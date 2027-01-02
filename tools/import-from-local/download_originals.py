#!/usr/bin/env python3
"""Syncs every live photo's originals from an instance down to a local directory,
downloading only what isn't there yet. One way, additive: it never overwrites or
deletes a local file, and never changes anything on the server.

A file counts as already there only if its size and contentHash (the HMAC of the
plaintext, crypto-format.md) are the stored original's, wherever it sits under
--dest and whatever it's called. That check reads local files and the API (DynamoDB)
only. An original's S3 object is touched solely to download it, because a GET moves
it back to Intelligent-Tiering's Frequent Access tier (README.md "Archive tiers").
--dry-run never touches one at all.

Usage (from tools/import-from-local/, with its own venv active):

    .venv/bin/python3 download_originals.py --host photos.example.com \\
        --username someone@example.com --dest /path/to/local/photos --dry-run

Same credentials as main.py: ARCHIVIST_PASSWORD / ARCHIVIST_RECOVERY_CODE, or prompts.
"""

from __future__ import annotations

import argparse
import io
import os
import shutil
import sys
import tempfile
import threading
from collections import Counter
from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import dataclass

import cli_auth
import crypto_format as cf
import library_cache
import library_scan
import locate_missing
import media_probe
import thumbnails
from api_client import ApiError, download_media
from importer import EnrollmentError, b64d, enroll
from PIL import Image, ImageOps
from modify_media import ArchivedOriginal, LocalOriginals, _parse_utc, download_original

PRESENT = "present"
MOVED = "present-elsewhere"  # same content under another name or directory
DOWNLOAD = "download"
CONFLICT = "conflict"  # the target path holds different content: left alone
ARCHIVED = "archived"
ERROR = "error"

# Downloads are decrypted and verified in a directory of this name under --dest (same
# filesystem, so the final move is atomic). A killed run can leave one behind; its
# contents must never count as local copies.
WORKDIR_PREFIX = ".archivist-download-"


@dataclass
class Original:
    photo_id: str
    meta: dict
    rendition: dict
    target: str = ""
    kind: str = ERROR
    message: str = ""

    @property
    def path(self) -> str:
        return self.rendition["path"]


def human(n: float) -> str:
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1000:
            return f"{n:.0f} {unit}" if unit == "B" else f"{n:.1f} {unit}"
        n /= 1000
    return f"{n:.1f} TB"


def target_path(dest: str, rel: str) -> str:
    """`rel` (a server path, whatever the uploader sent) under `dest`; ValueError if
    it could land anywhere else."""
    parts = rel.split("/")
    if any(p in ("", ".", "..") or "\0" in p or os.sep in p for p in parts):
        raise ValueError(f"unsafe server path {rel!r}")
    return os.path.join(dest, *parts)


class LocalIndex:
    """LocalOriginals (exact path, then same name), plus a last look at any file of the
    same size, so a photo renamed on either side isn't downloaded again."""

    def __init__(self, dest: str, hash_secret: bytes, progress):
        self.originals = LocalOriginals.build(dest, hash_secret, progress)
        self.by_size: dict[int, list[str]] = {}
        for name, files in self.originals.by_name.items():
            kept = [f for f in files if not self._is_leftover(dest, f[0])]
            self.originals.by_name[name] = kept
            for path, size in kept:
                self.by_size.setdefault(size, []).append(path)

    @staticmethod
    def _is_leftover(dest: str, path: str) -> bool:
        return os.path.relpath(path, dest).split(os.sep)[0].startswith(WORKDIR_PREFIX)

    def find(self, rendition: dict) -> str | None:
        match = self.originals.find(rendition)
        if match.path is not None:
            return match.path
        for path in self.by_size.get(rendition["plainBytes"], []):
            if self.originals._content_hash(path)[0] == rendition["contentHash"]:
                return path
        return None


def classify(o: Original, dest: str, index: LocalIndex) -> Original:
    try:
        o.target = target_path(dest, o.path)
        found = index.find(o.rendition)
        if found is not None:
            same = os.path.exists(o.target) and os.path.samefile(found, o.target)
            o.kind, o.message = (PRESENT, "") if same else (MOVED, f"found: {found}, expected: {o.target}")
        elif os.path.lexists(o.target):
            o.kind, o.message = CONFLICT, "a local file with different content is at this path"
        else:
            o.kind = DOWNLOAD
    except Exception as e:  # noqa: BLE001 -- one bad file must not abort the run
        o.kind, o.message = ERROR, f"{type(e).__name__}: {e}"
    return o


