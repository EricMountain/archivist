#!/usr/bin/env python3
"""Writes notes for photos that have none, by describing each with a vision model that
runs on this Mac (Apple silicon, mlx-vlm). Two steps, run separately:

  generate  Describes the local copies (e.g. download_originals.py's --dest) of the
            photos without a note, into a JSON Lines file to read through and edit.
            Changes nothing on the server. Re-run to continue an interrupted run.
  upload    Encrypts the file's notes and stores them. A dry run unless given --execute.

Neither touches a photo that has a note, or had one that was cleared. The server enforces
that too, so a note written on the phone during an upload is safe.

Images never leave this machine: only the model is downloaded, on first use.

Usage (from tools/import-from-local/, with its venv active, and for `generate` also
`pip install mlx-vlm==0.8.6`):

    caffeinate -i python3 generate_notes.py generate --host photos.example.com \\
        --username someone@example.com --source-dir /path/to/local/photos --limit 20
    python3 generate_notes.py upload --host photos.example.com \\
        --username someone@example.com

Same credentials as main.py: ARCHIVIST_PASSWORD / ARCHIVIST_RECOVERY_CODE, or prompts.
"""

from __future__ import annotations

import argparse
import json
import os
import random
import sys
import time
from collections import Counter

import cli_auth
import crypto_format as cf
import download_originals as dl
import library_cache
import library_scan
import media_probe
from api_client import ApiError
from importer import b64, b64d
from PIL import Image, ImageOps

DEFAULT_MODEL = "mlx-community/Qwen2.5-VL-7B-Instruct-8bit"
DEFAULT_NOTES = os.path.join(os.path.dirname(os.path.abspath(__file__)), "generated-notes.jsonl")

PROMPT = (
    "Describe this image in 1 sentence. "
    "Use UK English spelling only. "
    "Start directly with the main subject or action — never begin with 'The image', 'This photo', or 'A picture of'. "
    "Do not embellish, invent, or extrapolate. "
    "Example style: 'A skier in a red jacket carves down a snow-covered slope under an overcast sky, "
    "pine trees lining the far edge of the trail.'"
)
IMAGE_PX = 768  # longest edge given to the model; more is slower for little gain
MAX_TOKENS = 300  # far more than a sentence: reaching it means the model is rambling
CONFLICT_ATTEMPTS = 6


# --- The notes file -----------------------------------------------------------------


class NotesFileError(Exception):
    pass


def read_notes(path: str) -> dict[str, dict]:
    """photoId -> entry. An emptied "note" stays in: it means "don't upload this one"."""
    entries: dict[str, dict] = {}
    with open(path, encoding="utf-8") as f:
        for number, line in enumerate(f, 1):
            if not line.strip():
                continue
            try:
                entry = json.loads(line)
                if not isinstance(entry["photoId"], str) or not isinstance(entry["note"], str):
                    raise TypeError("photoId and note must be strings")
            except (ValueError, KeyError, TypeError) as e:
                raise NotesFileError(f"{path}, line {number}: {type(e).__name__}: {e}") from None
            entries[entry["photoId"]] = entry
    return entries


def open_for_append(path: str):
    """Owner-only, since notes are encrypted everywhere else. Adds the final newline an
    editor may have dropped."""
    f = os.fdopen(os.open(path, os.O_RDWR | os.O_CREAT | os.O_APPEND, 0o600), "r+b")
    if f.seek(0, os.SEEK_END) > 0:
        f.seek(-1, os.SEEK_END)
        if f.read(1) != b"\n":
            f.write(b"\n")
    return f


# --- generate -----------------------------------------------------------------------


def has_or_had_note(meta: dict) -> bool:
    """noteRev outlives a cleared note: whoever cleared it doesn't want another."""
    return bool(meta.get("noteEnc") or meta.get("noteRev"))


def image_renditions(detail: dict) -> list[dict]:
    """The renditions the model can look at, the photo's main version first."""
    primary = detail["meta"].get("primaryRend")
    usable = [r for r in detail.get("renditions", [])
              if not r.get("deletedAt") and media_probe.is_image(r["path"].rpartition(".")[2])]
    return sorted(usable, key=lambda r: r["renditionId"] != primary)


def load_image(path: str) -> Image.Image:
    with Image.open(path) as im:
        im = ImageOps.exif_transpose(im).convert("RGB")
        im.thumbnail((IMAGE_PX, IMAGE_PX), Image.LANCZOS)
        return im


