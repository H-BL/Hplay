package com.hpplay.cluster

import android.car.Car
import android.car.hardware.CarPropertyConfig
import android.car.hardware.CarPropertyValue
import android.car.hardware.property.CarPropertyManager
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ForkJoinPool

/** 分开检查原车空调、车辆信息与厂商偏好权限；授权互不替代。 */
internal class SgmwCarClimate(private val app: Context) : ServiceConnection, AutoCloseable {
    private val car = requireNotNull(Car.createCar(app, this))
    @Volatile private var connected = false
    @Volatile private var writer: CarPropertyManager? = null
    @Volatile private var climate: ClimateFeed? = null
    @Volatile private var lastDiagnostics = ""
    @Volatile private var lastSeatRaw: Array<Int>? = null

    fun start() = car.connect()

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        connected = true
    }

    override fun onServiceDisconnected(name: ComponentName) = disconnected()

    private fun disconnected() {
        connected = false
        writer = null
        settingsManager = null
        replaceDoors(null)
        replaceClimate(null)
    }

    override fun close() {
        disconnected()
        car.disconnect()
    }

    private fun granted(permission: String) = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    private fun authorized() = connected && car.isConnected && granted(Car.PERMISSION_CONTROL_CAR_CLIMATE)

    /** 连接重建后必须重新核对配置和有效反馈。一个可选属性读取失败不影响其他项。 */
    fun read(state: ClusterClimate): ClusterClimate {
        writer = null
        if (!authorized()) {
            replaceClimate(null)
            return state
        }
        val manager = car.getCarManager(Car.PROPERTY_SERVICE) as? CarPropertyManager ?: return state
        val configs = manager.propertyList
        // 写过一次之后轮询可能读不到可用值；变更事件仍会送达，用它兜底。
        val feed = climate?.takeIf { it.manager === manager } ?: ClimateFeed(manager).also { replaceClimate(it) }
        val writable = mutableSetOf<SgmwProperty>()
        val diagnostics = StringBuilder()
        fun <T : Any> read(key: SgmwProperty, type: Class<T>): T? {
            val config = configs.firstOrNull { it.propertyId == key.id && it.propertyType == type &&
                (key.area in it.areaIds || (key.area == 0 && it.isGlobalProperty)) }
            // 可写性只看配置；读不到值不应该让已经授权的写入口退化成只读。
            if (config != null && config.access == CarPropertyConfig.VEHICLE_PROPERTY_ACCESS_READ_WRITE) {
                writable.add(key)
            }
            var reason = "no-config"
            val polled = runCatching {
                val reading = manager.getProperty(type, key.id, key.area)
                if (reading == null) {
                    reason = "null"
                    return@runCatching null
                }
                if (reading.propertyId != key.id) {
                    reason = "id"
                    return@runCatching null
                }
                if (reading.areaId != key.area) {
                    reason = "area"
                    return@runCatching null
                }
                // F510C 厂商 HAL 对可用值也返回非 AVAILABLE 的 status（实车统一 -123687216），
                // 只按值能否按类型解码判定，status 仅作记录，避免丢掉有效温度等读数。
                if (reading.status != CarPropertyValue.STATUS_AVAILABLE) {
                    reason = "status=${reading.status}"
                }
                val cast = type.cast(reading.value)
                if (cast == null) {
                    if (reading.value != null) reason = "cast"
                    return@runCatching null
                }
                cast
            }.getOrNull()
            val eventValue = feed.value(key)
            // 事件同样带厂商非标准 status，这里只校验属性与区域，值仍要能按类型解码。
            val event = eventValue?.takeIf { it.propertyId == key.id && it.areaId == key.area }
            val value = polled ?: runCatching { event?.value?.let { type.cast(it) } }.getOrNull()
            diagnostics.append(' ').append(key.name).append('=').append(
                when {
                    polled != null -> if (reason.startsWith("status")) "poll/$reason" else "poll"
                    value != null -> "event"
                    eventValue != null -> "$reason/eventStatus=${eventValue.status}"
                    else -> "$reason/no-event"
                }).append("/v=").append(value ?: "-")
            if (polled == null && value == null) {
                val any = configs.firstOrNull { it.propertyId == key.id }
                diagnostics.append(if (any == null) "(absent)" else "(type=${any.propertyType.simpleName},areas=${any.areaIds.toList()},access=${any.access},want=${type.simpleName}/${key.area})")
            }
            return value
        }
        val ac = read(SgmwProperty.AC, Boolean::class.javaObjectType)
        val raw = read(SgmwProperty.TEMPERATURE, Int::class.javaObjectType)
        val fanGear = read(SgmwProperty.FAN_SPEED, Int::class.javaObjectType)
            ?: read(SgmwProperty.FAN_RPM, Int::class.javaObjectType)
        val rear = read(SgmwProperty.REAR_DEFROST, Boolean::class.javaObjectType)
        // MAX A/C 与 MAX 除霜在车端可能是布尔/整数/浮点/长整型属性，逐一尝试。
        fun switch(key: SgmwProperty): Boolean? =
            read(key, Boolean::class.javaObjectType)
                ?: read(key, Int::class.javaObjectType)?.let { it != 0 }
                ?: read(key, java.lang.Float::class.javaObjectType)?.let { it != 0f }
        val maxDefrost = switch(SgmwProperty.MAX_DEFROST)
        // AUTO 的「状态」与「请求」是两个属性：0x1520050A(area 117, BOOLEAN) 是实际开关状态，
        // 0x21405235(area 0, INT) 只是开启请求通道。读状态不再走请求通道。
        val autoState = switch(SgmwProperty.AUTO_STATE)
        // 座椅加热/通风：先记录原值用于解码，确认编码后再接入读写。
        val seatRaw = read(SgmwProperty.SEAT_STATE, Array<Int>::class.java)
        if (seatRaw != null && lastSeatRaw?.contentEquals(seatRaw) != true) {
            lastSeatRaw = seatRaw
            Log.i(TAG, "[hvac] seat raw=${seatRaw.joinToString(",")}")
        }
        val summary = diagnostics.toString()
        if (summary != lastDiagnostics) {
            lastDiagnostics = summary
            Log.i(TAG, "[hvac] property read$summary")
        }
        if (!authorized() || car.getCarManager(Car.PROPERTY_SERVICE) !== manager) {
            replaceClimate(null)
            return state
        }
        writer = manager
        // 两条来源不一致时留证据：IHvac 的档位是记忆设定还是实际运行，只有这里能看出来。
        val propertyFan = HvacCommand.fanLevel(fanGear?.takeIf { it > 0 })
        if (propertyFan != null && state.fanLevel != null && propertyFan != state.fanLevel) {
            Log.i(TAG, "[hvac] fan mismatch ihvac=${state.fanLevel} property=$propertyFan")
        }
        return SgmwClimate.withProperties(state, ac, SgmwProperty.AC in writable, raw, fanGear).copy(
            rearDefrostOn = rear, rearDefrostWritable = SgmwProperty.REAR_DEFROST in writable,
            // F510C HAL 里这两个属性固定 access=0x3（dumpsys 实测），类型匹配失败也按可写处理。
            maxDefrostOn = maxDefrost, maxDefrostWritable = true,
            autoClimateOn = autoState, autoEnableSupported = SgmwProperty.AUTO in writable,
        )
    }

    @Synchronized private fun replaceClimate(next: ClimateFeed?) {
        val old = climate
        if (old === next) return
        climate = next
        old?.close()
    }

    /** 订阅原车空调属性的变更事件；轮询读不到值时用它兜底。 */
    private class ClimateFeed(val manager: CarPropertyManager) {
        private val values = ConcurrentHashMap<Long, CarPropertyValue<*>>()
        private val removers = mutableListOf<() -> Unit>()

        init {
            for (key in SgmwProperty.entries) subscribe(key.id)
        }

        fun value(key: SgmwProperty): CarPropertyValue<*>? = values[keyOf(key.id, key.area)]

        fun close() {
            removers.forEach { remove -> runCatching { ForkJoinPool.commonPool().execute { remove() } } }
            removers.clear()
            values.clear()
        }

        private fun accept(value: CarPropertyValue<*>) {
            values[keyOf(value.propertyId, value.areaId)] = value
        }

        // F510C API 28 为 EventListener，SDK 37 只有 EventCallback。只匹配公开、可成对注销的签名。
        private fun subscribe(id: Int) {
            val type = CarPropertyManager::class.java
            for (suffix in listOf("Listener", "Callback")) {
                val callback = runCatching { Class.forName("${type.name}\$CarPropertyEvent$suffix") }.getOrNull() ?: continue
                val register = runCatching { type.getMethod("register$suffix", callback, Integer.TYPE, java.lang.Float.TYPE) }
                    .getOrNull() ?: continue
                val unregister = runCatching { type.getMethod("unregister$suffix", callback) }.getOrNull() ?: continue
                val listener = Proxy.newProxyInstance(callback.classLoader, arrayOf(callback)) { proxy, method, args ->
                    when (method.name) {
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.firstOrNull()
                        "toString" -> "SgmwClimateListener"
                        "onChangeEvent" -> {
                            (args?.firstOrNull() as? CarPropertyValue<*>)?.let(::accept)
                            null
                        }
                        "onErrorEvent" -> null
                        else -> null
                    }
                }
                val remove: () -> Unit = { runCatching { unregister.invoke(manager, listener) } }
                if (runCatching { register.invoke(manager, listener, id, 0f) }.getOrNull() == true) {
                    removers.add(remove)
                    return
                }
                remove()
            }
        }

        private companion object {
            fun keyOf(id: Int, area: Int) = (id.toLong() shl 32) or (area.toLong() and 0xffffffffL)
        }
    }

    private val f510c by lazy {
        val pkg = app.packageManager.getPackageInfo("com.sgmw.lingos.setting", 0)
        pkg.versionName?.startsWith("SGMW-F510C_SGMWSetting_") == true &&
            (pkg.applicationInfo?.flags ?: 0) and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
    }

    /** F510C 车速和挡位是全局 INT32。厂商的自动变化通知不会在驻车时反复报告 P。 */
    fun parkingFrame(): F510ParkingGuard.Frame? {
        if (!connected || !car.isConnected || !f510c || !granted("android.car.permission.CAR_INFO")) return null
        val manager = car.getCarManager(Car.PROPERTY_SERVICE) as? CarPropertyManager ?: return null
        // F510C 厂商 HAL 对有效值也返回非标准 status，这里只校验属性/区域/时间戳，status 仅诊断。
        fun read(id: Int) = manager.getProperty<Any>(id, 0)?.takeIf {
            it.propertyId == id && it.areaId == 0 && it.timestamp > 0L
        }
        val gear = read(0x21405021) ?: return null
        val speed = read(0x21405019) ?: return null
        val pulse = read(0x21415128) ?: return null
        // 0x21415128(CAN_SIGNAL_LOST_STATE) 实测是数组（Integer[]/int[]），不是标量。
        if (!connected || !car.isConnected || !F510ParkingGuard.busHealthy(pulse.value)) return null
        return F510ParkingGuard.Frame(speed.value as? Int ?: return null, gear.value as? Int ?: return null,
            speed.timestamp / 1_000_000L, gear.timestamp / 1_000_000L, pulse.timestamp / 1_000_000L)
    }

    private fun permitted(key: CabinSetting) = when (key) {
        CabinSetting.FOLLOW_HOME, CabinSetting.LIGHT_DELAY -> granted("android.car.permission.CAR_INFO")
        CabinSetting.LOCATE_FEEDBACK, CabinSetting.LOCK_FEEDBACK -> granted(VENDOR_PERMISSION)
    }

    private fun readSetting(manager: CarPropertyManager, key: CabinSetting): CabinReading? {
        if (!permitted(key)) return null
        val type = if (key.bytes) ByteArray::class.java else Int::class.javaObjectType
        val config = manager.propertyList.firstOrNull { it.propertyId == key.id && it.propertyType == type &&
            it.isGlobalProperty } ?: return null
        val reading = manager.getProperty<Any>(key.id, 0) ?: return null
        if (reading.propertyId != key.id || reading.areaId != 0 || reading.status != CarPropertyValue.STATUS_AVAILABLE ||
            reading.timestamp <= 0) return null
        val value = key.decode(reading.value) ?: return null
        return CabinReading(value, config.access == CarPropertyConfig.VEHICLE_PROPERTY_ACCESS_READ_WRITE)
    }

    @Volatile private var settingsManager: CarPropertyManager? = null
    @Volatile private var doors: DoorFeed? = null
    @Volatile private var doorEpoch = 0L

    /** 仪表只读内存；权限、车型、配置和所有 CarPropertyManager 调用都在后台核对。 */
    fun correctDoorPositions(snapshot: ClusterTelemetrySnapshot): ClusterTelemetrySnapshot {
        val feed = doors ?: return snapshot
        val now = SystemClock.elapsedRealtimeNanos()
        if (!connected || !feed.current(now)) return snapshot
        val corrected = feed.events.correct(snapshot, now)
        return if (connected && doors === feed) corrected else snapshot
    }

    /** 断开时立即摘除；旧连接上尚未返回的注册结果也必须释放。 */
    @Synchronized private fun replaceDoors(next: DoorFeed?, epoch: Long? = null) {
        if (epoch == null) doorEpoch++
        if (epoch != null && epoch != doorEpoch) {
            next?.close()
            return
        }
        val old = doors
        if (old === next) return
        doors = next
        old?.close()
    }

    private fun readDoors(manager: CarPropertyManager): DoorFeed? {
        if (!granted("android.car.permission.CAR_INFO") || !f510c) return null
        val config = manager.propertyList.firstOrNull {
            it.propertyId == F510DoorEvents.PROPERTY && it.propertyType == ByteArray::class.java &&
                it.changeMode == CarPropertyConfig.VEHICLE_PROPERTY_CHANGE_MODE_ONCHANGE &&
                (it.access == CarPropertyConfig.VEHICLE_PROPERTY_ACCESS_READ ||
                    it.access == CarPropertyConfig.VEHICLE_PROPERTY_ACCESS_READ_WRITE)
        } ?: return null
        val areas = config.areaIds.filter { F510DoorEvents.supports(it) }.toSet()
        if (areas.isEmpty()) return null
        val feed = doors?.takeIf { it.manager === manager && it.areas == areas && it.current(SystemClock.elapsedRealtimeNanos()) }
            ?: DoorFeed(manager, areas)
        feed.refresh()
        return feed
    }

    private class DoorFeed(val manager: CarPropertyManager, val areas: Set<Int>) {
        val events = F510DoorEvents()
        private val id = F510DoorEvents.PROPERTY
        private val unsubscribe = subscribe()
        @Volatile private var checkedAt = 0L

        fun current(now: Long) = now - checkedAt in 0L until 2_000_000_000L

        fun refresh() {
            if (unsubscribe == null) for (area in areas) {
                val reading = runCatching { manager.getProperty<Any>(id, area) }.getOrNull()
                if (reading == null || reading.areaId != area || reading.propertyId != id) {
                    events.observe(area, null, false, 0L, SystemClock.elapsedRealtimeNanos())
                } else accept(reading)
            }
            checkedAt = SystemClock.elapsedRealtimeNanos()
        }

        private fun accept(value: CarPropertyValue<*>) {
            if (value.propertyId != id || value.areaId !in areas) return
            val available = value.status == CarPropertyValue.STATUS_AVAILABLE
            events.observe(value.areaId, if (available) value.value else null, available,
                value.timestamp, SystemClock.elapsedRealtimeNanos())
        }

        // F510C API 28 为 EventListener，SDK 37 只有 EventCallback。只匹配公开、可成对注销的签名。
        private fun subscribe(): (() -> Unit)? {
            val type = CarPropertyManager::class.java
            for (suffix in listOf("Listener", "Callback")) {
                val callback = runCatching { Class.forName("${type.name}\$CarPropertyEvent$suffix") }.getOrNull() ?: continue
                val register = runCatching { type.getMethod("register$suffix", callback, Integer.TYPE, java.lang.Float.TYPE) }
                    .getOrNull() ?: continue
                val unregister = runCatching { type.getMethod("unregister$suffix", callback) }.getOrNull() ?: continue
                val listener = Proxy.newProxyInstance(callback.classLoader, arrayOf(callback)) { proxy, method, args ->
                    when (method.name) {
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.firstOrNull()
                        "toString" -> "F510DoorListener"
                        "onChangeEvent" -> {
                            runCatching { accept(args?.firstOrNull() as CarPropertyValue<*>) }.onFailure { events.clear() }
                            null
                        }
                        "onErrorEvent" -> { events.clear(); null }
                        else -> null
                    }
                }
                val remove: () -> Unit = { runCatching { unregister.invoke(manager, listener) } }
                if (runCatching { register.invoke(manager, listener, id, 0f) }.getOrNull() == true) return remove
                remove()
                events.clear()
                return null
            }
            return null
        }

        fun close() {
            events.clear()
            // ServiceConnection 和 close 可能在主线程；延迟回调只能访问已摘除的旧实例。
            unsubscribe?.let { remove -> ForkJoinPool.commonPool().execute { remove() } }
        }
    }

    fun readSettings(): Map<CabinSetting, CabinReading> {
        settingsManager = null
        val epoch = doorEpoch
        val manager = runCatching {
            if (connected && car.isConnected) car.getCarManager(Car.PROPERTY_SERVICE) as? CarPropertyManager else null
        }.getOrNull()
        if (manager == null) {
            replaceDoors(null, epoch)
            return emptyMap()
        }
        replaceDoors(runCatching { readDoors(manager) }.getOrNull(), epoch)
        val values = CabinSetting.entries.mapNotNull { key ->
            runCatching { readSetting(manager, key) }.getOrNull()?.let { key to it }
        }.toMap()
        if (!connected || runCatching { car.getCarManager(Car.PROPERTY_SERVICE) }.getOrNull() !== manager) {
            replaceDoors(null, epoch)
            return emptyMap()
        }
        settingsManager = manager
        return values
    }

    fun setPreference(command: CabinCommand.Setting, expected: CabinReading, stillAllowed: () -> Boolean): Boolean {
        val manager = settingsManager ?: return false
        val key = command.key
        if (!connected || !car.isConnected || car.getCarManager(Car.PROPERTY_SERVICE) !== manager ||
            !expected.writable || readSetting(manager, key) != expected || expected.code == command.value ||
            settingsManager !== manager || !permitted(key) || !stillAllowed()) return false
        if (key.bytes) manager.setProperty(ByteArray::class.java, key.id, 0, byteArrayOf(command.value.toByte()))
        else manager.setIntProperty(key.id, 0, command.value)
        return true
    }

    fun send(command: HvacCommand.Property): Boolean {
        val manager = writer ?: return false
        if (!authorized() || car.getCarManager(Car.PROPERTY_SERVICE) !== manager) return false
        val key = SgmwProperty.forCommand(command)
        when (command) {
            is HvacCommand.Compressor -> manager.setBooleanProperty(key.id, key.area, command.on)
            is HvacCommand.RearDefrost -> manager.setBooleanProperty(key.id, key.area, command.on)
            is HvacCommand.MaxDefrost -> setSwitch(manager, key, command.on)
            HvacCommand.EnableAuto -> {
                if (!granted(VENDOR_PERMISSION)) return false
                // 原车只有开启请求 1，状态 2 才表示已开启。禁止用风速或空调总开关模拟退出。
                manager.setIntProperty(key.id, key.area, 1)
            }
        }
        return true
    }

    /** MAX A/C 与 MAX 除霜属性类型不确定：布尔、整数、浮点依次尝试写入。 */
    private fun setSwitch(manager: CarPropertyManager, key: SgmwProperty, on: Boolean) {
        if (runCatching { manager.setBooleanProperty(key.id, key.area, on) }.isSuccess) return
        if (runCatching { manager.setIntProperty(key.id, key.area, if (on) 1 else 0) }.isSuccess) return
        manager.setFloatProperty(key.id, key.area, if (on) 1f else 0f)
    }

    private companion object {
        const val VENDOR_PERMISSION = "android.car.permission.CAR_VENDOR_EXTENSION"
        const val TAG = "HplayClimate"
    }
}

