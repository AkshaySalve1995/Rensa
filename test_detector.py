"""Detection tests using REAL Miruro URLs from MAL-Sync's upstream test suite."""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from core.detector import anilist_id_from_html, detect, parse_miruro_url


class TestMiruroDetection(unittest.TestCase):
    # From https://github.com/MALSync/MALSync .../Miruro/tests.json
    CASES = [
        ("https://www.miruro.tv/watch/rx_c8v5PbJ7kOpUjVKDv9rcIJevyAJIs/boku-no-hero-academia-6?ep=1", 1),
        ("https://www.miruro.tv/watch/qsM8VP3YsFM6vf_WAVFC_O7MpoVy-icy/tensei-shitara-slime-datta-ken?ep=19", 19),
        ("https://www.miruro.tv/watch/6a_6K_WnxBSifBlG0ydUtpVTzKtrAdWD/yuru-camp-season-2?ep=13", 13),
        ("https://miruro.cx/watch/juZNWYRnOYRELpt-gouK7k83HEhT9qZ2/ranma12-2024-season-3?ep=4", 4),
        ("https://miruro.pw/watch/qsM8VP3YsFM6vf_WAVFC_O7MpoVy-icy/tensei-shitara-slime-datta-ken?ep=19", 19),
    ]

    def test_real_watch_pages(self):
        for url, ep in self.CASES:
            with self.subTest(url=url):
                d = parse_miruro_url(url)
                self.assertIsNotNone(d)
                self.assertTrue(d.is_watch_page)
                self.assertEqual(d.episode, ep)
                self.assertGreaterEqual(len(d.identifier), 20)

    def test_info_pages_are_not_watch_pages(self):
        d = parse_miruro_url(
            "https://miruro.ws/info/PY-3UFes_366EOcdQiutUPQFmcTOBN4v/boku-no-hero-academia-7"
        )
        self.assertIsNotNone(d)
        self.assertFalse(d.is_watch_page)
        self.assertIsNone(d.episode)

    def test_rejects_other_domains(self):
        for url in [
            "https://evil.com/watch/abcdefghijklmnopqrst/show?ep=1",
            "https://miruro.com.evil.test/watch/abcdefghijklmnopqrst/show?ep=1",
            "http://miruro.tv/watch/abcdefghijklmnopqrst/show?ep=1",
        ]:
            self.assertIsNone(parse_miruro_url(url), url)

    def test_rejects_malformed_episodes(self):
        for url in [
            "https://miruro.tv/watch/abcdefghijklmnopqrst/show",
            "https://miruro.tv/watch/abcdefghijklmnopqrst/show?ep=abc",
            "https://miruro.tv/watch/abcdefghijklmnopqrst/show?ep=0",
            "https://miruro.tv/watch/abcdefghijklmnopqrst/show?ep=100001",
        ]:
            self.assertIsNone(parse_miruro_url(url), url)

    def test_sanitizes_metadata(self):
        d = detect(
            self.CASES[0][0],
            page_title="  My\u0000Hero\x1fAcademia  ",
            image_url="https://evil.test/track.png",
            external_links="junk https://anilist.co/anime/12345/foo",
        )
        self.assertNotIn("\x00", d.title)
        self.assertNotIn("\x1f", d.title)
        self.assertEqual(d.image_url, "")
        self.assertEqual(anilist_id_from_html("https://anilist.co/anime/12345"), 12345)


if __name__ == "__main__":
    unittest.main()