def load_describer(model_id: str):
    """Image -> the model's text. mlx-vlm is imported only here: `upload` and the tests
    don't need it, and it installs only on Apple silicon."""
    from mlx_vlm import generate, load
    from mlx_vlm.prompt_utils import apply_chat_template

    model, processor = load(model_id)
    prompt = apply_chat_template(processor, model.config, PROMPT, num_images=1, enable_thinking=False)

    def describe(image: Image.Image) -> str:
        out = generate(model, processor, prompt, image=[image], max_tokens=MAX_TOKENS, temperature=0.0, verbose=False)
        if out.finish_reason == "length":
            raise ValueError(f"the model didn't finish within {MAX_TOKENS} tokens")
        return out.text

    return describe


def clean(text: str) -> str:
    note = " ".join(text.split("</think>")[-1].split())
    if not note:
        raise ValueError("the model returned nothing")
    cf.pad_note(note)  # raises if it's too long to be a note
    return note


def generate_main(api, args, *, progress=lambda msg: print(msg, file=sys.stderr), enroll_fn=None,
                  read_recovery=None, load_model=load_describer) -> int:
    """Everything after sign-in, with the collaborators injectable for tests."""
    done = read_notes(args.notes) if os.path.exists(args.notes) else {}
    enrollment = dl.unlock(api, enroll_fn, read_recovery)  # the hash secret identifies local files
    if enrollment is None:
        return 1
    details, _ = library_cache.get_snapshot(
        api, args.host, args.username, progress,
        refresh_listing=args.cached, refresh_cache=not args.cached, concurrency=args.concurrency,
    )

    c = Counter()
    todo = []
    for photo_id, detail in details.items():
        if detail["meta"].get("deletedAt"):
            continue
        if has_or_had_note(detail["meta"]):
            c["noted"] += 1
        elif photo_id in done:
            c["done"] += 1
        elif not (renditions := image_renditions(detail)):
            c["not an image"] += 1
        else:
            todo.append((renditions[0]["path"], photo_id, renditions))
    todo.sort(key=lambda t: t[:2])

    progress(f"Indexing local files under {args.source_dir}...")
    index = dl.LocalIndex(args.source_dir, enrollment.hash_secret, progress)

    describe = None
    spent = 0.0
    try:
        with open_for_append(args.notes) as out:
            for i, (path, photo_id, renditions) in enumerate(todo):
                if c["written"] == args.limit:
                    break
                try:
                    found = next(((r, p) for r in renditions if (p := index.find(r)) is not None), None)
                    if found is None:
                        c["missing"] += 1
                        print(f"NO LOCAL COPY  {path}  [{photo_id}]")
                        continue
                    image = load_image(found[1])
                except Exception as e:  # noqa: BLE001 -- one bad file must not abort the run
                    c["errors"] += 1
                    print(f"ERROR  {path}  [{photo_id}]: {type(e).__name__}: {e}")
                    continue
                if describe is None:
                    progress(f"Loading {args.model}...")
                    describe = load_model(args.model)
                start = time.monotonic()
                try:
                    note = clean(describe(image))
                except ValueError as e:  # anything else (out of memory...) would hit every photo
                    c["errors"] += 1
                    print(f"ERROR  {path}  [{photo_id}]: {e}")
                    continue
                spent += time.monotonic() - start
                entry = {"photoId": photo_id, "path": found[0]["path"], "note": note, "model": args.model}
                out.write((json.dumps(entry, ensure_ascii=False) + "\n").encode("utf-8"))
                out.flush()
                c["written"] += 1
                left = len(todo) - i - 1
                if args.limit is not None:
                    left = min(left, args.limit - c["written"])
                eta = spent / c["written"] * left / 60
                print(f"[{i + 1}/{len(todo)}, ~{eta:.0f} min left] {found[0]['path']}: {note}", flush=True)
    except KeyboardInterrupt:
        print("\nInterrupted. Re-run to continue.", file=sys.stderr)
        return 130

    print(f"\nDone: {args.notes}")
    print(f"  {'notes written':<32} {c['written']}")
    print(f"  {'already in the file':<32} {c['done']}")
    print(f"  {'have (or had) a note':<32} {c['noted']}")
    print(f"  {'no image version (video, RAW)':<32} {c['not an image']}")
    print(f"  {'no local copy':<32} {c['missing']}")
    print(f"  {'errors':<32} {c['errors']}")
    return 1 if c["errors"] else 0


# --- upload -------------------------------------------------------------------------


def put_first_note(api, photo_id: str, enc: str, iv: str, sleep=time.sleep) -> bool:
    """Stores a photo's first note. False if it already has, or had, one: ifRev 0 makes
    the server refuse to replace anything."""
    for attempt in range(1, CONFLICT_ATTEMPTS + 1):
        try:
            if api.put_photo_note(photo_id, enc, iv, if_rev=0) is None:
                raise ValueError("the photo no longer exists")
            return True
        except ApiError as e:
            if e.status != 409:
                raise
            # Another write touched a shared counter: nothing stored, send it again.
            if "TRANSACTION_CONFLICT" not in e.body:
                return False
            if attempt == CONFLICT_ATTEMPTS:
                raise
            sleep(random.uniform(0.5, 1) * 0.2 * 2 ** attempt)
    raise AssertionError("unreachable")


