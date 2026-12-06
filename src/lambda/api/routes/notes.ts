// PUT /photos/{photoId}/note, GET /notes and POST /photos/batch — docs/plans/notes.md
// steps 2-3. See design.md "Notes (query 17)" and repo/notes.ts.
import { ApiError } from "@archivist/core/errors";
import {
  batchGetLive,
  notesMeta,
  parseNoteBody,
  parsePhotoIds,
  readNotes,
  setNote,
} from "@archivist/core/repo/notes";
import { metaEntryDto } from "../dto";
import { ifNoneMatch, notModified, ok, okCacheable, parseJsonBody } from "../http";
import type { ApiRequest, RouteHandler } from "../http";

/** Distinct from `"tl-<n>"` and `"pl-<n>"`: another counter, never to be confused. */
function notesEtag(version: number): string {
  return `"nt-${version}"`;
}

/** Sets or clears one photo's note. Body `{note: {enc, iv} | null, ifRev}`; responds
 * `{noteRev}`. A stale `ifRev` is a 409. */
export const putPhotoNote: RouteHandler = async (req: ApiRequest) => {
  const photoId = req.params["photoId"];
  if (!photoId) throw ApiError.validation("photoId is required");
  const body = parseNoteBody(parseJsonBody<unknown>(req));
  return ok(await setNote(req.auth!.ownerId, photoId, body));
};

/**
 * The owner's note search copy, one page at a time (`?cursor=` from `next`). The first
 * page answers a matching `If-None-Match` with a bodiless 304, for one key read; later
 * pages carry `version` in the body, and a client that sees it change mid-walk starts
 * over.
 */
export const getNotes: RouteHandler = async (req: ApiRequest) => {
  const ownerId = req.auth!.ownerId;
  const cursor = req.query["cursor"];
  if (!cursor) {
    const etag = notesEtag((await notesMeta(ownerId)).version);
    if (ifNoneMatch(req) === etag) return notModified(etag);
    const page = await readNotes(ownerId);
    return okCacheable(page, notesEtag(page.version));
  }
  return ok(await readNotes(ownerId, cursor));
};

/** Up to 100 photos by id, live ones only, in `GET /photos`' item shape; the rest (trashed
 * or unknown) are listed in `missing`. Body `{photoIds}`. */
export const postPhotosBatch: RouteHandler = async (req: ApiRequest) => {
  const body = parseJsonBody<{ photoIds?: unknown }>(req);
  if (typeof body !== "object" || body === null || Array.isArray(body)) {
    throw ApiError.validation("body must be an object");
  }
  const photoIds = parsePhotoIds(body.photoIds);
  const { items, missing } = await batchGetLive(req.auth!.ownerId, photoIds);
  return ok({ items: items.map(metaEntryDto), missing });
};
