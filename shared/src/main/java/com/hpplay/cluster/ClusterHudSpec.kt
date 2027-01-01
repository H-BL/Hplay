package com.hpplay.cluster

/** Instrument-cluster policy shared by AirPlay advertisement, capture, and verification. */
object ClusterHudSpec {
    const val WIDTH = 1280
    const val HEIGHT = 480
    const val FPS = 30
    /** Theme package layouts are authored on a 1920x720 reference canvas, scaled to the panel. */
    const val THEME_REFERENCE_WIDTH = 1920
    const val THEME_REFERENCE_HEIGHT = 720
    /** Physical width advertised for the cluster panel so density matches the theme canvas. */
    const val PHYSICAL_WIDTH_MM = 300

    /**
     * Actual cluster panel resolution reported by WulingClusterHub's /state
     * (StandardVehicleState.screenWidth/screenHeight; F510S/F510C/XG10 are 1280x480).
     * Defaults to the same 1280x480 before the hub answers.
     */
    @Volatile var clusterWidth: Int = WIDTH
        private set
    @Volatile var clusterHeight: Int = HEIGHT
        private set

    fun updateClusterSize(width: Int, height: Int): Boolean {
        if (width !in 320..4096 || height !in 160..4096) return false
        if (clusterWidth == width && clusterHeight == height) return false
        clusterWidth = width
        clusterHeight = height
        return true
    }

    const val ALT_SCREEN_STREAM_TYPE = 111
    const val FRAME_BYTES = WIDTH * HEIGHT * 4
    const val DEFAULT_HOST_PORT = 10014
    /** Four rows of 32-bit pixels per logical display line. */
    const val STRIDE_BYTES = WIDTH * 4
}
