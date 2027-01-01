package com.hpplay.airplay.mfi4

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.crypto.signers.ECDSASigner
import org.bouncycastle.jce.ECNamedCurveTable
import java.io.ByteArrayOutputStream

/** Unpacks Apple's compressed MFi 4.0 attestation certificates and verifies ECDSA signatures. */
internal object Mfi4Cert {
    private val LEAVES = 0xA0..0xA3
    private val INTERMEDIATES = 0xA4..0xA5
    private const val NAME_LEN = 8
    private const val TIME_LEN = 14
    private const val PROPERTY_LEN = 32
    private const val KEY_ID_LEN = 20
    private const val PLAN_ID_LEN = 36
    private const val HELD_BY_APPLE_DEVICE = 0x03
    private const val ORGANIZATION = "Apple Inc."
    private const val STATE = "California"
    private const val ROOT_PREFIX = "Apple Accessory Root CA - "
    private const val AUTHORITY_PREFIX = "Apple Accessory Host Attestation Authority - "
    private const val LEAF_UNIT = "Apple Accessory Host Attestations"

    private val OID_COMMON_NAME = hex("550403")
    private val OID_UNIT = hex("55040b")
    private val OID_ORGANIZATION = hex("55040a")
    private val OID_STATE = hex("550408")
    private val OID_ECDSA_SHA256 = hex("2a8648ce3d040302")
    private val OID_EC_PUBLIC_KEY = hex("2a8648ce3d0201")
    private val OID_P256 = hex("2a8648ce3d030107")
    private val OID_BASIC_CONSTRAINTS = hex("551d13")
    private val OID_KEY_USAGE = hex("551d0f")
    private val OID_SUBJECT_KEY_ID = hex("551d0e")
    private val OID_AUTHORITY_KEY_ID = hex("551d23")
    private val OID_APPLE_ACCESSORY = hex("2a864886f763640647")
    private val domain: ECDomainParameters = ECNamedCurveTable.getParameterSpec("secp256r1").let {
        ECDomainParameters(it.curve, it.g, it.n, it.h)
    }

    class Unpacked(
        val leaf: Boolean,
        val der: ByteArray,
        val point: ByteArray,
        val authority: ByteArray,
        val keyId: ByteArray,
        val property: ByteArray?,
        val signatureDer: ByteArray,
    )

    fun unpack(packed: ByteArray): Unpacked? {
        var offset = 0
        fun take(size: Int): ByteArray? {
            if (size < 0 || offset + size > packed.size) return null
            return packed.copyOfRange(offset, offset + size).also { offset += size }
        }
        fun text(size: Int): String? = take(size)?.toString(Charsets.UTF_8)
        fun shortSequence(): ByteArray? {
            if (offset + 2 > packed.size) return null
            val tag = packed[offset].toInt() and 0xff
            val len = packed[offset + 1].toInt() and 0xff
            if (tag != 0x30 || len >= 0x80) return null
            return take(2 + len)
        }

        val kind = take(1)?.firstOrNull()?.toInt()?.and(0xff) ?: return null
        val leaf = kind in LEAVES
        if (!leaf && kind !in INTERMEDIATES) return null
        val issuer = text(NAME_LEN) ?: return null
        val notBefore = text(TIME_LEN) ?: return null
        val notAfter = text(TIME_LEN) ?: return null
        val subject = if (leaf) null else text(NAME_LEN) ?: return null
        val compressed = take(POINT_SIZE) ?: return null
        val point = fullPoint(compressed) ?: return null
        val property = if (leaf) take(PROPERTY_LEN) else null
        val authority = take(KEY_ID_LEN) ?: return null
        val planId = if (kind and 0x01 != 0) take(PLAN_ID_LEN) else null
        val signature = shortSequence() ?: return null
        val accessoryData = if (leaf && kind and 0x02 != 0) shortSequence() else null
        if (offset != packed.size) return null

        val keyId = Mfi4Keys.sha1(point)
        val issuerName: List<ByteArray> = if (leaf) {
            name(OID_COMMON_NAME to "$AUTHORITY_PREFIX$issuer")
        } else {
            name(OID_COMMON_NAME to "$ROOT_PREFIX$issuer")
        }
        val subjectName: List<ByteArray> = if (leaf) {
            name(
                OID_COMMON_NAME to upperHex(Mfi4Keys.sha256(point)),
                OID_UNIT to LEAF_UNIT,
            )
        } else {
            name(OID_COMMON_NAME to "$AUTHORITY_PREFIX$subject")
        }

        val extensions = ByteArrayOutputStream()
        if (!leaf) {
            extensions.write(
                extension(OID_BASIC_CONSTRAINTS, true, der(0x30, der(0x01, byteArrayOf(0xff.toByte())))),
            )
        }
        extensions.write(extension(OID_AUTHORITY_KEY_ID, false, der(0x30, der(0x80, authority))))
        if (!leaf) {
            extensions.write(extension(OID_SUBJECT_KEY_ID, false, der(0x04, keyId)))
            extensions.write(extension(OID_KEY_USAGE, true, der(0x03, byteArrayOf(0x01, 0x06))))
        }
        property?.let { extensions.write(extension(apple(0x01), true, it)) }
        planId?.let { extensions.write(extension(apple(0x02), false, it)) }
        accessoryData?.let { extensions.write(extension(apple(0x03), false, it)) }

        val algorithm = der(0x30, der(0x06, OID_ECDSA_SHA256))
        val keyInfo = der(
            0x30,
            der(
                0x30,
                der(0x06, OID_EC_PUBLIC_KEY) + der(0x06, OID_P256),
            ) + bitString(point),
        )
        val tbs = der(
            0x30,
            der(0xa0, der(0x02, byteArrayOf(2))) +
                der(0x02, point.copyOfRange(0, KEY_ID_LEN)) +
                algorithm +
                withPlace(issuerName) +
                der(0x30, time(notBefore) + time(notAfter)) +
                withPlace(subjectName) +
                keyInfo +
                der(0xa3, der(0x30, extensions.toByteArray())),
        )
        val certificateDer = der(0x30, tbs + algorithm + bitString(signature))

        return Unpacked(leaf, certificateDer, point, authority, keyId, property, signature)
    }

