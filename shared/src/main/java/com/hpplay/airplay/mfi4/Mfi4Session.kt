package com.hpplay.airplay.mfi4

import android.util.Log

/** MFi 3.0 coprocessor operations needed by the MFi 4.0 SIGMA-I handshake. */
interface MfiSigner {
    fun protocolMajor(): Int
    fun certificate(): ByteArray
    fun sign(digest: ByteArray): ByteArray
}

/** MFi 4.0 /auth-setup responder, mirroring LIVI's mfi4::Session state machine. */
internal class Mfi4Session {
    private enum class Step { FRESH, SET_UP, AWAITING_PHONE_CERT, FINISHED, PROVEN, ENDED }

    private object Id {
        const val PHONE_SETUP = 0x5100
        const val PHONE_SETUP_FAILED = 0x5102
        const val PHONE_START = 0x5111
        const val PHONE_WANTS_CERT = 0x5112
        const val PHONE_CERT = 0x5113
        const val PHONE_TUNNEL_READ = 0x5163
        const val PHONE_TUNNEL_DATA = 0x5164
        const val PHONE_GAVE_UP = 0x51FA
        const val PHONE_FAILED = 0x51FE
        const val PHONE_SUCCEEDED = 0x51FF

        const val SETUP = 0x5201
        const val SETUP_FAILED = 0x5202
        const val WANT_CERT = 0x5212
        const val CERT = 0x5213
        const val FINISH = 0x5214
        const val TUNNEL_DATA = 0x5264
        const val TUNNEL_FAILED = 0x5265
        const val TUNNEL_TAKEN = 0x5266
        const val GAVE_UP = 0x52FA
        const val RESET = 0x52FD
        const val FAILED = 0x52FE
        const val SUCCEEDED = 0x52FF

        const val TUNNELED_FROM_PHONE = 0x5500
        const val TUNNELED_FROM_US = 0x5501
    }

    private class Malformed(message: String) : Exception(message)

    private var step = Step.FRESH
    private var ourNonce = 0
    private var sessionId = 0
    private var ephemeral: Mfi4Keys.Ephemeral? = null
    private var keys: Mfi4Keys.Keys? = null
    private var phoneAuthTypes: List<Int> = emptyList()
    private var phoneCapabilities: List<Int> = emptyList()
    private var version = 0
    private var phonePoint = ByteArray(0)
    private var phoneHash = ByteArray(0)
    private var phoneSignature = ByteArray(0)
    private var ourPrefix = ByteArray(0)
    private var ourCert = ByteArray(0)
    private var ourHash = ByteArray(0)
    private var tunnelOut = ByteArray(0)
    var bindsPairing: Boolean = false