/** F510CV2 的属性编号不同于编译 SDK 中的通用 VehiclePropertyIds。 */
internal enum class SgmwProperty(val id: Int, val area: Int) {
    AC(622874660, 1), TEMPERATURE(624971797, 1), REAR_DEFROST(589320229, 2), AUTO(557863477, 0),
    // 风量档位：只用正牌 HVAC_FAN_SPEED(0x15400500, areaId 117)，实车实测 3 档 = 3。
    // 0x25405016 名为 RPM、实测常为 0，仅作兜底，不能作为档位来源。
    FAN_SPEED(356517120, 117),
    FAN_RPM(624971798, 1),
    // AUTO 实际开关状态（0x1520050A, areaId 117, 实测 true）；上面 AUTO 只是开启请求通道。
    AUTO_STATE(354419978, 117),
    // 车端配置实测：type=Boolean、areaIds=[117]（dumpsys 打印的 "75" 是十六进制 0x75）。
    MAX_DEFROST(354419975, 117),
    // 座椅加热/通风状态（CAR_SEAT_VT_HT_STATE），编码待解码。
    SEAT_STATE(557929008, 0);

    companion object {
        fun forCommand(command: HvacCommand.Property) = when (command) {
            is HvacCommand.Compressor -> AC
            is HvacCommand.RearDefrost -> REAR_DEFROST
            is HvacCommand.MaxDefrost -> MAX_DEFROST
            HvacCommand.EnableAuto -> AUTO
        }
    }
}
