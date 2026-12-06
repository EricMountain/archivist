package fr.enry.archivist.data.remote

import fr.enry.archivist.domain.Place
import kotlinx.serialization.Serializable
import okhttp3.ResponseBody
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.HTTP
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.Response
import retrofit2.http.PUT
import retrofit2.http.Query
import retrofit2.http.Url

/**
 * The instance's own metadata API — `apiBase` from the discovery document, JWT
 * bearer-authenticated via [ArchivistAuthInterceptor]/[ArchivistAuthenticator]. Plan
 * step 2.5 adds the `/keys*` routes; later plan steps (2.6+) add the rest of
 * `docs/design/api.md`'s route table here.
 */
interface ArchivistApi {
    @POST
    suspend fun postSessionBootstrap(
        @Url url: String,
        @Body body: SessionBootstrapRequest,
    ): SessionBootstrapResponse

    /** [wrapId] requests full unwrapping material for *that one* wrapping — every
     * other entry in the response still comes back metadata-only (see `GET /keys` in
     * api.md). The server doesn't separately check that [wrapId] "belongs" to the
     * caller in any stronger sense than that: ownership is already scoped by the JWT,
     * so any wrap in the list is by definition this owner's own. */
    @GET
    suspend fun getKeys(
        @Url url: String,
        @Query("wrapId") wrapId: String? = null,
    ): KeysResponse

    @POST
    suspend fun postKey(
        @Url url: String,
        @Body body: PostKeyWrapRequest,
    ): PostKeyWrapResponse

    /** 204 No Content on success — declared as `Response<ResponseBody>` rather than a
     * bare `ResponseBody` (nullable or not) so the kotlinx-serialization converter is
     * never asked to parse an empty body, *and* so a non-2xx doesn't need Retrofit's
     * "throw `HttpException` automatically" behavior, which a raw-body suspend return
     * type would otherwise apply — `Response<T>` opts out of that, in exchange for the
     * caller checking `isSuccessful` itself. Confirmed by running this against a real
     * 204 in `EnrolmentRepositoryTest`: a non-nullable raw-body return type throws a
     * `NullPointerException` here (OkHttp/Retrofit represent a 204's body as `null`
     * regardless of what the declared type says), and even a *nullable* raw-body
     * return type didn't reliably suppress that in this Kotlin/Retrofit combination. */
    @DELETE
    suspend fun deleteKey(
        @Url url: String,
    ): Response<ResponseBody>

    @POST
    suspend fun postKeyVersion(
        @Url url: String,
    ): MasterKeyVersionResponse

    @PUT
    suspend fun putHashSecret(
        @Url url: String,
        @Body body: PutHashSecretRequest,
    ): Response<ResponseBody>

    /** `Response<T>` rather than a bare `HashSecretResponse` for the same reason as
     * [deleteKey]: a `404` (no device has ever called [putHashSecret] for this owner
     * yet) is an ordinary, expected outcome the caller checks for via `isSuccessful`,
     * not something that should throw `HttpException` on its own. */
    @GET
    suspend fun getHashSecret(
        @Url url: String,
    ): Response<HashSecretResponse>

    /** Plan step 2.10: the stem/hash handshake — see `POST /uploads` in `api.md` and
     * "Ingest"/"Resuming an interrupted upload" in `design.md`. Never throws on a
     * `4xx`/`5xx` on its own ([Response] rather than a bare return type), because
     * [fr.enry.archivist.data.repo.UploadRepository] has to tell a permanent failure
     * (bad metadata — stop retrying) apart from a transient one (retry with backoff),
     * which `HttpException` alone doesn't distinguish as cleanly as a status code does.
     */
    @POST
    suspend fun postUpload(
        @Url url: String,
        @Body body: PostUploadRequest,
    ): Response<PostUploadResponse>

    /** The "repair a photo" action's server half — `POST /photos/{photoId}/thumbs`
     * (api.md). Same shape as [postUpload]'s own thumbnail handling (descriptors in,
     * presigned PUT URLs out), just without a rendition alongside it: this asset's
     * original is already uploaded, only its derived thumbnails are being replaced.
     * `Response<T>`, not a bare return type, for the same reason as [postUpload] — a
     * `404` (unknown photoId) is an ordinary outcome [fr.enry.archivist.data.repo.RepairRepository]
     * checks for via `isSuccessful`, not something that should throw on its own. */
    @POST
    suspend fun postPhotoThumbs(
        @Url url: String,
        @Body body: PostPhotoThumbsRequest,
    ): Response<PostPhotoThumbsResponse>

