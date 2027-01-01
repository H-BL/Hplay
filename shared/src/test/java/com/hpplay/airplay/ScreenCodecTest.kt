package com.hpplay.airplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenCodecTest {
    private fun configHeader(vararg values: Float): ByteArray {
        val bytes = java.nio.ByteBuffer.allocate(128).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bytes.put(4, 1.toByte())
        val offsets = intArrayOf(16, 20, 32, 36, 40, 44)
        values.forEachIndexed { i, value -> bytes.putFloat(offsets[i], value) }
        return bytes.array()
    }

    @Test fun contentAreaIsIndependentOfCodedFrame() {
        val ref = AirPlayWindowSize(1920, 720)
        val header = configHeader(1920f, 1080f, 0f, 0f, 1920f, 720f)
        val area = requireNotNull(ScreenViewArea.parse(header))
        assertEquals(AirPlayWindowSize(1920, 1080), area.coded)
        assertEquals(ref, area.content)
        assertEquals(false, area.fullFrame)
        assertEquals(true, area.fixedCenterInLargerFrame(ref))
        val full = requireNotNull(ScreenViewArea.parse(configHeader(1920f, 1080f, 0f, 0f, 1920f, 1080f)))
        assertEquals(true, full.fullFrame)
        assertEquals(false, full.fixedCenterInLargerFrame(ref))
        val aligned = requireNotNull(ScreenViewArea.parse(configHeader(1920f, 1088f, 0f, 0f, 1920f, 1080f)))
        assertEquals(false, aligned.fixedCenterInLargerFrame(ref))
        val inset = requireNotNull(ScreenViewArea.parse(configHeader(1920f, 1080f, 0f, 180f, 1920f, 720f)))
        assertEquals(false, inset.fixedCenterInLargerFrame(ref))
    }

    @Test fun badOrMissingGeometryIsUnknownAndNeverAnInstructionToCrop() {
        val valid = configHeader(1920f, 1080f, 0f, 0f, 1920f, 720f)
        for (header in listOf(valid.copyOf(47), valid.clone().apply { this[4] = 0 }, ByteArray(128),
            configHeader(1920f, 1080f, 0f, 0f, 1920f, Float.NaN),
            configHeader(1920f, 1080f, 0f, 0f, 1920f, Float.POSITIVE_INFINITY),
            configHeader(1920f, 1080f, -1f, 0f, 1920f, 720f),
            configHeader(1920f, 1080f, 1f, 0f, 1920f, 720f),
            configHeader(1920f, 1080f, 0f, 0f, 1920f, 720.5f))) {
            assertEquals(null, ScreenViewArea.parse(header))
        }
    }

    @Test
    fun validLengthPrefixesBecomeAnnexBInPlace() {
        val first = byteArrayOf(0x40, 0x01)
        val second = byteArrayOf(0x42, 0x01, 0x02)
        val payload =
            byteArrayOf(0, 0, 0, first.size.toByte()) + first +
                byteArrayOf(0, 0, 0, second.size.toByte()) + second

        val converted = ScreenCodec.lengthPrefixedToAnnexB(payload)

        assertSame(payload, converted)
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 1) + first +
                byteArrayOf(0, 0, 0, 1) + second,
            converted,
        )
    }

    @Test
    fun malformedLengthsRejectTheAccessUnitWithoutMutatingInput() {
        val payload = byteArrayOf(0, 0, 0, 5, 0x40, 0x01)
        val original = payload.copyOf()

        assertEquals(0, ScreenCodec.lengthPrefixedToAnnexB(payload).size)
        assertArrayEquals(original, payload)
    }
    @Test
    fun negotiatedLengthSizesAreHonored() {
        for (lengthSize in listOf(1, 2, 4)) {
            val nal = byteArrayOf(0x26, 1, 0x80.toByte())
            val prefix = ByteArray(lengthSize).apply { this[lastIndex] = nal.size.toByte() }
            assertArrayEquals(byteArrayOf(0, 0, 0, 1) + nal,
                ScreenCodec.lengthPrefixedToAnnexB(prefix + nal, lengthSize))
        }
    }

    @Test
    fun oneByteAvcNalIsNotMistakenForAnAnnexBStartCode() {
        val payload = byteArrayOf(0, 0, 0, 1, 9, 0, 0, 0, 2, 0x65, 1)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 9, 0, 0, 0, 1, 0x65, 1),
            ScreenCodec.lengthPrefixedToAnnexB(payload))
    }
}
