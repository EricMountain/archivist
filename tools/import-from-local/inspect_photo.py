#!/usr/bin/env python3
"""Prints everything the API can tell you about every asset matching a given
filename -- meant for eyeballing a `dedupe_by_filename.py` report before
trusting it, or checking what actually landed after `--execute`: full `#META`
(dimensions, timestamps, status, grouping) and every `R#` rendition (role,
path, size, content hash) for each match, human-readable.

**Live assets only by default** -- "did this actually get trashed?" is exactly
the question a dedupe report gets asked right after `--execute`, and
design.md's `deletedAt`/`deletedBy` on `#META` already answer it directly once
an asset's detail is in hand, so trash inclusion was made default-on for a
while once both sections were cached the same way (library_cache.py). Reverted
back to opt-in: a `GET /trash` listing walk -- needed to build or refresh the
trashed section's cache, unlike the live section which the timeline's own
paging keeps cheap -- has been observed timing out server-side at real trash
sizes even with the bounded-concurrency fix in `getTrash` (STATUS.md 1.12),
surfacing as a bare `HTTP 500` here. Pass `--include-trashed` to search trashed
assets too; a warning is printed whenever it's left off, so an absent trashed
match is never silently mistaken for "not trashed".

Doesn't touch DynamoDB directly -- same as dedupe_by_filename.py, this walks
the ordinary `GET /photos`/`GET /photos/{photoId}`/`GET /trash` routes
docs/design/api.md documents, with the same Cognito sign-in and no master key
or recovery code (nothing here is encrypted).

**`--thumbnail` is the exception**: it also shows each match's picture, inline in
the terminal where that's supported (iTerm2, including under tmux with
`allow-passthrough on`), else in Preview. Thumbnails are end-to-end encrypted, so
it needs the recovery code: ARCHIVIST_RECOVERY_CODE, or a prompt.

**`--photo-id`/`--path` resolve directly** -- `GET /photos/{photoId}` or
`GET /photos/by-path` (one DynamoDB read either way, live or trashed) -- instead of
loading or paging through the library at all. Use `--photo-id` when you already have
one (straight from a `dedupe_by_filename.py` report, which prints it for every
candidate), `--path` when you have the exact server path but not the id (this tool's
own `stem` output). `--filename`/`--contains` are for when you have neither, and pay
for a full cached-library search instead.

Usage:
    .venv/bin/python3 inspect_photo.py --host photos.example.com \\
        --username someone@example.com --filename IMG_1234.jpg

    .venv/bin/python3 inspect_photo.py --host photos.example.com \\
        --username someone@example.com --path -1739773001/IMG_1234.jpg

    .venv/bin/python3 inspect_photo.py --host photos.example.com \\
        --username someone@example.com --photo-id 01K5A2QB3HN7WYP2GKD4RVXM8C --thumbnail
"""

from __future__ import annotations

import argparse
import io
import posixpath
import sys

import cli_auth
import download_originals as dl
import library_cache
import library_scan
from api_client import download_media

THUMBNAIL_COLUMNS = 60


def matches(filename: str, candidate: str, contains: bool) -> bool:
    if contains:
        return filename.lower() in candidate.lower()
    return filename == candidate


def find_matches(
    details: dict[str, dict], filename: str, contains: bool
) -> list[tuple[str, dict, list[dict]]]:
    """(photoId, detail, matching renditions) for every asset with at least one
    rendition whose path's basename matches -- not just the primary, so a photo
    is still found by its RAW sibling's own filename, say."""
    out = []
    for photo_id, detail in details.items():
        hits = [r for r in detail["renditions"] if matches(filename, posixpath.basename(r["path"]), contains)]
        if hits:
            out.append((photo_id, detail, hits))
    return out


def status_tag(meta: dict) -> str:
    """Read directly off `deletedAt` (design.md "Trash and deletion"), not off
    which cache section a photoId happened to be discovered through -- the two
    can disagree the instant something's trashed or restored elsewhere, and
    this is the one that's actually true."""
    return "TRASHED" if meta.get("deletedAt") else "live"


def format_thumbs(thumbs: dict | None) -> str:
    """The still ladder's sizes and ciphertext bytes, or `none` -- an asset with no
    thumbnails at all shows a grey square in the app (see "Repair thumbnails")."""
    if not thumbs:
        return "none"
    return ", ".join(f"{size}px={t.get('bytes'):,}B" for size, t in sorted(thumbs.items(), key=lambda kv: int(kv[0])))


def format_preview(preview: dict | None) -> str:
    """The video preview clip's descriptor (design.md, "Video preview clip"), or `none`.
    Absent for every still, and for any video whose preview was never generated or never
    made it to the server -- the app then shows only the still thumbnail. The key's
    shape tells you what happened: `th/<owner>/<photo>/preview` is the plain
    upload-time key, `th/<owner>/<photo>/<generation>/preview` is a repair's."""
    if not preview:
        return "none"
    return f"{preview.get('bytes'):,}B  key={preview.get('key')}"