def upload_main(api, args, *, progress=lambda msg: print(msg, file=sys.stderr), enroll_fn=None,
                read_recovery=None, sleep=time.sleep) -> int:
    entries = read_notes(args.notes)
    notes = {pid: e["note"].strip() for pid, e in entries.items() if e["note"].strip()}
    c = Counter(blank=len(entries) - len(notes))
    enrollment = dl.unlock(api, enroll_fn, read_recovery)
    if enrollment is None:
        return 1

    progress(f"Checking {len(notes)} photo(s)...")
    details = library_scan.fetch_details(api, list(notes), progress, args.concurrency)
    todo = []
    for photo_id, note in notes.items():
        meta = details[photo_id]["meta"] if photo_id in details else None
        if meta is None or meta.get("deletedAt"):
            c["gone"] += 1
        elif has_or_had_note(meta):
            c["noted"] += 1
        else:
            todo.append((photo_id, note, meta))
    if args.limit is not None:
        todo = todo[:args.limit]

    try:
        for i, (photo_id, note, meta) in enumerate(todo, 1):
            label = f"{entries[photo_id].get('path', '')}  [{photo_id}]"
            try:
                dek = cf.unwrap_key(enrollment.master_key, b64d(meta["encDek"]))
                enc = cf.encrypt_note(dek, photo_id, note)
                if args.execute and not put_first_note(api, photo_id, b64(enc.ciphertext), b64(enc.iv), sleep):
                    c["noted"] += 1
                    print(f"SKIPPED  {label}: a note was written during this run")
                    continue
                c["uploaded"] += 1
                print(f"[{i}/{len(todo)}] {'' if args.execute else 'would upload  '}{label}: {note}")
            except Exception as e:  # noqa: BLE001 -- one failure must not abort the run
                c["errors"] += 1
                print(f"ERROR  {label}: {type(e).__name__}: {e}")
    except KeyboardInterrupt:
        print("\nInterrupted. Re-run to continue.", file=sys.stderr)
        return 130

    print(f"\n{'Done' if args.execute else 'Dry run -- nothing uploaded (add --execute)'}:")
    print(f"  {'uploaded' if args.execute else 'would upload':<32} {c['uploaded']}")
    print(f"  {'have (or had) a note':<32} {c['noted']}")
    print(f"  {'blank in the file':<32} {c['blank']}")
    print(f"  {'trashed or gone':<32} {c['gone']}")
    print(f"  {'errors':<32} {c['errors']}")
    return 1 if c["errors"] else 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    gen = sub.add_parser("generate", help="describe local photos that have no note, into a file")
    up = sub.add_parser("upload", help="store the file's notes on the instance")
    for p in (gen, up):
        p.add_argument("--host", required=True, help="the instance's domain, e.g. photos.example.com")
        p.add_argument("--username", required=True, help="Cognito username (usually an email address)")
        p.add_argument("--notes", default=DEFAULT_NOTES, help="the notes file (default: %(default)s)")
        p.add_argument("--limit", type=dl.positive_int, help="at most N notes this run")
        p.add_argument("--concurrency", type=dl.positive_int, default=library_scan.DEFAULT_CONCURRENCY,
                       help="parallel API reads (default: %(default)s)")
    gen.add_argument("--source-dir", required=True, help="local directory holding the originals")
    gen.add_argument("--model", default=DEFAULT_MODEL, help="an mlx-vlm model (default: %(default)s)")
    gen.add_argument("--cached", action="store_true",
                     help="trust the local cache for photos it already knows (may describe a photo noted since; "
                     "upload still skips it)")
    up.add_argument("--execute", action="store_true", help="really upload; without it, only list")
    return parser


def main() -> int:
    args = build_parser().parse_args()
    if args.command == "generate":
        if not os.path.isdir(args.source_dir):
            print(f"error: --source-dir {args.source_dir!r} is not an existing directory", file=sys.stderr)
            return 2
        try:
            import mlx_vlm  # noqa: F401 -- fail now, not after scanning the library
        except ImportError as e:
            print(f"error: {e}. Run: pip install mlx-vlm==0.8.6", file=sys.stderr)
            return 2
    try:
        session = cli_auth.authenticate(args.host, args.username)
        return (generate_main if args.command == "generate" else upload_main)(session.api, args)
    except (cli_auth.AuthFailed, NotesFileError, FileNotFoundError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