    /** Replaces one rendition's stored bytes in place — `POST
     * /photos/{photoId}/renditions/{renditionId}/replace` (api.md, design.md
     * "Replacing a rendition's bytes"). For [fr.enry.archivist.data.repo.RotateRepository]:
     * the original's own content needs correcting (a rotation), not just its derived
     * thumbnails, which [postPhotoThumbs] is still a separate follow-up call for. Same
     * S3 key as before comes back implicitly via [PostRenditionReplaceResponse.uploadUrl]
     * — no fresh key to mint here, unlike thumbnail repair (the `media` CloudFront
     * behavior is cache-disabled, see that route's own doc). `Response<T>` for the same reason
     * as [postPhotoThumbs] — a validation failure or a content-hash collision is an
     * ordinary outcome the caller checks for. */
    @POST
    suspend fun postRenditionReplace(
        @Url url: String,
        @Body body: PostRenditionReplaceRequest,
    ): Response<PostRenditionReplaceResponse>

    /** The same `GET /photos/{photoId}` endpoint [getPhoto] calls, decoded instead as
     * [TimelineEntryDto] — the shape [fr.enry.archivist.data.repo.PhotoRepository]'s Room
     * cache actually needs (`thumbs`/`status` included, unlike [PhotoMetaDto]'s
     * deliberately narrower subset). Used only after a repair: refetching this one row
     * and upserting it directly is what makes the freshly-repaired thumbnails show up
     * without waiting for [fr.enry.archivist.data.repo.UploadEvents]'s "newest end of
     * the range" refresh, which a repaired-but-older photo would never fall inside. */
    @GET
    suspend fun getPhotoAsTimelineEntry(
        @Url url: String,
    ): PhotoAsTimelineEntryResponse

    /** Plan step 2.11's `RemoteMediator` calls this once per page — see
     * [fr.enry.archivist.data.repo.TimelineRemoteMediator]. [cursor] is the opaque
     * string `dto.ts`'s `GET /photos` returns, never constructed client-side. [from]/
     * [to] are the server's inclusive range bound (`routes/photos.ts`'s `getPhotos` —
     * must be supplied together or not at all) — used for a fast-scroll jump to an
     * arbitrary timestamp, never alongside [cursor]. [order] `"asc"` returns that range
     * oldest-first (design.md pattern 3b), which is what a `PREPEND` — loading the page
     * immediately *newer* than the cache — needs. */
    @GET
    suspend fun getPhotos(
        @Url url: String,
        @Query("cursor") cursor: String? = null,
        @Query("limit") limit: Int? = null,
        @Query("from") from: String? = null,
        @Query("to") to: String? = null,
        @Query("order") order: String? = null,
    ): PhotosPageResponse

    /** `GET /photos/bounds` in api.md, design.md pattern 14 — the fast-scroll range for
     * the timeline scrollbar. Both fields absent when the owner has no live photos. */
    @GET
    suspend fun getPhotosBounds(
        @Url url: String,
    ): PhotosBoundsResponse

    /**
     * `GET /photos/histogram` in api.md, design.md pattern 15 — live photos per local
     * day, which is what the scrollbar weights itself by.
     *
     * Conditional: [ifNoneMatch] carries the `ETag` of whatever is already cached, and
     * the server answers 304 with no body when nothing has changed. `Response<..>`
     * rather than a bare body because 304 *is* the common answer — the histogram only
     * changes when a photo is added or trashed — and Retrofit would otherwise fail
     * deserialising an empty body.
     */
    @GET
    suspend fun getPhotosHistogram(
        @Url url: String,
        @Header("If-None-Match") ifNoneMatch: String?,
    ): Response<PhotosHistogramResponse>

    /**
     * `GET /places` in api.md, design.md pattern 16 — the owner's place vocabulary (every
     * country, region and town with live photos, with counts), which place search
     * matches against on the device. Conditional in exactly the way
     * [getPhotosHistogram] is: the cached `ETag` (`"pl-<version>"`) goes back as
     * [ifNoneMatch], and the usual answer is a bodiless 304.
     */
    @GET
    suspend fun getPlaces(
        @Url url: String,
        @Header("If-None-Match") ifNoneMatch: String?,
    ): Response<PlacesResponse>

    /** `PUT /photos/{photoId}/location` in api.md (geolocation plan step 9): replaces the
     * asset's place, or clears it with `place: null`, and optionally its `exifEnc`. A 409
     * means the place or trash state changed between the server's read and write; retry
     * from a fresh read. */
    @PUT
    suspend fun putPhotoLocation(
        @Url url: String,
        @Body body: PutLocationRequest,
    ): Response<PutLocationResponse>

    /** `GET /notes` in api.md (notes plan step 4): the owner's note search copy, one page
     * at a time. The first page is conditional like [getPlaces] (`"nt-<version>"`); later
     * pages pass [cursor] (the previous page's `next`) and no [ifNoneMatch]. */
    @GET
    suspend fun getNotes(
        @Url url: String,
        @Header("If-None-Match") ifNoneMatch: String?,
        @Query("cursor") cursor: String? = null,
    ): Response<NotesPageResponse>

