package com.wearsic.server

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** PhoneAppUpdateService: the `<state>/phone/` deployment path. */
class PhoneAppUpdateServiceTest {

    private fun tempState(): File =
        Files.createTempDirectory("wearsic-phone-update-test").toFile().apply { deleteOnExit() }

    @Test
    fun `no deployed apk means no release`() {
        assertNull(PhoneAppUpdateService(tempState()).latest())
    }

    @Test
    fun `newest phone apk wins and sidecar metadata is applied`() {
        val state = tempState()
        val dir = File(state, "phone").apply { mkdirs() }
        File(dir, "Wearsic-phone-v0.1.0.apk").writeBytes(ByteArray(1_100_000) { 1 })
        val newest = File(dir, "Wearsic-phone-v0.2.0.apk").apply { writeBytes(ByteArray(1_200_000) { 2 }) }
        File(newest.path + ".json").writeText("""{"versionCode":7,"notes":"Faster search"}""")

        val release = PhoneAppUpdateService(state).latest()

        assertNotNull(release)
        assertEquals("0.2.0", release.versionName)
        assertEquals(7, release.versionCode)
        assertEquals("Faster search", release.notes)
        assertEquals(newest.length(), release.sizeBytes)
        assertEquals(EngineUpdater.sha256Of(newest), release.sha256)
    }

    @Test
    fun `tiny and unversioned files are not installable`() {
        val state = tempState()
        val dir = File(state, "phone").apply { mkdirs() }
        File(dir, "Wearsic-phone-v0.3.0.apk").writeBytes(ByteArray(10))
        assertNull(PhoneAppUpdateService(state).latest())

        File(dir, "Wearsic-phone.apk").writeBytes(ByteArray(1_100_000) { 3 })
        assertNull(PhoneAppUpdateService(state).latest())
    }
}
