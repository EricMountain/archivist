from __future__ import annotations

import contextlib
import io
import os
import sys
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import crypto_format as cf
import library_cache
import modify_media as mm
import resolve_conflict as rc
import test_download_originals as tdo
from test_modify_media import KYOTO_GPS, _Enrolled, _jpeg


class ResolveConflict(unittest.TestCase):
    """Uses DownloadOriginals' fixture by delegation, so its tests aren't inherited."""

    def setUp(self):
        self.f = tdo.DownloadOriginals()
        self.f.setUp()
        self.addCleanup(self.f.doCleanups)
        self.api = self.f.api
        self.trashed, self.posts, self.puts = [], [], []
        self.strip = False
        self.fail_put = False
        self.api.post_rendition_replace = self.replace
        self.api.post_photo_thumbs = lambda pid, t: {"thumbUploads": {s: f"thumb:{pid}:{s}" for s in t}}
        patch = mock.patch.object(mm, "put_bytes", self.put)
        patch.start()
        self.addCleanup(patch.stop)

        self.local = _jpeg(pad=5)
        self.api.add("P1", original=b"server")
        self.rend = self.api.details["P1"]["renditions"][0]
        self.rend.update(mime="image/jpeg", width=10, height=10)
        self.f.write("dir/P1.jpg", self.local)

    def replace(self, photo_id, rid, body):
        self.posts.append(body)
        rend = next(r for r in self.api.details[photo_id]["renditions"] if r["renditionId"] == rid)
        rend.pop("encIv", None)
        rend.update(body)
        return {"uploadUrl": rend["s3Key"]}

    def put(self, url, mime, data):
        if self.fail_put:
            raise TimeoutError("stalled")
        self.puts.append(url)
        self.api.media[url] = data

    def trash(self, path):
        self.trashed.append(path)
        os.remove(path)

    def run_cmd(self, command, *extra, photo_id="P1"):
        args = rc.build_parser().parse_args([
            command, "--host", "photos.example.com", "--username", "someone@example.com", "--dest", self.f.dest,
            "--photo-id", photo_id, *extra])
        enrolled = _Enrolled()
        enrolled.strip_location = self.strip
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            code = rc.resolve_main(
                self.api, args, progress=lambda m: None, enroll_fn=lambda a, c: enrolled, read_recovery=lambda: "x",
                get=self.f.downloads, download_thumb=self.f.download_thumb, viewer=self.f.viewer, trash=self.trash)
        self.out = out.getvalue()
        return code

    def test_show(self):
        self.f.add_thumb("P1", (255, 0, 0))
        self.assertEqual(self.run_cmd("show"), 0)
        self.assertEqual(len(self.f.viewer.shown), 1)
        self.assertEqual(self.f.downloads.calls, [])

    def test_dry_runs_change_nothing(self):
        for command in ("upload", "download"):
            self.assertEqual(self.run_cmd(command), 0)
            self.assertIn("Dry run only", self.out)
        self.assertEqual((self.posts, self.puts, self.trashed, self.f.downloads.calls), ([], [], [], []))
        self.assertEqual(self.f.read("dir/P1.jpg"), self.local)

    def test_upload_then_a_sync_agrees(self):
        self.f.run_sync("--dry-run")  # fills the cache with the old record
        self.assertEqual(self.run_cmd("upload", "--execute"), 0, self.out)
        self.assertEqual(self.puts, ["raw/P1", "thumb:P1:256", "thumb:P1:1024", "thumb:P1:2048"])
        self.assertEqual((self.rend["width"], self.rend["height"]), (32, 24))
        plain = cf.whole_object_decrypt(self.api.deks["P1"], mm.b64d(self.rend["encIv"]),
                                        cf.aad("P1", cf.object_ref_rendition("RP1")), self.api.media["raw/P1"])
        self.assertEqual(plain, self.local)
        self.f.run_sync("--dry-run", "--cached")
        self.assertRegex(self.f.out, r"already there +1\n")

    def test_upload_does_not_create_a_partial_cache(self):
        self.assertEqual(self.run_cmd("upload", "--execute"), 0)
        self.assertIsNone(library_cache._load_all("photos.example.com", "someone@example.com"))

    def test_failed_upload_puts_the_record_back(self):
        before = dict(self.rend)
        self.fail_put = True
        self.assertEqual(self.run_cmd("upload", "--execute"), 1)
        self.assertEqual(self.rend, before)
        self.assertEqual(len(self.posts), 2)

    def test_upload_refuses_gps_when_location_is_stripped(self):
        self.strip = True
        self.f.write("dir/P1.jpg", _jpeg(KYOTO_GPS))
        self.assertEqual(self.run_cmd("upload", "--execute"), 1)
        self.assertIn("GPS", self.out)
        self.assertEqual(self.posts, [])
        self.f.write("dir/P1.jpg", _jpeg())
        self.assertEqual(self.run_cmd("upload", "--execute"), 0)

    def test_download_trashes_the_local_file(self):
        self.assertEqual(self.run_cmd("download", "--execute"), 0)
        self.assertEqual(self.f.read("dir/P1.jpg"), b"server")
        self.assertEqual(self.trashed, [os.path.join(self.f.dest, "dir/P1.jpg")])

    def test_failed_download_leaves_the_local_file(self):
        self.api.media["raw/P1"] = bytes(50)
        self.assertEqual(self.run_cmd("download", "--execute"), 1)
        self.assertEqual(self.trashed, [])
        self.assertEqual(self.f.read("dir/P1.jpg"), self.local)

    def test_no_conflict(self):
        self.f.write("dir/P1.jpg", b"server")
        self.assertEqual(self.run_cmd("upload", "--execute"), 1)
        self.assertIn("No conflict", self.out)

    def test_several_versions_need_a_path(self):
        raw = dict(self.rend, renditionId="RAW", path="dir/P1.dng", s3Key="raw/RAW",
                   contentHash=cf.content_hash(_Enrolled.hash_secret, b"rawraw"))
        self.api.details["P1"]["renditions"].append(raw)
        self.f.write("dir/P1.dng", b"other")
        self.assertEqual(self.run_cmd("upload", "--execute"), 1)
        self.assertIn("pick one with --path", self.out)
        self.assertEqual(self.run_cmd("upload", "--execute", "--path", "dir/P1.dng"), 0)
        self.assertEqual(self.puts, ["raw/RAW"])  # not the primary: thumbnails untouched


if __name__ == "__main__":
    unittest.main()
