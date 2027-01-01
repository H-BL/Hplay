package com.hpplay.ultra

/**
 * Cluster_Display layouts declared by the CarPlay Ultra theme package (asset 985), with the
 * DCA_Map zone the phone streams live content on for each layout.
 *
 * The phone picks the layout from the in-car theme picker and reports it over uiSync
 * (START_LAYOUT_TRANSITION / PALETTE_CHANGE). The head unit mirrors that choice both for its
 * local cluster scene and for any later requestLayout (appearance changes etc.).
 */
object UltraThemeCatalog {
    const val COBRANDED = "6C45CC47-EC01-527A-B40D-1316AA9C936F"
    const val DIGI_RING = "8BC9ABB1-CB20-595E-92BF-D8F099BF3515"
    const val MODULAR = "0D38B526-1271-575D-8A92-393A86B718F9"
    const val DIGI_BAND_TICKS = "1B0484EC-1933-524D-80F8-2FC1FC7B4B2D"
    const val DIGI_BAND = "1B54747B-5609-52E0-A1DD-9CC8EF0B11BE"
    const val MAPS_MEDIA = "DB7C6944-5DFF-58DF-94E9-91006781FA93"

    // 985 / Cluster_Display 的 package.json 坐标，单位为 1920×720 参考像素。
    data class Zone(val x: Int, val y: Int, val width: Int, val height: Int)
    val leftDial = Zone(30, 30, 600, 600)
    val rightDial = Zone(1290, 30, 600, 600)
    val leftModule = Zone(30, 46, 600, 554)
    val rightModule = Zone(1290, 46, 600, 554)
    val dynamicCard = Zone(660, 120, 600, 480)
    val fullMap = Zone(0, 0, 1920, 720)
    val mapReadouts = Zone(0, 514, 1920, 206)
    const val CARD_RADIUS = 56

    // theme.json / defaultPaletteIDs。只有 MapsMedia 把地图铺到读数后面。
    enum class Layout(val id: String, val defaultPalette: String) {
        COBRANDED(UltraThemeCatalog.COBRANDED, "custom"),
        DIGI_RING(UltraThemeCatalog.DIGI_RING, "green"),
        MODULAR(UltraThemeCatalog.MODULAR, "blue"),
        DIGI_BAND_TICKS(UltraThemeCatalog.DIGI_BAND_TICKS, "orange"),
        DIGI_BAND(UltraThemeCatalog.DIGI_BAND, "starlight"),
        MAPS_MEDIA(UltraThemeCatalog.MAPS_MEDIA, "vibrant");

        val map: Zone get() = if (this == MAPS_MEDIA) fullMap else dynamicCard
        val readouts: Zone? get() = if (this == MAPS_MEDIA) mapReadouts else null
    }

    // 车端 985 r/PackageData.lua 的 speed、gearPosition、speedUnit、remainingChargeFuelRange。
    // 位置相对 600×600 分区，保留原始点单位；车速量程、混动车双续航仍按 F510C。
    internal data class DialSlots(
        val numberSize: Float, val captionY: Float, val rangeY: Float,
        val trackInset: Float, val trackWidth: Float, val trackStartDegrees: Float,
    )
    internal val cobrandedSlots = DialSlots(150f, 394f, 525.5f, 0f, 6f, 130.9893f)
    internal val digiRingSlots = DialSlots(170f, 402f, 506.5f, 30f, 10f, 128.8770f)
    internal val digiBandSlots = DialSlots(170f, 402f, 527.5f, 0f, 10f, 130.5912f)
    internal val modularSpeedBar = Zone(43, 314, 514, 22)

    // r/ThemeData.lua：Cluster_Display 强制深色，进度条取 primaryActive 而非 activeTicks。
    internal fun primaryActive(layout: Layout, palette: String?): Int? = when (palette?.trim()?.lowercase()) {
        "orange" -> 0xFFEC5B36.toInt()
        "yellow" -> 0xFFEDED63.toInt()
        "green", "racinggreen" -> 0xFF757E60.toInt()
        "blue" -> 0xFF438BA8.toInt()
        "midnight" -> 0xFF8188A2.toInt()
        "red" -> if (layout == Layout.MODULAR) 0xFFFFFFFF.toInt() else 0xFFB01A0A.toInt()
        "rose" -> 0xFFB59CA1.toInt()
        "starlight" -> 0xFFCFC5BD.toInt()
        "multicolor" -> 0xFFFF2862.toInt()
        "custom", "vibrant" -> 0xFFFFFFFF.toInt()
        else -> null
    }

    private val layouts = Layout.entries.associateBy { it.id }
    fun layout(id: String?): Layout? = id?.let { layouts[it] ?: layouts[it.trim().uppercase()] }

