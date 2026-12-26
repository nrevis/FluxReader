package io.fluxreader.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** The system tree and the destination inside the library are independent. */
data class MainFolder(val tree: Uri, val name: String, val destination: String)

/** Only the first successful folder import or an explicit change selects a tree. */
internal class MainFolderStore(context: Context, libraryFolders: List<String>) {
    private val resolver = context.contentResolver
    private val state = File(context.filesDir, "library-main-folder.json")
    private val current = MutableStateFlow(load(libraryFolders))
    val source = current.asStateFlow()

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
            it.isReadPermission && DocumentsContract.isTreeUri(it.uri)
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
        runCatching { resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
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
