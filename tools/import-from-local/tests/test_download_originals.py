from __future__ import annotations

import contextlib
import io
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import crypto_format as cf
import download_originals as dl
import library_cache
from PIL import Image
from test_modify_media import FakeApi, FakeDownloads, _Enrolled, _jpeg


class FakeViewer:
    def __init__(self):
        self.shown = []

    def display(self, data, columns):
        self.shown.append(Image.open(io.BytesIO(data)))


class DownloadOriginals(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.addCleanup(setattr, library_cache, "CACHE_DIR", library_cache.CACHE_DIR)
        library_cache.CACHE_DIR = os.path.join(tmp.name, "cache")
        self.dest = os.path.join(tmp.name, "dest")
        os.mkdir(self.dest)
        self.api = FakeApi()
        self.downloads = FakeDownloads(self.api)
        self.viewer = FakeViewer()
        self.thumb_calls = []

    def download_thumb(self, key, dest):
        self.thumb_calls.append(key)
        with open(dest, "wb") as f:
            f.write(self.api.media[key])

    def add_thumb(self, photo_id, colour, size=1024):
        buf = io.BytesIO()
        Image.new("RGB", (size, size // 2), colour).save(buf, "WEBP")
        enc = cf.encrypt_object(self.api.deks[photo_id], cf.aad(photo_id, cf.object_ref_thumbnail(size)),
                                buf.getvalue(), 0)
        key = f"th/{photo_id}/{size}"
        self.api.media[key] = enc.ciphertext
        self.api.details[photo_id]["meta"].setdefault("thumbs", {})[str(size)] = {"key": key, "iv": dl_b64(enc.iv)}

    def run_sync(self, *extra):
        args = dl.build_parser().parse_args(
            ["--host", "photos.example.com", "--username", "someone@example.com", "--dest", self.dest, *extra])
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(io.StringIO()):
            rc = dl.sync_main(self.api, args, progress=lambda m: None, enroll_fn=lambda api, code: _Enrolled(),
                              download=self.downloads, read_recovery=lambda: "unused",
                              download_thumb=self.download_thumb, viewer=self.viewer)
        self.out = out.getvalue()
        return rc

    def write(self, rel, data):
        path = os.path.join(self.dest, rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "wb") as f:
            f.write(data)

    def read(self, rel):
        with open(os.path.join(self.dest, rel), "rb") as f:
            return f.read()

    def files(self):
        return sorted(os.path.relpath(os.path.join(d, n), self.dest)
                      for d, _, names in os.walk(self.dest) for n in names)

    def test_dry_run_downloads_and_writes_nothing(self):
        self.api.add("P1", original=b"one")
        self.assertEqual(self.run_sync("--dry-run"), 0)
        self.assertEqual(self.downloads.calls, [])
        self.assertEqual(os.listdir(self.dest), [])
        self.assertIn("would download  dir/P1.jpg", self.out)

    def test_downloads_once_with_the_taken_time_then_never_again(self):
        self.api.add("P1", original=b"one", taken_at="2025-02-17T06:16:41.000Z")
        self.assertEqual(self.run_sync(), 0)
        self.assertEqual(self.read("dir/P1.jpg"), b"one")
        self.assertEqual(os.path.getmtime(os.path.join(self.dest, "dir/P1.jpg")), 1739773001)
        self.assertEqual(os.listdir(self.dest), ["dir"])  # no work directory left
        self.assertEqual(self.run_sync(), 0)
        self.assertEqual(len(self.downloads.calls), 1)

    def test_a_large_chunked_jpeg_is_fetched_whole(self):
        data = os.urandom(cf.SEGMENT * 2 + 123)
        self.api.add("P1", original=data, chunked=True)
        self.assertEqual(self.run_sync(), 0)
        self.assertEqual(self.downloads.calls, [("raw/P1", None)])
        self.assertEqual(self.read("dir/P1.jpg"), data)

    def test_same_content_under_another_name_is_not_downloaded(self):
        self.api.add("P1", original=b"one")
        self.write("elsewhere/renamed.jpg", b"one")
        self.assertEqual(self.run_sync(), 0)
        self.assertEqual(self.downloads.calls, [])
        self.assertEqual(self.files(), ["elsewhere/renamed.jpg"])

    def test_different_content_at_the_path_is_left_alone(self):
        self.api.add("P1", original=b"one")
        self.write("dir/P1.jpg", b"two")
        self.assertEqual(self.run_sync(), 0)
        self.assertEqual(self.downloads.calls, [])
        self.assertEqual(self.read("dir/P1.jpg"), b"two")
        self.assertIn("CONFLICT  dir/P1.jpg", self.out)
        self.assertEqual(self.viewer.shown, [])  # only with --show-conflicts

    def test_conflict_shows_both_sides_without_reading_the_original(self):
        self.api.add("P1", original=b"one")
        self.add_thumb("P1", (255, 0, 0), 256)
        self.add_thumb("P1", (255, 0, 0), 1024)
        self.write("dir/P1.jpg", _jpeg())  # (10, 120, 200)
        self.assertEqual(self.run_sync("--dry-run", "--show-conflicts"), 0)
        self.assertEqual(self.downloads.calls, [])
        self.assertEqual(self.thumb_calls, ["th/P1/1024"])
        (sheet,) = self.viewer.shown
        self.assertEqual(sheet.width, 1024)
        local, server = sheet.getpixel((256, 256)), sheet.getpixel((768, 256))
        self.assertGreater(local[2], 150)
        self.assertGreater(server[0], 200)
        self.assertLess(server[2], 50)
        self.assertNotIn("no local preview", self.out)
        self.assertNotIn("no server preview", self.out)

    def test_a_side_that_cannot_be_shown_is_said_and_harmless(self):
        self.api.add("P1", original=b"one")
        self.write("dir/P1.jpg", b"not an image")
        self.assertEqual(self.run_sync("--show-conflicts"), 0)
        self.assertEqual(len(self.viewer.shown), 1)
        self.assertIn("no local preview", self.out)
        self.assertIn("no server preview: ValueError: it has no thumbnail", self.out)

    def test_same_name_different_photo_elsewhere_still_downloads(self):
        self.api.add("P1", original=b"one")
        self.write("other/P1.jpg", b"two")
        self.run_sync()
        self.assertEqual(self.read("dir/P1.jpg"), b"one")

    def test_leftover_of_a_killed_run_is_not_a_local_copy(self):
        self.api.add("P1", original=b"one", path="original.bin")
        self.write(dl.WORKDIR_PREFIX + "x/original.bin", b"one")
        self.run_sync()
        self.assertEqual(self.read("original.bin"), b"one")

    def test_corrupt_or_unsafe_or_archived_does_not_stop_the_rest(self):
        self.api.add("P1", original=b"one")
        self.api.media["raw/P1"] = bytes(len(self.api.media["raw/P1"]))
        self.api.add("P2", original=b"two", path="../escape.jpg")
        self.api.add("P3", original=b"three")
        self.downloads.archived.add("raw/P3")
        self.api.add("P4", original=b"four")
        self.assertEqual(self.run_sync(), 1)
        self.assertEqual(self.files(), ["dir/P4.jpg"])
        self.assertFalse(os.path.exists(os.path.join(self.dest, "../escape.jpg")))
        self.assertIn("ARCHIVED  dir/P3.jpg", self.out)

    def test_content_hash_mismatch_is_not_kept(self):
        self.api.add("P1", original=b"one")
        self.api.details["P1"]["renditions"][0]["contentHash"] = cf.content_hash(_Enrolled.hash_secret, b"new")
        self.assertEqual(self.run_sync(), 1)
        self.assertEqual(self.files(), [])

    def test_trashed_photos_and_renditions_are_skipped(self):
        self.api.add("P1", original=b"one", trashed=True)
        self.api.add("P2", original=b"two")
        self.api.details["P2"]["renditions"][0]["deletedAt"] = "2026-01-01T00:00:00.000Z"
        self.assertEqual(self.run_sync(), 0)
        self.assertEqual(self.downloads.calls, [])

    def test_a_rendition_added_since_the_cache_was_built_is_found(self):
        self.api.add("P1", original=b"one")
        self.run_sync()
        self.api.add("P2", original=b"raw", ext="dng")
        added = self.api.details.pop("P2")["renditions"][0]
        dek = self.api.deks["P1"]
        enc = cf.encrypt_object(dek, cf.aad("P1", cf.object_ref_rendition("RP2")), b"raw", 0)
        added["encIv"] = dl_b64(enc.iv)
        self.api.media["raw/P2"] = enc.ciphertext
        self.api.details["P1"]["renditions"].append(added)
        self.run_sync("--cached")
        self.assertEqual(self.files(), ["dir/P1.jpg"])
        self.assertEqual(self.run_sync(), 0)
        self.assertEqual(self.files(), ["dir/P1.jpg", "dir/P2.dng"])

    def test_limit(self):
        self.api.add("P1", original=b"one")
        self.api.add("P2", original=b"two")
        self.assertEqual(self.run_sync("--limit", "1"), 0)
        self.assertEqual(self.files(), ["dir/P1.jpg"])
        self.assertIn("left for later (--limit)   1", self.out)


def dl_b64(b):
    import base64
    return base64.b64encode(b).decode("ascii")


if __name__ == "__main__":
    unittest.main()