    fun signedBy(cert: Unpacked, data: ByteArray, signatureRaw: ByteArray): Boolean {
        if (signatureRaw.size != 64) return false
        return try {
            // The SIGMA signature is raw r||s (32+32). cert.signatureDer is the CA's signature
            // over the attestation certificate itself and has nothing to do with this proof.
            val r = java.math.BigInteger(1, signatureRaw.copyOfRange(0, 32))
            val s = java.math.BigInteger(1, signatureRaw.copyOfRange(32, 64))
            val point = domain.curve.decodePoint(cert.point)
            // ECDSASigner() without a digest verifies the pre-hashed ECDSA input directly; the
            // signature is over sha256(data), matching LIVI's p256_verify_fixed.
            val signer = ECDSASigner()
            signer.init(false, ECPublicKeyParameters(point, domain))
            signer.verifySignature(Mfi4Keys.sha256(data), r, s)
        } catch (_: Exception) {
            false
        }
    }

    /** Expands a 33-byte SEC1 compressed point to the 65-byte uncompressed form used in the DER. */
    fun fullPoint(compressed: ByteArray): ByteArray? {
        if (compressed.size != POINT_SIZE) return null
        return try {
            domain.curve.decodePoint(compressed).normalize().getEncoded(false).takeIf { it.size == FULL_POINT }
        } catch (_: Exception) {
            null
        }
    }

    fun isAppleDeviceLeaf(cert: Unpacked): Boolean =
        cert.leaf && cert.property?.get(PROPERTY_LEN - 1)?.toInt() == HELD_BY_APPLE_DEVICE

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        when {
            content.size < 0x80 -> out.write(content.size)
            content.size < 0x100 -> {
                out.write(0x81)
                out.write(content.size)
            }
            else -> {
                out.write(0x82)
                out.write(content.size ushr 8)
                out.write(content.size and 0xff)
            }
        }
        out.write(content, 0, content.size)
        return out.toByteArray()
    }

    private fun bitString(bytes: ByteArray): ByteArray = der(0x03, byteArrayOf(0) + bytes)

    private fun withPlace(entries: List<ByteArray>): ByteArray = der(
        0x30,
        (entries + rdn(OID_ORGANIZATION, ORGANIZATION) + rdn(OID_STATE, STATE)).reduce { a, b -> a + b },
    )

    private fun name(vararg entries: Pair<ByteArray, String>): List<ByteArray> =
        entries.map { (oid, value) -> rdn(oid, value) }

    private fun rdn(oid: ByteArray, value: String): ByteArray =
        der(0x31, der(0x30, der(0x06, oid) + der(0x0c, value.toByteArray(Charsets.UTF_8))))

    private fun extension(oid: ByteArray, critical: Boolean, value: ByteArray): ByteArray {
        val flag = if (critical) der(0x01, byteArrayOf(0xff.toByte())) else ByteArray(0)
        return der(0x30, der(0x06, oid) + flag + der(0x04, value))
    }

    private fun apple(arc: Int): ByteArray = OID_APPLE_ACCESSORY + byteArrayOf(arc.toByte())

    private fun time(digits: String): ByteArray {
        require(digits.length == TIME_LEN && digits.all { it in '0'..'9' })
        val year = digits.substring(0, 4).toInt()
        val text = if (year in 1950..2050) digits.substring(2) + "Z" else digits + "Z"
        return der(if (year in 1950..2050) 0x17 else 0x18, text.toByteArray(Charsets.US_ASCII))
    }

    private fun upperHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02X".format(it.toInt() and 0xff) }

    private const val POINT_SIZE = 33
    private const val FULL_POINT = 65

    private fun hex(value: String): ByteArray =
        ByteArray(value.length / 2) { i -> value.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
