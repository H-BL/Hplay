package com.hpplay.cluster

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Off-screen consumer for CarPlay alt-screen (type 111) decoder output.
 *
 * AndroidMediaSink's existing MediaCodec renders into [surface]. Its OES texture is sampled into
 * an RGBA pbuffer; glReadPixels is converted from bottom-up to top-down scanlines accepted by
 * the instrument firmware. Nothing is synthesized: with no decoder frames the sender stays idle.
 */
class ClusterHudCapture(
    val width: Int = ClusterHudSpec.WIDTH,
    val height: Int = ClusterHudSpec.HEIGHT,
    port: Int = ClusterHudSpec.DEFAULT_HOST_PORT,
    private val telemetrySource: ClusterTelemetrySource? = null,
    private val projectionMode: ClusterProjectionMode = ClusterProjectionMode.ULTRA,
    /** Atomic layout + palette from the active uiSync runtime. */
    private val sceneProvider: () -> com.hpplay.ultra.UltraThemeRuntime.Scene? = { null },
    private val log: (String) -> Unit = {},
    /** Output publisher. Default keeps the legacy WLK-FMAP v2 server on [port]. */
    publisher: ClusterVideoPublisher? = null,
    /** Optional one-shot RGBA dump hook for on-device geometry diagnostics. */
    private val debugFrameSink: ((ByteArray) -> Unit)? = null,
    private val themeGauges: Boolean = true,
    private val onVehicleState: ((ClusterTelemetrySnapshot) -> Unit)? = null,
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val ready = CountDownLatch(1)
    @Volatile private var setupFailure: Throwable? = null
    private val overlayMode = AtomicReference(projectionMode)
    @Volatile private var outputSurface: Surface? = null
    @Volatile private var surfaceTexture: SurfaceTexture? = null
    private val sender: ClusterVideoPublisher =
        publisher ?: ClusterFrameSender(port, width * height * 4, log)
    private val worker = HandlerThread("wuling-cluster-hud-gl").apply { start() }
    private val handler = Handler(worker.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglRead: EGLSurface = EGL14.EGL_NO_SURFACE
    private var textureId = 0
    private var program = 0
    private var aPosition = 0
    private var aTexCoord = 0
    private var uTexMatrix = 0
    private var overlayProgram = 0
    private var overlayPosition = 0
    private var overlayTexCoord = 0
    private var overlaySampler = 0
    private var overlayRenderer: ClusterHudOverlayRenderer? = null
    private val texMatrix = FloatArray(16)
    private val rowBuffer: ByteBuffer = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
    /** Reused top-down RGBA frame handed to the publisher (offer consumes it synchronously). */
    private val frameBuffer = ByteArray(width * height * 4)
    private val dcaProbe = NativeDcaProbe(width, height)
    private var frameCounter = 0L
    @Volatile private var decodedFrameCounter = 0L
    @Volatile private var lastDecodedAtNanos = 0L
    private val pageRedrawPending = AtomicBoolean(false)
    @Volatile private var telemetrySnapshot = ClusterTelemetrySnapshot()
    private var telemetryWorker: ScheduledExecutorService? = null
    private var telemetryProbed = false
    private var telemetryWasAvailable = false
    private var telemetryLastErrorAt = 0L

    init {
        require(width > 0 && height > 0)
        running.set(true)
        handler.post { setup() }
        val finished = ready.await(5, TimeUnit.SECONDS)
        val failure = setupFailure
        if (!finished || failure != null || outputSurface == null) {
            close()
            throw IllegalStateException("Could not initialize off-screen cluster capture", failure)
        }
        log("ClusterHudCapture ready ${width}x$height stride=${width * 4} port=${sender.localPort}")
        startTelemetry()
    }

    /** Feed this to AndroidMediaSink.setSurface(111, surface). */
    fun decoderSurface(): Surface = checkNotNull(outputSurface) { "capture is closed" }

    val localPort: Int get() = sender.localPort

    /** 只在主题或配色变化时重用近期手机帧，不把重绘当作解码心跳。 */
    fun refreshPage() {
        if (!running.get() || !pageRedrawPending.compareAndSet(false, true)) return
        handler.post {
            pageRedrawPending.set(false)
            if (!running.get() || !sender.hasClient || !hasRecentDecodedFrame(3_000L)) return@post
            val texture = surfaceTexture ?: return@post
            runCatching { drawAndRead(texture.timestamp) }
                .onFailure { Log.w(TAG, "page redraw failed", it) }
        }
    }

    /** Debug-only: re-render and dump the current texture/page without waiting for a new frame. */
    fun refreshFrameForDebug() {
        if (!running.get()) return
        handler.post {
            runCatching { drawAndRead(0L, forceDump = true, publish = false) }
                .onFailure { Log.w(TAG, "debug redraw failed", it) }
        }
    }

    fun stats(): String = "accepted=${sender.acceptedConnections.get()} sent=${sender.framesSent.get()} " +
        "droppedOffline=${sender.framesDroppedOffline.get()} readPixels=$frameCounter"

    /** Diagnostics for the settings panel and the Ultra auto-fallback watchdog. */
    fun diagnostics(): Map<String, Any?> = mapOf(
        "output" to "${width}x$height",
        "decodedFrames" to decodedFrameCounter,
        "publishedFrames" to frameCounter,
        "lastDecodedAgoMs" to if (lastDecodedAtNanos > 0L) {
            (System.nanoTime() - lastDecodedAtNanos) / 1_000_000L
        } else null,
        "acceptedConnections" to sender.acceptedConnections.get(),
        "framesSent" to sender.framesSent.get(),
        "framesDroppedOffline" to sender.framesDroppedOffline.get(),
        "telemetryAvailable" to telemetryWasAvailable,
        "layout" to sceneProvider()?.layoutId,
        "themeGauges" to themeGauges,
        "dca" to if (overlayMode.get() == ClusterProjectionMode.ULTRA) "phone" else null,
    )

    fun hasRecentDecodedFrame(timeoutMs: Long): Boolean =
        decodedFrameCounter > 0L && lastDecodedAtNanos > 0L &&
            System.nanoTime() - lastDecodedAtNanos <= timeoutMs * 1_000_000L

    private fun setup() {
        try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
            val version = IntArray(2)
            check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }
            val attributes = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(eglDisplay, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0) {
                "no RGBA8888 ES2 EGL config"
            }
            val config = checkNotNull(configs[0])
            eglRead = EGL14.eglCreatePbufferSurface(
                eglDisplay, config, intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE), 0,
            )
            check(eglRead != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface failed: 0x${Integer.toHexString(EGL14.eglGetError())}" }
            eglContext = EGL14.eglCreateContext(
                eglDisplay, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
            )
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
            check(EGL14.eglMakeCurrent(eglDisplay, eglRead, eglRead, eglContext)) { "eglMakeCurrent failed" }

            program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            aPosition = GLES20.glGetAttribLocation(program, "aPosition")
            aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
            uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
            check(aPosition >= 0 && aTexCoord >= 0 && uTexMatrix >= 0) { "GL attribute lookup failed" }
            overlayProgram = buildProgram(OVERLAY_VERTEX_SHADER, OVERLAY_FRAGMENT_SHADER)
            overlayPosition = GLES20.glGetAttribLocation(overlayProgram, "aPosition")
            overlayTexCoord = GLES20.glGetAttribLocation(overlayProgram, "aTexCoord")
            overlaySampler = GLES20.glGetUniformLocation(overlayProgram, "sTexture")
            check(overlayPosition >= 0 && overlayTexCoord >= 0 && overlaySampler >= 0) { "overlay GL lookup failed" }
            overlayRenderer = ClusterHudOverlayRenderer(
                width, height, { overlayMode.get() }, sceneProvider, log, themeGauges,
            )
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            textureId = textures[0]
            check(textureId != 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val texture = SurfaceTexture(textureId)
            texture.setOnFrameAvailableListener { handler.post { consumeFrame() } }
            surfaceTexture = texture
            outputSurface = Surface(texture)
            sender.start()
            ready.countDown()
        } catch (t: Throwable) {
            setupFailure = t
            ready.countDown()
        }
    }

    private fun consumeFrame() {
        if (!running.get()) return
        val texture = surfaceTexture ?: return
        try {
            texture.updateTexImage()
            texture.getTransformMatrix(texMatrix)
            // Decoder liveness is independent of the hub TCP client, local redraws and PNG dumps.
            decodedFrameCounter++
            lastDecodedAtNanos = System.nanoTime()
            if (!sender.hasClient) return
            drawAndRead(texture.timestamp, decoded = true)
        } catch (t: Throwable) {
            Log.e(TAG, "cluster capture frame failed", t)
        }
    }

    private fun drawAndRead(timestampNanos: Long, forceDump: Boolean = false, publish: Boolean = true, decoded: Boolean = false) {
        val scene = if (decoded && overlayMode.get() == ClusterProjectionMode.ULTRA) sceneProvider() else null
        GLES20.glViewport(0, 0, width, height)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 0, VERTICES)
        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 0, TEX_COORDS)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
        // Renderer caches the immutable overlay content; one upload per decoded frame.
        val overlayTexture = overlayRenderer?.upload(telemetrySnapshot)
        if (overlayTexture != null)
            drawOverlay(overlayTexture)
        val frame = readPixelsTopDown()
        // Never encode a PNG on the GL worker during ordinary driving or page changes.
        if (forceDump) runCatching { debugFrameSink?.invoke(frame) }
        if (publish && sender.offer(frame)) {
            frameCounter++
            if (scene != null && scene === sceneProvider()) {
                dcaProbe.sample(scene, frame, System.nanoTime() / 1_000_000L)?.let(log)
            }
        }
        if (frameCounter == 1L || frameCounter % 150L == 0L) {
            log("ClusterHudCapture frame=$frameCounter surfaceTs=$timestampNanos ${stats()}")
        }
    }

    private fun readPixelsTopDown(): ByteArray {
        rowBuffer.position(0)
        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rowBuffer)
        // glReadPixels calls the framebuffer's bottom row "row 0"; scan out top-down into the
        // reused buffer so publishing allocates nothing per frame.
        val stride = width * 4
        val frame = frameBuffer
        for (y in 0 until height) {
            rowBuffer.position((height - 1 - y) * stride)
            rowBuffer.get(frame, y * stride, stride)
        }
        return frame
    }

    /**
     * Switch the HUD policy for subsequent decoded frames without rebuilding the
     * decoder Surface or reconnecting the instrument. This changes overlay content
     * only; the session owner (not this capture) decides which video may be offered.
     */
    fun setProjectionMode(mode: ClusterProjectionMode) {
        val previous = overlayMode.getAndSet(mode)
        if (previous != mode) log("ClusterHud overlay mode $previous -> $mode")
    }

    private fun startTelemetry() {
        val source = telemetrySource ?: return
        val worker = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "wuling-cluster-telemetry").apply { isDaemon = true }
        }
        telemetryWorker = worker
        worker.scheduleWithFixedDelay({
            if (!running.get()) return@scheduleWithFixedDelay
            val fresh = try {
                source.read()
            } catch (t: Exception) {
                val now = System.currentTimeMillis()
                if (now - telemetryLastErrorAt > 10_000L) {
                    telemetryLastErrorAt = now
                    log("ClusterHud telemetry read failed: ${t.javaClass.simpleName}")
                }
                ClusterTelemetrySnapshot()
            }
            if (!running.get()) return@scheduleWithFixedDelay
            if (!telemetryProbed || fresh != telemetrySnapshot) {
                val available = fresh.hasDisplayFields || fresh.tireKpa != null || fresh.hasAssistSignals
                if (!telemetryProbed || available != telemetryWasAvailable) log("ClusterHud telemetry available=$available")
                telemetryProbed = true
                telemetryWasAvailable = available
                telemetrySnapshot = fresh
                try {
                    onVehicleState?.invoke(fresh)
                } catch (e: Exception) {
                    telemetryProbed = false
                    Log.w(TAG, "vehicleState update failed", e)
                }
            }
        }, 0L, if (onVehicleState != null) 100L else 500L, TimeUnit.MILLISECONDS)
    }

    private fun drawOverlay(texture: Int) {
        GLES20.glUseProgram(overlayProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glUniform1i(overlaySampler, 0)
        GLES20.glVertexAttribPointer(overlayPosition, 2, GLES20.GL_FLOAT, false, 0, VERTICES)
        GLES20.glEnableVertexAttribArray(overlayPosition)
        GLES20.glVertexAttribPointer(overlayTexCoord, 2, GLES20.GL_FLOAT, false, 0, OVERLAY_TEX_COORDS)
        GLES20.glEnableVertexAttribArray(overlayTexCoord)
        GLES20.glEnable(GLES20.GL_BLEND)
        // Android Canvas bitmaps and GLUtils uploads are premultiplied-alpha.
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisableVertexAttribArray(overlayPosition)
        GLES20.glDisableVertexAttribArray(overlayTexCoord)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    override fun close() {
        if (!running.getAndSet(false)) return
        telemetryWorker?.shutdownNow()
        telemetryWorker = null
        sender.close()
        val done = CountDownLatch(1)
        val posted = handler.post {
            try { releaseGl() } catch (t: Throwable) { Log.w(TAG, "GL release failed", t) } finally { done.countDown() }
        }
        if (posted) done.await(1500, TimeUnit.MILLISECONDS)
        worker.quitSafely()
    }

    private fun releaseGl() {
        overlayRenderer?.close()
        overlayRenderer = null
        if (overlayProgram != 0) { GLES20.glDeleteProgram(overlayProgram); overlayProgram = 0 }
        outputSurface?.let { runCatching { it.release() } }
        outputSurface = null
        surfaceTexture?.let { runCatching { it.release() } }
        surfaceTexture = null
        if (textureId != 0) { GLES20.glDeleteTextures(1, intArrayOf(textureId), 0); textureId = 0 }
        if (program != 0) { GLES20.glDeleteProgram(program); program = 0 }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglRead != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglRead)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(eglDisplay)
        }
        eglRead = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        eglDisplay = EGL14.EGL_NO_DISPLAY
    }

    private fun buildProgram(vertex: String, fragment: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertex)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragment)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs); GLES20.glAttachShader(p, fs); GLES20.glLinkProgram(p)
        val status = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs); GLES20.glDeleteShader(fs)
        if (status[0] == 0) { val msg = GLES20.glGetProgramInfoLog(p); GLES20.glDeleteProgram(p); error("program link: $msg") }
        return p
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source); GLES20.glCompileShader(shader)
        val status = IntArray(1); GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) { val msg = GLES20.glGetShaderInfoLog(shader); GLES20.glDeleteShader(shader); error("shader: $msg") }
        return shader
    }

    companion object {
        private const val TAG = "ClusterHudCapture"
        private val VERTICES: FloatBuffer = floatBuffer(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private val TEX_COORDS: FloatBuffer = floatBuffer(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        /** Canvas row 0 is the image's top; GL texture row 0 is the framebuffer's bottom. */
        private val OVERLAY_TEX_COORDS: FloatBuffer = floatBuffer(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
        private fun floatBuffer(vararg values: Float): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(values); position(0) }

        private const val VERTEX_SHADER = "attribute vec4 aPosition; attribute vec4 aTexCoord; uniform mat4 uTexMatrix; varying vec2 vTexCoord; void main(){ gl_Position=aPosition; vTexCoord=(uTexMatrix*aTexCoord).xy; }"
        private const val FRAGMENT_SHADER = "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 vTexCoord; uniform samplerExternalOES sTexture; void main(){ gl_FragColor=texture2D(sTexture,vTexCoord); }"
        private const val OVERLAY_VERTEX_SHADER = "attribute vec4 aPosition; attribute vec4 aTexCoord; varying vec2 vTexCoord; void main(){ gl_Position=aPosition; vTexCoord=aTexCoord.xy; }"
        private const val OVERLAY_FRAGMENT_SHADER = "precision mediump float; varying vec2 vTexCoord; uniform sampler2D sTexture; void main(){ gl_FragColor=texture2D(sTexture,vTexCoord); }"
    }
}