    /**
     * Handles one POST body of `/auth-setup` (or a tunneled `/pair-setup` frame once proven).
     * [tunnel] receives the data of a phone tunnel frame and returns the bytes to send back; it
     * returns null when the frame is rejected.
     */
    fun handle(
        body: ByteArray,
        signer: MfiSigner,
        tunnel: ((ByteArray) -> ByteArray?)? = null,
    ): ByteArray? {
        if (step == Step.ENDED) return null
        val peek = Mfi4Wire.peek(body) ?: return clear(Id.FAILED)
        val start = peek.first
        val id = peek.second
        if (id == Id.PHONE_SETUP_FAILED || id == Id.PHONE_FAILED || id == Id.PHONE_GAVE_UP) {
            step = Step.ENDED
            return null
        }
        if (id == Id.PHONE_SETUP && step != Step.FRESH) {
            // The phone restarts the handshake on the same HTTP connection after any failure.
            reset()
        }
        val msg = when {
            start == Mfi4Wire.CLEAR -> Mfi4Wire.decode(body) ?: return clear(Id.FAILED)
            sessionId != 0 && start == sessionId -> open(id, body) ?: return clear(Id.RESET)
            else -> return clear(Id.FAILED)
        }
        return try {
            val answer = when (id to step) {
                (Id.PHONE_SETUP to Step.FRESH) -> {
                    if (signer.protocolMajor() != OUR_VERSION) {
                        step = Step.ENDED
                        null
                    } else {
                        setup(msg) ?: clear(Id.SETUP_FAILED)
                    }
                }

                (Id.PHONE_START to Step.SET_UP) -> wrap { start(msg, signer) }
                (Id.PHONE_CERT to Step.AWAITING_PHONE_CERT) -> wrap { phoneCert(msg, signer) }
                (Id.PHONE_WANTS_CERT to Step.FINISHED) -> wrap { ourCert(msg) }
                (Id.PHONE_SUCCEEDED to Step.FINISHED) -> {
                    step = Step.PROVEN
                    wrap { Mfi4Wire.Message(sessionId, Id.SUCCEEDED) }
                }

                (Id.PHONE_TUNNEL_DATA to Step.PROVEN) -> tunnelIn(msg, tunnel)
                (Id.PHONE_TUNNEL_READ to Step.PROVEN) -> wrap { tunnelRead() }
                else -> clear(Id.FAILED)
            }
            if (answer != null) {
                val outId = Mfi4Wire.peek(answer)?.second ?: 0
                Log.i(TAG, "mfi4 ${id.hex()} -> ${outId.hex()} ($step)")
            }
            answer
        } catch (error: Malformed) {
            Log.w(TAG, "mfi4 ${id.hex()} malformed: ${error.message}")
            clear(Id.FAILED)
        } catch (error: Exception) {
            Log.w(TAG, "mfi4 ${id.hex()} failed: ${error.message ?: error.javaClass.simpleName}")
            clear(Id.GAVE_UP)
        }
    }

    private fun reset() {
        step = Step.FRESH
        ourNonce = 0
        sessionId = 0
        ephemeral = null
        keys = null
        phoneAuthTypes = emptyList()
        phoneCapabilities = emptyList()
        version = 0
        phonePoint = ByteArray(0)
        phoneHash = ByteArray(0)
        phoneSignature = ByteArray(0)
        ourPrefix = ByteArray(0)
        ourCert = ByteArray(0)
        ourHash = ByteArray(0)
        tunnelOut = ByteArray(0)
    }

    private inline fun wrap(block: () -> Mfi4Wire.Message): ByteArray {
        val answer = block()
        return seal(answer)
    }

    private fun setup(msg: Mfi4Wire.Message): ByteArray? {
        val lowest = msg.u8(0) ?: return null
        val highest = msg.u8(1) ?: return null
        if (lowest < LOWEST_VERSION || msg.u8(2) != PHONE_PROVES_AS_DEVICE) return null
        val authTypes = msg.params.filter { it.first == 3 && it.second.size == 1 }.map { it.second[0].toInt() and 0xff }
        val capabilities = msg.params.filter { it.first == 4 && it.second.size == 1 }.map { it.second[0].toInt() and 0xff }
        if (authTypes.isEmpty() || authTypes.size > MAX_AUTH_TYPES || capabilities.size > MAX_CAPABILITIES) return null
        if (WE_RESPOND !in authTypes) return null
        version = minOf(highest, OUR_VERSION)
        phoneAuthTypes = authTypes
        phoneCapabilities = capabilities
        ourNonce = Mfi4Keys.randomU16Nonce()
        ephemeral = Mfi4Keys.generateEphemeral()
        step = Step.SET_UP
        return Mfi4Wire.Message(
            Mfi4Wire.CLEAR,
            Id.SETUP,
            listOf(
                0 to byteArrayOf(version.toByte()),
                1 to byteArrayOf(WE_RESPOND.toByte()),
                2 to byteArrayOf(OUR_CHAIN_IS_ACCESSORY.toByte()),
                3 to u16(ourNonce),
                4 to ephemeral!!.public,
            ),
        ).encode()
    }

