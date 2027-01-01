package com.hpplay.rail

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.view.View
import com.hpplay.cluster.ClusterTelemetrySnapshot
import java.util.zip.ZipFile

/** 只读已安装正式基座的原厂 PNG，不加载其他应用的代码，不改手机的仪表视频。 */
internal class F510CarLayers private constructor(private val images: Map<String, Bitmap>) {
    fun draw(canvas: Canvas, word: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        fun bit(n: Int) = word and (1 shl n) != 0
        fun layer(name: String, x: Int, y: Int) {
            canvas.drawBitmap(images.getValue("NomCar$name"), x.toFloat(), y.toFloat(), paint)
        }
        fun door(name: String, n: Int, x: Int, y: Int) = layer("Door$name" + if (bit(n)) "O" else "C", x, y)
        // 1.0.3 与 1.0.4 的素材相同；坐标相对 127×94 底图，不能给每扇门单独居中。
        layer("", 0, 0)
        door("Tail", 5, 36, 12)
        door("LeftF", 0, -2, -1)
        door("LeftR", 2, -5, 6)
        door("RightF", 1, 88, -2)
        door("RightR", 3, 88, 6)
        if (bit(8)) {
            if (bit(0)) layer("TurnLeft_DoorOpen", 20, 4) else layer("TurnLeft", 23, 7)
        }
        if (bit(9)) {
            if (bit(1)) layer("TurnRight_DoorOpen", 87, 3) else layer("TurnRight", 87, 7)
        }
        if (bit(10)) {
            if (bit(5)) {
                layer("PositionL_DoorOpen", 21, 35)
                layer("PositionM_DoorOpen", 38, 9)
                layer("PositionR_DoorOpen", 91, 38)
            } else layer("Position_DoorClose", 21, 41)
        }
        if (bit(15)) layer("ReversingLight", 52, 72)
        if (bit(12)) layer("RearFog", 50, 70)
        if (bit(13)) {
            layer("BrakeL", 21, 34)
            layer("BrakeR", 91, 41)
            if (!bit(5)) layer("BrakeH", 56, 31)
        }
        if (bit(7)) layer("HighBeam", 30, -27)
        if (bit(6)) layer("LowBeam", 22, -15)
    }

    companion object {
        private const val HUB = "org.wulingcluster.hub"
        private const val PATH = "org/wulingcluster/theme/navcar/F510C/"
        private const val SIGNER = "19fe345b085b9c3c945c720091ea6c63c185d633d8c69f43f75d5abf1ce4d217"

        fun load(context: Context): F510CarLayers? = runCatching {
            if (Build.VERSION.SDK_INT < 28) return null
            val pm = context.packageManager
            val signer = SIGNER.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            if (!pm.hasSigningCertificate(HUB, signer, PackageManager.CERT_INPUT_SHA256)) return null
            val apk = pm.getApplicationInfo(HUB, 0).publicSourceDir ?: return null
            val images = mutableMapOf<String, Bitmap>()
            ZipFile(apk).use { zip ->
                for (entry in zip.entries()) {
                    if (!entry.name.startsWith(PATH) || !entry.name.endsWith(".png")) continue
                    if (images.size >= 32 || entry.size !in 1..131072) return null
                    val bitmap = zip.getInputStream(entry).use { BitmapFactory.decodeStream(it) } ?: return null
                    if (bitmap.width !in 1..180 || bitmap.height !in 1..140) return null
                    bitmap.density = Bitmap.DENSITY_NONE
                    images[entry.name.removePrefix(PATH).removeSuffix(".png")] = bitmap
                }
            }
            if (images.size != 26) return null
            val layers = F510CarLayers(images)
            // 新版基座改变资源名时只显示文字，不能在绘制过程中崩溃。
            val probe = Canvas(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
            layers.draw(probe, 0xffff)
            layers.draw(probe, 0xffff and 0x2f.inv())
            layers
        }.getOrNull()
    }
}

internal class VehicleOverviewView(context: Context, private val ink: Int, private val muted: Int,
    private val accent: Int, private val warning: Int, surface: Int) : View(context) {
    private var vehicle = ClusterTelemetrySnapshot()
    private var layers: F510CarLayers? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val regular = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val backgroundColor = surface

    fun update(state: ClusterTelemetrySnapshot, car: F510CarLayers?) {
        if (vehicle == state && layers === car) return
        vehicle = state
        layers = car
        contentDescription = VehicleRailText.summary(state)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val s = vehicle
        canvas.save()
        canvas.scale(width / 480f, height / 460f)
        paint.color = backgroundColor
        canvas.drawRoundRect(0f, 0f, 480f, 460f, 24f, 24f, paint)
        fun label(value: String, x: Float, y: Float, size: Float, color: Int, bold: Boolean = false) {
            paint.textSize = size
            paint.color = color
            paint.typeface = if (bold) Typeface.DEFAULT_BOLD else regular
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText(value, x, y, paint)
        }
        fun metric(x: Float, title: String, value: String) {
            label(title, x, 33f, 16f, muted)
            label(value, x, 66f, 24f, ink, true)
        }
        metric(80f, "动力电池", s.socPercent?.let { "$it%" } ?: "—")
        metric(240f, "综合续航", s.combinedRangeKm?.let { "$it km" } ?: "—")
        metric(400f, "驾驶模式", VehicleRailText.drive(s))
        val body = s.carBodyWord?.takeIf { it in 0..0xffff && s.bodyModelId == "F510C" }
        val car = layers
        if (body != null && car != null) {
            canvas.save()
            canvas.translate(113f, 161f)
            canvas.scale(2f, 2f)
            car.draw(canvas, body)
            canvas.restore()
        } else {
            label(if (body == null) "等待车身信号" else "星光 F510C", 240f, 222f, 21f, muted)
        }
        for (i in 0..3) {
            val x = if (i % 2 == 0) 56f else 424f
            val y = if (i < 2) 139f else 269f
            val open = body?.let { it and (1 shl i) != 0 }
            val name = listOf("左前", "右前", "左后", "右后")[i]
            val kpa = s.tireKpa?.getOrNull(i)?.takeIf { it in 1..1000 }
            val temp = s.tireTempC?.getOrNull(i)?.takeIf { kpa != null && it in -50..150 }
            label(if (open == true) "$name 开" else name, x, y, 17f, if (open == true) warning else muted)
            label(kpa?.toString() ?: "—", x, y + 30f, 26f,
                if (kpa != null && (s.tireAlert?.getOrNull(i) ?: 0) > 0) warning else ink, true)
            label(temp?.let { "$it℃" } ?: "—", x, y + 54f, 16f, muted)
        }
        label("胎压 kPa  /  胎温 ℃", 240f, 99f, 15f, muted)
        val opened = s.openDoors.joinToString("、")
        val description = when {
            opened.isNotEmpty() -> "$opened 未关"
            s.doorsOpen == true -> "车门未关"
            body != null && s.hoodOpen == false -> "车门及舱盖已关闭"
            else -> "门盖状态不完整"
        }
        label(description, 240f, 362f, 18f, if (opened.isNotEmpty() || s.doorsOpen == true) warning else accent, true)
        fun km(v: Int?) = v?.let { "$it km" } ?: "—"
        label("纯电 ${km(s.evRangeKm)}     燃油 ${km(s.fuelRangeKm)}", 240f, 403f, 18f, ink)
        label("${VehicleRailText.charge(s)}    ·    总里程 ${s.odoKm?.let { "$it km" } ?: "—"}", 240f, 436f, 17f, muted)
        canvas.restore()
    }
}
