package io.fluxreader.app.audio

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import io.fluxreader.app.data.LibraryFolderTree
import io.fluxreader.app.data.queryTreeChildren
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Direct selections and a tree child can name the very same document. */
internal fun audioDocumentKey(uri: Uri): String = runCatching {
    "${uri.authority}/${DocumentsContract.getDocumentId(uri)}"
}.getOrDefault(uri.toString())

internal class AudioFolderScanner(
    private val context: Context,
    existing: List<AudiobookEntry>,
    private val progress: (String) -> Unit,
) {
    private val previous = existing.filterNot { it.missing }.associateBy { it.document }
    private val resolver = context.contentResolver
    private val buffer = ByteArray(128 * 1024)

    private fun displayName(uri: Uri): String? = resolver.query(
        uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
    )?.use { if (it.moveToFirst()) it.getString(0) else null }

    private fun segment(raw: String): String = raw.replace('/', ' ').replace('\\', ' ').trim()
        .take(120).takeUnless { it.isBlank() || it == "." || it == ".." } ?: "Аудио"

    suspend fun selected(uris: List<Uri>, destination: String): AudioScan {
        val files = mutableListOf<AudioFile>()
        for (uri in uris.distinct()) {
            currentCoroutineContext().ensureActive()
            try {
                val name = displayName(uri) ?: continue
                if (AudiobookFormatPolicy.isAccepted(name)) files += read(uri, name, destination, null, 0)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Inaccessible files are counted below; keep the rest of the selection.
            }
        }
        return AudioScan(null, files, uris.size - files.size)
    }

    private data class Level(val id: String, val path: String, val depth: Int)

    suspend fun folder(tree: Uri, destination: String, old: AudioFolder?): AudioScan {
        val root = DocumentsContract.getTreeDocumentId(tree)
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(tree, root)
        val name = segment(displayName(rootUri) ?: error("Папка недоступна"))
        val source = old ?: AudioFolder(tree.toString(), name, LibraryFolderTree.join(destination, name))
        val queue = ArrayDeque<Level>()
        queue.add(Level(root, source.destination, 0))
        val visited = hashSetOf(root)
        val files = mutableListOf<AudioFile>()
        var remaining = 20_000
        var skipped = 0
        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val level = queue.removeFirst()
            progress(level.path)
            val children = context.queryTreeChildren(tree, level.id, remaining + 1)
            remaining -= children.size
            require(remaining >= 0) { "В папке больше 20 000 объектов. Выберите подпапку." }
            for (file in children) {
                currentCoroutineContext().ensureActive()
                if (!visited.add(file.documentId)) continue
                if (file.mimeType == Document.MIME_TYPE_DIR) {
                    require(level.depth < 64) { "Слишком много уровней вложенности" }
                    queue += Level(file.documentId, LibraryFolderTree.join(level.path, segment(file.name)), level.depth + 1)
                } else if (AudiobookFormatPolicy.isAccepted(file.name)) {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, file.documentId)
                    try {
                        files += read(uri, file.name, level.path, file.size, file.modified)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        skipped++
                    }
                }
            }
        }
        return AudioScan(source, files, skipped)
    }

    private suspend fun read(uri: Uri, name: String, path: String, expected: Long?, modified: Long): AudioFile {
        progress(name)
        val key = audioDocumentKey(uri)
        val cached = previous[key]
        val hash: String
        var bytes = 0L
        resolver.openInputStream(uri)?.use { input ->
            // Most audiobook chapters are large. Reuse an existing signature only
            // when the provider supplies both reliable metadata fields.
            if (cached != null && cached.fingerprint.isNotBlank() && modified > 0 &&
                cached.modified == modified && expected != null && cached.size == expected) {
                require(input.read() >= 0)
                bytes = expected
                hash = cached.fingerprint
            } else {
                val digest = MessageDigest.getInstance("SHA-256")
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                    bytes += n
                }
                require(bytes > 0 && (expected == null || bytes == expected))
                hash = digest.digest().joinToString("") { "%02x".format(it) }
            }
        } ?: error("Не удалось открыть аудиофайл")
        return AudioFile(uri.toString(), key, name, path, hash, bytes, modified)
    }
}
