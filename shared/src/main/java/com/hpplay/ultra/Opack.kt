package com.hpplay.ultra

import java.io.ByteArrayOutputStream

/**
 * OPACK (typed binary plist-like) codec used by the CarPlay instrument theme protocols
 * (uiSync, vehicleStateProtocol). Mirrors the wire subset in the reference CarPlay stack:
 * small ints, signed ints of 1/2/4/8 bytes, float64, UTF-8 strings, data blobs, UUIDs,
 * arrays and dictionaries with up to 14 inline entries (larger containers use OPEN + END).
 */
sealed class OVal {
    object Null : OVal()
    data class Bool(val value: Boolean) : OVal()
    data class Num(val value: Long) : OVal()
    data class Real(val value: Double) : OVal()
    data class Str(val value: String) : OVal()
    class Data(val value: ByteArray) : OVal()
    class Arr(val items: List<OVal>) : OVal()
    class Dict(val entries: List<Pair<OVal, OVal>>) : OVal()

    fun asInt(): Long? = (this as? Num)?.value
    fun asStr(): String? = (this as? Str)?.value
    fun asBool(): Boolean? = (this as? Bool)?.value
    fun asData(): ByteArray? = (this as? Data)?.value
    fun asArr(): List<OVal>? = (this as? Arr)?.items
    fun get(key: String): OVal? = (this as? Dict)?.entries?.firstOrNull {
        (it.first as? Str)?.value == key
    }?.second
    fun asDict(): List<Pair<OVal, OVal>>? = (this as? Dict)?.entries

    /** uiSync 和车况目录的字段名必须是真正的字符串，不能使用 Str.toString()。 */
    internal fun toPlistValue(): Any = when (this) {
        Null -> ByteArray(0)
        is Bool -> value
        is Num -> value
        is Real -> value
        is Str -> value
        is Data -> value
        is Arr -> items.map { it.toPlistValue() }
        is Dict -> entries.associate { (key, item) -> requireNotNull(key.asStr()) to item.toPlistValue() }
    }
}

object Opack {
    private const val TRUE = 0x01
    private const val FALSE = 0x02
    private const val END = 0x03
    private const val NULL = 0x04
    private const val UUID = 0x05
    private const val SMALL_INT = 0x08
    private const val SMALL_INT_MAX = 39L
    private const val INT8 = 0x30
    private const val FLOAT64 = 0x36
    private const val STRING = 0x40
    private const val DATA = 0x70
    private const val SHORT_LEN = 0x20
    private const val REF = 0xA0
    private const val REF_WIDE = 0xC0
    private const val ARRAY = 0xD0
    private const val DICT = 0xE0
    private const val SHORT_COUNT = 14
    private const val OPEN = 0x0F
    private const val MAX_DEPTH = 64

    fun dict(vararg entries: Pair<String, Any?>): OVal.Dict {
        val list = ArrayList<Pair<OVal, OVal>>(entries.size)
        for ((k, v) in entries) list.add(OVal.Str(k) to value(v))
        return OVal.Dict(list)
    }

    fun intDict(entries: List<Pair<Long, Any?>>): OVal.Dict {
        val list = ArrayList<Pair<OVal, OVal>>(entries.size)
        for ((k, v) in entries) list.add(OVal.Num(k) to value(v))
        return OVal.Dict(list)
    }

    fun value(v: Any?): OVal = when (v) {
        null -> OVal.Null
        is OVal -> v
        is Boolean -> OVal.Bool(v)
        is Byte, is Short, is Int, is Long -> OVal.Num((v as Number).toLong())
        is Float, is Double -> OVal.Real((v as Number).toDouble())
        is String -> OVal.Str(v)
        is ByteArray -> OVal.Data(v)
        is List<*> -> OVal.Arr(v.map { value(it) })
        is Map<*, *> -> OVal.Dict(v.entries.map { value(it.key.toString()) to value(it.value) })
        else -> throw IllegalArgumentException("unsupported OPACK value $v")
    }

    fun encode(v: OVal): ByteArray {
        val out = ByteArrayOutputStream()
        write(out, v)
        return out.toByteArray()
    }

    private fun writeLen(out: ByteArrayOutputStream, base: Int, n: Int) {
        if (n <= SHORT_LEN) {
            out.write(base + n)
            return
        }
        val width = when {
            n <= 0xFF -> 1
            n <= 0xFFFF -> 2
            n <= 0xFFFFFF -> 3
            else -> 4
        }
        out.write(base + SHORT_LEN + width)
        for (i in 0 until width) out.write((n ushr (8 * i)) and 0xFF)
    }

    private fun writeCount(out: ByteArrayOutputStream, base: Int, n: Int): Boolean {
        if (n <= SHORT_COUNT) {
            out.write(base + n)
            return false
        }
        out.write(base + OPEN)
        return true
    }