def fetch(o: Original, enrollment, dest: str, download, place_lock, discard=None) -> Original:
    """Download, decrypt, verify, then move into place: `target` only ever appears
    complete and verified. A file already there is a conflict, unless `discard` is given
    to get rid of it, which happens only once its replacement is ready. Never raises."""
    r = o.rendition
    try:
        dek = cf.unwrap_key(enrollment.master_key, b64d(o.meta["encDek"]))
        with tempfile.TemporaryDirectory(prefix=WORKDIR_PREFIX, dir=dest) as workdir:
            # "bin": the temporary name doesn't matter, and `ext` is the server's.
            plain, _ = download_original(download, o.photo_id, dek, r, "bin", workdir, whole=True)
            if cf.content_hash_of_file(enrollment.hash_secret, plain) != r["contentHash"]:
                raise ValueError("decrypted content doesn't match its contentHash; not kept")
            taken = _parse_utc(o.meta.get("takenAt"))
            if taken is not None:
                os.utime(plain, (taken.timestamp(), taken.timestamp()))
            os.makedirs(os.path.dirname(o.target), exist_ok=True)
            # Locked check-then-move: two server paths differing only in case are one
            # file on a default macOS volume, and the second must not replace the first.
            with place_lock:
                if discard is not None:
                    discard(o.target)
                if os.path.lexists(o.target):
                    o.kind, o.message = CONFLICT, "another file appeared at this path during the run"
                    return o
                os.replace(plain, o.target)
        o.kind = DOWNLOAD
    except ArchivedOriginal as e:
        o.kind, o.message = ARCHIVED, f"in an S3 archive tier, needs a restore first ({e})"
    except Exception as e:  # noqa: BLE001
        o.kind, o.message = ERROR, f"{type(e).__name__}: {e}"
        if isinstance(e, ApiError) and e.status in (403, 404) and o.meta.get("status") == "processing":
            o.message = f"not in S3: its upload never finished (HTTP {e.status})"
    return o


# --- Conflict previews --------------------------------------------------------------

PREVIEW_PX = 512


def _fit(im: Image.Image) -> Image.Image:
    im = im.convert("RGB")
    im.thumbnail((PREVIEW_PX, PREVIEW_PX))
    return im


def local_preview(o: Original) -> tuple[Image.Image, str]:
    """(image, caption) for the local file, upright like the server's thumbnails."""
    caption = f"LOCAL  {human(os.path.getsize(o.target))}"
    ext = o.path.rpartition(".")[2].lower()
    if media_probe.is_video(ext):
        ladder = thumbnails.generate_for_video(o.target, None)
        if not ladder:
            raise ValueError("no frame extracted (is ffmpeg installed?)")
        with Image.open(io.BytesIO(ladder[1].bytes_)) as im:
            return _fit(im), caption
    with Image.open(o.target) as im:
        upright = ImageOps.exif_transpose(im)
        return _fit(upright), f"{caption}  {upright.width}x{upright.height}"


def stored_thumbnail(photo_id: str, meta: dict, master_key: bytes, download_thumb) -> Image.Image:
    """The stored photo, from its thumbnail and never its original: the original's S3
    access tier must not be reset just to look at it."""
    sizes = sorted(int(s) for s in meta.get("thumbs") or {})
    if not sizes:
        raise ValueError("it has no thumbnail")
    size = next((s for s in sizes if s >= PREVIEW_PX), sizes[-1])
    entry = meta["thumbs"][str(size)]
    with tempfile.TemporaryDirectory(prefix="archivist-preview-") as workdir:
        path = os.path.join(workdir, "thumb.enc")
        download_thumb(entry["key"], path)
        with open(path, "rb") as f:
            ciphertext = f.read()
    dek = cf.unwrap_key(master_key, b64d(meta["encDek"]))
    plain = cf.whole_object_decrypt(
        dek, b64d(entry["iv"]), cf.aad(photo_id, cf.object_ref_thumbnail(size)), ciphertext)
    with Image.open(io.BytesIO(plain)) as im:
        return _fit(im)


