package io.fluxreader.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** The system tree and the destination inside the library are independent. */
data class MainFolder(val tree: Uri, val name: String, val destination: String)

/** Only the first successful folder import or an explicit change selects a tree. */
internal class MainFolderStore(context: Context, libraryFolders: List<String>, private val trees: SharedTreeAccess) {
    private val resolver = context.contentResolver
    private val state = File(context.filesDir, "library-main-folder.json")
    private val current = MutableStateFlow(load(libraryFolders))
    val source = current.asStateFlow()
    init {
        trees.books = current.value?.tree
        // Make the one-time migration durable before an audio folder can share
        // the grant. Otherwise its ownership would become ambiguous on restart.
        if (current.value != null && !state.exists()) runCatching { set(current.value) }
    }

    private fun load(folders: List<String>): MainFolder? = runCatching {
        if (state.exists()) {
            val obj = JSONObject(AtomicFile(state).readFully().decodeToString())
            if (!obj.has("tree")) return@runCatching null
            return@runCatching MainFolder(
                Uri.parse(obj.getString("tree")).also { require(DocumentsContract.isTreeUri(it)) },
                obj.getString("name"),
                LibraryFolderTree.normalize(obj.getString("destination")).also { require(it.isNotBlank()) },
            )
        }
        // alpha.112 persisted read grants without their virtual destinations. Only
        // migrate an unambiguous Storage Access Framework volume/path match. We
        // never query providers at startup or scan until the reader asks.
        val tree = resolver.persistedUriPermissions.singleOrNull {
            it.isReadPermission && DocumentsContract.isTreeUri(it.uri) && it.uri !in trees.audio
        }?.uri ?: return@runCatching null
        if (tree.authority != "com.android.externalstorage.documents") return@runCatching null
        val name = DocumentsContract.getTreeDocumentId(tree).substringAfter(':').substringAfterLast('/')
        val destination = folders.singleOrNull { LibraryFolderTree.name(it) == name } ?: return@runCatching null
        MainFolder(tree, name, destination)
    }.getOrNull()

    fun retain(tree: Uri): Boolean = runCatching {
        resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }
    }.getOrDefault(false)

    fun release(tree: Uri) {
        trees.releaseUnused(tree)
    }

    @Synchronized
    fun set(next: MainFolder?) {
        val previous = current.value
        val json = JSONObject().apply {
            if (next != null) {
                put("tree", next.tree.toString())
                put("name", next.name)
                put("destination", next.destination)
            }
        }
        // An empty record deliberately suppresses legacy auto-detection after unlinking.
        writeLibraryFile(state, json.toString())
        trees.books = next?.tree
        current.value = next
        if (previous != null && previous.tree != next?.tree) release(previous.tree)
    }

    @Synchronized
    fun remap(from: String, to: String, deleted: Boolean = false) {
        val root = current.value ?: return
        if (!LibraryFolderTree.isSameOrDescendant(root.destination, from)) return
        val path = LibraryFolderTree.replacePrefix(root.destination, from, to)
        if (deleted && root.destination == from) set(null)
        else set(root.copy(destination = path))
    }
}

/** A storage error must leave the previous catalog intact, including bookmarks. */
internal fun writeLibraryFile(file: File, text: String) {
    val atomic = AtomicFile(file)
    val stream = atomic.startWrite()
    try {
        stream.write(text.encodeToByteArray())
        atomic.finishWrite(stream)
    } catch (failure: Throwable) {
        atomic.failWrite(stream)
        throw failure
    }
}

/** Android owns one read grant per tree even if both libraries use it. */
class SharedTreeAccess(private val context: Context) {
    @Volatile internal var books: Uri? = null
    @Volatile internal var audio: Set<Uri> = emptySet()

    internal fun releaseUnused(tree: Uri) {
        if (tree == books || tree in audio) return
        runCatching {
            context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}

internal data class TreeEntry(
    val documentId: String,
    val name: String,
    val mimeType: String,
    val size: Long?,
    val modified: Long,
)

internal suspend fun Context.queryTreeChildren(treeUri: Uri, parentDocumentId: String, limit: Int): List<TreeEntry> {
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
    val projection = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
    )
    return buildList {
        contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            require(idIndex >= 0 && nameIndex >= 0 && mimeIndex >= 0) {
                "Провайдер файлов вернул неполные сведения о папке"
            }
            val modifiedIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            check(cursor.extras.getString(DocumentsContract.EXTRA_ERROR).isNullOrEmpty()) { "Ошибка чтения папки" }
            check(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) { "Папка ещё загружается" }
            while (size < limit && cursor.moveToNext()) {
                currentCoroutineContext().ensureActive()
                val id = cursor.getString(idIndex).orEmpty()
                if (id.isBlank()) continue
                add(
                    TreeEntry(
                        documentId = id,
                        name = cursor.getString(nameIndex).orEmpty().ifBlank { "Без имени" },
                        mimeType = cursor.getString(mimeIndex).orEmpty(),
                        modified = if (modifiedIndex < 0 || cursor.isNull(modifiedIndex)) 0 else cursor.getLong(modifiedIndex),
                        size = if (sizeIndex < 0 || cursor.isNull(sizeIndex)) null else cursor.getLong(sizeIndex).takeIf { it > 0 },
                    ),
                )
            }
        } ?: error("Провайдер файлов не вернул содержимое папки")
    }
}
