from __future__ import annotations

import base64
import contextlib
import io
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import crypto_format as cf
import generate_notes as gn
import library_cache
from api_client import ApiError
from PIL import Image
from test_modify_media import FakeApi, _Enrolled


class NotesApi(FakeApi):
    """FakeApi plus PUT .../note, with the server's ifRev check."""

    def __init__(self):
        super().__init__()
        self.note_puts = []
        self.busy = 0  # answer this many PUTs with TRANSACTION_CONFLICT
        self.before_put = lambda photo_id: None

    def put_photo_note(self, photo_id, enc, iv, if_rev):
        self.note_puts.append(photo_id)
        self.before_put(photo_id)
        if self.busy:
            self.busy -= 1
            raise ApiError(409, '{"error":"busy","code":"TRANSACTION_CONFLICT"}')
        meta = self.details[photo_id]["meta"]
        if meta.get("noteRev", 0) != if_rev:
            raise ApiError(409, '{"error":"note changed"}')
        meta.update(noteEnc=enc, noteIv=iv, noteRev=if_rev + 1)
        return {"noteRev": if_rev + 1}

    def note(self, photo_id):
        meta = self.details[photo_id]["meta"]
        return cf.decrypt_note(self.deks[photo_id], photo_id, base64.b64decode(meta["noteIv"]),
                               base64.b64decode(meta["noteEnc"]))


class GenerateNotes(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.addCleanup(setattr, library_cache, "CACHE_DIR", library_cache.CACHE_DIR)
        library_cache.CACHE_DIR = os.path.join(tmp.name, "cache")
        self.src = os.path.join(tmp.name, "src")
        os.mkdir(self.src)
        self.notes = os.path.join(tmp.name, "notes.jsonl")
        self.api = NotesApi()
        self.seen = []
        self.reply = lambda image: f" A  {image.size[0]}x{image.size[1]}\nscene. "

    def add(self, photo_id, local=True, size=(40, 20), orientation=None, ext="jpg", **kw):
        exif = Image.Exif()
        if orientation:
            exif[274] = orientation
        buf = io.BytesIO()
        Image.new("RGB", size, (len(self.api.details) * 20, 0, 0)).save(buf, "JPEG", exif=exif)
        self.api.add(photo_id, original=buf.getvalue(), ext=ext, **kw)
        if local:
            os.makedirs(os.path.join(self.src, "dir"), exist_ok=True)
            with open(os.path.join(self.src, "dir", f"{photo_id}.{ext}"), "wb") as f:
                f.write(buf.getvalue())

    def describe(self, image):
        self.seen.append(image)
        return self.reply(image)

    def run_cmd(self, command, *extra):
        argv = [command, "--host", "photos.example.com", "--username", "someone@example.com", "--notes", self.notes]
        if command == "generate":
            argv += ["--source-dir", self.src]
        args = gn.build_parser().parse_args([*argv, *extra])
        common = dict(progress=lambda m: None, enroll_fn=lambda api, code: _Enrolled(), read_recovery=lambda: "unused")
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(io.StringIO()):
            if command == "generate":
                rc = gn.generate_main(self.api, args, load_model=lambda model: self.describe, **common)
            else:
                rc = gn.upload_main(self.api, args, sleep=lambda s: None, **common)
        self.out = out.getvalue()
        return rc

    def write_notes(self, **notes):
        with open(self.notes, "w", encoding="utf-8") as f:
            f.writelines(json.dumps({"photoId": k, "note": v}) + "\n" for k, v in notes.items())

    def set_note(self, photo_id, rev=1, cleared=False):
        meta = self.api.details[photo_id]["meta"]
        meta["noteRev"] = rev
        if not cleared:
            enc = cf.encrypt_note(self.api.deks[photo_id], photo_id, "mine")
            meta["noteEnc"] = base64.b64encode(enc.ciphertext).decode()
            meta["noteIv"] = base64.b64encode(enc.iv).decode()

    def test_describes_only_photos_that_never_had_a_note(self):
        for pid in ("P1", "P2", "P3"):
            self.add(pid)
        self.set_note("P2")
        self.set_note("P3", rev=2, cleared=True)
        self.add("P4", local=False)
        self.add("P5", ext="mp4")
        self.assertEqual(self.run_cmd("generate"), 0)
        entries = gn.read_notes(self.notes)
        self.assertEqual(list(entries), ["P1"])
        self.assertEqual(entries["P1"]["note"], "A 40x20 scene.")
        self.assertEqual(entries["P1"]["path"], "dir/P1.jpg")
        self.assertIn("NO LOCAL COPY  dir/P4.jpg", self.out)
        self.assertEqual(self.api.note_puts, [])
        self.assertEqual(os.stat(self.notes).st_mode & 0o777, 0o600)

    def test_image_is_upright_and_shrunk(self):
        self.add("P1", size=(2000, 1000), orientation=6)
        self.run_cmd("generate")
        self.assertEqual(self.seen[0].size, (384, 768))

    def test_rerun_continues_and_respects_rejected_notes(self):
        for pid in ("P1", "P2", "P3"):
            self.add(pid)
        self.write_notes(P1="")
        with open(self.notes, "rb+") as f:  # an editor dropped the final newline
            f.truncate(os.path.getsize(self.notes) - 1)
        self.run_cmd("generate", "--limit", "1")
        self.assertEqual(list(gn.read_notes(self.notes)), ["P1", "P2"])
        self.run_cmd("generate")
        self.assertEqual(list(gn.read_notes(self.notes)), ["P1", "P2", "P3"])
        self.assertEqual(len(self.seen), 2)

    def test_a_bad_answer_is_reported_not_saved(self):
        self.add("P1")
        self.reply = lambda image: "  "
        self.assertEqual(self.run_cmd("generate"), 1)
        self.assertEqual(gn.read_notes(self.notes), {})

    def test_broken_file_names_the_line(self):
        with open(self.notes, "w") as f:
            f.write('{"photoId": "P1", "note": "x"}\n{"photoId"\n')
        with self.assertRaisesRegex(gn.NotesFileError, "line 2"):
            gn.read_notes(self.notes)

    def test_upload_is_a_dry_run_by_default(self):
        self.add("P1")
        self.write_notes(P1="Été.")
        self.assertEqual(self.run_cmd("upload"), 0)
        self.assertEqual(self.api.note_puts, [])
        self.assertIn("would upload", self.out)

    def test_upload_stores_readable_notes_and_skips_the_rest(self):
        for pid in ("P1", "P2", "P3", "P4"):
            self.add(pid)
        self.add("P5", trashed=True)
        self.set_note("P2")
        self.set_note("P3", rev=2, cleared=True)
        self.api.busy = 2
        self.write_notes(P1="Été.", P2="no", P3="no", P4=" ", P5="no", P6="no")
        self.assertEqual(self.run_cmd("upload", "--execute"), 0)
        self.assertEqual(self.api.note_puts, ["P1"] * 3)  # two retries
        self.assertEqual(self.api.note("P1"), "Été.")
        self.assertEqual(self.api.note("P2"), "mine")

    def test_a_note_written_during_the_upload_wins(self):
        self.add("P1")
        self.write_notes(P1="generated")
        self.api.before_put = self.set_note
        self.assertEqual(self.run_cmd("upload", "--execute"), 0)
        self.assertEqual(self.api.note("P1"), "mine")
        self.assertIn("SKIPPED", self.out)


if __name__ == "__main__":
    unittest.main()
