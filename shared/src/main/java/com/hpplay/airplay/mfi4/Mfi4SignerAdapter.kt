package com.hpplay.airplay.mfi4

import com.hpplay.mfi.MfiAuthenticator

/** Adapts the MFi 3.0 coprocessor client (CH341 / I2C) to the MFi4 signer contract. */
class Mfi4SignerAdapter(private val authenticator: MfiAuthenticator) : MfiSigner {
    override fun protocolMajor(): Int = authenticator.protocolMajor()

    override fun certificate(): ByteArray = authenticator.readCertificate()

    override fun sign(digest: ByteArray): ByteArray = authenticator.signChallenge(digest)
}
