package com.wearsic.app.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Version comparison used by the in-app update check. */
class AppUpdateVersionTest {

    @Test
    fun `patch bump is newer`() {
        assertTrue(AppUpdateVersion.isNewer("1.0.3", "1.0.2"))
        assertTrue(AppUpdateVersion.isNewer("v1.0.3", "1.0.2"))
    }

    @Test
    fun `minor bump is newer than any patch`() {
        assertTrue(AppUpdateVersion.isNewer("1.1.0", "1.0.99"))
    }

    @Test
    fun `same version is not newer`() {
        assertFalse(AppUpdateVersion.isNewer("1.0.3", "1.0.3"))
        assertFalse(AppUpdateVersion.isNewer("v1.0.3", "1.0.3"))
    }

    @Test
    fun `older version is not newer`() {
        assertFalse(AppUpdateVersion.isNewer("1.0.2", "1.0.3"))
        assertFalse(AppUpdateVersion.isNewer("0.9.9", "1.0.0"))
    }

    @Test
    fun `variant suffix is ignored`() {
        assertFalse(AppUpdateVersion.isNewer("1.0.3-minified", "1.0.3"))
        assertTrue(AppUpdateVersion.isNewer("1.0.4", "1.0.3-minified"))
    }
}
