package com.smartprint.app

import com.smartprint.app.update.AppUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun `isNewer compares semantic versions accurately`() {
        assertTrue(AppUpdater.isNewer("v1.3.2", "1.3.1"))
        assertTrue(AppUpdater.isNewer("v1.10.0", "1.9.5"))
        assertTrue(AppUpdater.isNewer("2.0.0", "1.9.9"))
        assertTrue(AppUpdater.isNewer("v1.3.1.1", "1.3.1"))

        assertFalse(AppUpdater.isNewer("v1.3.1", "1.3.1"))
        assertFalse(AppUpdater.isNewer("1.3.0", "1.3.1"))
        assertFalse(AppUpdater.isNewer("v0.9.0", "1.0.0"))
    }

    @Test
    fun `pickSmartPrintAsset prefers SmartPrint prefixed apk and falls back to any apk`() {
        assertEquals(
            "SmartPrint-v1.3.2-release.apk",
            AppUpdater.pickSmartPrintAsset(listOf("checksums.txt", "SmartPrint-v1.3.2-release.apk"))
        )
        assertEquals(
            "SmartPrint-v1.3.2.apk",
            AppUpdater.pickSmartPrintAsset(listOf("other.apk", "SmartPrint-v1.3.2.apk"))
        )
        assertEquals(
            "app-release.apk",
            AppUpdater.pickSmartPrintAsset(listOf("README.md", "app-release.apk"))
        )
        assertNull(AppUpdater.pickSmartPrintAsset(listOf("README.md", "notes.txt")))
    }
}
