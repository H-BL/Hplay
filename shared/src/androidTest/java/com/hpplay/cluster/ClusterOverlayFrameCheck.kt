package com.hpplay.cluster

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import com.hpplay.ultra.UltraThemeCatalog
import com.hpplay.ultra.UltraThemeRuntime
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 模拟器 app_process 入口。用真实 OES → GL 合成 → RGBA 路径，不连接车辆或手机。 */
object ClusterOverlayFrameCheck {
    private const val W = 1280
    private const val H = 480

    private fun litLampCount(
        s: ClusterTelemetrySnapshot,
    ): Int {
        var count = 0

        if (s.leftTurnOn == true) count++
        if (s.rightTurnOn == true) count++
        if (s.lowBeamOn == true) count++
        if (s.highBeamOn == true) count++
        if (s.frontFogOn == true) count++
        if (s.rearFogOn == true) count++

        return count
    }

    private fun allowedUpperMapPixel(
        x: Int,
        y: Int,
        lampCount: Int,
    ): Boolean {
        if (y !in 21 until 60) return false
        if (lampCount <= 0) return false

        for (i in 0 until lampCount) {
            val left = 64 + i * 44

            if (x in (left - 3) until (left + 37)) {
                return true
            }
        }

        return false
    }

    private fun checkPhonePixels(
        baseline: ByteArray,
        result: ByteArray,
        fullMap: Boolean,
        snapshot: ClusterTelemetrySnapshot,
        layoutName: String,
    ) {
        check(baseline.size == W * H * 4)
        check(result.size == baseline.size)

        val xStart = if (fullMap) 0 else 440
        val xEnd = if (fullMap) W else 840

        val yStart = if (fullMap) 0 else 80
        val yEnd = if (fullMap) 343 else 400

        val lamps = if (fullMap) {
            litLampCount(snapshot)
        } else {
            0
        }

        val changedByLamp = IntArray(lamps)

        for (y in yStart until yEnd) {
            for (x in xStart until xEnd) {
                val p = (y * W + x) * 4

                val changed =
                    result[p] != baseline[p] ||
                        result[p + 1] != baseline[p + 1] ||
                        result[p + 2] != baseline[p + 2] ||
                        result[p + 3] != baseline[p + 3]

                if (!changed) continue

                if (
                    fullMap &&
                    allowedUpperMapPixel(x, y, lamps)
                ) {
                    for (i in 0 until lamps) {
                        val left = 64 + i * 44

                        if (
                            x in (left - 3) until (left + 37)
                        ) {
                            changedByLamp[i]++
                            break
                        }
                    }

                    continue
                }

                error(
                    "$layoutName 手机内容受到覆盖 x=$x y=$y"
                )
            }
        }

        if (fullMap) {
            for (i in changedByLamp.indices) {
                check(changedByLamp[i] > 0) {
                    "$layoutName 第 $i 个点亮灯语没有输出"
                }
            }
        }
    }

    private class Frames : ClusterVideoPublisher {
        val queue = LinkedBlockingQueue<ByteArray>()
        override val localPort = 0
        override val hasClient = true
        override val acceptedConnections = AtomicLong(1)
        override val framesSent = AtomicLong()
        override val framesDroppedOffline = AtomicLong()
        override fun start() = Unit
        override fun close() = Unit
        override fun offer(frame: ByteArray) = queue.offer(frame.copyOf())
    }

    @JvmStatic fun main(args: Array<String>) {
        if (Looper.myLooper() == null) Looper.prepare()
        // 独立的 app_process 不经过应用进程的字体初始化。
        if (android.graphics.Typeface.DEFAULT == null) {
            android.graphics.Typeface::class.java.getDeclaredMethod("loadPreinstalledSystemFontMap").invoke(null)
        }
        runCheck(args, false)
        runCheck(args, true)
    }

