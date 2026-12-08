package com.rensa.tracker

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test fun newerVersions() {
        assertTrue(Updater.isNewer("v0.2", "0.1"))
        assertTrue(Updater.isNewer("1.0", "0.9.9"))
        assertTrue(Updater.isNewer("0.1.1", "0.1"))
    }

    @Test fun sameOrOlderVersions() {
        assertFalse(Updater.isNewer("0.1", "0.1"))
        assertFalse(Updater.isNewer("v0.0.9", "0.1"))
        assertFalse(Updater.isNewer("v0.1", "0.1.0"))
    }
}
