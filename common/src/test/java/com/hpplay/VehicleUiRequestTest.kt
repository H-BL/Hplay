package com.hpplay

import org.junit.Assert.*
import org.junit.Test

class VehicleUiRequestTest {
    @Test fun onlyRecentMainTapInSameSessionCanOpenOnce() {
        val request = VehicleUiRequest()
        val session = Any()
        fun wantsUi() = request.consume(session, 1000, "requestUI", emptyMap())
        assertFalse(wantsUi())
        request.tap(session, 500)
        assertFalse(request.consume(Any(), 600, "requestUI", emptyMap()))
        assertTrue(wantsUi())
        assertFalse(wantsUi())
        request.tap(session, 1100)
        assertFalse(request.consume(session, 2601, "requestUI", emptyMap()))
    }

    @Test fun mediaModesAndUnknownUrlsAreNotVehicleLaunches() {
        val request = VehicleUiRequest()
        val session = Any()
        for (cmd in listOf("modesChanged", "suggestUI", "changeUIContext", "writeRequest")) {
            request.tap(session, 400)
            assertFalse(request.consume(session, 401, cmd, emptyMap()))
        }
        for (url in listOf("videoplayback:", "carplay:/home", "unknown:", 0)) {
            request.tap(session, 500)
            assertFalse(request.consume(session, 720, "requestUI", mapOf("url" to url)))
        }
        request.tap(session, 500)
        assertFalse(request.consume(session, 600, "requestUI", mapOf("display" to 111)))
    }
}
