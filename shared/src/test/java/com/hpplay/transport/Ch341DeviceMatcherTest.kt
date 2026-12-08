package com.hpplay.transport

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ch341DeviceMatcherTest {
    @Test
    fun matchesOnlyConfiguredUsbIdentities() {
        val matcher = Ch341DeviceMatcher(listOf(UsbDeviceId(0x1A86, 0x5512)))

        assertTrue(matcher.matches(0x1A86, 0x5512))
        assertFalse(matcher.matches(0x1A86, 0x5513))
        assertFalse(matcher.matches(0x1234, 0x5512))
    }

    @Test
    fun matchesBothCh341BridgeProductIds() {
        val matcher = Ch341DeviceMatcher(
            listOf(
                UsbDeviceId(0x1A86, 0x5512),
                UsbDeviceId(0x1A86, 0x5523),
            ),
        )

        // 0x5512 is the standard serial id, 0x5523 the UART-LPT id of CH341-MFi 3.0 boards.
        assertTrue(matcher.matches(0x1A86, 0x5512))
        assertTrue(matcher.matches(0x1A86, 0x5523))
        assertFalse(matcher.matches(0x1A86, 0x5522))
        assertFalse(matcher.matches(0x1A85, 0x5523))
    }
}