    /** `PUT /photos/{photoId}/note`: sets the encrypted note, or clears it with
     * `note: null`. A plain 409 means [PutNoteRequest.ifRev] is stale: reload the photo. */
    @PUT
    suspend fun putPhotoNote(
        @Url url: String,
        @Body body: PutNoteRequest,
    ): Response<PutNoteResponse>

    /** `POST /photos/batch`: up to 100 live photos by id, in `GET /photos`' item shape;
     * trashed and unknown ids come back in `missing`. How note search fills its grid. */
    @POST
    suspend fun postPhotosBatch(
        @Url url: String,
        @Body body: PhotosBatchRequest,
    ): PhotosBatchResponse

    /** `GET /facets/{type}/{value}` in api.md — the photos carrying one facet value,
     * newest first, [cursor]-paginated like [getPhotos]. Place search calls it with
     * `COUNTRY`/`REGION`/`PLACE` and a `cc`/region id/geonameid (geolocation plan
     * step 8); the value is already in [url]'s path. */
    @GET
    suspend fun getFacetPage(
        @Url url: String,
        @Query("cursor") cursor: String? = null,
        @Query("limit") limit: Int? = null,
    ): FacetPageResponse

    /** Plan step 2.12: single-asset detail — `GET /photos/{photoId}` in `api.md`. Unlike
     * [getPhotos], `routes/photos.ts`'s `getPhoto` returns the raw `#META`/`R#` items
     * (not `dto.ts`'s DTOs), so [PhotoDetailResponse]/[PhotoMetaDto]/[RenditionDto] only
     * declare the subset of those items' fields this screen needs — the converter's
     * `ignoreUnknownKeys` (see `NetworkModule`) drops the rest (`pk`/`sk`/`ownerId`/
     * `s3Bucket`/etc.) rather than requiring them. */
    @GET
    suspend fun getPhoto(
        @Url url: String,
    ): PhotoDetailResponse

    /** Plan step 2.13: `DELETE /photos/{photoId}` in `api.md` — trashes the whole asset.
     * `routes/photos.ts`'s `deletePhoto` accepts an optional `{deletedBy}` body and
     * defaults it server-side when absent, so this never sends one. `Response<T>` for
     * the same reason as [deleteKey]: a 204 with no body shouldn't go through Retrofit's
     * automatic-`HttpException`-on-non-2xx path, since the caller (`DeleteRepository`)
     * needs to distinguish a 404 (already trashed/deleted elsewhere) from other
     * failures. */
    @DELETE
    suspend fun deletePhoto(
        @Url url: String,
    ): Response<ResponseBody>

    /** Plan step 2.13: `GET /trash` in `api.md` — trashed assets pending purge, each
     * optionally carrying its primary rendition's blocked-re-upload counters (see
     * [TrashEntryDto]). */
    @GET
    suspend fun getTrash(
        @Url url: String,
        @Query("cursor") cursor: String? = null,
        @Query("limit") limit: Int? = null,
    ): TrashPageResponse

    /** Plan step 2.14: `GET /devices` in `api.md` — every camera `deviceKey` this
     * owner's library has ever seen, for the Devices settings section. */
    @GET
    suspend fun getDevices(
        @Url url: String,
    ): DevicesResponse

    /** [PatchDeviceRequest] has no optional/defaulted fields on purpose — see its own
     * doc for why this always sends both, rather than relying on kotlinx.serialization
     * to distinguish "omitted" from "explicitly null" the way [PostUploadRequest]'s
     * comment already flags as unreliable with `encodeDefaults = false`. `Response<T>`
     * for the same reason as [deleteKey]: a 404 (this device was never seen by ingest)
     * is an ordinary outcome the caller checks for, not one that should throw. */
    @PATCH
    suspend fun patchDevice(
        @Url url: String,
        @Body body: PatchDeviceRequest,
    ): Response<ResponseBody>

    @DELETE
    suspend fun deleteDevice(
        @Url url: String,
    ): Response<ResponseBody>

    /** `PATCH /photos/{photoId}` in `api.md` — manually corrects `takenAt`/
     * `tzOffsetMin` (design.md "Manually correcting takenAt"). Sets `takenAtSrc`/
     * `tzSrc` to `manual` server-side; see [fr.enry.archivist.data.repo.TakenAtRepository]
     * for the local-state refresh a caller needs afterwards, since this moves the
     * photo's position in the timeline. `Response<T>` for the same reason as
     * [deleteKey]/[patchDevice]: a validation failure (a malformed `takenAt`) is an
     * ordinary outcome the caller checks for. */
    @PATCH
    suspend fun patchTakenAt(
        @Url url: String,
        @Body body: PatchTakenAtRequest,
    ): Response<ResponseBody>

    /** Plan step 2.18: `GET /settings` in `api.md` — owner-level policy every client
     * reads before it acts, the same way it already needs `homeTz`. Currently just
     * [SettingsResponse.stripLocationOnUpload]. */
    @GET
    suspend fun getSettings(
        @Url url: String,
    ): SettingsResponse

