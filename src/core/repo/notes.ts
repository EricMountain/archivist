// Pattern 17 — notes: `#META.noteEnc`/`noteIv`/`noteRev`, and the search copy in
// `O#<ownerId>#NOTES`, one `N#<photoId>` row per live photo with a note. See "Notes" in
// design.md and "Notes" in crypto-format.md.
//
// The note is ciphertext; the server checks its size and never its content. The search
// copy is kept in step the way repo/places.ts keeps `#PLACES`: the transactions that
// already move an asset in and out of the live timeline (trash and restore in
// repo/trash.ts, a `takenAt` correction in repo/timestamps.ts) fold in the items built
// here, and [setNote] writes both copies at once.
import { BatchGetCommand, GetCommand, QueryCommand, TransactWriteCommand } from "@aws-sdk/lib-dynamodb";
import type { TransactWriteCommandInput } from "@aws-sdk/lib-dynamodb";
import { ApiError, cancelledWriteError } from "../errors";
import { ddb, RESERVED_ATTRS, tableName } from "../db";
import { decodeCursor, encodeCursor } from "../cursor";
import { isUlid } from "../ids";
import { mediaPk, metaSk, noteRowSk, notesMetaSk, notesPk } from "../keys";
import type { MetaItem } from "../items";
import { getMetaItem } from "./media";

type TransactItems = NonNullable<TransactWriteCommandInput["TransactItems"]>;

// ---------------------------------------------------------------------------
// Validation — crypto-format.md "Notes": a 12-byte IV, and a ciphertext of 16 + 32k
// bytes (k ≥ 1), at most 8,048: 2,000 code points of at most 4 UTF-8 bytes, plus the
// padding marker, padded to 8,032, plus the GCM tag.
// ---------------------------------------------------------------------------

export const NOTE_TAG_BYTES = 16;
export const NOTE_BLOCK_BYTES = 32;
export const NOTE_MAX_CIPHER_BYTES = 8_048;
export const NOTE_IV_BYTES = 12;

const BASE64_RE = /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/;

function base64Bytes(value: unknown, field: string): number {
  if (typeof value !== "string" || value.length === 0 || !BASE64_RE.test(value)) {
    throw ApiError.validation(`${field} must be non-empty standard base64`);
  }
  const padding = value.endsWith("==") ? 2 : value.endsWith("=") ? 1 : 0;
  return (value.length / 4) * 3 - padding;
}

export interface NoteCipher {
  enc: string;
  iv: string;
}

export interface NoteBody {
  /** `null` clears the note. */
  note: NoteCipher | null;
  /** The `noteRev` the client read: 0 when the photo had no note yet. */
  ifRev: number;
}

/** Validates `PUT /photos/{photoId}/note`'s body. Throws a 400 naming the first bad field. */
export function parseNoteBody(raw: unknown): NoteBody {
  if (typeof raw !== "object" || raw === null || Array.isArray(raw)) {
    throw ApiError.validation("body must be an object");
  }
  const body = raw as Record<string, unknown>;
  // Required, so a client can't clear a note by forgetting the field.
  if (!("note" in body)) throw ApiError.validation("note is required (null to clear)");
  const ifRev = body["ifRev"];
  if (typeof ifRev !== "number" || !Number.isInteger(ifRev) || ifRev < 0) {
    throw ApiError.validation("ifRev must be a non-negative integer (0 when there was no note)");
  }
  if (body["note"] === null) return { note: null, ifRev };

  const note = body["note"];
  if (typeof note !== "object" || note === null || Array.isArray(note)) {
    throw ApiError.validation("note must be an object {enc, iv} or null");
  }
  const { enc, iv } = note as Record<string, unknown>;
  const encBytes = base64Bytes(enc, "note.enc");
  if (
    encBytes < NOTE_TAG_BYTES + NOTE_BLOCK_BYTES ||
    encBytes > NOTE_MAX_CIPHER_BYTES ||
    (encBytes - NOTE_TAG_BYTES) % NOTE_BLOCK_BYTES !== 0
  ) {
    throw ApiError.validation(
      `note.enc must decode to 16 + a multiple of 32 bytes, from 48 to ${NOTE_MAX_CIPHER_BYTES}`,
    );
  }
  if (base64Bytes(iv, "note.iv") !== NOTE_IV_BYTES) {
    throw ApiError.validation(`note.iv must decode to ${NOTE_IV_BYTES} bytes`);
  }
  return { note: { enc: enc as string, iv: iv as string }, ifRev };
}