    private fun start(msg: Mfi4Wire.Message, signer: MfiSigner): Mfi4Wire.Message {
        val nonce = msg.u16(0) ?: throw Malformed("no nonce")
        val point = msg.param(1) ?: throw Malformed("no point")
        val sealed = msg.param(2) ?: throw Malformed("no seal")
        if (point.size != Mfi4Keys.POINT || sealed.size != 32 + 64 + Mfi4Keys.TAG) {
            throw Malformed("bad start size")
        }
        if (nonce == 0 || nonce == 0xffff) throw Malformed("reserved nonce")
        sessionId = nonce xor ourNonce
        if (sessionId == 0) throw Malformed("equal nonces")
        val ephemeral = ephemeral ?: throw IllegalStateException("no ephemeral")
        val shared = ephemeral.shared(point) ?: throw Malformed("bad peer point")
        val negotiation = byteArrayOf(OUR_VERSION.toByte()) +
            phoneAuthTypes.map { it.toByte() }.toByteArray() +
            phoneCapabilities.map { it.toByte() }.toByteArray() +
            byteArrayOf(version.toByte(), WE_RESPOND.toByte())
        val context = byteArrayOf(SIGMA.toByte()) + ephemeral.public + point + negotiation
        val derived = Mfi4Keys.derive(shared, context)
        val opened = derived.start.open(ByteArray(0), sealed)
            ?: throw Malformed("seal does not open")
        if (opened.size != 96) throw Malformed("bad opened size")
        keys = derived
        phoneHash = opened.copyOfRange(0, 32)
        phoneSignature = opened.copyOfRange(32, 96)
        phonePoint = point
        ourPrefix = Mfi4Keys.randomBytes(16)
        ourCert = signer.certificate()
        ourHash = Mfi4Keys.sha256(ourPrefix, ourCert)
        step = Step.AWAITING_PHONE_CERT
        return Mfi4Wire.Message(sessionId, Id.WANT_CERT, listOf(0 to phoneHash))
    }

    private fun phoneCert(msg: Mfi4Wire.Message, signer: MfiSigner): Mfi4Wire.Message {
        val kind = msg.u8(0) ?: throw Malformed("no cert kind")
        val packed = msg.param(1) ?: throw Malformed("no cert")
        val ids = msg.ids().sorted()
        val cert = Mfi4Cert.unpack(packed) ?: throw Malformed("bad cert")
        if (kind != PHONE_LEAF || ids != listOf(0, 1, 2)) {
            throw Malformed("unexpected certificate kind=$kind ids=$ids")
        }
        val prefix = msg.param(2) ?: throw Malformed("no cert prefix")
        if (!Mfi4Keys.sha256(prefix, cert.der).contentEquals(phoneHash)) {
            throw Malformed("phone cert hash mismatch")
        }
        if (!Mfi4Cert.isAppleDeviceLeaf(cert)) throw Malformed("not an Apple device leaf")
        return finish(cert, signer)
    }

    private fun finish(cert: Mfi4Cert.Unpacked, signer: MfiSigner): Mfi4Wire.Message {
        val keys = keys ?: throw IllegalStateException("no keys")
        val ours = ephemeral?.public ?: throw IllegalStateException("no ephemeral")
        val phoneMac = Mfi4Keys.cmac(keys.phoneMac, phoneHash)
        val theirs = Mfi4Keys.signedData(ours, phonePoint, phoneMac)
        if (!Mfi4Cert.signedBy(cert, theirs, phoneSignature)) {
            throw Malformed("phone signature invalid")
        }
        val ourMac = Mfi4Keys.cmac(keys.ourMac, ourHash)
        val digest = Mfi4Keys.sha256(Mfi4Keys.signedData(ours, phonePoint, ourMac))
        val signature = signer.sign(digest)
        if (signature.size != 64) throw IllegalStateException("bad signature size ${signature.size}")
        step = Step.FINISHED
        return Mfi4Wire.Message(sessionId, Id.FINISH, listOf(0 to ourHash, 1 to signature))
    }