    /** Plan step 2.18: `PATCH /settings` — v1 only accepts `stripLocationOnUpload`,
     * deliberately narrow (see `routes/settings.ts`'s own doc). `Response<T>` for the
     * same reason as [deleteKey]: a validation failure (an unrecognised field) is an
     * ordinary outcome the caller checks for. */
    @PATCH
    suspend fun patchSettings(
        @Url url: String,
        @Body body: PatchSettingsRequest,
    ): Response<ResponseBody>

    /** Plan step 2.14: `DELETE /account` in `api.md` — requires the caller to echo
     * back its own ownerId as an explicit confirmation. Retrofit's `@DELETE` refuses
     * to build a request with `@Body` at all ("Non-body HTTP method cannot contain
     * @Body" — a `RequestFactory` build-time failure, only surfaced by actually
     * calling this method, not by anything that compiles) even though HTTP itself
     * and OkHttp both allow a DELETE body and `routes/account.ts` requires one —
     * `@HTTP(hasBody = true)` is Retrofit's own documented escape hatch for exactly
     * this combination. `Response<T>` so the caller can distinguish a validation
     * failure (mistyped confirmation) from success without relying on `HttpException`. */
    @HTTP(method = "DELETE", path = "", hasBody = true)
    suspend fun deleteAccount(
        @Url url: String,
        @Body body: DeleteAccountRequest,
    ): Response<ResponseBody>
}

@Serializable
data class SessionBootstrapRequest(
    val homeTz: String? = null,
    val displayName: String? = null,
)

@Serializable
data class SessionBootstrapResponse(
    val userId: String,
    val ownerId: String,
    val created: Boolean,
)

@Serializable
data class KdfParamsDto(
    val alg: String,
    val m: String,
    val t: Int,
    val p: Int,
)

/** One `W#` item. Metadata-only entries (every wrap that isn't the one the caller
 * asked for by `wrapId`) simply have the unwrapping-material fields null — see
 * `toMeta` server-side in `routes/keys.ts`. */
@Serializable
data class KeyWrapDto(
    val wrapId: String,
    val kind: String,
    val label: String,
    val masterKeyVer: String,
    val rotatedAt: String? = null,
    val wrapAlg: String? = null,
    val wrappedKey: String? = null,
    val epk: String? = null,
    val credentialId: String? = null,
    val prfSalt: String? = null,
    val kdfSalt: String? = null,
    val kdfParams: KdfParamsDto? = null,
    val createdAt: String? = null,
    val lastUsedAt: String? = null,
)

@Serializable
data class KeysResponse(val wraps: List<KeyWrapDto>)

@Serializable
data class PostKeyWrapRequest(
    val kind: String,
    val label: String,
    val wrapAlg: String,
    val wrappedKey: String,
    val epk: String? = null,
    val credentialId: String? = null,
    val prfSalt: String? = null,
    val kdfSalt: String? = null,
    val kdfParams: KdfParamsDto? = null,
)

@Serializable
data class PostKeyWrapResponse(val wrapId: String, val masterKeyVer: String)

@Serializable
data class MasterKeyVersionResponse(val masterKeyVer: String, val rotatedAt: String)

@Serializable
data class PutHashSecretRequest(val encHashSecret: String, val hashSecretKeyId: String)

@Serializable
data class HashSecretResponse(val encHashSecret: String, val hashSecretKeyId: String)

/** The generic `{"error": "..."}` shape every non-`ApiError` response from the
 * Archivist API (not Cognito's) uses — see `src/lambda/api/index.ts`. */
@Serializable
data class ArchivistErrorBody(val error: String? = null)

@Serializable
data class ThumbDescriptorDto(val bytes: Long, val iv: String)

/** `src/lambda/api/routes/uploads.ts`'s `UploadBody`. [photoId] is this device's
 * candidate — see design.md's "Why the client gets to propose a photoId". [encIv] is
 * whole-object mode only (`encChunkSize == 0L`); left `null` for streaming mode, per
 * crypto-format.md, and kotlinx.serialization's default `encodeDefaults = false` then
 * drops it from the JSON entirely rather than sending an explicit `null` — matching
 * `uploads.ts`'s own "encIv is required for whole-object mode" check, not just
 * satisfying it by accident. */