def server_preview(o: Original, master_key: bytes, download_thumb) -> tuple[Image.Image, str]:
    """(image, caption) for the stored photo."""
    r = o.rendition
    caption = f"SERVER  {human(r['plainBytes'])}  {r.get('width', '?')}x{r.get('height', '?')}"
    if r["renditionId"] != o.meta.get("primaryRend"):
        caption += "  (main version shown)"  # thumbnails are made from the primary rendition
    return stored_thumbnail(o.photo_id, o.meta, master_key, download_thumb), caption


def show_conflict(o: Original, viewer, master_key: bytes, download_thumb) -> None:
    """Both sides next to each other. A side that can't be shown is a grey tile, with
    the reason printed."""
    tiles, problems = [], []
    for side, make in (("LOCAL", lambda: local_preview(o)),
                       ("SERVER", lambda: server_preview(o, master_key, download_thumb))):
        try:
            tiles.append(make())
        except Exception as e:  # noqa: BLE001 -- a preview must never fail the sync
            tiles.append((Image.new("RGB", (PREVIEW_PX, PREVIEW_PX), (60, 60, 60)), f"{side}  (no preview)"))
            problems.append(f"  no {side.lower()} preview: {type(e).__name__}: {e}")
    viewer.display(locate_missing.contact_sheet(tiles, 2, PREVIEW_PX), 100)
    for p in problems:
        print(p)


def add_viewer_arg(parser: argparse.ArgumentParser) -> None:
    parser.add_argument(
        "--viewer", choices=("auto", "inline", "open"), default="auto",
        help="how to show images: inline (iTerm2), or open in Preview; auto = inline if the terminal can",
    )


def make_viewer(mode: str):
    # A fixed directory, not deleted on exit: Preview may still have the files open.
    return locate_missing.Viewer(mode, "", os.path.join(tempfile.gettempdir(), "archivist-conflicts"))


def unlock(api, enroll_fn=None, read_recovery=None):
    """The Enrollment, or None with the error already printed."""
    print("Unlocking the library with the account's recovery code...", file=sys.stderr)
    read_recovery = read_recovery or (lambda: cli_auth.read_secret(
        "ARCHIVIST_RECOVERY_CODE", "Recovery code (XXXXX-XXXXX-XXXXX-XXXXX-XXXXXX): "
    ))
    try:
        return (enroll_fn or enroll)(api, read_recovery())
    except EnrollmentError as e:
        print(f"error: {e}", file=sys.stderr)
    except Exception as e:  # noqa: BLE001
        print(f"error unwrapping the master key -- likely a mistyped recovery code: {e}", file=sys.stderr)
    return None