def format_meta(meta: dict) -> str:
    lines = [
        f"  photoId       {meta.get('photoId')}",
        f"  status        {meta.get('status')}",
        f"  stem          {meta.get('stem')}",
        f"  takenAt       {meta.get('takenAt')}  (src={meta.get('takenAtSrc')})",
        f"  tzOffsetMin   {meta.get('tzOffsetMin')}  (src={meta.get('tzSrc')})",
        f"  dimensions    {meta.get('width')}x{meta.get('height')}",
        f"  mime          {meta.get('mime')}",
        f"  primaryRend   {meta.get('primaryRend')}",
        f"  renditions    {meta.get('renditions')}",
        f"  groupSrc      {meta.get('groupSrc')}",
    ]
    lines.append(f"  uploadedAt    {meta.get('uploadedAt')}")
    lines.append(f"  encKeyId      {meta.get('encKeyId')}")
    lines.append(f"  exif          {'encrypted (not decryptable here)' if meta.get('exifEnc') else 'none'}")
    lines.append(f"  thumbs        {format_thumbs(meta.get('thumbs'))}")
    lines.append(f"  preview       {format_preview(meta.get('preview'))}")
    if meta.get("deviceKey"):
        lines.append(f"  deviceKey     {meta['deviceKey']}")
    if meta.get("deletedAt"):
        lines.append(f"  deletedAt     {meta['deletedAt']}")
        lines.append(f"  deletedBy     {meta.get('deletedBy')}")
    return "\n".join(lines)


def format_rendition(r: dict, is_match: bool) -> str:
    marker = "→" if is_match else " "
    return (
        f"  {marker} {r.get('renditionId')}  role={r.get('role')}  "
        f"path={r.get('path')!r}\n"
        f"      {r.get('width')}x{r.get('height')}  "
        f"plainBytes={r.get('plainBytes'):,}  bytes={r.get('bytes'):,}  "
        f"encChunkSize={r.get('encChunkSize')}\n"
        f"      contentHash={r.get('contentHash')}\n"
        f"      addedAt={r.get('addedAt')}"
    )


def format_facets(facets: list[dict]) -> str:
    """One facet per line, sorted by type then value, in the same shape as the Android
    app's Details dialog. `confidence`/`labelSrc` are LABEL-only."""
    lines = ["  facets:"]
    if not facets:
        lines.append("    (none)")
    for f in sorted(facets, key=lambda f: (f.get("facetType", ""), f.get("facetValue", ""))):
        extra = []
        if f.get("confidence") is not None:
            extra.append(f"confidence={f['confidence']:.2f}")
        if f.get("labelSrc"):
            extra.append(f"src={f['labelSrc']}")
        suffix = f"  ({'  '.join(extra)})" if extra else ""
        lines.append(f"    {f.get('facetType', ''):<9} {f.get('facetValue')}{suffix}")
    return "\n".join(lines)


def print_asset(photo_id: str, detail: dict, matched_rendition_ids: set[str]) -> None:
    meta = detail["meta"]
    print(f"\n=== {photo_id}  [{status_tag(meta)}] ===")
    print(format_meta(meta))
    print("  renditions:")
    for r in detail["renditions"]:
        print(format_rendition(r, r["renditionId"] in matched_rendition_ids))
    print(format_facets(detail.get("facets", [])))


def show_thumbnail(photo_id: str, meta: dict, master_key: bytes, download_thumb, viewer) -> None:
    """A thumbnail that can't be shown is a printed reason, never a failed inspection."""
    try:
        buf = io.BytesIO()
        dl.stored_thumbnail(photo_id, meta, master_key, download_thumb).save(buf, "JPEG", quality=85)
        viewer.display(buf.getvalue(), THUMBNAIL_COLUMNS)
    except Exception as e:  # noqa: BLE001
        print(f"  (no thumbnail shown: {type(e).__name__}: {e})")