@Serializable
data class PostUploadRequest(
    val path: String,
    val plainBytes: Long,
    val bytes: Long,
    val mime: String,
    val width: Int,
    val height: Int,
    val contentHash: String,
    val takenAt: String,
    val takenAtSrc: String,
    val tzOffsetMin: Int,
    val tzSrc: String,
    val deviceKey: String? = null,
    val exifEnc: String? = null,
    val exifIv: String? = null,
    val encDek: String,
    val encKeyId: String,
    val encIv: String? = null,
    val encChunkSize: Long,
    val thumbs: Map<String, ThumbDescriptorDto>? = null,
    /** The video preview clip's descriptor (video assets only) — same `{bytes, iv}` shape
     * as a thumbnail's; left `null` (and so dropped from the JSON) for a still. */
    val preview: ThumbDescriptorDto? = null,
    val reAddDeleted: Boolean? = null,
    val groupWith: String? = null,
    val noGroup: Boolean? = null,
    val photoId: String? = null,
    /** The on-device geocoded approximate location (design.md "Location"); left `null`,
     * and so dropped from the JSON, when the file has no usable coordinates. */
    val place: PlaceDto? = null,
)

/** `place`'s wire shape — `{cc, region?: {id, name}, locality?: {id, name}, src}` — as
 * `POST /uploads` validates it (api.md; `src/core/repo/places.ts`'s `parsePlace`). */
@Serializable
data class PlaceDto(
    val cc: String,
    val region: PlaceRefDto? = null,
    val locality: PlaceRefDto? = null,
    val sub: PlaceRefDto? = null,
    val spot: PlaceRefDto? = null,
    /** 1–3 entries when present; never sent empty (the server rejects `[]`). */
    val areas: List<PlaceRefDto>? = null,
    val feature: PlaceRefDto? = null,
    val src: String,
) {
    /** Most specific first, for display: "Le Planet, Argentière, Chamonix-Mont-Blanc". */
    val names: List<String> get() = listOfNotNull(spot?.name, sub?.name, locality?.name)

    companion object {
        /** Sent as the lookup returned it. `{cc, locality}` with no `region` is a valid
         * result (~460 GeoNames towns, e.g. Stanley, FK, have no admin1) and the server
         * accepts it (design.md "Location", "Validation"). */
        fun forUpload(place: Place): PlaceDto =
            PlaceDto(
                cc = place.cc,
                region = place.region?.let { PlaceRefDto(it.id, it.name) },
                locality = place.locality?.let { PlaceRefDto(it.id, it.name) },
                sub = place.sub?.let { PlaceRefDto(it.id, it.name) },
                spot = place.spot?.let { PlaceRefDto(it.id, it.name) },
                areas = place.areas.map { PlaceRefDto(it.id, it.name) }.ifEmpty { null },
                feature = place.feature?.let { PlaceRefDto(it.id, it.name) },
                src = place.src,
            )
    }
}

@Serializable
data class PlaceRefDto(val id: String, val name: String)

/** `PUT /photos/{photoId}/location`'s body. [place] has no default, so it is always sent,
 * as JSON `null` to clear (the server requires the key). [exifEnc]/[exifIv] are both set
 * or both left out (then omitted from the JSON). */
@Serializable
data class PutLocationRequest(
    val place: PlaceDto?,
    val exifEnc: String? = null,
    val exifIv: String? = null,
)

/** A note as the server stores it: base64 ciphertext and IV (crypto-format.md "Notes"). */
@Serializable
data class NoteCipherDto(val enc: String, val iv: String)

/** `PUT /photos/{photoId}/note`'s body. [note] has no default, so it is always sent, as
 * JSON `null` to clear (the server requires the key). [ifRev] is the `noteRev` read, 0
 * when the photo had no note. */
@Serializable
data class PutNoteRequest(val note: NoteCipherDto?, val ifRev: Int)

@Serializable
data class PutNoteResponse(val noteRev: Int)

/** One row of `GET /notes`: a live photo's encrypted note, with what decrypts it and
 * what orders it. */
@Serializable
data class NoteRowDto(
    val photoId: String,
    val takenAt: String,
    val tzOffsetMin: Int,
    val enc: String,
    val iv: String,
    val encDek: String,
    val encKeyId: String,
)

@Serializable
data class NotesPageResponse(
    val notes: List<NoteRowDto> = emptyList(),
    val total: Int = 0,
    val version: Long = 0,
    val next: String? = null,
)

@Serializable
data class PhotosBatchRequest(val photoIds: List<String>)

@Serializable
data class PhotosBatchResponse(
    val items: List<TimelineEntryDto> = emptyList(),
    val missing: List<String> = emptyList(),
)

/** `PUT /photos/{photoId}/location`'s answer: the place as stored, or null. */
@Serializable
data class PutLocationResponse(val place: PlaceDto? = null)

/** One `timelineEntryDto` entry (`dto.ts`), for `GET /photos`. Reuses
 * [fr.enry.archivist.data.local.db.ThumbEntry] directly rather than a parallel DTO
 * class — it's already `@Serializable` and its fields (`bucket`/`key`/`iv`/`bytes`)
 * are exactly the wire shape. `thumbs`' keys are the size ("256"/"1024"/"2048") as a
 * JSON object key, i.e. a string even though the server's own `ThumbMap` is keyed by
 * number — `TimelineRemoteMediator.kt`'s `toEntity()` parses it back to `Int`.
 * `status` is the lowercase wire value (`"processing"`/`"ready"`/`"failed"`), not
 * [fr.enry.archivist.data.local.db.AssetStatus]'s own uppercase enum names. */
