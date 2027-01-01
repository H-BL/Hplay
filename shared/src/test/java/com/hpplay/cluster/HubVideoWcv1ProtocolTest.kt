package com.hpplay.cluster

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HubVideoWcv1ProtocolTest {
    @Test fun fullscreenMetaMatchesWulingClusterHubLayerContract() {
        val meta = String(HubVideoWcv1Protocol.fullscreenMeta(), Charsets.UTF_8)
        assertTrue(meta.contains("\"layerId\":\"hplay_ultra\""))
        assertTrue(meta.contains("\"x\":0,\"y\":0,\"width\":1280,\"height\":480"))
        assertTrue(meta.contains("\"zIndex\":90"))
        assertTrue(meta.contains("\"alpha\":1.0"))
        assertTrue(meta.contains("\"cornerRadius\":0"))
        assertTrue(meta.contains("\"visible\":true"))
        assertTrue(meta.contains("\"slotName\":\"\""))
        assertTrue(meta.toByteArray().size <= HubVideoWcv1Protocol.MAX_META_BYTES)
    }

    @Test fun packetUsesWcv1BigEndianHeaderReadableByHubServer() {
        val meta = HubVideoWcv1Protocol.fullscreenMeta()
        val jpeg = ByteArray(64) { (it + 1).toByte() }
        val packet = HubVideoWcv1Protocol.packet(meta, jpeg)
        assertEquals(12 + meta.size + jpeg.size, packet.size)
        val din = DataInputStream(ByteArrayInputStream(packet))
        assertEquals(0x57435631, din.readInt()) // "WCV1" servers readInt big-endian
        val metaLen = din.readInt()
        val jpegLen = din.readInt()
        assertEquals(meta.size, metaLen)
        assertEquals(jpeg.size, jpegLen)
        val metaRead = ByteArray(metaLen); din.readFully(metaRead)
        val jpegRead = ByteArray(jpegLen); din.readFully(jpegRead)
        assertEquals(String(meta, Charsets.UTF_8), String(metaRead, Charsets.UTF_8))
        assertTrue(jpeg.contentEquals(jpegRead))
        assertEquals(0, din.available())
    }

    @Test fun closePacketCarriesZeroJpegLength() {
        val meta = HubVideoWcv1Protocol.fullscreenMeta()
        val packet = HubVideoWcv1Protocol.closePacket(meta)
        val din = DataInputStream(ByteArrayInputStream(packet))
        assertEquals(0x57435631, din.readInt())
        assertEquals(meta.size, din.readInt())
        assertEquals(0, din.readInt())
        assertTrue(String(ByteArray(meta.size).also { din.readFully(it) }, Charsets.UTF_8).contains("hplay_ultra"))
    }
}