    /** layout id -> (DCA_Map zone id to DCA_Map component id). */
    private val mapZones: Map<String, Pair<String, String>> = mapOf(
        COBRANDED to ("D6E7BC4C-744C-5944-BA96-8F578A31ED6D" to "8D56ED3C-CA1D-5110-B846-EC79FF4A2A93"),
        DIGI_RING to ("BC653D68-76F1-5FC2-B2D5-2F1B78E72C90" to "5B5182A0-F0F6-5A8E-B108-D625D0FDC01B"),
        MODULAR to ("F0786093-7DEF-5F93-A171-2839E58C7EB4" to "2B28C705-6563-5F11-8867-2AAEC2FC0555"),
        DIGI_BAND_TICKS to ("9A37CE0F-197C-5087-8734-466801532847" to "8ADC3266-A892-5C79-AB5E-6FC2B95794B4"),
        DIGI_BAND to ("0B64D0E5-D130-5269-A668-DBF46FEBB017" to "E5F49B90-ADDE-5E2B-8995-66A7C2D0E92F"),
        MAPS_MEDIA to ("1839387C-CF95-5D87-B686-7E8501ECE674" to "2C9F5C1F-EA6C-51CA-9AAE-68DA4021DB00"),
    )

    // 车端 r/PackageData.lua 的 RequestContent 区域。MapsMedia 的弹窗不在全屏地图区。
    private val secondaryZones = mapOf(
        COBRANDED to "22E31B11-2B54-551A-95BC-1A02AD962407",
        DIGI_RING to "13810C29-CC04-5887-9815-22219CA34620",
        MODULAR to "F14C0A89-FA10-5EC2-AB3B-09692D84B517",
        DIGI_BAND_TICKS to "A0AD5FCA-8053-587B-BCDB-5D9875B70940",
        DIGI_BAND to "3C979019-8F30-583F-8FD9-4752BE4062ED",
    )

    internal fun popoverZone(layout: Layout, id: String): Zone? {
        val zone = id.uppercase()
        if (layout == Layout.MAPS_MEDIA) return when (zone) {
            "2C0D06EB-E4D1-5744-8E91-D804B2F52BCA" -> Zone(1250, 46, 570, 574)
            "EA68F645-0F17-54D0-B744-9A286B8EA1DD" -> Zone(100, 46, 436, 574)
            else -> null
        }
        if (zone == mapZones[layout.id]?.first) return dynamicCard
        if (zone != secondaryZones[layout.id]) return null
        return if (layout == Layout.MODULAR) rightModule else rightDial
    }

    // 985 的 Zone1 主组件。adasView 是车端输入槽，仅识别手机回报，不主动请求或补画。
    private val adasComponents = mapOf(
        COBRANDED to "C1A48632-8A76-54EA-B1E9-D9D15A4EAF0E",
        DIGI_RING to "C2FF85F1-E39A-55C3-8E1F-8C0E19AE39E4",
        MODULAR to "3E54DD57-2BB8-5D1C-931B-BBED915D60A8",
        DIGI_BAND_TICKS to "A7BEAACD-59EA-5952-B4E4-3FEA02F16899",
        DIGI_BAND to "DAC15BD9-E31F-5DD7-8A4D-49569F1505C1",
    )

    fun isAdas(layoutId: String?, component: String): Boolean =
        adasComponents[layoutId]?.equals(component, ignoreCase = true) == true

    /** 只接受当前布局自己的主组件和手机为该 DCA 生成的标识，排除其他区域、菜单和通知。 */
    fun activeZone(layoutId: String, components: Map<*, *>): Pair<String, String>? {
        val map = mapZones[layoutId] ?: return null
        val id = components.entries.firstOrNull { map.first.equals(it.key as? String, ignoreCase = true) }
            ?.value as? String ?: return null
        if (map.second.equals(id, ignoreCase = true)) return map
        val adas = adasComponents[layoutId] ?: return null // MapsMedia 的全幅地图不是 DCA。
        if (adas.equals(id, ignoreCase = true)) return map.first to adas
        val prefix = "${map.first}.component."
        if (id.length !in (prefix.length + 1)..256 || !id.startsWith(prefix, ignoreCase = true) ||
            id.any { it.isWhitespace() || it.isISOControl() }
        ) return null
        return map.first to id
    }

    /** Incoming scene notifications must name a complete cluster layout, not a panel or a prefix. */
    fun phoneLayout(layoutId: String?): String? = layout(layoutId)?.id

    fun mapZone(layoutId: String?): Pair<String, String>? {
        val id = layoutId?.trim()?.uppercase() ?: return null
        mapZones[id]?.let { return it }
        // Tolerate shortened UUIDs in hand-written overrides (first block only).
        return mapZones.entries.firstOrNull { id.length >= 8 && it.key.startsWith(id) }?.value
    }

    fun isKnown(layoutId: String?): Boolean = mapZone(layoutId) != null
}