def refresh_matches(
    api,
    matched_ids: set[str],
    host: str,
    username: str,
    use_cache: bool,
    progress,
    concurrency: int = library_scan.DEFAULT_CONCURRENCY,
) -> tuple[dict[str, dict], int]:
    """Re-fetches live detail for exactly `matched_ids` (a handful, not the
    library) and, if `use_cache`, patches just those entries into the on-disk
    cache -- `--refresh-match`'s whole point: bypass staleness for this one
    query without a full listing walk or full re-fetch.

    `GET /photos/{photoId}` answers identically regardless of live/trashed
    status (`getAssetPartition` server-side has no such filter), so a refresh
    also catches a status change since the cache was built -- the fresh detail
    is written into whichever of the two cache sections it now actually
    belongs to, and removed from the other one if it had been cached there
    under a now-stale status. Returns (fresh_details, removed_count);
    `removed_count` counts a matched id no longer reachable at all (purged),
    which is dropped from both sections rather than left stale in either."""
    fetched = library_scan.fetch_details(api, list(matched_ids), progress, concurrency)
    removed = matched_ids - set(fetched.keys())
    if use_cache:
        live_updates: dict[str, dict | None] = {}
        trashed_updates: dict[str, dict | None] = {}
        for pid in matched_ids:
            detail = fetched.get(pid)
            if detail is None:
                live_updates[pid] = None
                trashed_updates[pid] = None
            elif detail["meta"].get("deletedAt"):
                live_updates[pid] = None
                trashed_updates[pid] = detail
            else:
                live_updates[pid] = detail
                trashed_updates[pid] = None
        library_cache.merge_updates(host, username, live_updates, section="live")
        library_cache.merge_updates(host, username, trashed_updates, section="trashed")
    return fetched, len(removed)