    private fun write(out: ByteArrayOutputStream, v: OVal) {
        when (v) {
            OVal.Null -> out.write(NULL)
            is OVal.Bool -> out.write(if (v.value) TRUE else FALSE)
            is OVal.Num -> {
                val n = v.value
                when {
                    n in 0..SMALL_INT_MAX -> out.write(SMALL_INT + n.toInt())
                    n in Byte.MIN_VALUE..Byte.MAX_VALUE -> {
                        out.write(INT8)
                        out.write((n and 0xFF).toInt())
                    }
                    n in Short.MIN_VALUE..Short.MAX_VALUE -> {
                        out.write(INT8 + 1)
                        writeLe(out, n, 2)
                    }
                    n in Int.MIN_VALUE..Int.MAX_VALUE -> {
                        out.write(INT8 + 2)
                        writeLe(out, n, 4)
                    }
                    else -> {
                        out.write(INT8 + 3)
                        writeLe(out, n, 8)
                    }
                }
            }
            is OVal.Real -> {
                out.write(FLOAT64)
                writeLe(out, java.lang.Double.doubleToRawLongBits(v.value), 8)
            }
            is OVal.Str -> {
                val bytes = v.value.toByteArray(Charsets.UTF_8)
                writeLen(out, STRING, bytes.size)
                out.write(bytes)
            }
            is OVal.Data -> {
                writeLen(out, DATA, v.value.size)
                out.write(v.value)
            }
            is OVal.Arr -> {
                val open = writeCount(out, ARRAY, v.items.size)
                for (item in v.items) write(out, item)
                if (open) out.write(END)
            }
            is OVal.Dict -> {
                val open = writeCount(out, DICT, v.entries.size)
                for ((k, value) in v.entries) {
                    write(out, k)
                    write(out, value)
                }
                if (open) out.write(END)
            }
        }
    }

    private fun writeLe(out: ByteArrayOutputStream, value: Long, width: Int) {
        for (i in 0 until width) out.write(((value ushr (8 * i)) and 0xFF).toInt())
    }

    fun decode(bytes: ByteArray): OVal? {
        val reader = Reader(bytes)
        val v = reader.value() ?: return null
        return if (reader.at == bytes.size) v else null
    }

    private class Reader(val buf: ByteArray) {
        var at = 0
        val seen = ArrayList<OVal>()
        var depth = 0

        fun take(n: Int): ByteArray? {
            if (n < 0 || at + n > buf.size) return null
            val s = buf.copyOfRange(at, at + n)
            at += n
            return s
        }

        fun unsigned(width: Int): Long? {
            val s = take(width) ?: return null
            var acc = 0L
            for (i in width - 1 downTo 0) acc = (acc shl 8) or (s[i].toLong() and 0xFF)
            return acc
        }

        fun signed(width: Int): Long? {
            val raw = unsigned(width) ?: return null
            val shift = 64 - 8 * width
            return (raw shl shift) shr shift
        }

        fun readLen(tag: Int, base: Int): Int? {
            val n = tag - base
            if (n <= SHORT_LEN) return n
            val width = n - SHORT_LEN
            if (width !in 1..4) return null
            return unsigned(width)?.toInt()
        }

        fun remember(v: OVal): OVal {
            seen.add(v)
            return v
        }

        fun value(): OVal? {
            depth++
            val v = if (depth > MAX_DEPTH) null else item()
            depth--
            return v
        }

        private fun item(): OVal? {
            val tag = take(1)?.get(0)?.toInt()?.and(0xFF) ?: return null
            return when {
                tag == TRUE -> OVal.Bool(true)
                tag == FALSE -> OVal.Bool(false)
                tag == NULL -> OVal.Null
                tag == UUID -> {
                    val b = take(16) ?: return null
                    remember(OVal.Data(b))
                }
                tag == 0x06 || tag == FLOAT64 -> {
                    val bits = unsigned(8) ?: return null
                    remember(OVal.Real(java.lang.Double.longBitsToDouble(bits)))
                }
                tag == 0x35 -> {
                    val bits = unsigned(4) ?: return null
                    remember(OVal.Real(java.lang.Float.intBitsToFloat(bits.toInt()).toDouble()))
                }
                tag in SMALL_INT..0x2F -> OVal.Num((tag - SMALL_INT).toLong())
                tag in 0x30..0x33 -> {
                    val width = 1 shl (tag - INT8)
                    remember(OVal.Num(signed(width) ?: return null))
                }
                tag in 0x40..0x64 -> {
                    val n = readLen(tag, STRING) ?: return null
                    val b = take(n) ?: return null
                    remember(OVal.Str(String(b, Charsets.UTF_8)))
                }
                tag in 0x70..0x94 -> {
                    val n = readLen(tag, DATA) ?: return null
                    val b = take(n) ?: return null
                    remember(OVal.Data(b))
                }
                tag in REF..REF_WIDE -> seen.getOrNull(tag - REF)
                tag in 0xC1..0xC4 -> {
                    val width = tag - REF_WIDE
                    val idx = unsigned(width)?.toInt() ?: return null
                    seen.getOrNull(idx)
                }
                tag in 0xD0..0xDF -> {
                    val count = if (tag == ARRAY + OPEN) null else tag - ARRAY
                    val items = ArrayList<OVal>()
                    while (count == null || items.size < count) {
                        if (count == null && buf.getOrNull(at)?.toInt()?.and(0xFF) == END) {
                            at++
                            break
                        }
                        items.add(value() ?: return null)
                    }
                    OVal.Arr(items)
                }
                tag in 0xE0..0xEF -> {
                    val count = if (tag == DICT + OPEN) null else tag - DICT
                    val entries = ArrayList<Pair<OVal, OVal>>()
                    while (count == null || entries.size < count) {
                        if (count == null && buf.getOrNull(at)?.toInt()?.and(0xFF) == END) {
                            at++
                            break
                        }
                        val k = value() ?: return null
                        val v = value() ?: return null
                        entries.add(k to v)
                    }
                    OVal.Dict(entries)
                }
                else -> null
            }
        }
    }
}
