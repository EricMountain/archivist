// docs/plans/notes.md steps 2-3: PUT /photos/{photoId}/note, GET /notes, POST
// /photos/batch, and the note search copy kept in step by trash, restore, a takenAt
// correction, a takenAt improvement on attach, and account deletion. Same DynamoDB
// Local + S3 emulator gate as the other lambda-level suites.
import { describe, expect, it } from "vitest";
import { BatchWriteCommand, QueryCommand } from "@aws-sdk/lib-dynamodb";
import { ddb, tableName } from "../../src/core/db";
import { newUlid } from "../../src/core/ids";
import { toIsoUtc } from "../../src/core/time";
import { noteRowSk, notesPk } from "../../src/core/keys";
import { bootstrapUser } from "../../src/core/repo/session";
import { getAssetPartition } from "../../src/core/repo/media";
import { deleteOwnerData } from "../../src/core/repo/account";
import { NOTES_PAGE_LIMIT } from "../../src/core/repo/notes";
import { postUpload } from "../../src/lambda/api/routes/uploads";
import { deletePhoto, getPhoto, patchTakenAt, postRestore } from "../../src/lambda/api/routes/photos";
import { getNotes, postPhotosBatch, putPhotoNote } from "../../src/lambda/api/routes/notes";
import { ApiError } from "../../src/core/errors";
import type { ApiRequest, ApiResponse } from "../../src/lambda/api/http";

const RUN =
  !!process.env["DYNAMODB_ENDPOINT"] &&
  !!process.env["MEDIA_TABLE"] &&
  !!process.env["S3_ENDPOINT"] &&
  !!process.env["ORIGINALS_BUCKET"] &&
  !!process.env["DERIVED_BUCKET"];

async function newOwner() {
  return bootstrapUser({ issuer: "cognito", subject: newUlid(), displayName: "Notes Test", homeTz: "UTC" });
}

function req(
  ownerId: string,
  userId: string,
  opts: {
    method?: string;
    params?: Record<string, string>;
    query?: Record<string, string>;
    body?: unknown;
    headers?: Record<string, string>;
  } = {},
): ApiRequest {
  return {
    method: opts.method ?? "GET",
    path: "/",
    params: opts.params ?? {},
    query: opts.query ?? {},
    auth: { userId, ownerId, role: "owner" },
    requestId: newUlid(),
    rawBody: opts.body === undefined ? undefined : JSON.stringify(opts.body),
    headers: opts.headers ?? {},
  };
}

function uploadBody(overrides: Record<string, unknown> = {}) {
  const stem = `2026/notes-test/${newUlid()}`;
  return {
    path: `${stem}.jpg`,
    plainBytes: 100,
    bytes: 116,
    mime: "image/jpeg",
    width: 100,
    height: 80,
    contentHash: `hmac-sha256:${newUlid()}`,
    takenAt: toIsoUtc(new Date(Date.now() - 3_600_000)),
    takenAtSrc: "exif",
    tzOffsetMin: 540,
    tzSrc: "exif-offset",
    encDek: "dek",
    encKeyId: "mk-test",
    encIv: "iv",
    encChunkSize: 0,
    thumbs: { "256": { bytes: 10, iv: "t256" }, "1024": { bytes: 20, iv: "t1024" } },
    ...overrides,
  };
}

async function upload(ownerId: string, userId: string, body: Record<string, unknown>) {
  const res = await postUpload(req(ownerId, userId, { method: "POST", body }));
  return res.body as { photoId: string; created?: boolean };
}

/** A note as the API takes it: `bytes` of ciphertext (16 + 32k) and a 12-byte IV. */
function cipher(bytes = 48, fill = 1) {
  return {
    enc: Buffer.alloc(bytes, fill).toString("base64"),
    iv: Buffer.alloc(12, fill).toString("base64"),
  };
}

async function putNote(ownerId: string, userId: string, photoId: string, body: unknown): Promise<ApiResponse> {
  return putPhotoNote(req(ownerId, userId, { method: "PUT", params: { photoId }, body }));
}

