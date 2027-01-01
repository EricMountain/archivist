#!/usr/bin/env python3
"""Looks at, or settles, one conflict reported by download_originals.py: a local file
whose content differs from the original stored under the same path.

  show      Both images side by side (the server's from its thumbnail).
  upload    The local file wins: it replaces the stored original, and the thumbnails.
  download  The server wins: its original replaces the local file, which goes to the
            Trash.

upload and download are dry runs unless given --execute.

Usage (from tools/import-from-local/, with its venv active):

    python3 resolve_conflict.py show --host photos.example.com \\
        --username someone@example.com --dest /path/to/local/photos \\
        --photo-id 01K5A2QB3HN7WYP2GKD4RVXM8C

Same credentials as main.py: ARCHIVIST_PASSWORD / ARCHIVIST_RECOVERY_CODE, or prompts.
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
import threading

import cli_auth
import crypto_format as cf
import download_originals as dl
import library_cache
import media_probe
import mp4box
import thumbnails
from api_client import download_media
from importer import b64d
from modify_media import replace_original, upload_thumbs


def move_to_trash(path: str) -> None:
    subprocess.run(["trash", os.path.abspath(path)], check=True, capture_output=True)


def location_problem(path: str, ext: str) -> str | None:
    """Why this file can't be uploaded while stripLocationOnUpload is on, or None."""
    if media_probe.is_video(ext):
        has_gps = mp4box.probe_location(path) is not None
    elif media_probe.is_image(ext):
        has_gps = media_probe.extract_exif(path).has_gps
    else:
        return f"a .{ext} file can't be checked for GPS"
    return "the local file contains GPS coordinates" if has_gps else None


def make_thumbs(path: str, ext: str) -> list:
    if media_probe.is_video(ext):
        return thumbnails.generate_for_video(path, None) or []
    return thumbnails.generate_for_image(path) if media_probe.is_image(ext) else []


def dimensions(path: str, ext: str, rendition: dict) -> tuple[int, int]:
    """As the importer records them; the stored ones for a file it can't read (RAW)."""
    probe = None
    if media_probe.is_video(ext):
        probe = media_probe.probe_video(path)
    elif media_probe.is_image(ext):
        probe = media_probe.extract_exif(path)
    if probe is not None and probe.width and probe.height:
        return probe.width, probe.height
    return rendition["width"], rendition["height"]


def upload(api, args, o: dl.Original, enrollment) -> int:
    ext = o.path.rpartition(".")[2].lower()
    if enrollment.strip_location:
        problem = location_problem(o.target, ext)
        if problem:
            print(f"error: stripLocationOnUpload is on and {problem}. Not uploading it.", file=sys.stderr)
            return 1
    # Everything that can fail on a bad file happens before the server is touched.
    width, height = dimensions(o.target, ext, o.rendition)
    primary = o.rendition["renditionId"] == o.meta.get("primaryRend")
    thumbs = make_thumbs(o.target, ext) if primary else []
    with open(o.target, "rb") as f:
        plain = f.read()
    if not plain:
        print("error: the local file is empty.", file=sys.stderr)
        return 1

    print(f"{'Replacing' if args.execute else 'Would replace'} the SERVER's original "
          f"({dl.human(o.rendition['plainBytes'])}) with {o.target} ({dl.human(len(plain))})"
          + (", and its thumbnails." if thumbs else "."))
    if primary and not thumbs:
        print("note: no thumbnails can be made from this file here, so the old ones stay"
              + (" (is ffmpeg installed?)." if media_probe.is_video(ext) else "."))
    if primary and o.meta.get("preview"):
        print("note: the video's preview clip stays the old one.")
    print("The server's current original can't be recovered afterwards.")
    if not args.execute:
        return 0

    dek = cf.unwrap_key(enrollment.master_key, b64d(o.meta["encDek"]))
    replace_original(api, o.photo_id, dek, enrollment.hash_secret, o.rendition, plain, width, height)
    print("Original replaced.")
    try:
        if thumbs:
            upload_thumbs(api, o.photo_id, dek, thumbs)
            print("Thumbnails replaced.")
    except Exception as e:  # noqa: BLE001
        print(f"error: the original was replaced, but not its thumbnails: {e}\nRedo them with: modify_media.py "
              f"orientation --photo-id {o.photo_id} --source-file {o.target!r} --execute", file=sys.stderr)
        return 1
    finally:
        refresh_cache(api, args, o.photo_id)
    return 0


def refresh_cache(api, args, photo_id: str) -> None:
    """So that a later --cached sync compares with what is stored now. Only an entry
    that exists: adding one to an empty cache would pass for the whole library."""
    cached = (library_cache._load_all(args.host, args.username) or {}).get("live", {})
    if photo_id not in cached:
        return
    try:
        library_cache.merge_updates(args.host, args.username, {photo_id: api.get_photo_detail(photo_id)})
    except Exception as e:  # noqa: BLE001 -- the work itself is done
        print(f"warning: local cache not updated ({e}); run the next sync without --cached", file=sys.stderr)