    private fun ourCert(msg: Mfi4Wire.Message): Mfi4Wire.Message {
        val hash = msg.param(0)
        if (hash == null || !hash.contentEquals(ourHash)) {
            throw Malformed("unexpected cert request")
        }
        if (msg.param(1) != null) throw IllegalStateException("intermediate requested")
        return Mfi4Wire.Message(
            sessionId,
            Id.CERT,
            listOf(
                0 to byteArrayOf(OUR_CERT_IS_3_0_LEAF.toByte()),
                1 to ourCert,
                2 to ourPrefix,
            ),
        )
    }

    private fun tunnelIn(msg: Mfi4Wire.Message, tunnel: ((ByteArray) -> ByteArray?)?): ByteArray {
        val out = try {
            val inner = msg.params.firstOrNull()?.second?.let { Mfi4Wire.decode(it) }
            when {
                !bindsPairing -> null
                inner == null -> null
                inner.start != Mfi4Wire.TUNNELED -> null
                inner.id != Id.TUNNELED_FROM_PHONE && inner.id != Id.TUNNELED_FROM_US -> null
                else -> inner.param(1)?.let { tunnel?.invoke(it) }
            }
        } catch (_: Exception) {
            null
        }
        if (out == null) {
            return Mfi4Wire.Message(sessionId, Id.TUNNEL_FAILED).encode()
        }
        tunnelOut = out
        return seal(Mfi4Wire.Message(sessionId, Id.TUNNEL_TAKEN))
    }

    private fun tunnelRead(): Mfi4Wire.Message {
        val inner = Mfi4Wire.Message(
            Mfi4Wire.TUNNELED,
            Id.TUNNELED_FROM_US,
            listOf(0 to byteArrayOf(PAIRING_DATA.toByte()), 1 to tunnelOut),
        ).encode()
        tunnelOut = ByteArray(0)
        return Mfi4Wire.Message(sessionId, Id.TUNNEL_DATA, listOf(0 to inner))
    }

    private fun channel(id: Int, ours: Boolean): Mfi4Keys.Channel? {
        val k = keys ?: return null
        return when {
            id == Id.WANT_CERT || id == Id.PHONE_CERT -> k.phoneCert
            id == Id.CERT || id == Id.PHONE_WANTS_CERT -> k.ourCert
            id == Id.FINISH -> k.finish
            ours -> k.ours
            else -> k.fromPhone
        }
    }

    private fun open(id: Int, body: ByteArray): Mfi4Wire.Message? {
        val channel = channel(id, false) ?: return null
        val plain = channel.open(body.copyOfRange(0, Mfi4Wire.HEADER), body.copyOfRange(Mfi4Wire.HEADER, body.size))
            ?: return null
        val params = Mfi4Wire.decodeParams(plain) ?: return null
        return Mfi4Wire.Message(sessionId, id, params)
    }

    private fun seal(msg: Mfi4Wire.Message): ByteArray {
        val params = msg.encodeParams()
        val header = msg.header(params.size + Mfi4Keys.TAG)
        val channel = channel(msg.id, true) ?: throw IllegalStateException("no keys")
        return header + channel.seal(header, params)
    }

    private fun clear(id: Int): ByteArray = Mfi4Wire.Message(Mfi4Wire.CLEAR, id).encode()

    private fun u16(value: Int): ByteArray = byteArrayOf((value ushr 8).toByte(), value.toByte())

    private fun Int.hex(): String = "0x%04x".format(this)

    companion object {
        private const val TAG = "hplay-mfi4"
        private const val LOWEST_VERSION = 2
        private const val OUR_VERSION = 3
        private const val PHONE_PROVES_AS_DEVICE = 1
        private const val WE_RESPOND = 2
        private const val OUR_CHAIN_IS_ACCESSORY = 0
        private const val OUR_CERT_IS_3_0_LEAF = 0
        private const val PHONE_LEAF = 6
        private const val MAX_AUTH_TYPES = 4
        private const val MAX_CAPABILITIES = 3
        private const val PAIRING_DATA = 1
        private const val SIGMA = 0x01
    }
}