async function expectError(p: Promise<unknown>, statusCode: number, message?: RegExp) {
  try {
    await p;
  } catch (err) {
    expect(err).toBeInstanceOf(ApiError);
    expect((err as ApiError).code).toBe(
      ({ 400: "VALIDATION", 404: "NOT_FOUND", 409: "CONFLICT" } as Record<number, string>)[statusCode],
    );
    if (message) expect((err as ApiError).message).toMatch(message);
    return;
  }
  throw new Error(`expected a ${statusCode}`);
}

/** Every row of the NOTES partition, raw. */
async function noteRows(ownerId: string): Promise<Record<string, Record<string, unknown>>> {
  const res = await ddb().send(
    new QueryCommand({
      TableName: tableName(),
      KeyConditionExpression: "pk = :pk",
      ExpressionAttributeValues: { ":pk": notesPk(ownerId) },
      ConsistentRead: true,
    }),
  );
  const out: Record<string, Record<string, unknown>> = {};
  for (const item of res.Items ?? []) out[item["sk"] as string] = item;
  return out;
}

async function metaOf(ownerId: string, photoId: string) {
  return (await getAssetPartition(ownerId, photoId)).meta!;
}

describe.skipIf(!RUN)("PUT /photos/{photoId}/note", () => {
  it("creates, edits and clears a note, keeping #META and the N# row in step", async () => {
    const { userId, ownerId } = await newOwner();
    const { photoId } = await upload(ownerId, userId, uploadBody());
    const first = cipher(48, 1);

    expect((await putNote(ownerId, userId, photoId, { note: first, ifRev: 0 })).body).toEqual({ noteRev: 1 });
    let meta = await metaOf(ownerId, photoId);
    expect(meta).toMatchObject({ noteEnc: first.enc, noteIv: first.iv, noteRev: 1 });
    let rows = await noteRows(ownerId);
    expect(rows["#META"]).toMatchObject({ version: 1, total: 1 });
    expect(rows[noteRowSk(photoId)]).toMatchObject({
      photoId,
      noteEnc: first.enc,
      noteIv: first.iv,
      encDek: "dek",
      encKeyId: "mk-test",
      takenAt: meta.takenAt,
      tzOffsetMin: 540,
    });

    // The detail route returns it with the rest of meta.
    const detail = (await getPhoto(req(ownerId, userId, { params: { photoId } }))).body as {
      meta: Record<string, unknown>;
    };
    expect(detail.meta).toMatchObject({ noteEnc: first.enc, noteIv: first.iv, noteRev: 1 });

    const second = cipher(80, 2);
    expect((await putNote(ownerId, userId, photoId, { note: second, ifRev: 1 })).body).toEqual({ noteRev: 2 });
    rows = await noteRows(ownerId);
    expect(rows["#META"]).toMatchObject({ version: 2, total: 1 });
    expect(rows[noteRowSk(photoId)]).toMatchObject({ noteEnc: second.enc });

    expect((await putNote(ownerId, userId, photoId, { note: null, ifRev: 2 })).body).toEqual({ noteRev: 3 });
    meta = await metaOf(ownerId, photoId);
    expect(meta.noteEnc).toBeUndefined();
    expect(meta.noteIv).toBeUndefined();
    expect(meta.noteRev).toBe(3);
    rows = await noteRows(ownerId);
    expect(rows[noteRowSk(photoId)]).toBeUndefined();
    expect(rows["#META"]).toMatchObject({ version: 3, total: 0 });

    // Clearing a photo with no note writes nothing.
    expect((await putNote(ownerId, userId, photoId, { note: null, ifRev: 3 })).body).toEqual({ noteRev: 3 });
    expect((await noteRows(ownerId))["#META"]).toMatchObject({ version: 3 });
  });

  it("refuses a stale ifRev with a plain 409, and writes nothing", async () => {
    const { userId, ownerId } = await newOwner();
    const { photoId } = await upload(ownerId, userId, uploadBody());
    await putNote(ownerId, userId, photoId, { note: cipher(48, 1), ifRev: 0 });

    // A second device that read before the first write.
    await expectError(putNote(ownerId, userId, photoId, { note: cipher(48, 9), ifRev: 0 }), 409, /changed/);
    await expectError(putNote(ownerId, userId, photoId, { note: null, ifRev: 5 }), 409);
    expect((await metaOf(ownerId, photoId)).noteEnc).toBe(cipher(48, 1).enc);
  });

  it("404s an unknown photo", async () => {
    const { userId, ownerId } = await newOwner();
    await expectError(putNote(ownerId, userId, newUlid(), { note: cipher(), ifRev: 0 }), 404);
  });

  it("validates the body", async () => {
    const { userId, ownerId } = await newOwner();
    const { photoId } = await upload(ownerId, userId, uploadBody());
    const bad: unknown[] = [
      [],
      { ifRev: 0 },
      { note: cipher(), ifRev: -1 },
      { note: cipher(), ifRev: 1.5 },
      { note: cipher(), ifRev: "0" },
      { note: "text", ifRev: 0 },
      { note: { enc: "not base64!", iv: cipher().iv }, ifRev: 0 },
      { note: cipher(32), ifRev: 0 }, // tag only, no block
      { note: cipher(50), ifRev: 0 }, // not 16 + 32k
      { note: cipher(8_048 + 32), ifRev: 0 }, // over the cap
      { note: { enc: cipher().enc, iv: Buffer.alloc(16).toString("base64") }, ifRev: 0 },
      { note: { enc: cipher().enc }, ifRev: 0 },
    ];
    for (const body of bad) await expectError(putNote(ownerId, userId, photoId, body), 400);
    // The boundaries are accepted.
    await putNote(ownerId, userId, photoId, { note: cipher(8_048), ifRev: 0 });
    await putNote(ownerId, userId, photoId, { note: cipher(48), ifRev: 1 });
  });
});