def download(args, o: dl.Original, enrollment, get, trash) -> int:
    print(f"{'Replacing' if args.execute else 'Would replace'} the LOCAL file {o.target} "
          f"({dl.human(os.path.getsize(o.target))}) with the server's original "
          f"({dl.human(o.rendition['plainBytes'])}). The local file goes to the Trash.")
    if trash is move_to_trash and shutil.which("trash") is None:
        print("error: there is no `trash` command here. Move the local file away yourself, then run "
              "download_originals.py.", file=sys.stderr)
        return 1
    if not args.execute:
        return 0
    dl.fetch(o, enrollment, args.dest, get, threading.Lock(), discard=trash)
    if o.kind != dl.DOWNLOAD:
        print(f"error: {o.message}", file=sys.stderr)
        return 1
    print("Local file replaced.")
    return 0


def resolve_main(api, args, *, progress=lambda msg: print(msg, file=sys.stderr), enroll_fn=None, read_recovery=None,
                 get=None, download_thumb=None, viewer=None, trash=move_to_trash) -> int:
    """Everything after sign-in, with the collaborators injectable for tests."""
    enrollment = dl.unlock(api, enroll_fn, read_recovery)
    if enrollment is None:
        return 1
    detail = api.get_photo_detail(args.photo_id)  # live, never the cache
    if detail is None:
        print(f"error: no photo with photoId {args.photo_id!r}", file=sys.stderr)
        return 1
    if detail["meta"].get("deletedAt"):
        print("error: this photo is in the server's trash", file=sys.stderr)
        return 1

    progress(f"Indexing local files under {args.dest}...")
    index = dl.LocalIndex(args.dest, enrollment.hash_secret, progress)
    originals = [dl.classify(dl.Original(args.photo_id, detail["meta"], r), args.dest, index)
                 for r in detail.get("renditions", []) if not r.get("deletedAt")]
    if args.path:
        originals = [o for o in originals if o.path == args.path]
    conflicts = [o for o in originals if o.kind == dl.CONFLICT]
    if not conflicts:
        print("No conflict for this photo:" if originals else "error: this photo has no such path")
        for o in originals:
            print(f"  {o.path}: {o.kind}" + (f" ({o.message})" if o.message else ""))
        return 1

    if args.command == "show":
        viewer = viewer or dl.make_viewer(args.viewer)
        download_thumb = download_thumb or (lambda key, dest: download_media(args.host, key, dest, area="thumbs"))
        for o in conflicts:
            print(f"CONFLICT  {o.path}  [{o.photo_id}], taken {o.meta.get('takenAt')}")
            dl.show_conflict(o, viewer, enrollment.master_key, download_thumb)
        return 0

    if len(conflicts) > 1:
        print("error: several versions of this photo conflict; pick one with --path:", file=sys.stderr)
        for o in conflicts:
            print(f"  {o.path}", file=sys.stderr)
        return 1
    o = conflicts[0]
    if os.path.islink(o.target) or not os.path.isfile(o.target):
        print(f"error: {o.target} is not a regular file", file=sys.stderr)
        return 1
    try:
        if args.command == "upload":
            rc = upload(api, args, o, enrollment)
        else:
            get = get or (lambda key, dest, rng: download_media(args.host, key, dest, rng))
            rc = download(args, o, enrollment, get, trash)
    except Exception as e:  # noqa: BLE001
        print(f"error: {type(e).__name__}: {e}", file=sys.stderr)
        return 1
    if rc == 0 and not args.execute:
        print("\nDry run only -- nothing changed. Re-run with --execute to apply.")
    return rc


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    for name, text in (("show", "show both images side by side"),
                       ("upload", "replace the server's original with the local file"),
                       ("download", "replace the local file with the server's original")):
        p = sub.add_parser(name, help=text, description=text)
        p.add_argument("--host", required=True)
        p.add_argument("--username", required=True)
        p.add_argument("--dest", required=True, help="the directory download_originals.py syncs into")
        p.add_argument("--photo-id", required=True, help="from the CONFLICT line")
        p.add_argument("--path", help="the server path, when several of the photo's versions conflict")
        if name == "show":
            dl.add_viewer_arg(p)
        else:
            p.add_argument("--execute", action="store_true", help="do it (default: dry run)")
    return parser


def main() -> int:
    args = build_parser().parse_args()
    if not os.path.isdir(args.dest):
        print(f"error: --dest {args.dest!r} is not an existing directory", file=sys.stderr)
        return 2
    try:
        session = cli_auth.authenticate(args.host, args.username)
    except cli_auth.AuthFailed as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    return resolve_main(session.api, args)


if __name__ == "__main__":
    sys.exit(main())
