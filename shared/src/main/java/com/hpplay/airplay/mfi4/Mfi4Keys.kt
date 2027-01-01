package com.hpplay.airplay.mfi4

import org.bouncycastle.crypto.agreement.ECDHBasicAgreement
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.engines.AESFastEngine
import org.bouncycastle.crypto.generators.ECKeyPairGenerator
import org.bouncycastle.crypto.macs.CMac
import org.bouncycastle.crypto.modes.CCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECKeyGenerationParameters
import org.bouncycastle.crypto.params.ECPrivateKeyParameters
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.jce.ECNamedCurveTable
import java.security.MessageDigest
import java.security.SecureRandom

/** P-256 ECDH, AES-CMAC KDF and AES-CCM channels for MFi 4.0 SIGMA-I. */
internal object Mfi4Keys {
    const val POINT = 33
    const val TAG = 16
    private const val EXPANDED = 200
    private const val SIGMA = 0x01
    private val EXTRACTION = "MFi 4.0 SIGMA-I Authentication Randomness Extraction".toByteArray(Charsets.US_ASCII)
    private val EXPANSION = "MFi 4.0 SIGMA-I Authentication Key Expansion".toByteArray(Charsets.US_ASCII)
    private val domain: ECDomainParameters = ECNamedCurveTable.getParameterSpec("secp256r1").let {
        ECDomainParameters(it.curve, it.g, it.n, it.h)
    }
    private val random = SecureRandom()

    class Ephemeral(val private: ECPrivateKeyParameters, val public: ByteArray) {
        fun shared(peer: ByteArray): ByteArray? = try {
            val point = domain.curve.decodePoint(peer)
            val agreement = ECDHBasicAgreement()
            agreement.init(private)
            val value = agreement.calculateAgreement(ECPublicKeyParameters(point, domain))
            val raw = value.toByteArray()
            when {
                raw.size == 32 -> raw
                raw.size == 33 && raw[0] == 0.toByte() -> raw.copyOfRange(1, 33)
                raw.size < 32 -> ByteArray(32 - raw.size) + raw
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun generateEphemeral(): Ephemeral {
        val generator = ECKeyPairGenerator()
        generator.init(ECKeyGenerationParameters(domain, random))
        val keyPair = generator.generateKeyPair()
        val private = keyPair.private as ECPrivateKeyParameters
        val public = (keyPair.public as ECPublicKeyParameters).q.normalize().getEncoded(true)
        return Ephemeral(private, public)
    }

    fun cmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = CMac(AESFastEngine())
        mac.init(KeyParameter(key))
        mac.update(data, 0, data.size)
        val out = ByteArray(16)
        mac.doFinal(out, 0)
        return out
    }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts) digest.update(part)
        return digest.digest()
    }

    fun sha1(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-1")
        for (part in parts) digest.update(part)
        return digest.digest()
    }

    class Channel(internal val key: ByteArray, internal val nonce: ByteArray) {
        private fun step() {
            for (i in nonce.indices.reversed()) {
                nonce[i] = (nonce[i].toInt() + 1).toByte()
                if (nonce[i] != 0.toByte()) break
            }
        }

        fun seal(aad: ByteArray, plain: ByteArray): ByteArray {
            val cipher = CCMBlockCipher(AESEngine())
            cipher.init(true, AEADParameters(KeyParameter(key), TAG * 8, nonce, aad))
            val output = ByteArray(cipher.getOutputSize(plain.size))
            var length = cipher.processBytes(plain, 0, plain.size, output, 0)
            length += cipher.doFinal(output, length)
            step()
            return output
        }

        fun open(aad: ByteArray, sealed: ByteArray): ByteArray? = try {
            if (sealed.size < TAG) null else {
                val cipher = CCMBlockCipher(AESEngine())
                cipher.init(false, AEADParameters(KeyParameter(key), TAG * 8, nonce, aad))
                val output = ByteArray(cipher.getOutputSize(sealed.size))
                var length = cipher.processBytes(sealed, 0, sealed.size, output, 0)
                length += cipher.doFinal(output, length)
                step()
                output.copyOf(length)
            }
        } catch (_: Exception) {
            null
        }
    }

    class Keys(
        val start: Channel,
        val phoneMac: ByteArray,
        val phoneCert: Channel,
        val fromPhone: Channel,
        val finish: Channel,
        val ourMac: ByteArray,
        val ourCert: Channel,
        val ours: Channel,
    )

    fun derive(shared: ByteArray, context: ByteArray): Keys {
        val salt = sha256(EXTRACTION).copyOf(16)
        val kdk = cmac(salt, shared)
        // LIVI concatenates u32 big-endian values here; BigInteger.toByteArray() would strip
        // leading zero bytes and break the key schedule.
        val bits = u32be(EXPANDED * 8)
        val material = java.io.ByteArrayOutputStream()
        var block = 1
        while (material.size() < EXPANDED) {
            val input = u32be(block) + EXPANSION + byteArrayOf(0) + context + bits
            material.write(cmac(kdk, input))
            block++
        }
        val buf = material.toByteArray()
        fun channel(keyAt: Int, nonceAt: Int) = Channel(buf.copyOfRange(keyAt, keyAt + 16), buf.copyOfRange(nonceAt, nonceAt + 12))
        return Keys(
            start = channel(0, 16),
            phoneMac = buf.copyOfRange(28, 44),
            phoneCert = channel(44, 60),
            fromPhone = channel(72, 88),
            finish = channel(100, 116),
            ourMac = buf.copyOfRange(128, 144),
            ourCert = channel(144, 160),
            ours = channel(172, 188),
        )
    }

    fun signedData(ours: ByteArray, phone: ByteArray, mac: ByteArray): ByteArray =
        byteArrayOf(SIGMA.toByte()) + ours + phone + mac

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

    fun u32be(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte(),
    )

    fun randomU16Nonce(): Int {
        while (true) {
            val bytes = randomBytes(2)
            val value = ((bytes[0].toInt() and 0xff) shl 8) or (bytes[1].toInt() and 0xff)
            if (value != 0 && value != 0xffff) return value
        }
    }
}
