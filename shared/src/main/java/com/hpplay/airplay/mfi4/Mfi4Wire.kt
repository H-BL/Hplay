package com.hpplay.airplay.mfi4

/** Wire framing for the MFi 4.0 SIGMA-I /auth-setup exchange. */
internal object Mfi4Wire {
    const val HEADER = 6
    const val PARAM_HEADER = 4
    const val CLEAR = 0x0000
    const val TUNNELED = 0x4040

    data class Message(
        val start: Int,
        val id: Int,
        val params: List<Pair<Int, ByteArray>> = emptyList(),
    ) {
        fun param(id: Int): ByteArray? = params.firstOrNull { it.first == id }?.second

        fun u8(id: Int): Int? = param(id)?.let { if (it.size == 1) it[0].toInt() and 0xff else null }

        fun u16(id: Int): Int? = param(id)?.let {
            if (it.size == 2) ((it[0].toInt() and 0xff) shl 8) or (it[1].toInt() and 0xff) else null
        }

        fun ids(): List<Int> = params.map { it.first }

        fun encodeParams(): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            for ((id, value) in params) {
                out.writeU16(value.size + PARAM_HEADER)
                out.writeU16(id)
                out.write(value)
            }
            return out.toByteArray()
        }

        fun header(bodyLength: Int): ByteArray {
            val out = ByteArray(HEADER)
            out[0] = (start ushr 8).toByte()
            out[1] = start.toByte()
            val total = HEADER + bodyLength
            out[2] = (total ushr 8).toByte()
            out[3] = total.toByte()
            out[4] = (id ushr 8).toByte()
            out[5] = id.toByte()
            return out
        }

        fun encode(): ByteArray = header(encodeParams().size) + encodeParams()
    }

    fun peek(buf: ByteArray): Pair<Int, Int>? {
        if (buf.size < HEADER) return null
        val length = ((buf[2].toInt() and 0xff) shl 8) or (buf[3].toInt() and 0xff)
        if (length != buf.size) return null
        return u16(buf, 0) to u16(buf, 4)
    }

    fun decode(buf: ByteArray): Message? {
        val (start, id) = peek(buf) ?: return null
        val params = decodeParams(buf.copyOfRange(HEADER, buf.size)) ?: return null
        return Message(start, id, params)
    }

    fun decodeParams(buf: ByteArray): List<Pair<Int, ByteArray>>? {
        var offset = 0
        val result = mutableListOf<Pair<Int, ByteArray>>()
        while (offset < buf.size) {
            if (buf.size - offset < PARAM_HEADER) return null
            val length = u16(buf, offset)
            if (length < PARAM_HEADER || offset + length > buf.size) return null
            val id = u16(buf, offset + 2)
            result += id to buf.copyOfRange(offset + PARAM_HEADER, offset + length)
            offset += length
        }
        return result
    }

    private fun u16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xff) shl 8) or (buf[offset + 1].toInt() and 0xff)

    private fun java.io.ByteArrayOutputStream.writeU16(value: Int) {
        write(value ushr 8)
        write(value and 0xff)
    }
}