    private fun runCheck(args: Array<String>, gauges: Boolean) {
        val frames = Frames()
        val scene = AtomicReference(UltraThemeRuntime.Scene(UltraThemeCatalog.MAPS_MEDIA, "vibrant"))
        val vehicle = AtomicReference(ClusterTelemetrySnapshot())
        val sampled = LinkedBlockingQueue<ClusterTelemetrySnapshot>()
        val driving = ClusterTelemetrySnapshot(speedKmh = 68, gear = "D", lampWord1 = 5L,
            doorsOpen = true, socPercent = 72, powerPct = 25, powerKw = 26, rangeKm = 160,
            powertrain = "PHEV", hybridMode = 2, evRangeKm = 86, fuelRangeKm = 310, fuelBars = 50,
            driveMode = "ECO", clockText = "09:41", odoKm = 55848)
        ClusterHudCapture(publisher = frames, themeGauges = gauges, sceneProvider = { scene.get() },
            telemetrySource = {
            vehicle.get().also { sampled.offer(it) }
        }).use { capture ->
            val surface = capture.decoderSurface()
            // Canvas 不像视频解码器那样自行设置输出缓冲区大小。
            val texture = capture.javaClass.getDeclaredField("surfaceTexture").apply { isAccessible = true }
            (texture.get(capture) as android.graphics.SurfaceTexture).setDefaultBufferSize(W, H)
            fun frame(background: Bitmap? = null): ByteArray {
                val canvas = surface.lockCanvas(null)
                try {
                    check(canvas.width == W && canvas.height == H)
                    if (background != null) {
                        canvas.drawBitmap(background, 0f, 0f, null)
                    } else {
                        canvas.drawColor(Color.rgb(38, 146, 184))
                        val paint = android.graphics.Paint()
                        for (i in 0..7) {
                            paint.color = Color.rgb(42 + 18 * i, 192 - 9 * i, 98 + 10 * i)
                            canvas.drawRect(160f * i, 343f, 160f * (i + 1), H.toFloat(), paint)
                        }
                    }
                } finally { surface.unlockCanvasAndPost(canvas) }
                return checkNotNull(frames.queue.poll(3, TimeUnit.SECONDS)) { "未收到合成帧" }
            }
            fun report(value: ClusterTelemetrySnapshot) {
                vehicle.set(value)
                sampled.clear()
                check((1..3).any { sampled.poll(2, TimeUnit.SECONDS) == value }) { "遥测未更新" }
                // 下一次采样确认上一个快照已交给 GL 线程。
                check(sampled.poll(2, TimeUnit.SECONDS) == value)
            }
            val raw = frame()
            check(raw.size == W * H * 4 && raw[0].toInt() == 38 && raw[343 * W * 4].toInt() == 42)
            fun changes(data: ByteArray, x0: Int, y0: Int, x1: Int, y1: Int): Int {
                var count = 0
                for (y in y0 until y1) for (x in x0 until x1) {
                    val p = (y * W + x) * 4
                    if ((0..3).any { raw[p + it] != data[p + it] }) count++
                }
                return count
            }
            fun save(name: String, data: ByteArray) {
                if (args.isEmpty()) return
                val image = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
                image.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(data))
                File(args[0], "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                image.recycle()
            }
            // SurfaceTexture 在纹理边界可能插值。每种输入先采一份没有叠层的同路径基准。
            val phonePage = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
            val phoneCanvas = android.graphics.Canvas(phonePage)
            val phonePaint = android.graphics.Paint()
            fun phoneFrame(colour: Int): ByteArray {
                phoneCanvas.drawColor(Color.rgb(15, 24, 36))
                phonePaint.color = colour
                phoneCanvas.drawRect(440f, 80f, 840f, 400f, phonePaint)
                return frame(phonePage)
            }
            val inputs = listOf(Color.RED, Color.BLUE, Color.GREEN).associateWith { phoneFrame(it) }
            for ((colour, input) in inputs) {
                val mid = (240 * W + 640) * 4
                check(input[mid].toInt() and 255 == Color.red(colour) && input[mid + 1].toInt() and 255 == Color.green(colour) &&
                    input[mid + 2].toInt() and 255 == Color.blue(colour)) { "输入没有切换" }
                val edge = (80 * W + 440) * 4
                println("OES baseline at 440,80: ${input.slice(edge..edge+2).map { it.toInt() and 255 }}")
            }
            report(driving)
            check(!frame().contentEquals(raw)) { "安全层首次绘制失败" }
            val renderer = capture.javaClass.getDeclaredField("overlayRenderer").apply { isAccessible = true }.get(capture)!!
            val bitmap = renderer.javaClass.getDeclaredField("bitmap").apply { isAccessible = true }.get(renderer) as Bitmap
            var redraws = 0
            repeat(5) { n ->
                val generation = bitmap.generationId
                report(driving.copy(odoKm = if (gauges) driving.odoKm else 56000L + n,
                    adasTargetType = n, tireKpa = listOf(235 + n, 240, 240, 240)))
                frame()
                if (bitmap.generationId != generation) redraws++
            }
            println("unrelatedTelemetryRedraws=$redraws/5")
            val layouts = listOf(UltraThemeCatalog.MAPS_MEDIA, UltraThemeCatalog.DIGI_RING,
                UltraThemeCatalog.MODULAR, UltraThemeCatalog.DIGI_BAND, UltraThemeCatalog.COBRANDED,
                UltraThemeCatalog.DIGI_BAND_TICKS, UltraThemeCatalog.MAPS_MEDIA)
            val fingerprints = mutableSetOf<Int>()
            var firstMap = 0
            for ((index, id) in layouts.withIndex()) {
                val layout = checkNotNull(UltraThemeCatalog.layout(id))
                scene.set(UltraThemeRuntime.Scene(id, layout.defaultPalette))
                val rendered = frame()
                if (gauges) save(layout.name, rendered) else if (index == 0) save("safety", rendered)
                val bottom = changes(rendered, 0, 343, W, H)
                val card = changes(rendered, 440, 80, 840, 400)
                val alerts = changes(rendered, 440, 0, 840, 70)
                val safety = changes(rendered, 0, 70, 430, 343)
                println("gauges=$gauges ${layout.name} bottom=$bottom card=$card alerts=$alerts safety=$safety")
                check(alerts > 0)
                if (!gauges) {
                    check(bottom == 0 && card == 0 && safety > 0) { "仅安全读数时不应有表盘或分页" }
                } else if (id == UltraThemeCatalog.MAPS_MEDIA) {
                    check(
                        changes(rendered, 0, 60, W, 343) == 0
                    ) {
                        "MapsMedia y=60..342 地图内容区被覆盖"
                    }
                    check(bottom in 1 until W * 137 / 2) { "读数缺失或整宽底板遮挡" }
                    if (index == 0) firstMap = rendered.contentHashCode()
                    else check(firstMap == rendered.contentHashCode()) { "切回地图有残留" }
                } else {
                    check(card == 0 && safety > 0 && changes(rendered, 860, 80, 1260, 400) > 0)
                }
                fingerprints.add(rendered.contentHashCode())
                check(rendered.contentEquals(frame())) { "重复帧残留了不同的叠层" }
                if (gauges && id == UltraThemeCatalog.DIGI_RING) {
                    scene.set(UltraThemeRuntime.Scene(id, "blue"))
                    val blue = frame()
                    check(!blue.contentEquals(rendered) && changes(blue, 440, 80, 840, 400) == 0)
                    val region = mapOf("identifier" to "popover:info?zone=13810C29-CC04-5887-9815-22219CA34620",
                        "bounds" to listOf(1290, 30, 600, 600), "transform2D" to listOf(1, 0, 0, 1, 0, 0), "opacity" to 1)
                    val mask = com.hpplay.ultra.UltraRemoteRegion.parse(id, listOf(region))
                    scene.set(UltraThemeRuntime.Scene(id, "blue", mask))
                    val popped = frame()
                    check(changes(popped, 900, 90, 1220, 380) == 0) { "右表仍然遮住原生弹窗" }
                    check(changes(popped, 440, 80, 840, 400) == 0 && changes(popped, 120, 180, 310, 270) > 0)
                    scene.set(UltraThemeRuntime.Scene(id, "blue"))
                    check(blue.contentEquals(frame())) { "弹窗收回后仍有遮罩" }
                    println("DigiRing: popover visible, speed retained, mask cleared")
                }
            }
            check(fingerprints.size == if (gauges) 6 else 1)
            check(redraws == 0) { "无关车况不应导致原画模式重绘" }

            run {
                val base = driving.copy(
                    lampWord1 = null,
                    carBodyWord = 0,
                    brakeRedActive = false,
                    brakeYellowActive = false,
                    autoHighBeamMode = 0,
                )

                val left = base.copy(
                    carBodyWord = 1 shl 8,
                )

                val right = base.copy(
                    carBodyWord = 1 shl 9,
                )

                val rearFog = base.copy(
                    carBodyWord = 1 shl 12,
                )

                check(
                    !ClusterHudOverlayPolicy.sameSafety(
                        base, left
                    )
                ) {
                    "左转向灯回退字段未触发重绘"
                }

                check(
                    !ClusterHudOverlayPolicy.sameSafety(
                        base, right
                    )
                ) {
                    "右转向灯回退字段未触发重绘"
                }

                check(
                    !ClusterHudOverlayPolicy.sameSafety(
                        base, rearFog
                    )
                ) {
                    "后雾灯回退字段未触发重绘"
                }

                check(
                    !ClusterHudOverlayPolicy.sameSafety(
                        base.copy(brakeYellowActive = true),
                        base.copy(brakeRedActive = true),
                    )
                ) {
                    "制动告警颜色变化未触发重绘"
                }

                check(
                    !ClusterHudOverlayPolicy.sameSafety(
                        base.copy(autoHighBeamMode = 1),
                        base.copy(autoHighBeamMode = 2),
                    )
                ) {
                    "自动远光模式变化未触发重绘"
                }

                check(
                    ClusterHudOverlayPolicy.sameGauges(
                        base,
                        base.copy(
                            clockText = "23:59",
                            odoKm = 999999L,
                            tripKm = 123.4,
                            tireKpa = listOf(
                                230, 231, 232, 233
                            ),
                            adasTargetType = 3,
                        ),
                    )
                ) {
                    "无关字段仍然触发主题重绘"
                }

                check(
                    !ClusterHudOverlayPolicy.sameGauges(
                        base.copy(hybridMode = 1),
                        base.copy(hybridMode = 3),
                    )
                ) {
                    "EV 绿色与蓝色状态切换未触发重绘"
                }

                check(
                    !ClusterHudOverlayPolicy.sameGauges(
                        base.copy(powerKw = -24),
                        base.copy(powerKw = 24),
                    )
                ) {
                    "功率方向变化未触发重绘"
                }

                println("PASS: safety and gauge cache dependencies")
            }
            // 模拟 111 在同一布局中连续切换中央内容，包含静止帧和切回原页。
            for (layout in UltraThemeCatalog.Layout.entries.filter { it.map == UltraThemeCatalog.dynamicCard }) {
                scene.set(UltraThemeRuntime.Scene(layout.id, layout.defaultPalette))
                val first = phoneFrame(Color.RED)
                val firstInput = inputs.getValue(Color.RED)
                for ((colour, input) in inputs) {
                    val next = phoneFrame(colour)
                    for (y in 0 until H) for (x in 0 until W) {
                        val i = (y * W + x) * 4
                        for (c in 0..3) {
                            val p = i + c
                            if (x in 440 until 840 && y in 80 until 400) {
                                check(next[p] == input[p]) { "${layout.name}: 中央页被覆盖 $x,$y" }
                            } else {
                                check(next[p] - input[p] == first[p] - firstInput[p]) { "${layout.name}: 切页影响表盘 $x,$y" }
                            }
                        }
                    }
                    check(next.contentEquals(phoneFrame(colour)))
                }
                check(first.contentEquals(phoneFrame(Color.RED)))
                println("${layout.name}: DCA changed, gauges unchanged")
            }
            scene.set(UltraThemeRuntime.Scene(UltraThemeCatalog.MAPS_MEDIA, "vibrant"))
            report(ClusterTelemetrySnapshot(speedKmh = 0, gear = "P"))
            val parked = frame()
            check(if (gauges) changes(parked, 410, 343, 840, H) > 0 else changes(parked, 0, 70, 430, 343) > 0) {
                "零车速和驻车挡应可见"
            }
            report(ClusterTelemetrySnapshot())
            check(raw.contentEquals(frame())) { "车况清空后仍有旧纹理" }
            if (gauges && args.size >= 2) {
                val panel = checkNotNull(
                    android.graphics.BitmapFactory.decodeFile(
                        File(args[1], "panel.png").path
                    )
                )

                val map = checkNotNull(
                    android.graphics.BitmapFactory.decodeFile(
                        File(args[1], "map.png").path
                    )
                )

                try {
                    val panelBase = frame(panel)
                    val mapBase = frame(map)

                    val cleanDriving = driving.copy(
                        doorsOpen = false,
                        openDoors = emptyList(),
                        charging = false,
                        brakeRedActive = false,
                        brakeYellowActive = false,
                        hdcState = 0,
                        autoHighBeamMode = 0,
                        lampWord2 = 0L,
                    )

                    check(cleanDriving.alerts.isEmpty())

                    report(cleanDriving)

                    for (
                        layout in UltraThemeCatalog.Layout.entries
                    ) {
                        scene.set(
                            UltraThemeRuntime.Scene(
                                layout.id,
                                layout.defaultPalette,
                            )
                        )

                        val full =
                            layout == UltraThemeCatalog.Layout.MAPS_MEDIA

                        val baseline = if (full) {
                            mapBase
                        } else {
                            panelBase
                        }

                        val result = frame(
                            if (full) map else panel
                        )

                        checkPhonePixels(
                            baseline = baseline,
                            result = result,
                            fullMap = full,
                            snapshot = cleanDriving,
                            layoutName = layout.name,
                        )

                        val repeated = frame(
                            if (full) map else panel
                        )

                        check(result.contentEquals(repeated)) {
                            "${layout.name} 真图重复渲染结果不一致"
                        }

                        println(
                            "${layout.name} protectedPhonePixelsUnchanged=true"
                        )

                        save(
                            "view-${layout.name}",
                            result,
                        )
                    }

                    scene.set(
                        UltraThemeRuntime.Scene(
                            UltraThemeCatalog.MAPS_MEDIA,
                            "vibrant",
                        )
                    )

                    val noLamps = cleanDriving.copy(
                        lampWord1 = 1L,
                        carBodyWord = 0,
                    )

                    report(noLamps)

                    val noLampResult = frame(map)

                    checkPhonePixels(
                        baseline = mapBase,
                        result = noLampResult,
                        fullMap = true,
                        snapshot = noLamps,
                        layoutName = "MAPS_MEDIA_NO_LAMPS",
                    )

                    save(
                        "view-MAPS_MEDIA_NO_LAMPS",
                        noLampResult,
                    )

                    val allLamps = cleanDriving.copy(
                        lampWord1 =
                            (1L shl 0) or
                                (1L shl 2) or
                                (1L shl 3) or
                                (1L shl 4) or
                                (1L shl 5) or
                                (1L shl 6) or
                                (1L shl 7),
                    )

                    report(allLamps)

                    val allLampResult = frame(map)

                    checkPhonePixels(
                        baseline = mapBase,
                        result = allLampResult,
                        fullMap = true,
                        snapshot = allLamps,
                        layoutName = "MAPS_MEDIA_ALL_LAMPS",
                    )

                    save(
                        "view-MAPS_MEDIA_ALL_LAMPS",
                        allLampResult,
                    )

                    report(ClusterTelemetrySnapshot())

                    check(mapBase.contentEquals(frame(map))) {
                        "所有灯语关闭后地图仍有叠层残留"
                    }
                } finally {
                    panel.recycle()
                    map.recycle()
                }
            }

            println("PASS: themeGauges=$gauges")
        }
    }
}
