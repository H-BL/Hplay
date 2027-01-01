package com.hpplay.airplay.mfi4

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class Mfi4ProtocolTest {
    @Test
    fun wireMatchesLiviVector() {
        val message = Mfi4Wire.Message(
            start = Mfi4Wire.CLEAR,
            id = 0x5201,
            params = listOf(
                0 to byteArrayOf(3),
                3 to byteArrayOf(0x12, 0x34),
            ),
        )
        val expected = byteArrayOf(
            0, 0, 0, 17, 0x52, 0x01, 0, 5, 0, 0, 3, 0, 6, 0, 3, 0x12, 0x34,
        )
        assertArrayEquals(expected, message.encode())
        val decoded = Mfi4Wire.decode(expected)
        assertNotNull(decoded)
        assertEquals(message.encode().toList(), decoded!!.encode().toList())
    }

    @Test
    fun cmacMatchesRfc4493() {
        val key = hex("2b7e151628aed2a6abf7158809cf4f3c")
        val message = hex("6bc1bee22e409f96e93d7e117393172a")
        assertArrayEquals(hex("070a16b46b4d4144f79bdd9dd04a287c"), Mfi4Keys.cmac(key, message))
    }

    @Test
    fun deriveMatchesIndependentReference() {
        // Reference computed with an independent Python + OpenSSL AES-ECB CMAC implementation
        // following LIVI's keys::derive byte layout (u32 big-endian block counters).
        val shared = ByteArray(32) { it.toByte() }
        val context = ByteArray(32) { (0x40 + it).toByte() }
        val keys = Mfi4Keys.derive(shared, context)
        assertArrayEquals(hex("2bb2b02b2a4004c40b891761a254848a"), keys.start.key)
        assertArrayEquals(hex("7dee6caf8dc1073140553ad2"), keys.start.nonce)
        assertArrayEquals(hex("5b8d99fbaa19731da5494a4471fea351"), keys.finish.key)
        assertArrayEquals(hex("15b45b794b44204c3c40c331"), keys.finish.nonce)
    }

    @Test
    fun channelCcmMatchesIndependentReference() {
        val key = hex("2bb2b02b2a4004c40b891761a254848a")
        val nonce = hex("7dee6caf8dc1073140553ad2")

        val emptyAad = Mfi4Keys.Channel(key.copyOf(), nonce.copyOf())
        assertArrayEquals(
            hex("a7658ebeb7ec82aea5437f7a898e91d6020d0f"),
            emptyAad.seal(ByteArray(0), hex("010203")),
        )

        val padded = Mfi4Keys.Channel(key.copyOf(), nonce.copyOf())
        assertArrayEquals(
            hex("a6628d2e04eb18dea8119b2d35de49fd572b93a1acaa34"),
            padded.seal(hex("000000105212"), hex("00050000000101")),
        )
    }

    @Test
    fun compressedPointExpandsToFullPoint() {
        val ephemeral = Mfi4Keys.generateEphemeral()
        val full = Mfi4Cert.fullPoint(ephemeral.public)
        assertNotNull(full)
        assertEquals(65, full!!.size)
        assertEquals(0x04, full[0].toInt())
    }

    private fun hex(value: String): ByteArray =
        ByteArray(value.length / 2) { i -> value.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
