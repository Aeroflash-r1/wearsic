package com.wearsic.server

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Ed25519 release signing.
 *
 * The auto-update pipeline verifies a release ZIP against an embedded
 * Ed25519 public key (see [EngineUpdater.PUBLIC_KEY_BASE64]) BEFORE staging.
 * That closes the supply-chain gap the old SHA-256-only check left open: a
 * checksum fetched from the same GitHub release proves the download is not
 * corrupt/truncated, but it cannot prove the release was made by the project
 * maintainers — a compromised account or malicious release would push its own
 * matching checksum. A signature by [PUBLIC_KEY_BASE64]'s private key can.
 *
 * The private key never ships in the repo. It is kept as a GitHub Actions
 * secret (`WEARSIC_SIGN_KEY`, PKCS#8 PEM) and used by the release workflow:
 *
 *   echo "$WEARSIC_SIGN_KEY" > /tmp/sign-key.pem
 *   openssl pkeyutl -sign -inkey /tmp/sign-key.pem -rawin -in wearsic-server-termux-vX.zip \
 *     -out wearsic-server-termux-vX.zip.sig
 *
 * The `.sig` asset is the raw 64-byte Ed25519 signature over the whole ZIP.
 */
object ReleaseSigner {

    /** True when [signature] is a valid Ed25519 signature of [data] by the
     *  public key encoded in base64 (raw 32-byte or X.509 DER). */
    fun verify(data: ByteArray, signature: ByteArray, publicKeyBase64: String): Boolean = try {
        val raw = Base64.getDecoder().decode(publicKeyBase64)
        val encodedKey = if (raw.size == 32) {
            // Raw 32-byte Ed25519 public key -> wrap in X.509 SubjectPublicKeyInfo.
            X509EncodedKeySpec(
                byteArrayOf(
                    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70,
                    0x03, 0x21, 0x00,
                ) + raw
            )
        } else {
            X509EncodedKeySpec(raw)
        }
        val publicKey = KeyFactory.getInstance("Ed25519").generatePublic(encodedKey)
        val verifier = Signature.getInstance("Ed25519")
        verifier.initVerify(publicKey)
        verifier.update(data)
        verifier.verify(signature)
    } catch (_: Exception) {
        false
    }

    /** Signs [data] with a PKCS#8 PEM Ed25519 private key (raw 64-byte signature). */
    fun sign(data: ByteArray, privateKeyPem: String): ByteArray {
        val pem = privateKeyPem
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace(Regex("\\s"), "")
        val keySpec = PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem))
        val privateKey = KeyFactory.getInstance("Ed25519").generatePrivate(keySpec)
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(privateKey)
        signer.update(data)
        return signer.sign()
    }

    /** Generates a fresh keypair (tests, key bootstrap). */
    fun generateKeyPair(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    /** Base64 (raw) of an Ed25519 public key. */
    fun publicKeyBase64(keyPair: KeyPair): String =
        Base64.getEncoder().encodeToString(keyPair.public.encoded.takeLast(32).toByteArray())

    /**
     * CLI: sign a release artifact.
     *
     * Usage: ReleaseSigner <private-key.pem> <input.zip> <output.sig>
     */
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size != 3) {
            System.err.println("Usage: ReleaseSigner <private-key.pem> <input.zip> <output.sig>")
            kotlin.system.exitProcess(2)
        }
        val (keyPath, inputPath, outPath) = args
        val privatePem = java.io.File(keyPath).readText()
        val data = java.io.File(inputPath).readBytes()
        val sig = sign(data, privatePem)
        java.io.File(outPath).writeBytes(sig)
        println("signed ${java.io.File(inputPath).name} -> ${java.io.File(outPath).name} (${sig.size} bytes)")
    }
}