@Serializable
data class TimelineEntryDto(
    val photoId: String,
    val takenAt: String,
    val thumbs: Map<String, fr.enry.archivist.data.local.db.ThumbEntry>,
    /** Absent for stills and for videos without a preview clip. */
    val preview: fr.enry.archivist.data.local.db.ThumbEntry? = null,
    val encDek: String,
    val encKeyId: String,
    val width: Int,
    val height: Int,
    val mime: String,
    val tzOffsetMin: Int,
    val status: String,
    /** `#META.place` (design.md "Location"); absent for photos with no location. */
    val place: PlaceDto? = null,
)

@Serializable
data class PhotosPageResponse(val items: List<TimelineEntryDto>, val cursor: String? = null)

/** `GET /photos/bounds` — see [ArchivistApi.getPhotosBounds]. */
@Serializable
data class PhotosBoundsResponse(val oldest: String? = null, val newest: String? = null)

/** `GET /photos/histogram`'s body. [days] is keyed `yyyy-mm-dd` in the *photo's* own
 * offset, matching [fr.enry.archivist.data.local.db.localDate] and therefore the grid's
 * own date headers; days with no photos are absent rather than zero. */
@Serializable
data class PhotosHistogramResponse(
    val days: Map<String, Int> = emptyMap(),
    val total: Int = 0,
    val version: Long = 0,
)

/** One country in `GET /places`. Its name is never sent: the client renders it from
 * [cc] in the viewer's own locale (design.md "Place vocabulary (query 16)"). */
@Serializable
data class PlaceCountryDto(val cc: String, val n: Int)

/** One region (`R#<admin1 key>`) in `GET /places`; [id] is the admin1 key, e.g. `JP.22`. */
@Serializable
data class PlaceRegionDto(val id: String, val name: String, val cc: String, val n: Int)

/** One named place (`L#<place id>`) in `GET /places`: a town or commune, or, from a
 * region pack, a village, hamlet, protected area or natural feature. [regionName] is
 * absent for a place with no GeoNames admin1 region (e.g. Stanley, FK). [kind] is
 * `locality`, `sub`, `spot`, `area` or `feature`, and absent on rows written before region
 * packs (all localities). [within] names the locality of a `sub`/`spot`/`feature` row. */
@Serializable
data class PlaceLocalityDto(
    val id: String,
    val name: String,
    val regionName: String? = null,
    val cc: String,
    val n: Int,
    val kind: String? = null,
    val within: String? = null,
)

/** `GET /places`' body (`routes/places.ts`), zero-count rows already filtered out. */
@Serializable
data class PlacesResponse(
    val countries: List<PlaceCountryDto> = emptyList(),
    val regions: List<PlaceRegionDto> = emptyList(),
    val localities: List<PlaceLocalityDto> = emptyList(),
    val total: Int = 0,
    val version: Long = 0,
)

/** One `facetEntryDto` entry (`dto.ts`): the same grid projection as
 * [TimelineEntryDto], minus `preview`/`place` (facet items carry neither), plus the
 * facet's own type and value. `thumbs` defaults empty for safety: a facet item written
 * before its asset's thumbnails were synced onto it has `{}`.
 *
 * `mime` and `status` default too, because the server doesn't send them: facet items
 * denormalise only what design.md's "`F#` facet items" lists (`places.ts`
 * `facetDenormOf`), so `dto.ts` passes through `undefined` and the JSON omits both.
 * Requiring them crashed the app on the first place search against dev (2026-11-14).
 * Nothing in the result grid reads `mime`; the detail screen takes it from
 * `GET /photos/{id}`. */
@Serializable
data class FacetEntryDto(
    val photoId: String,
    val facetType: String,
    val facetValue: String,
    val takenAt: String,
    val thumbs: Map<String, fr.enry.archivist.data.local.db.ThumbEntry> = emptyMap(),
    val encDek: String,
    val encKeyId: String,
    val width: Int = 0,
    val height: Int = 0,
    val mime: String = "",
    val tzOffsetMin: Int = 0,
    val status: String = "ready",
)

@Serializable
data class FacetPageResponse(val items: List<FacetEntryDto>, val cursor: String? = null)

/** The subset of `MetaItem` (`src/core/items.ts`) plan step 2.12 needs, plus (`stem`
 * through `deletedBy`) the rest of what the "Details" menu action shows — see
 * [ArchivistApi.getPhoto]'s doc for why this doesn't declare the item's full field set
 * even now. [exifEnc]/[exifIv] are absent for an asset that had no EXIF worth
 * encrypting ([fr.enry.archivist.domain.ExifBlob.from] returns null in that case),
 * which is exactly the "photo lacking EXIF" case plan step 2.12's "Done when" names.
 * [deletedAt]/[deletedBy] are here for parity with `inspect_photo.py`'s own dump, not
 * because `DetailScreen` is reachable for a trashed asset today. */