// ---------------------------------------------------------------------------
// Transaction items for the search copy
// ---------------------------------------------------------------------------

/** What an `N#` row copies from `#META`. */
export type NoteRowSource = Pick<MetaItem, "takenAt" | "tzOffsetMin" | "encDek" | "encKeyId"> & {
  noteEnc: string;
  noteIv: string;
};

function bumpNotesMeta(ownerId: string, totalDelta: number): TransactItems[number] {
  return {
    Update: {
      TableName: tableName(),
      Key: { pk: notesPk(ownerId), sk: notesMetaSk() },
      UpdateExpression: "ADD #version :one, #total :d",
      ExpressionAttributeNames: { "#version": "version", "#total": "total" },
      ExpressionAttributeValues: { ":one": 1, ":d": totalDelta },
    },
  };
}

/** Puts (or replaces) one photo's `N#` row. [isNew]: the photo had no row, so `total`
 * goes up. */
export function noteRowPut(
  ownerId: string,
  photoId: string,
  source: NoteRowSource,
  isNew: boolean,
): TransactItems {
  return [
    {
      Put: {
        TableName: tableName(),
        Item: {
          pk: notesPk(ownerId),
          sk: noteRowSk(photoId),
          photoId,
          noteEnc: source.noteEnc,
          noteIv: source.noteIv,
          encDek: source.encDek,
          encKeyId: source.encKeyId,
          takenAt: source.takenAt,
          tzOffsetMin: source.tzOffsetMin,
        },
      },
    },
    bumpNotesMeta(ownerId, isNew ? 1 : 0),
  ];
}

/** Deletes one photo's `N#` row. */
export function noteRowDelete(ownerId: string, photoId: string): TransactItems {
  return [
    { Delete: { TableName: tableName(), Key: { pk: notesPk(ownerId), sk: noteRowSk(photoId) } } },
    bumpNotesMeta(ownerId, -1),
  ];
}

/** A live photo's `takenAt` changed: its row follows (empty for a photo with no note). */
export function noteRowRetime(
  ownerId: string,
  photoId: string,
  meta: Pick<MetaItem, "noteEnc">,
  takenAt: string,
  tzOffsetMin: number,
): TransactItems {
  if (!meta.noteEnc) return [];
  return [
    {
      Update: {
        TableName: tableName(),
        Key: { pk: notesPk(ownerId), sk: noteRowSk(photoId) },
        UpdateExpression: "SET takenAt = :t, tzOffsetMin = :o",
        ExpressionAttributeValues: { ":t": takenAt, ":o": tzOffsetMin },
      },
    },
    bumpNotesMeta(ownerId, 0),
  ];
}

/** The `N#` row a live [meta] should have, put back (restore). Empty for no note. */
export function noteRowAdd(ownerId: string, photoId: string, meta: MetaItem): TransactItems {
  if (!meta.noteEnc || !meta.noteIv) return [];
  return noteRowPut(ownerId, photoId, { ...meta, noteEnc: meta.noteEnc, noteIv: meta.noteIv }, true);
}

/** The `N#` row a photo leaving the live timeline loses (trash). Empty for no note. */
export function noteRowRemove(ownerId: string, photoId: string, meta: Pick<MetaItem, "noteEnc">): TransactItems {
  return meta.noteEnc ? noteRowDelete(ownerId, photoId) : [];
}

/**
 * The condition that `#META`'s note is still the one that was read, for a transaction
 * that moves the `N#` row by what it read (trash, restore, a `takenAt` correction). A
 * note written in between makes it a 409 instead of leaving the row behind or missing.
 */
