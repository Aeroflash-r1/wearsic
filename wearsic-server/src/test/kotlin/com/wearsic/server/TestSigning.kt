package com.wearsic.server

import java.util.Base64

/**
 * Shared test signing material for the auto-updater tests. Tests sign tiny
 * fake release zips with this keypair and construct updaters with
 * [publicKeyBase64], so the production pinned key is never exercised with
 * fake data.
 */
object TestSigning {

    private val pair = ReleaseSigner.generateKeyPair()

    val publicKeyBase64: String = ReleaseSigner.publicKeyBase64(pair)

    val privatePem: String =
        "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getEncoder().encodeToString(pair.private.encoded) +
            "\n-----END PRIVATE KEY-----"

    /** Signs [data] (the zip bytes) with the test private key. */
    fun sign(data: ByteArray): ByteArray = ReleaseSigner.sign(data, privatePem)
}
