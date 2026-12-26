package io.fluxreader.app.audio

import java.util.UUID

/** A tree read grant is shared by all files below it. A folder is not a copy. */
data class AudioFolder(val tree: String, val name: String, val destination: String)

internal data class AudioFile(
    val uri: String,
    val document: String,
    val name: String,
    val path: String,
    val fingerprint: String,
    val size: Long,
    val modified: Long,
)

internal data class AudioScan(
    val source: AudioFolder?,
    val files: List<AudioFile>,
    val skipped: Int = 0,
    val unavailable: Boolean = false,
)

internal data class AudioMerge(
    val entries: List<AudiobookEntry>,
    val added: Int,
    val missing: Int,
    val restored: Int,
)

/** Only the same real directory forms an automatic chapter queue. */
internal object AudiobookCatalog {
    private val tokens = Regex("[0-9]+|[^0-9]+")
    private fun natural(a: String, b: String): Int {
        val left = tokens.findAll(a).iterator()
        val right = tokens.findAll(b).iterator()
        while (left.hasNext() && right.hasNext()) {
            val x = left.next().value
            val y = right.next().value
            val byPart = if (x[0] in '0'..'9' && y[0] in '0'..'9') {
                val m = x.trimStart('0')
                val n = y.trimStart('0')
                m.length.compareTo(n.length).takeIf { it != 0 } ?: m.compareTo(n)
            } else x.compareTo(y, ignoreCase = true)
            if (byPart != 0) return byPart
        }
        return left.hasNext().compareTo(right.hasNext())
    }

    private val byChapter = Comparator<AudiobookEntry> { a, b ->
        natural(a.sourcePath, b.sourcePath).takeIf { it != 0 }
            ?: natural(a.name, b.name).takeIf { it != 0 }
            ?: a.name.compareTo(b.name)
    }

    fun chapters(entries: List<AudiobookEntry>, activeId: String?): List<AudiobookEntry> {
        val active = entries.find { it.id == activeId } ?: return emptyList()
        if (active.tree.isBlank()) return listOf(active)
        return entries.filter { it.tree == active.tree && it.sourcePath == active.sourcePath }.sortedWith(byChapter)
    }

    /** Identify lost files before considering alternate locations from other
     * trees. Recovery must not depend on which tree was picked first. */
    fun markUnavailable(entries: List<AudiobookEntry>, scans: List<AudioScan>): List<AudiobookEntry> {
        val scanned = scans.mapNotNull { scan ->
            scan.source?.tree?.let { tree -> tree to scan.files.mapTo(hashSetOf()) { it.fingerprint } }
        }.toMap()
        if (scanned.isEmpty()) return entries
        return entries.map { track ->
            val present = scanned[track.tree]
            if (present != null && track.fingerprint.isNotBlank() && track.fingerprint !in present) {
                track.copy(missing = true)
            } else track
        }
    }

    /** Merge against the latest state, so playback and moves during IO keep their checkpoints. */
    fun merge(current: List<AudiobookEntry>, scan: AudioScan): AudioMerge {
        val tree = scan.source?.tree.orEmpty()
        val records = current.associateByTo(linkedMapOf()) { it.id }
        val byDocument = current.associateByTo(mutableMapOf()) { it.document }
        val byHash = current.filter { it.fingerprint.isNotBlank() }.associateByTo(mutableMapOf()) { it.fingerprint }
        val seen = hashSetOf<String>()
        var added = 0
        var restored = 0
        // Prefer the existing physical file over a duplicate of it, irrespective
        // of provider enumeration order. This also keeps chapter names stable.
        val preferred = scan.files.sortedWith(compareBy({ it.document !in byDocument }, { it.name.lowercase() }))
        for (file in preferred) {
            val direct = byDocument[file.document]
            // A changed file at the same path may be a different edition. Never
            // silently transfer a position if the previous content is known.
            val old = byHash[file.fingerprint] ?: direct?.takeIf {
                it.fingerprint.isBlank() || it.fingerprint == file.fingerprint
            }
            if (old != null && !seen.add(old.id)) continue
            if (old != null && tree.isBlank() && !old.missing && old.document != file.document) continue
            if (old != null && old.tree != tree && !old.missing &&
                (tree.isBlank() || old.tree.isNotBlank())) continue
            val base = old ?: AudiobookEntry(
                id = UUID.randomUUID().toString(), uri = file.uri, name = file.name, folderPath = file.path,
            ).also { added++ }
            if (old?.missing == true) restored++
            val updated = base.copy(
                uri = file.uri, document = file.document, name = file.name, tree = tree,
                sourcePath = file.path, missing = false, fingerprint = file.fingerprint,
                size = file.size, modified = file.modified,
                folderPath = if (old != null && old.folderPath != old.sourcePath) old.folderPath else file.path,
            )
            records[updated.id] = updated
            seen += updated.id
            byDocument[file.document] = updated
            byHash[file.fingerprint] = updated
        }
        if (tree.isBlank()) return AudioMerge(records.values.toList(), added, 0, restored)
        val members = records.values.filter { it.tree == tree }.map {
            if (it.id in seen || it.missing) it else it.copy(missing = true)
        }.sortedWith(byChapter)
        val all = records.values.filter { it.tree != tree } + members
        return AudioMerge(all, added, members.count { it.missing }, restored)
    }
}