describe.skipIf(!RUN)("trash, restore and dates move the N# row", () => {
  it("trash deletes the row and keeps the note; restore puts it back", async () => {
    const { userId, ownerId } = await newOwner();
    const { photoId } = await upload(ownerId, userId, uploadBody());
    const note = cipher(48, 3);
    await putNote(ownerId, userId, photoId, { note, ifRev: 0 });

    await deletePhoto(req(ownerId, userId, { method: "DELETE", params: { photoId } }));
    expect((await metaOf(ownerId, photoId)).noteEnc).toBe(note.enc);
    let rows = await noteRows(ownerId);
    expect(rows[noteRowSk(photoId)]).toBeUndefined();
    expect(rows["#META"]).toMatchObject({ version: 2, total: 0 });

    await postRestore(req(ownerId, userId, { method: "POST", params: { photoId } }));
    rows = await noteRows(ownerId);
    expect(rows[noteRowSk(photoId)]).toMatchObject({ noteEnc: note.enc });
    expect(rows["#META"]).toMatchObject({ version: 3, total: 1 });
  });

  it("a note written while trashed changes #META only; restore indexes the new one", async () => {
    const { userId, ownerId } = await newOwner();
    const { photoId } = await upload(ownerId, userId, uploadBody());
    await deletePhoto(req(ownerId, userId, { method: "DELETE", params: { photoId } }));

    const note = cipher(48, 4);
    await putNote(ownerId, userId, photoId, { note, ifRev: 0 });
    expect(await noteRows(ownerId)).toEqual({});

    await postRestore(req(ownerId, userId, { method: "POST", params: { photoId } }));
    expect((await noteRows(ownerId))[noteRowSk(photoId)]).toMatchObject({ noteEnc: note.enc });
  });

  it("trash and restore of a photo with no note leave the partition alone", async () => {
    const { userId, ownerId } = await newOwner();
    const { photoId } = await upload(ownerId, userId, uploadBody());
    await deletePhoto(req(ownerId, userId, { method: "DELETE", params: { photoId } }));
    await postRestore(req(ownerId, userId, { method: "POST", params: { photoId } }));
    expect(await noteRows(ownerId)).toEqual({});
  });

  it("PATCH /photos/{photoId} retimes a live photo's row", async () => {
    const { userId, ownerId } = await newOwner();
    const { photoId } = await upload(ownerId, userId, uploadBody());
    await putNote(ownerId, userId, photoId, { note: cipher(), ifRev: 0 });

    const takenAt = "2011-03-02T19:44:10.000Z";
    await patchTakenAt(req(ownerId, userId, { method: "PATCH", params: { photoId }, body: { takenAt, tzOffsetMin: 0 } }));
    const rows = await noteRows(ownerId);
    expect(rows[noteRowSk(photoId)]).toMatchObject({ takenAt, tzOffsetMin: 0 });
    expect(rows["#META"]).toMatchObject({ version: 2, total: 1 });
  });

  it("a takenAt improvement on attach retimes the row", async () => {
    const { userId, ownerId } = await newOwner();
    const first = uploadBody({ takenAtSrc: "file-mtime", tzSrc: "assumed-utc", tzOffsetMin: 0 });
    const { photoId } = await upload(ownerId, userId, first);
    await putNote(ownerId, userId, photoId, { note: cipher(), ifRev: 0 });

    const stem = (first.path as string).replace(/\.jpg$/, "");
    const takenAt = "2026-07-14T09:22:05.000Z";
    const second = await upload(
      ownerId,
      userId,
      uploadBody({ path: `${stem}.dng`, mime: "image/x-adobe-dng", takenAt, takenAtSrc: "exif" }),
    );
    expect(second).toMatchObject({ photoId, created: false });
    expect((await metaOf(ownerId, photoId)).takenAt).toBe(takenAt);
    expect((await noteRows(ownerId))[noteRowSk(photoId)]).toMatchObject({ takenAt, tzOffsetMin: 540 });
  });
});