def _load_section(api, host, username, section, progress, *, use_cache, refresh_listing, refresh_cache, concurrency):
    details, stats = library_cache.get_snapshot(
        api, host, username, progress,
        section=section, use_cache=use_cache, refresh_listing=refresh_listing,
        refresh_cache=refresh_cache, concurrency=concurrency,
    )
    if stats.listing_checked_live:
        progress(
            f"  {section}: {stats.from_cache} from cache, {stats.fetched_fresh} fetched fresh, "
            f"{stats.dropped_stale} no longer {section}."
        )
    else:
        progress(f"  {section}: {stats.from_cache} from cache (not checked live -- pass --refresh-listing to).")
    return details


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--host", required=True)
    parser.add_argument("--username", required=True)
    target = parser.add_mutually_exclusive_group(required=True)
    target.add_argument("--filename", help="exact basename to match, e.g. IMG_1234.jpg")
    target.add_argument(
        "--path",
        help="exact full path as the server stores it, e.g. -1739773001/IMG_1234.jpg -- the same "
        "string this tool's own 'stem' field is built from. Resolves it directly via "
        "GET /photos/by-path (one DynamoDB read, live or trashed) instead of loading or paging "
        "through the library at all -- use this over --filename whenever you already have the "
        "exact path (e.g. from a dedupe_by_filename.py report). --contains/--include-trashed/"
        "--refresh-* don't apply here: there's no listing to filter or cache to refresh.",
    )
    target.add_argument(
        "--photo-id",
        help="a ULID already in hand -- straight to GET /photos/{photoId}, no pointer read, no "
        "listing, no cache. The natural choice right after dedupe_by_filename.py's own report, "
        "which prints each candidate's photo_id directly. --contains/--include-trashed/--refresh-* "
        "don't apply here either.",
    )
    parser.add_argument(
        "--contains",
        action="store_true",
        help="with --filename: substring match (case-insensitive) instead of an exact basename match",
    )
    parser.add_argument(
        "--include-trashed",
        action="store_true",
        help="also search trashed assets -- off by default because building or refreshing the "
        "trashed section's cache means a GET /trash listing walk, which has been observed timing "
        "out server-side at real trash sizes (HTTP 500). A warning is printed whenever this is "
        "left off.",
    )
    parser.add_argument("--concurrency", type=int, default=library_scan.DEFAULT_CONCURRENCY)
    parser.add_argument(
        "--no-cache", action="store_true", help="always fetch fresh, ignoring and not writing any local cache"
    )
    parser.add_argument(
        "--refresh-listing",
        action="store_true",
        help="check live for photos added/trashed/restored since the cache was built (cheap -- tens "
        "of calls, not thousands) and fetch detail for any new ones; default is to use the cache "
        "exactly as it is, with no live calls at all",
    )
    parser.add_argument(
        "--refresh-cache",
        action="store_true",
        help="re-fetch every photo's detail even if cached (a rename elsewhere wouldn't otherwise "
        "be picked up -- see library_cache.py); implies --refresh-listing",
    )
    parser.add_argument(
        "--refresh-match",
        action="store_true",
        help="after finding matches (from the cache, by default), re-fetch live detail for "
        "exactly those photos and patch the cache with the result -- bypasses staleness for "
        "this one query without a full listing walk or full re-fetch. Won't find a photo the "
        "cache has nothing matching at all (e.g. renamed away from this filename); "
        "--refresh-listing/--refresh-cache are for that",
    )
    parser.add_argument(
        "--thumbnail",
        action="store_true",
        help="also show each matching photo's thumbnail; needs the recovery code to decrypt it "
        "(ARCHIVIST_RECOVERY_CODE, or a prompt)",
    )
    dl.add_viewer_arg(parser)
    args = parser.parse_args()

    def progress(msg: str) -> None:
        print(msg, file=sys.stderr)

    try:
        api = cli_auth.authenticate(args.host, args.username, progress).api
    except cli_auth.AuthFailed as e:
        print(f"error: {e}", file=sys.stderr)
        return 1

    show_asset = print_asset
    if args.thumbnail:
        enrollment = dl.unlock(api)
        if enrollment is None:
            return 1
        # Piped output must not get an image escape sequence in the middle of it.
        mode = "open" if args.viewer == "auto" and not sys.stdout.isatty() else args.viewer
        viewer = dl.make_viewer(mode)

        def show_asset(photo_id: str, detail: dict, matched_rendition_ids: set[str]) -> None:
            print_asset(photo_id, detail, matched_rendition_ids)
            show_thumbnail(photo_id, detail["meta"], enrollment.master_key,
                           lambda key, dest: download_media(args.host, key, dest, area="thumbs"), viewer)

    if args.photo_id:
        progress(f"Fetching {args.photo_id} directly (GET /photos/{{photoId}} -- one read, no listing)...")
        detail = api.get_photo_detail(args.photo_id)
        if detail is None:
            print(f"\nNo asset with photoId {args.photo_id!r} (wrong id, or purged already).")
            return 0
        print(f"\nAsset {args.photo_id}:")
        show_asset(args.photo_id, detail, set())
        return 0

    if args.path:
        progress(f"Resolving {args.path!r} directly (GET /photos/by-path -- one read, no listing)...")
        ptr = api.get_photo_by_path(args.path)
        if ptr is None:
            print(f"\nNo asset filed under path {args.path!r} (never uploaded, wrong path, or purged already).")
            return 0
        detail = api.get_photo_detail(ptr["photoId"])
        if detail is None:
            print(
                f"\n{args.path!r} resolves to {ptr['photoId']} but that asset is gone -- purged since "
                "the PATH pointer was written (pointers aren't cleaned up until overwritten)."
            )
            return 0
        print(f"\n1 asset matching path {args.path!r}:")
        show_asset(ptr["photoId"], detail, {ptr["renditionId"]})
        return 0

    progress("Loading the library (cache by default -- see --refresh-listing/--refresh-cache)...")
    common = dict(use_cache=not args.no_cache, refresh_listing=args.refresh_listing,
                  refresh_cache=args.refresh_cache, concurrency=args.concurrency)
    all_details = _load_section(api, args.host, args.username, "live", progress, **common)
    if args.include_trashed:
        try:
            all_details.update(_load_section(api, args.host, args.username, "trashed", progress, **common))
        except Exception as e:  # noqa: BLE001 -- trash inclusion is opt-in, not a requirement: a
            # live server error (the GET /trash timeout this default exists because of, a network
            # blip api_client.py's own retries didn't absorb, or anything else here must not take
            # down a search that live results alone can still usefully answer. Reported plainly
            # rather than silently swallowed either way.
            print(f"warning: couldn't load trashed assets ({e}) -- showing live results only", file=sys.stderr)
    else:
        print(
            "warning: skipping trashed assets (off by default -- the trash listing can time out "
            "at real trash sizes). Pass --include-trashed to search them too.",
            file=sys.stderr,
        )

    matches_found = find_matches(all_details, args.filename, args.contains)

    if not matches_found:
        scope = "live or trashed assets" if args.include_trashed else "live assets"
        print(f"\nNo asset found among {scope} with a rendition matching {args.filename!r}.")
        if not args.include_trashed:
            print("(trashed assets were skipped by default -- pass --include-trashed to also search them.)")
        return 0

    if args.refresh_match and not args.no_cache:
        matched_ids = {pid for pid, _, _ in matches_found}
        progress(f"Bypassing the cache for {len(matched_ids)} matched photo(s)...")
        fresh, removed_count = refresh_matches(
            api, matched_ids, args.host, args.username, True, progress, args.concurrency
        )
        for pid in matched_ids:
            if pid in fresh:
                all_details[pid] = fresh[pid]
            else:
                all_details.pop(pid, None)
        if removed_count:
            progress(f"  {removed_count} matched photo(s) no longer reachable at all -- dropped from the cache.")
        matches_found = find_matches(all_details, args.filename, args.contains)
        if not matches_found:
            print(f"\nNo asset matching {args.filename!r} is still reachable after refreshing.")
            return 0

    print(f"\n{len(matches_found)} asset(s) matching {args.filename!r}:")
    for photo_id, detail, hit_renditions in sorted(matches_found, key=lambda t: t[1]["meta"].get("takenAt", "")):
        matched_ids = {r["renditionId"] for r in hit_renditions}
        show_asset(photo_id, detail, matched_ids)

    return 0


if __name__ == "__main__":
    sys.exit(main())
