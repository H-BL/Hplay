package com.hpplay.cluster

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import com.sgmw.lingos.hvac.IHvac
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

interface SgmwClimateService : AutoCloseable {
    val supported: Boolean
    fun start()
    fun stop()
    fun current(): ClusterClimate?
    fun canAdjust(): Boolean
    fun send(command: HvacCommand): Boolean
    fun sendAsync(command: HvacCommand, report: (Boolean) -> Unit)
    fun openPanel(context: Context): Boolean
}

/** 仅绑定正在运行、版本和接口匹配的原厂服务。两种入口共用串行工作线程，不注册单例监听器。 */
internal class SgmwClimateReader(
    private val app: Context,
    private val onSample: () -> Unit = {},
) : SgmwClimateService, SgmwCabinService {
    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "sgmw-climate").apply { isDaemon = true }
    }
    @Volatile private var link: Link? = null

    internal data class Sample(
        val timeMs: Long, val state: ClusterClimate, val parked: Boolean = false,
        val cabin: CabinState = CabinState(),
        val originalParking: Boolean = false,
        /** 车辆数据实时有效。空调可在行驶中调节；照明与提示偏好仍要求驻车。 */
        val live: Boolean = false,
        /** 空调控制通道本身的可用性：IHvac 可读且有新鲜回读。写入不再依赖仪表帧。 */
        val control: Boolean = false,
    ) {
        fun current(nowMs: Long) = state.takeIf { nowMs - timeMs in 0L until 2_000L }
        // 空调写只要求「有新鲜的原车回读 + 控制通道活着」，仪表帧冻结（vehicleFresh=false）不再拦写。
        fun writable(nowMs: Long) = control && nowMs - timeMs in 0L until 1_500L
        fun allows(command: HvacCommand, nowMs: Long) = writable(nowMs) &&
            (command !is HvacCommand.Property || state.supports(command))
        fun allowsCabin(command: CabinCommand, nowMs: Long) = when (command) {
            is CabinCommand.Preset -> writable(nowMs) && cabin.allows(command)
            is CabinCommand.Setting -> parked && nowMs - timeMs in 0L until 1_500L && cabin.allows(command)
        }
    }

    override fun cabin() = link?.sample?.takeIf { it.current(SystemClock.elapsedRealtime()) != null }?.cabin

    fun parkedNow(): Boolean = link?.sample?.let {
        it.parked && SystemClock.elapsedRealtime() - it.timeMs in 0L until 1_500L
    } == true

    fun correctDoorPositions(snapshot: ClusterTelemetrySnapshot): ClusterTelemetrySnapshot =
        link?.properties?.correctDoorPositions(snapshot) ?: snapshot

    override fun current(): ClusterClimate? = link?.sample?.current(SystemClock.elapsedRealtime())
    override fun canAdjust() = link?.sample?.writable(SystemClock.elapsedRealtime()) == true

    override val supported by lazy {
        if (Build.VERSION.SDK_INT != 28) return@lazy false
        runCatching {
            val pm = app.packageManager
            val pkg = pm.getPackageInfo(SERVICE.packageName, 0)
            val service = pm.getServiceInfo(SERVICE, 0)
            pkg.longVersionCode == 359L && pkg.versionName == "SGMW-E230_SGMWHvac_65a334c_260122_T" &&
                service.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0 &&
                service.enabled && service.exported && service.permission.isNullOrEmpty()
        }.getOrDefault(false)
    }

    override fun start() {
        if (link != null || worker.isShutdown || !supported) return
        val next = Link()
        link = next
        val granted = app.checkSelfPermission(CLIMATE_PERMISSION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val info = app.checkSelfPermission("android.car.permission.CAR_INFO") == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted || info) {
            next.properties = runCatching { SgmwCarClimate(app).apply { start() } }.getOrNull()
        }
        Log.i(TAG, "[hvac] OEM climatePermission=$granted propertyClient=${next.properties != null}")
        val intent = Intent(SERVICE.className).setComponent(SERVICE)
        if (!runCatching { app.bindService(intent, next, 0) }.getOrDefault(false)) {
            stop()
            Log.i(TAG, "[hvac] OEM service unavailable")
        }
    }

    override fun stop() {
        val old = link ?: return
        link = null
        old.clear()
        runCatching { old.properties?.close() }
        runCatching { app.unbindService(old) }
    }

    override fun close() {
        stop()
        worker.shutdownNow()
    }

    /** 只在用户点选入口时打开原厂界面，不用其他命令代替 A/C、AUTO 或后除霜。 */
    override fun openPanel(context: Context): Boolean {
        if (!supported) return false
        return runCatching {
            val pm = app.packageManager
            val intent = pm.getLaunchIntentForPackage(SERVICE.packageName)
                ?: Intent.makeMainActivity(ComponentName(SERVICE.packageName, "com.sgmw.lingos.hvac.ui.MainActivity"))
            val component = intent.component ?: return false
            if (component.packageName != SERVICE.packageName) return false
            val info = pm.getActivityInfo(component, 0)
            if (!info.enabled || !info.exported || !info.permission.isNullOrEmpty()) return false
            context.startActivity(intent)
        }.isSuccess
    }

    private fun enqueue(command: HvacCommand, report: ((Boolean) -> Unit)?): Future<Boolean>? {
        val label = command.javaClass.simpleName
        val task = submit(label, report, { sample, now -> sample.allows(command, now) }) { owner, api, _ ->
            val sent = SgmwClimate.send(api, command) { property -> owner.properties?.send(property) == true }
            if (sent) owner.expect(command)
            sent
        }
        if (task == null) {
            val reason = when {
                current() == null -> "no-readback"
                !canAdjust() -> "vehicle-data-stale"
                else -> "unsupported-or-disconnected"
            }
            Log.i(TAG, "[hvac] OEM $label refused=$reason")
        }
        return task
    }

    override fun sendCabin(command: CabinCommand, report: (Boolean) -> Unit) {
        val expected = cabin() ?: return report(false)
        val task = submit(command.javaClass.simpleName, report, { sample, now ->
            sample.cabin == expected && sample.allowsCabin(command, now)
        }, command is CabinCommand.Setting) { owner, api, stillAllowed ->
            when (command) {
                is CabinCommand.Preset -> command.target.applyTo(api, requireNotNull(expected.preset), stillAllowed)
                is CabinCommand.Setting -> owner.properties?.setPreference(command,
                    expected.settings.getValue(command.key), stillAllowed) == true
            }
        }
        if (task == null) report(false)
    }

    private fun submit(
        label: String, report: ((Boolean) -> Unit)?, allowed: (Sample, Long) -> Boolean,
        requiresParking: Boolean = false,
        operation: (Link, IHvac, () -> Boolean) -> Boolean,
    ): Future<Boolean>? {
        val owner = link ?: return null
        val api = owner.api ?: return null
        val started = SystemClock.elapsedRealtime()
        if (!allowed(owner.sample ?: return null, started)) return null
        return runCatching {
            worker.submit<Boolean> {
                fun stillAllowed(): Boolean {
                    val now = SystemClock.elapsedRealtime()
                    return link === owner && owner.api === api && now - started in 0L until 600L &&
                        allowed(owner.sample ?: return false, now) && api.asBinder().isBinderAlive
                }
                val sent = runCatching {
                    if (!stillAllowed()) return@runCatching false
                    if (requiresParking && owner.sample?.originalParking == true) {
                        val frame = owner.properties?.parkingFrame()
                        if (!owner.parking.observe(SystemClock.elapsedRealtime(), frame)) return@runCatching false
                    }
                    stillAllowed() && operation(owner, api, ::stillAllowed)
                }.getOrDefault(false)
                Log.i(TAG, "[hvac] OEM $label sent=$sent")
                report?.invoke(sent)
                sent
            }
        }.getOrNull()
    }

    override fun sendAsync(command: HvacCommand, report: (Boolean) -> Unit) {
        if (enqueue(command, report) == null) report(false)
    }

    /** 仅供 CAF 工作线程等待受理。超时不重试，也不把目标值写入回读缓存。 */
    override fun send(command: HvacCommand): Boolean {
        val task = enqueue(command, null) ?: return false
        return try {
            task.get(800, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            task.cancel(false)
            if (e is InterruptedException) Thread.currentThread().interrupt()
            Log.w(TAG, "[hvac] OEM write unconfirmed: ${e.javaClass.simpleName}")
            false
        }
    }

    private inner class Link : ServiceConnection {
        @Volatile var sample: Sample? = null
        @Volatile var api: IHvac? = null
        var properties: SgmwCarClimate? = null
        @Volatile var parking = F510ParkingGuard()
        private var poll: ScheduledFuture<*>? = null
        private var generation = 0L
        private val pending = mutableMapOf<String, Pair<HvacCommand, Long>>()

        @Synchronized fun expect(command: HvacCommand) {
            if (link === this && api != null) pending[command.javaClass.simpleName] = command to SystemClock.elapsedRealtime()
        }

        private fun checkFeedback(state: ClusterClimate?, now: Long) {
            val it = pending.entries.iterator()
            while (it.hasNext()) {
                val (name, request) = it.next()
                val matches = state?.let { sample -> SgmwClimate.matches(sample, request.first) }
                if (matches != true && now - request.second < 2_500L) continue
                val result = when (matches) { true -> "matched"; false -> "different"; null -> "unavailable" }
                Log.i(TAG, "[hvac] OEM $name feedback=$result")
                it.remove()
            }
        }

        @Synchronized fun clear() {
            pending.clear()
            generation++
            poll?.cancel(false)
            poll = null
            val hadState = sample != null
            sample = null
            api = null
            if (hadState && !worker.isShutdown) worker.execute { runCatching(onSample) }
        }

        override fun onServiceDisconnected(name: ComponentName) = clear()
        override fun onBindingDied(name: ComponentName) {
            if (link === this) stop()
        }
        override fun onNullBinding(name: ComponentName) {
            if (link === this) stop()
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (link !== this || name != SERVICE) return
            clear()
            val epoch = generation
            val service = IHvac.Stub.asInterface(binder) ?: return
            val hub = WulingHubClusterTelemetrySource(timeoutMs = 450)
            val guard = F510ParkingGuard()
            parking = guard
            var lastSource = ""
            poll = worker.scheduleWithFixedDelay({
                val started = SystemClock.elapsedRealtime()
                val value = runCatching {
                    if (!binder.isBinderAlive || binder.interfaceDescriptor != "com.sgmw.lingos.hvac.IHvac") return@runCatching null
                    val power = service.getOnOffStatus()
                    val state = SgmwClimate.decode(power, service.getAcStatus(), service.getTempLevel(),
                        service.getWindLevel(), service.getWindMode(), service.getLoopMode(), service.isBeforeDeforestOn())
                        ?: return@runCatching null
                    val enhanced = runCatching { properties?.read(state) }.getOrNull() ?: state
                    enhanced.takeIf { service.getOnOffStatus() == power }
                }.getOrNull()
                val cabin = if (value != null) CabinState(
                    preset = runCatching { CabinPreset.read(service) }.getOrNull(),
                    settings = runCatching { properties?.readSettings() }.getOrNull().orEmpty(),
                ) else CabinState()
                // 原车帧有效时不请求基座；原车读到行驶或异常时，也不能换来源放行驻车。
                val frame = runCatching { properties?.parkingFrame() }.getOrNull()
                val original = guard.observe(SystemClock.elapsedRealtime(), frame)
                val gate = if (frame != null) {
                    F510cGate(original, SystemClock.elapsedRealtime() - frame.pulseAt in 0L until 1_500L)
                } else runCatching { hub.readF510cState() }.getOrDefault(F510cGate(false, false))
                val parked = gate.parked
                val live = gate.live
                // 空调控制可用性只看控制通道本身：有新鲜的原车回读即成立，与仪表帧新鲜度解耦。
                val control = value != null && binder.isBinderAlive
                val source = if (frame != null) "OEM" else if (parked || live) "Hub" else "unavailable"
                val diagnostic = "$source live=$live parked=$parked control=$control climate=${value != null} settings=${cabin.settings.size}"
                if (lastSource != diagnostic) {
                    lastSource = diagnostic
                    Log.i(TAG, "[hvac] guard=$diagnostic")
                }
                synchronized(this) {
                    if (link !== this || generation != epoch) return@synchronized
                    val next = value?.let { Sample(started, it, parked, cabin, original, live, control) }?.takeIf { it.current(SystemClock.elapsedRealtime()) != null }
                    if ((sample == null) != (next == null) || sample?.state?.compressorWritable != next?.state?.compressorWritable) {
                        Log.i(TAG, "[hvac] OEM read available=${next != null} acWritable=${next?.state?.compressorWritable == true}")
                    }
                    api = service.takeIf { next != null }
                    sample = next
                    checkFeedback(next?.state, SystemClock.elapsedRealtime())
                }
                if (link === this) runCatching(onSample)
            }, 0L, 750L, TimeUnit.MILLISECONDS)
        }
    }

    private companion object {
        const val TAG = "HplayClimate"
        const val CLIMATE_PERMISSION = "android.car.permission.CONTROL_CAR_CLIMATE"
        val SERVICE = ComponentName("com.sgmw.lingos.hvac", "com.sgmw.lingos.hvac.HvacService")
    }
}