export function noteGuard(meta: Pick<MetaItem, "noteRev">): { condition: string; values: Record<string, unknown> } {
  return meta.noteRev === undefined
    ? { condition: "attribute_not_exists(noteRev)", values: {} }
    : { condition: "noteRev = :guardNoteRev", values: { ":guardNoteRev": meta.noteRev } };
}

// ---------------------------------------------------------------------------
// PUT /photos/{photoId}/note
// ---------------------------------------------------------------------------

/**
 * Sets or clears a photo's note, and for a live photo its `N#` row, in one transaction.
 * Refuses (409) when `ifRev` isn't the stored `noteRev`, so an edit never erases one made
 * elsewhere unseen. Clearing a photo that has no note writes nothing. A trashed photo's
 * note changes on `#META` only; restore puts the row back from it.
 */
export async function setNote(
  ownerId: string,
  photoId: string,
  body: NoteBody,
): Promise<{ noteRev: number }> {
  const meta = await getMetaItem(ownerId, photoId);
  if (!meta) throw ApiError.notFound("photo not found");

  const currentRev = meta.noteRev ?? 0;
  if (body.ifRev !== currentRev) {
    throw ApiError.conflict("the note changed since it was read; reload it");
  }
  const hadNote = meta.noteEnc !== undefined;
  if (!body.note && !hadNote) return { noteRev: currentRev };

  const live = !meta.deletedAt;
  const nextRev = currentRev + 1;
  const guard = noteGuard(meta);
  const values: Record<string, unknown> = { ":rev": nextRev, ...guard.values };
  let update: string;
  if (body.note) {
    update = "SET noteEnc = :enc, noteIv = :iv, noteRev = :rev";
    values[":enc"] = body.note.enc;
    values[":iv"] = body.note.iv;
  } else {
    update = "SET noteRev = :rev REMOVE noteEnc, noteIv";
  }

  const items: TransactItems = [
    {
      Update: {
        TableName: tableName(),
        Key: { pk: mediaPk(ownerId, photoId), sk: metaSk() },
        UpdateExpression: update,
        ConditionExpression: [
          "attribute_exists(pk)",
          live ? "attribute_not_exists(deletedAt)" : "attribute_exists(deletedAt)",
          guard.condition,
        ].join(" AND "),
        ExpressionAttributeValues: values,
      },
    },
  ];
  if (live) {
    if (body.note) {
      items.push(...noteRowPut(ownerId, photoId, { ...meta, noteEnc: body.note.enc, noteIv: body.note.iv }, !hadNote));
    } else {
      items.push(...noteRowDelete(ownerId, photoId));
    }
  }

  try {
    await ddb().send(new TransactWriteCommand({ TransactItems: items }));
  } catch (err) {
    throw cancelledWriteError(err, "the photo changed in the meantime; reload it") ?? err;
  }
  return { noteRev: nextRev };
}

// ---------------------------------------------------------------------------
// GET /notes
// ---------------------------------------------------------------------------

export interface NoteRow {
  photoId: string;
  takenAt: string;
  tzOffsetMin: number;
  enc: string;
  iv: string;
  encDek: string;
  encKeyId: string;
}

export interface NotesPage {
  notes: NoteRow[];
  /** Live photos with a note. */
  total: number;
  /** Bumped by every change; the ETag. */
  version: number;
  next?: string;
}

/** Rows per page. A note row is at most about 11 kB as base64, so this keeps a page under
 * Lambda's 6 MB response cap even if every note were the longest allowed. */
export const NOTES_PAGE_LIMIT = 400;

/** The partition's `#META`: version and total, 0 for an owner who never wrote a note. */
export async function notesMeta(ownerId: string): Promise<{ version: number; total: number }> {
  const res = await ddb().send(
    new GetCommand({ TableName: tableName(), Key: { pk: notesPk(ownerId), sk: notesMetaSk() } }),
  );
  return {
    version: (res.Item?.["version"] as number | undefined) ?? 0,
    total: (res.Item?.["total"] as number | undefined) ?? 0,
  };
}

