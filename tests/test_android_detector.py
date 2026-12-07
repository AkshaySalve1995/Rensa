"""Tests for the low-RAM Android notification/share detector."""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from android_detector import parse_notification, parse_share_url
from core.models import clean_text


class TestShareURL(unittest.TestCase):
    def test_current_official_domain(self):
        r = parse_share_url(
            "https://www.miruro.cx/watch/abcdefghijklmnopqrst/attack-on-titan?ep=7"
        )
        self.assertIsNotNone(r)
        self.assertEqual(r["episode"], 7)
        self.assertEqual(r["domain"], "miruro.cx")
        self.assertEqual(r["method"], "share")

    def test_other_sources(self):
        for url, ep in [
            ("https://hianime.to/watch/solo-leveling-123?ep=5", 5),
            ("https://hanime.tv/videos/hentai/some-show", 1),
            ("https://9anime.to/watch/show.abc123/episode-7", 7),
        ]:
            with self.subTest(url=url):
                r = parse_share_url(url)
                self.assertIsNotNone(r)
                self.assertEqual(r["episode"], ep)

    def test_rejects_spoof_and_http(self):
        for url in [
            "http://miruro.cx/watch/abcdefghijklmnopqrst/show?ep=1",
            "https://miruro.cx.evil.test/watch/abcdefghijklmnopqrst/show?ep=1",
            "https://miruro.cx/info/abcdefghijklmnopqrst/show?ep=1",
            "https://miruro.cx/watch/abcdefghijklmnopqrst/show?ep=0",
        ]:
            self.assertIsNone(parse_share_url(url), url)


class TestNotification(unittest.TestCase):
    def test_real_captured_notification_is_rejected(self):
        # Captured from the phone via: adb shell dumpsys notification --noredact
        result = parse_notification("Home / X", "org.mozilla.firefox", "")
        self.assertIsNone(result)

    def test_non_browser_packages_ignored(self):
        self.assertIsNone(parse_notification("Show - Episode 5", "com.whatsapp"))

    def test_episode_patterns(self):
        cases = [
            ("Attack on Titan - Episode 5", "com.android.chrome", 5, "Attack on Titan"),
            ("Frieren E12", "com.brave.browser", 12, "Frieren"),
            ("Jujutsu Kaisen S2E3", "com.android.chrome", 3, "Jujutsu Kaisen"),
            ("Death Note Ep. 4", "org.mozilla.firefox", 4, "Death Note"),
            ("Hunter x Hunter – 7", "com.android.chrome", 7, "Hunter x Hunter"),
            ("進撃の巨人 第9話", "org.mozilla.firefox", 9, "進撃の巨人"),
        ]
        for title, pkg, ep, name in cases:
            with self.subTest(title=title):
                r = parse_notification(title, pkg)
                self.assertIsNotNone(r)
                self.assertEqual(r["episode"], ep)
                self.assertEqual(r["title"], name)

    def test_no_false_positives(self):
        for title in [
            "USB debugging connected", "Chrome", "Playing music",
            "My favorite song - Artist", "Home / X", "",
        ]:
            self.assertIsNone(parse_notification(title, "com.android.chrome"), title)

    def test_control_chars_stripped(self):
        r = parse_notification("Show\x00Name - Episode 3", "com.android.chrome")
        self.assertIsNotNone(r)
        self.assertNotIn("\x00", r["title"])
        self.assertEqual(clean_text(r["title"]), r["title"])


if __name__ == "__main__":
    unittest.main()
