package fr.enry.archivist.domain

/** One decrypted note, folded for matching ([PlaceFold.fold]): what note search holds in
 * memory. The text itself is never kept, only its folded form. */
data class NoteIndexEntry(
    val photoId: String,
    val takenAt: String,
    val folded: String,
)

/**
 * Note search (design.md "Notes", "Searching"): [query] folded the way place search folds,
 * split on whitespace, and a note matches when it contains **every** word as a substring.
 * One word behaves exactly like place search; "beach mum" finds "Mum at the beach".
 *
 * The matches, newest first by `(takenAt, photoId)`, the timeline's order. Empty for a
 * blank query: notes have no quick picks.
 */
fun matchNotes(
    entries: Collection<NoteIndexEntry>,
    query: String,
): List<NoteIndexEntry> {
    val words = noteQueryWords(query)
    if (words.isEmpty()) return emptyList()
    return entries
        .filter { e -> words.all { e.folded.contains(it) } }
        .sortedWith(compareByDescending<NoteIndexEntry> { it.takenAt }.thenByDescending { it.photoId })
}

/** [query]'s folded words. The folded query doubles as the note stream's identity, so two
 * spellings that fold alike ("Étienne", "etienne") share one stream. */
fun noteQueryWords(query: String): List<String> = PlaceFold.fold(query).split(' ').filter { it.isNotEmpty() }
