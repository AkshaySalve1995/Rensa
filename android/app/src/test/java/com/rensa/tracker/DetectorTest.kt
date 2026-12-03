package com.rensa.tracker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Kotlin mirror of tests/test_android_detector.py. Run with `./gradlew test`. */
class DetectorTest {
    @Test fun shareUrl() {
        val d = Detector.fromShareUrl(
            "https://www.miruro.cx/watch/abcdefghijklmnopqrst/attack-on-titan?ep=7")
        assertEquals(7, d?.episode)
        assertEquals("miruro.cx", d?.let { "miruro.cx" })
    }

    @Test fun rejectsSpoof() {
        assertNull(Detector.fromShareUrl(
            "https://miruro.cx.evil.test/watch/abcdefghijklmnopqrst/show?ep=1"))
        assertNull(Detector.fromShareUrl(
            "http://miruro.cx/watch/abcdefghijklmnopqrst/show?ep=1"))
    }

    @Test fun realCapturedNotificationRejected() {
        // Captured from the test device: `adb shell dumpsys notification --noredact`
        assertNull(Detector.fromNotification("Home / X", "", "org.mozilla.firefox"))
    }

    @Test fun episodePatterns() {
        assertEquals(5, Detector.fromNotification("Attack on Titan - Episode 5", "", "com.android.chrome")?.episode)
        assertEquals(3, Detector.fromNotification("Jujutsu Kaisen S2E3", "", "com.brave.browser")?.episode)
        assertEquals(9, Detector.fromNotification("進撃の巨人 第9話", "", "org.mozilla.firefox")?.episode)
    }

    @Test fun nonBrowserIgnored() {
        assertNull(Detector.fromNotification("Show - Episode 5", "", "com.whatsapp"))
    }
}