describe.skipIf(!RUN)("GET /notes", () => {
  it("returns the rows, ETags them and answers a matching If-None-Match with 304", async () => {
    const { userId, ownerId } = await newOwner();
    const a = await upload(ownerId, userId, uploadBody());
    const b = await upload(ownerId, userId, uploadBody());
    await putNote(ownerId, userId, a.photoId, { note: cipher(48, 5), ifRev: 0 });
    await putNote(ownerId, userId, b.photoId, { note: cipher(80, 6), ifRev: 0 });

    const res = await getNotes(req(ownerId, userId));
    expect(res.statusCode).toBe(200);
    expect(res.headers?.["etag"]).toBe('"nt-2"');
    const body = res.body as { notes: Array<Record<string, unknown>>; total: number; version: number; next?: string };
    expect(body.total).toBe(2);
    expect(body.version).toBe(2);
    expect(body.next).toBeUndefined();
    expect(body.notes.map((n) => n["photoId"]).sort()).toEqual([a.photoId, b.photoId].sort());
    expect(body.notes.find((n) => n["photoId"] === a.photoId)).toEqual({
      photoId: a.photoId,
      takenAt: (await metaOf(ownerId, a.photoId)).takenAt,
      tzOffsetMin: 540,
      enc: cipher(48, 5).enc,
      iv: cipher(48, 5).iv,
      encDek: "dek",
      encKeyId: "mk-test",
    });

    const again = await getNotes(req(ownerId, userId, { headers: { "if-none-match": '"nt-2"' } }));
    expect(again.statusCode).toBe(304);
    expect(again.body).toBeUndefined();

    await putNote(ownerId, userId, a.photoId, { note: null, ifRev: 1 });
    const changed = await getNotes(req(ownerId, userId, { headers: { "if-none-match": '"nt-2"' } }));
    expect(changed.statusCode).toBe(200);
    expect((changed.body as { notes: unknown[] }).notes).toHaveLength(1);
  });

  it("an owner with no notes gets an empty page at version 0", async () => {
    const { userId, ownerId } = await newOwner();
    const res = await getNotes(req(ownerId, userId));
    expect(res.body).toEqual({ notes: [], total: 0, version: 0 });
    expect(res.headers?.["etag"]).toBe('"nt-0"');
  });

  it("pages past the limit with a cursor", async () => {
    const { userId, ownerId } = await newOwner();
    const ids = Array.from({ length: NOTES_PAGE_LIMIT + 5 }, () => newUlid());
    const items = ids.map((photoId) => ({
      pk: notesPk(ownerId),
      sk: noteRowSk(photoId),
      photoId,
      noteEnc: cipher().enc,
      noteIv: cipher().iv,
      encDek: "dek",
      encKeyId: "mk-test",
      takenAt: "2026-07-14T09:22:05.000Z",
      tzOffsetMin: 0,
    }));
    for (let i = 0; i < items.length; i += 25) {
      await ddb().send(
        new BatchWriteCommand({
          RequestItems: { [tableName()]: items.slice(i, i + 25).map((Item) => ({ PutRequest: { Item } })) },
        }),
      );
    }

    const first = (await getNotes(req(ownerId, userId))).body as { notes: unknown[]; next?: string };
    expect(first.notes).toHaveLength(NOTES_PAGE_LIMIT);
    expect(first.next).toBeDefined();
    const second = await getNotes(req(ownerId, userId, { query: { cursor: first.next! } }));
    expect(second.statusCode).toBe(200);
    expect(second.headers?.["etag"]).toBeUndefined();
    const body = second.body as { notes: Array<{ photoId: string }>; next?: string };
    expect(body.notes).toHaveLength(5);
    expect(body.next).toBeUndefined();
  });
});