@Serializable
data class PhotoMetaDto(
    val photoId: String,
    val stem: String,
    val primaryRend: String? = null,
    val renditions: Int,
    val mime: String,
    val width: Int,
    val height: Int,
    val encDek: String,
    val encKeyId: String,
    val takenAt: String,
    val tzOffsetMin: Int,
    val takenAtSrc: String,
    val tzSrc: String,
    val deviceKey: String? = null,
    val uploadedAt: String,
    val groupSrc: String,
    val status: String,
    val deletedAt: String? = null,
    val deletedBy: String? = null,
    val exifEnc: String? = null,
    val exifIv: String? = null,
    /** `#META.place` (design.md "Location"); absent for photos with no location. */
    val place: PlaceDto? = null,
    /** The encrypted note (design.md "Notes"): absent when there is none. */
    val noteEnc: String? = null,
    val noteIv: String? = null,
    /** Absent until the first note write; 0 is what `PUT …/note` takes then. */
    val noteRev: Int = 0,
)

/** The subset of `RenditionItem` (`src/core/items.ts`) plan step 2.12 needs, plus
 * [contentHash]/[addedAt] for the "Details" menu action ([s3Key] already carries the
 * `raw/` prefix `strip_media_prefix` (terraform/cloudfront.tf) strips at the edge, so
 * `"$apiBase-less-host/media/$s3Key"` (see
 * [fr.enry.archivist.data.repo.PhotoDetailRepository]) is the exact CloudFront URL —
 * same relationship [fr.enry.archivist.crypto.EncryptedThumbRef.url] has to `th/`
 * keys). */
@Serializable
data class RenditionDto(
    val renditionId: String,
    val role: String,
    val path: String,
    val ext: String,
    val mime: String,
    val s3Key: String,
    val contentHash: String,
    val bytes: Long,
    val plainBytes: Long,
    val width: Int,
    val height: Int,
    val encIv: String? = null,
    val encChunkSize: Long,
    val addedAt: String,
)

/** One `F#` item from `GET /photos/{photoId}`'s `facets` — only the fields the Details
 * dialog shows; [confidence]/[labelSrc] are `LABEL`-only. */
@Serializable
data class FacetDto(
    val facetType: String,
    val facetValue: String,
    val confidence: Double? = null,
    val labelSrc: String? = null,
)

@Serializable
data class PhotoDetailResponse(
    val meta: PhotoMetaDto,
    val renditions: List<RenditionDto>,
    val facets: List<FacetDto> = emptyList(),
)

/** `POST /photos/{photoId}/thumbs`'s body — one [ThumbDescriptorDto] per size being
 * repaired, keyed the same string-size way as [PostUploadRequest.thumbs]. Only the
 * sizes actually included are touched server-side; the rest of `#META.thumbs` is left
 * alone (api.md). */
@Serializable
data class PostPhotoThumbsRequest(
    val thumbs: Map<String, ThumbDescriptorDto>? = null,
    /** The video preview clip, repaired alongside (or instead of) the stills. */
    val preview: ThumbDescriptorDto? = null,
)

@Serializable
data class PostPhotoThumbsResponse(
    val thumbUploads: Map<String, String> = emptyMap(),
    val previewUpload: String? = null,
)

@Serializable
data class PostRenditionReplaceRequest(
    val contentHash: String,
    val plainBytes: Long,
    val bytes: Long,
    val mime: String,
    val width: Int,
    val height: Int,
    val encIv: String? = null,
    val encChunkSize: Long,
)

@Serializable
data class PostRenditionReplaceResponse(val uploadUrl: String)

/** `GET /photos/{photoId}`'s body, decoded as the same [TimelineEntryDto] shape `GET
 * /photos` itself returns — see [ArchivistApi.getPhotoAsTimelineEntry]'s own doc for
 * why. Ignoring the response's other top-level fields (`renditions`, `facets`) is
 * exactly what `PhotoDetailResponse`/`PhotoMetaDto` already do for the reverse
 * subset, just the other way around. */
@Serializable
data class PhotoAsTimelineEntryResponse(val meta: TimelineEntryDto)

/** One `GET /trash` entry (`routes/photos.ts`'s `getTrash`) — the same shape as
 * [TimelineEntryDto] plus, when the asset's primary rendition has a `HASH` pointer with
 * a non-zero `blockedAttempts`, the three fields that back plan step 2.13's warning:
 * *"N attempts to re-upload this from &lt;lastAttemptBy&gt; — delete it there too, or it
 * returns."* All three are absent together (never partially) — see `getTrash`'s own
 * `if (!ptr?.blockedAttempts) return dto` short-circuit. */
