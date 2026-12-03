package com.wearsic.server

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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
}