def sync_main(api, args, *, progress=lambda msg: print(msg, file=sys.stderr), enroll_fn=None, download=None,
              read_recovery=None, download_thumb=None, viewer=None) -> int:
    """Everything after sign-in, with the collaborators injectable for tests."""
    enrollment = unlock(api, enroll_fn, read_recovery)
    if enrollment is None:
        return 1

    # Every detail is re-read by default: the listing doesn't show a rendition added to
    # (or replaced on) a photo already in the cache, and a backup must not miss those.
    details, _ = library_cache.get_snapshot(
        api, args.host, args.username, progress,
        refresh_listing=args.cached, refresh_cache=not args.cached, concurrency=args.concurrency,
    )
    originals = sorted(
        (Original(pid, d["meta"], r) for pid, d in details.items() if not d["meta"].get("deletedAt")
         for r in d.get("renditions", []) if not r.get("deletedAt")),
        key=lambda o: o.path,
    )

    progress(f"Indexing local files under {args.dest}...")
    index = LocalIndex(args.dest, enrollment.hash_secret, progress)
    progress(f"Checking {len(originals)} original(s) against {index.originals.files_indexed} local file(s)...")
    with ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        for i, _ in enumerate(pool.map(lambda o: classify(o, args.dest, index), originals), 1):
            if i % 1000 == 0:
                progress(f"  checked {i}/{len(originals)}...")

    todo = [o for o in originals if o.kind == DOWNLOAD]
    found = len(todo)
    if args.limit is not None:
        todo = todo[:args.limit]
    total = sum(o.rendition["bytes"] for o in todo)

    if args.dry_run:
        for o in todo:
            print(f"would download  {o.path}  ({human(o.rendition['plainBytes'])}, taken {o.meta.get('takenAt')})")
    elif todo:
        # Each file briefly exists as ciphertext and plaintext, one per worker.
        spare = args.concurrency * max(o.rendition["bytes"] for o in todo)
        free = shutil.disk_usage(args.dest).free
        if free < total + spare:
            print(f"error: {human(total)} to download but only {human(free)} free under {args.dest}", file=sys.stderr)
            return 1
        print(f"Downloading {len(todo)} original(s), {human(total)}...")
        download = download or (lambda key, dest, rng: download_media(args.host, key, dest, rng))
        lock = threading.Lock()
        pool = ThreadPoolExecutor(max_workers=args.concurrency)
        try:
            futures = [pool.submit(fetch, o, enrollment, args.dest, download, lock) for o in todo]
            for i, future in enumerate(as_completed(futures), 1):
                o = future.result()
                if o.kind == DOWNLOAD:
                    print(f"[{i}/{len(todo)}] {o.path}  ({human(o.rendition['plainBytes'])})")
        except KeyboardInterrupt:
            print("\nInterrupted: finishing the downloads in progress. Re-run to continue.", file=sys.stderr)
            pool.shutdown(cancel_futures=True)
            return 130
        pool.shutdown()

    if args.show_conflicts and viewer is None and any(o.kind == CONFLICT for o in originals):
        viewer = make_viewer(args.viewer)
    download_thumb = download_thumb or (lambda key, dest: download_media(args.host, key, dest, area="thumbs"))
    for o in originals:
        if o.kind in (CONFLICT, ARCHIVED, ERROR):
            print(f"{o.kind.upper()}  {o.path}  [{o.photo_id}]: {o.message}")
        if o.kind == CONFLICT and args.show_conflicts:
            show_conflict(o, viewer, enrollment.master_key, download_thumb)

    c = Counter(o.kind for o in originals)
    done = [o for o in todo if o.kind == DOWNLOAD]
    size = human(sum(o.rendition["bytes"] for o in done))
    print(f"\n{'Dry run -- nothing downloaded' if args.dry_run else 'Done'}:")
    print(f"  {'would download' if args.dry_run else 'downloaded':<26} {len(done)} ({size})")
    if found > len(todo):
        print(f"  {'left for later (--limit)':<26} {found - len(todo)}")
    print(f"  {'already there':<26} {c[PRESENT]}")
    print(f"  {'there under another path':<26} {c[MOVED]}")
    print(f"  {'conflicts (left alone)':<26} {c[CONFLICT]}")
    if c[CONFLICT]:
        print("    (see one, or settle it either way: resolve_conflict.py show | upload | download --photo-id ...)")
    if c[ARCHIVED]:
        print(f"  {'archived':<26} {c[ARCHIVED]}")
    print(f"  {'errors':<26} {c[ERROR]}")
    return 1 if c[ERROR] else 0


def positive_int(value: str) -> int:
    n = int(value)
    if n < 1:
        raise argparse.ArgumentTypeError("must be at least 1")
    return n


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--host", required=True, help="the instance's domain, e.g. photos.example.com")
    parser.add_argument("--username", required=True, help="Cognito username (usually an email address)")
    parser.add_argument("--dest", required=True, help="existing local directory to sync into")
    parser.add_argument("--dry-run", action="store_true", help="list what would be downloaded, download nothing")
    parser.add_argument("--limit", type=positive_int, help="download at most N files this run")
    parser.add_argument(
        "--cached", action="store_true",
        help="trust the local cache for photos it already knows, e.g. right after a --dry-run (only new photos "
        "are looked up; misses renditions added or replaced since)",
    )
    parser.add_argument("--show-conflicts", action="store_true",
                        help="show the local and server images of each conflict side by side")
    add_viewer_arg(parser)
    parser.add_argument("--concurrency", type=positive_int, default=library_scan.DEFAULT_CONCURRENCY)
    return parser


def main() -> int:
    args = build_parser().parse_args()
    # Never created here: a typo or an unmounted drive would mean downloading everything.
    if not os.path.isdir(args.dest):
        print(f"error: --dest {args.dest!r} is not an existing directory", file=sys.stderr)
        return 2
    try:
        session = cli_auth.authenticate(args.host, args.username)
    except cli_auth.AuthFailed as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    return sync_main(session.api, args)


if __name__ == "__main__":
    sys.exit(main())
