// Shapes GSI-projected entries into API response bodies, recovering the fields
// the projection itself doesn't carry (photoId, facetType/facetValue, takenAt)
// from the key. See "GridProjectionFields" in core/items.ts.
import { photoIdFromMediaPk, parseFacetGsiPk, parseSortKey } from "@archivist/core/keys";
import type { FacetEntry, MetaItem, TimelineEntry } from "@archivist/core/items";

export function timelineEntryDto(item: TimelineEntry) {
  return {
    photoId: photoIdFromMediaPk(item.pk),
    takenAt: parseSortKey(item.timelineSk).timestamp,
    thumbs: item.thumbs,
    ...(item.preview ? { preview: item.preview } : {}),
    ...(item.place ? { place: item.place } : {}),
    encDek: item.encDek,
    encKeyId: item.encKeyId,
    width: item.width,
    height: item.height,
    mime: item.mime,
    tzOffsetMin: item.tzOffsetMin,
    status: item.status,
  };
}

export function facetEntryDto(item: FacetEntry) {
  const { type, value } = parseFacetGsiPk(item.facetPk);
  return {
    photoId: photoIdFromMediaPk(item.pk),
    facetType: type,
    facetValue: value,
    takenAt: parseSortKey(item.facetSk).timestamp,
    thumbs: item.thumbs,
    encDek: item.encDek,
    encKeyId: item.encKeyId,
    width: item.width,
    height: item.height,
    mime: item.mime,
    tzOffsetMin: item.tzOffsetMin,
    status: item.status,
  };
}

/** A `#META` item read directly (`POST /photos/batch`) in the same shape as
 * [timelineEntryDto], so a client renders it with the same code. */
export function metaEntryDto(item: MetaItem) {
  return {
    photoId: item.photoId,
    takenAt: item.takenAt,
    thumbs: item.thumbs,
    ...(item.preview ? { preview: item.preview } : {}),
    ...(item.place ? { place: item.place } : {}),
    encDek: item.encDek,
    encKeyId: item.encKeyId,
    width: item.width,
    height: item.height,
    mime: item.mime,
    tzOffsetMin: item.tzOffsetMin,
    status: item.status,
  };
}
