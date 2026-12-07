package com.wearsic.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * AppUpdateService local-file path: the development/offline deployment where
 * an APK is dropped into `<state>/app/`. The GitHub path is exercised by the
 * release pipeline + `wearsic sideload`, not here (no network in unit tests).
 */
class AppUpdateServiceTest {

    private fun tempState(): File =
        Files.createTempDirectory("wearsic-app-update-test").toFile().apply { deleteOnExit() }

    @Test
    fun `version is parsed from the release-style file name`() {
        assertEquals("1.2.3", AppUpdateService.versionFromFileName("Wearsic-v1.2.3.apk"))
        assertEquals("1.2.3", AppUpdateService.versionFromFileName("Wearsic-1.2.3.apk"))
        assertEquals("2.0.0", AppUpdateService.versionFromFileName("wearsic-v2.0.0-minified.apk"))
        assertNull(AppUpdateService.versionFromFileName("Wearsic.apk"))
    }

    @Test
    fun `newest local apk wins`() = runBlocking {
        val state = tempState()
        val appDir = File(state, "app").apply { mkdirs() }
        File(appDir, "Wearsic-v1.0.2.apk").writeBytes(ByteArray(1_100_000) { 1 })
        val newest = File(appDir, "Wearsic-v1.0.3.apk").apply { writeBytes(ByteArray(1_200_000) { 2 }) }
        File(appDir, "Wearsic-v1.0.3.apk.json").writeText(
            """{"versionName":"1.0.3","versionCode":4,"notes":"Test build"}"""
        )

        val service = AppUpdateService(HttpClient(CIO), state)
        val release = service.latest()

        assertNotNull(release)
        assertEquals("1.0.3", release.versionName)
        assertEquals(4, release.versionCode)
        assertEquals("Test build", release.notes)
        assertEquals(newest.length(), release.sizeBytes)
        assertEquals(EngineUpdater.sha256Of(newest), release.sha256)
    }

    @Test
    fun `explicit WEARSIC_APP_APK wins over the app directory`() = runBlocking {
        val state = tempState()
        val appDir = File(state, "app").apply { mkdirs() }
        File(appDir, "Wearsic-v9.9.9.apk").writeBytes(ByteArray(1_100_000) { 3 })
        val explicit = File(state, "Wearsic-v1.0.4.apk").apply {
            writeBytes(ByteArray(1_200_000) { 4 })
        }

        val service = AppUpdateService(
            client = HttpClient(CIO),
            stateDir = state,
            configuredApk = explicit,
        )
        val release = service.latest()

        assertNotNull(release)
        assertEquals("1.0.4", release.versionName)
        assertEquals(explicit.length(), release.sizeBytes)
    }

    @Test
    fun `a pinned key verifies a local apk sidecar signature`() = runBlocking {
        val state = tempState()
        val appDir = File(state, "app").apply { mkdirs() }
        val pair = ReleaseSigner.generateKeyPair()
        val pub = ReleaseSigner.publicKeyBase64(pair)
        val apk = File(appDir, "Wearsic-v2.0.0.apk").apply {
            writeBytes(ByteArray(1_100_000) { 7 })
        }
        File(apk.path + ".sig").writeBytes(ReleaseSigner.sign(apk.readBytes(), privatePem(pair)))

        val service = AppUpdateService(
            client = HttpClient(CIO),
            stateDir = state,
            releasePublicKeysBase64 = listOf(pub),
        )
        val release = service.latest()

        assertNotNull(release)
        assertEquals("2.0.0", release.versionName)
    }

    @Test
    fun `a bad local apk sidecar signature is refused`() = runBlocking {
        val state = tempState()
        val appDir = File(state, "app").apply { mkdirs() }
        val pair = ReleaseSigner.generateKeyPair()
        val apk = File(appDir, "Wearsic-v2.0.1.apk").apply {
            writeBytes(ByteArray(1_100_000) { 8 })
        }
        val sig = ReleaseSigner.sign(apk.readBytes(), privatePem(pair))
        sig[0] = (sig[0].toInt() xor 0x01).toByte()
        File(apk.path + ".sig").writeBytes(sig)

        val service = AppUpdateService(
            client = HttpClient(CIO),
            stateDir = state,
            // Keep the failure path offline: discovery is never reached with
            // a valid local APK, and this endpoint fails fast if it is.
            releasesApiUrl = "http://127.0.0.1:1/releases",
            releasePublicKeysBase64 = listOf(ReleaseSigner.publicKeyBase64(pair)),
        )

        assertNull(service.latest())
    }

    @Test
    fun `signature verification accepts any pinned key and rejects tampering`() {
        val pair = ReleaseSigner.generateKeyPair()
        val other = ReleaseSigner.generateKeyPair()
        val data = ByteArray(50_000) { (it * 13).toByte() }
        val sig = ReleaseSigner.sign(data, privatePem(pair))
        val file = File.createTempFile("wearsic-apk", ".apk").apply { writeBytes(data) }
        try {
            assertTrue(
                verifyApkSignature(
                    file,
                    sig,
                    listOf(ReleaseSigner.publicKeyBase64(other), ReleaseSigner.publicKeyBase64(pair)),
                )
            )
            assertFalse(verifyApkSignature(file, sig, listOf(ReleaseSigner.publicKeyBase64(other))))
            val tampered = sig.copyOf().apply { this[10] = (this[10].toInt() xor 0x40).toByte() }
            assertFalse(verifyApkSignature(file, tampered, listOf(ReleaseSigner.publicKeyBase64(pair))))
        } finally {
            file.delete()
        }
    }

    private fun privatePem(pair: java.security.KeyPair): String =
        "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getEncoder().encodeToString(pair.private.encoded) +
            "\n-----END PRIVATE KEY-----"
}