describe.skipIf(!RUN)("POST /photos/batch", () => {
  it("returns live photos in the order asked and lists trashed and unknown ids as missing", async () => {
    const { userId, ownerId } = await newOwner();
    const a = await upload(ownerId, userId, uploadBody());
    const b = await upload(ownerId, userId, uploadBody());
    const trashed = await upload(ownerId, userId, uploadBody());
    await deletePhoto(req(ownerId, userId, { method: "DELETE", params: { photoId: trashed.photoId } }));
    const unknown = newUlid();

    const res = await postPhotosBatch(
      req(ownerId, userId, {
        method: "POST",
        body: { photoIds: [b.photoId, trashed.photoId, a.photoId, unknown, b.photoId] },
      }),
    );
    const body = res.body as { items: Array<Record<string, unknown>>; missing: string[] };
    expect(body.items.map((i) => i["photoId"])).toEqual([b.photoId, a.photoId]);
    expect(body.missing).toEqual([trashed.photoId, unknown]);
    expect(Object.keys(body.items[0]!).sort()).toEqual(
      ["encDek", "encKeyId", "height", "mime", "photoId", "status", "takenAt", "thumbs", "tzOffsetMin", "width"].sort(),
    );
  });

  it("only reaches the caller's own photos", async () => {
    const mine = await newOwner();
    const theirs = await newOwner();
    const { photoId } = await upload(theirs.ownerId, theirs.userId, uploadBody());
    const res = await postPhotosBatch(req(mine.ownerId, mine.userId, { method: "POST", body: { photoIds: [photoId] } }));
    expect(res.body).toEqual({ items: [], missing: [photoId] });
  });

  it("validates the ids", async () => {
    const { userId, ownerId } = await newOwner();
    const bad: unknown[] = [
      {},
      { photoIds: [] },
      { photoIds: "x" },
      { photoIds: ["not-a-ulid"] },
      { photoIds: [`${newUlid()}#NOTES`] },
      { photoIds: Array.from({ length: 101 }, () => newUlid()) },
    ];
    for (const body of bad) {
      await expectError(postPhotosBatch(req(ownerId, userId, { method: "POST", body })), 400);
    }
  });
});

describe.skipIf(!RUN)("account deletion", () => {
  it("leaves no #NOTES rows", async () => {
    const { userId, ownerId } = await newOwner();
    const { photoId } = await upload(ownerId, userId, uploadBody());
    await putNote(ownerId, userId, photoId, { note: cipher(), ifRev: 0 });
    expect(Object.keys(await noteRows(ownerId)).length).toBe(2);

    await deleteOwnerData(ownerId, userId);
    expect(await noteRows(ownerId)).toEqual({});
  });
});