/** One page of the owner's note rows, in `photoId` order. */
export async function readNotes(ownerId: string, cursor?: string): Promise<NotesPage> {
  const [meta, res] = await Promise.all([
    notesMeta(ownerId),
    ddb().send(
      new QueryCommand({
        TableName: tableName(),
        KeyConditionExpression: "pk = :pk AND begins_with(sk, :n)",
        ExpressionAttributeValues: { ":pk": notesPk(ownerId), ":n": "N#" },
        Limit: NOTES_PAGE_LIMIT,
        ExclusiveStartKey: cursor ? decodeCursor(cursor) : undefined,
      }),
    ),
  ]);
  return {
    notes: (res.Items ?? []).map((item) => ({
      photoId: item["photoId"] as string,
      takenAt: item["takenAt"] as string,
      tzOffsetMin: item["tzOffsetMin"] as number,
      enc: item["noteEnc"] as string,
      iv: item["noteIv"] as string,
      encDek: item["encDek"] as string,
      encKeyId: item["encKeyId"] as string,
    })),
    total: meta.total,
    version: meta.version,
    ...(res.LastEvaluatedKey ? { next: encodeCursor(res.LastEvaluatedKey) } : {}),
  };
}

// ---------------------------------------------------------------------------
// POST /photos/batch (pattern 1e)
// ---------------------------------------------------------------------------

export const BATCH_MAX_IDS = 100;

/** Validates `POST /photos/batch`'s `photoIds`: 1-100 ULIDs. Duplicates are dropped. */
export function parsePhotoIds(raw: unknown): string[] {
  if (!Array.isArray(raw) || raw.length === 0 || raw.length > BATCH_MAX_IDS) {
    throw ApiError.validation(`photoIds must be a list of 1-${BATCH_MAX_IDS} photo ids`);
  }
  for (const id of raw) {
    if (typeof id !== "string" || !isUlid(id)) throw ApiError.validation("photoIds must hold photo ids (ULIDs)");
  }
  return [...new Set(raw as string[])];
}

/** The `#META` fields a batch item carries: `GET /photos`' item shape, plus what tells a
 * trashed photo apart. */
const BATCH_PROJECTION = [
  "photoId",
  "takenAt",
  "thumbs",
  "preview",
  "place",
  "encDek",
  "encKeyId",
  "width",
  "height",
  "mime",
  "tzOffsetMin",
  RESERVED_ATTRS["status"]!,
  "deletedAt",
].join(", ");

/**
 * The live photos among [photoIds], in the order asked, and the ids that aren't (unknown
 * or trashed). One `BatchGetItem` on `#META`, retrying unprocessed keys.
 */
export async function batchGetLive(
  ownerId: string,
  photoIds: string[],
): Promise<{ items: MetaItem[]; missing: string[] }> {
  const found = new Map<string, MetaItem>();
  let keys: Array<Record<string, unknown>> | undefined = photoIds.map((id) => ({
    pk: mediaPk(ownerId, id),
    sk: metaSk(),
  }));
  for (let attempt = 0; keys && keys.length > 0; attempt++) {
    if (attempt > 0) await new Promise((r) => setTimeout(r, Math.min(1000, 50 * 2 ** attempt)));
    if (attempt > 8) throw new Error("BatchGetItem left keys unprocessed after retries");
    const res: { Responses?: Record<string, Array<Record<string, unknown>>>; UnprocessedKeys?: Record<string, { Keys?: Array<Record<string, unknown>> }> } =
      await ddb().send(
        new BatchGetCommand({
          RequestItems: {
            [tableName()]: {
              Keys: keys,
              ProjectionExpression: BATCH_PROJECTION,
              ExpressionAttributeNames: { [RESERVED_ATTRS["status"]!]: "status" },
            },
          },
        }),
      );
    for (const item of res.Responses?.[tableName()] ?? []) {
      const meta = item as unknown as MetaItem;
      found.set(meta.photoId, meta);
    }
    keys = res.UnprocessedKeys?.[tableName()]?.Keys;
  }
  const items: MetaItem[] = [];
  const missing: string[] = [];
  for (const id of photoIds) {
    const meta = found.get(id);
    if (meta && !meta.deletedAt) items.push(meta);
    else missing.push(id);
  }
  return { items, missing };
}