@Serializable
data class TrashEntryDto(
    val photoId: String,
    val takenAt: String,
    val thumbs: Map<String, fr.enry.archivist.data.local.db.ThumbEntry>,
    val encDek: String,
    val encKeyId: String,
    val width: Int,
    val height: Int,
    val mime: String,
    val tzOffsetMin: Int,
    val status: String,
    val blockedAttempts: Int? = null,
    val lastAttemptAt: String? = null,
    val lastAttemptBy: String? = null,
)

@Serializable
data class TrashPageResponse(val items: List<TrashEntryDto>, val cursor: String? = null)

/** One `D#<deviceKey>` item (`GET /devices` in api.md, `DeviceItem` in `items.ts`).
 * [tzOffsetMin] absent means "no default set" — same convention as the wire item
 * itself, per design.md's "Device config items". */
@Serializable
data class DeviceDto(
    val deviceKey: String,
    val label: String,
    val tzOffsetMin: Int? = null,
    val firstSeenAt: String,
    val photoCount: Int,
)

@Serializable
data class DevicesResponse(val devices: List<DeviceDto>)

/** Deliberately no default values on either field — see [ArchivistApi.patchDevice]'s
 * doc for why: a defaulted `tzOffsetMin: Int? = null` would make kotlinx.serialization
 * drop it from the request body whenever the caller's value is `null` (its own
 * declared default), making "clear the default" indistinguishable from "leave it
 * alone" on the wire. Both fields are therefore required, and
 * [fr.enry.archivist.data.repo.DeviceRepository] always supplies both from its current
 * view of the device rather than a partial patch. */
@Serializable
data class PatchDeviceRequest(val label: String, val tzOffsetMin: Int?)

/** `takenAt` a UTC ISO-8601 instant (`toIsoUtc` format), `tzOffsetMin` in minutes —
 * see `routes/photos.ts`'s `patchTakenAt` for the exact validation. */
@Serializable
data class PatchTakenAtRequest(val takenAt: String, val tzOffsetMin: Int)

/** `DELETE /account` in api.md — the caller must echo back its own ownerId as an
 * explicit "type it to confirm". */
@Serializable
data class DeleteAccountRequest(val confirmOwnerId: String)

/** `GET /settings` in api.md — the non-secret subset of the owner's `#SETTINGS` item.
 * [stripLocationOnUpload] defaults `false` server-side when the attribute was never
 * written (an owner who bootstrapped before plan step 1.17 existed), so this always
 * comes back a concrete boolean, never absent. */
@Serializable
data class SettingsResponse(
    val homeTz: String,
    val displayName: String? = null,
    val stripLocationOnUpload: Boolean = false,
)

/** `PATCH /settings` in api.md — v1 only accepts this one field. */
@Serializable
data class PatchSettingsRequest(val stripLocationOnUpload: Boolean)

@Serializable
data class OriginalUploadDto(val url: String)

/** Every shape `postUpload` (server-side) can return, collapsed into one class with
 * variant-specific fields left null — same pattern as [KeyWrapDto]. See
 * `routes/uploads.ts` for which fields are set together:
 * - `duplicate`/`trashed`/`restored`/`skipped` — no upload needed, nothing to encrypt.
 * - `created`/`resumed`/`encDek`/`encKeyId`/`originalUpload`/`thumbUploads` — proceed;
 *   see [fr.enry.archivist.data.repo.UploadRepository] for exactly how the three
 *   combinations of `created`/`resumed` change what gets (re-)encrypted and PUT. */
@Serializable
data class PostUploadResponse(
    val photoId: String? = null,
    val renditionId: String? = null,
    val duplicate: Boolean? = null,
    val trashed: Boolean? = null,
    val restored: Boolean? = null,
    val skipped: Boolean? = null,
    val created: Boolean? = null,
    val resumed: Boolean? = null,
    /** Attach-only: whether this rendition just became the asset's primary one.
     * The server persists `#META.thumbs` to match exactly when this is true, so
     * it's now both safe and necessary for the client to also PUT to
     * [thumbUploads] — see [fr.enry.archivist.data.repo.UploadRepository]. Absent
     * (null) on the `created`/`resumed` shapes, where it's meaningless. */
    val becomesPrimary: Boolean? = null,
    val encDek: String? = null,
    val encKeyId: String? = null,
    /** Set only when [resumed] is true — the rendition's own `encIv`/`encChunkSize`
     * were fixed by whichever attempt's transaction actually committed and are never
     * rewritten afterwards, so a resuming client must reuse them exactly rather than
     * generating fresh ones (see "Resuming an interrupted upload" in design.md). */
    val encIv: String? = null,
    val encChunkSize: Long? = null,
    val originalUpload: OriginalUploadDto? = null,
    val thumbUploads: Map<String, String>? = null,
    /** Present only when the request carried a `preview` descriptor and the server will
     * keep it (never for a non-primary attach) — PUT the encrypted clip here. */
    val previewUpload: String? = null,
)
