package io.fluxreader.app.audio

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import androidx.core.net.toUri
import io.fluxreader.app.data.SharedTreeAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** SAF-backed audiobooks: no unbounded copy of large M4B/MP3 files into app storage. */
data class AudiobookEntry(
    val id: String,
    val uri: String,
    val name: String,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val folderPath: String = "",
    val tree: String = "",
    val sourcePath: String = folderPath,
    val document: String = uri,
    val fingerprint: String = "",
    val size: Long = 0,
    val modified: Long = 0,
    val missing: Boolean = false,
    val linkedFolders: List<String> = emptyList(),
) {
    val paths: List<String> get() = (listOf(folderPath) + linkedFolders).distinct()
}

data class AudiobookState(
    val entries: List<AudiobookEntry> = emptyList(),
    val folders: List<AudioFolder> = emptyList(),
    val activeId: String? = null,
    val loading: Boolean = false,
    val playing: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val error: String? = null,
)

class AudiobookController(
    private val context: Context,
    private val trees: SharedTreeAccess = SharedTreeAccess(context),
) {
    private val prefs = context.getSharedPreferences("audiobook_library_v1", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(restoredState())
    init { syncTreeAccess() }
    val state: StateFlow<AudiobookState> = _state.asStateFlow()
    private var player: MediaPlayer? = null
    private var lastSavedAt = 0L

    private val progressPoll = object : Runnable {
        override fun run() {
            val current = _state.value
            if (!current.playing) return
            val pos = runCatching { player?.currentPosition?.toLong() }.getOrNull() ?: current.positionMs
            _state.value = current.copy(positionMs = pos)
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastSavedAt >= 5_000L) {
                savePosition(pos)
                lastSavedAt = now
            }
            handler.postDelayed(this, 500L)
        }
    }

    /** Collect an immutable snapshot on IO. Merge only once back on the player thread. */
    suspend fun import(
        uris: List<Uri>,
        folderPath: String = "",
        tree: Uri? = null,
        progress: (String) -> Unit = {},
    ): String {
        val before = _state.value
        val path = AudiobookFolderPolicy.normalize(folderPath)
        val scans = withContext(Dispatchers.IO) {
            val scanner = AudioFolderScanner(context, before.entries, progress)
            when {
                uris.isNotEmpty() -> listOf(scanner.selected(uris, path))
                tree != null -> {
                    val previous = before.folders.find { it.tree == tree.toString() }
                    listOf(scanner.folder(tree, path, previous))
                }
                else -> before.folders.map { saved ->
                    try {
                        scanner.folder(saved.tree.toUri(), path, saved)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        AudioScan(saved, emptyList(), unavailable = true)
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
        if (tree != null && !retain(tree)) error("Android не сохранил доступ. Выберите папку на устройстве или SD-карте.")
        val latest = _state.value
        var next = latest.copy(entries = AudiobookCatalog.markUnavailable(latest.entries, scans))
        var added = 0
        var restored = 0
        var skipped = 0
        val previousDirect = next.entries.filter { it.tree.isEmpty() }.map { it.uri }.toSet()
        for (scan in scans) {
            val source = scan.source
            val granted = if (source != null) scan.files else scan.files.filter { item ->
                item.uri in previousDirect || retain(item.uri.toUri())
            }
            val merge = AudiobookCatalog.merge(next.entries, scan.copy(files = granted))
            val denied = scan.files.size - granted.size
            val entries = merge.entries
            if (source == null) {
                val used = entries.map { it.uri }.toSet()
                granted.filter { it.uri !in used }.forEach { trees.releaseUnused(it.uri.toUri()) }
            }
            val folders = if (source == null || next.folders.any { it.tree == source.tree }) next.folders else next.folders + source
            next = next.copy(entries = entries, folders = folders, error = null)
            added += merge.added
            skipped += scan.skipped + denied
            restored += merge.restored
        }
        val scannedTrees = scans.mapNotNull { it.source?.tree }.toSet()
        val missing = next.entries.count { it.missing && it.tree in scannedTrees }
        val selected = next.entries.firstOrNull { it.id == next.activeId }
        if (selected?.missing == true) {
            stopPlayer()
            prefs.edit { putLong("position:${selected.id}", next.positionMs) }
            next = next.copy(playing = false, loading = false,
                entries = next.entries.map {
                    if (it.id == selected.id) it.copy(positionMs = next.positionMs) else it
                })
        }
        _state.value = next
        persist()
        syncTreeAccess()
        val currentDirect = next.entries.map { it.uri }.toSet()
        // A stand-alone grant may have been replaced by a tree grant for this exact file.
        (previousDirect - currentDirect).forEach { trees.releaseUnused(it.toUri()) }
        return buildString {
            when {
                scans.any { it.unavailable } -> append("Папка недоступна. Проверьте носитель или выберите её заново.")
                added > 0 -> append("Добавлено аудиофайлов: ").append(added)
                skipped > 0 -> append("Аудиофайлы не добавлены")
                else -> append("Новых аудиофайлов нет")
            }
            if (restored > 0) append(" · снова доступны ").append(restored)
            if (missing > 0) append(" · недоступно ").append(missing)
            if (skipped > 0) append(" · пропущено ").append(skipped)
        }
    }

    private fun retain(uri: Uri): Boolean = runCatching {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        true
    }.getOrDefault(false)

    fun stopUpdating(tree: String) {
        _state.value = _state.value.copy(folders = _state.value.folders.filterNot { it.tree == tree })
        persist()
        syncTreeAccess()
    }

    private fun syncTreeAccess() {
        val previous = trees.audio
        trees.audio = (_state.value.entries.map { it.tree } + _state.value.folders.map { it.tree })
            .filter { it.isNotBlank() }.map { it.toUri() }.toSet()
        (previous - trees.audio).forEach { trees.releaseUnused(it) }
    }

    fun chapter(delta: Int) {
        val state = _state.value
        val queue = AudiobookCatalog.chapters(state.entries, state.activeId)
        val index = queue.indexOfFirst { it.id == state.activeId }
        if (index >= 0) queue.getOrNull(index + delta)?.let { play(it.id) }
    }

    fun play(id: String) {
        if (id == _state.value.activeId && player != null) { resume(); return }
        val entry = _state.value.entries.firstOrNull { it.id == id } ?: return
        if (entry.missing && entry.tree.isNotBlank()) {
            _state.value = _state.value.copy(error = "Глава недоступна. Подключите носитель и обновите папки.")
            return
        }
        pause()
        stopPlayer()
        _state.value = _state.value.copy(activeId = id, loading = true, playing = false,
            positionMs = entry.positionMs, durationMs = entry.durationMs, error = null)
        prefs.edit { putString("active", id) }
        val preparedPlayer = MediaPlayer()
        player = preparedPlayer
        try {
            preparedPlayer.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            preparedPlayer.setDataSource(context, entry.uri.toUri())
            preparedPlayer.setOnPreparedListener { ready ->
                if (player !== ready) return@setOnPreparedListener
                val length = ready.duration.coerceAtLeast(0).toLong()
                val desired = entry.positionMs.coerceIn(0L, (length - 1_000L).coerceAtLeast(0L))
                _state.value = _state.value.copy(durationMs = length, positionMs = desired)
                updateEntry(entry.id, desired, length)
                fun startAtBookmark() {
                    if (player !== ready) return
                    _state.value = _state.value.copy(loading = false)
                    resume()
                }
                if (desired == 0L) startAtBookmark() else {
                    ready.setOnSeekCompleteListener {
                        if (player === it) {
                            it.setOnSeekCompleteListener(null)
                            startAtBookmark()
                        }
                    }
                    runCatching { ready.seekTo(desired, MediaPlayer.SEEK_CLOSEST) }.onFailure {
                        _state.value = _state.value.copy(loading = false, error = "Не удалось перейти к сохранённой позиции")
                        stopPlayer()
                    }
                }
            }
            preparedPlayer.setOnCompletionListener { completed ->
                if (player !== completed) return@setOnCompletionListener
                handler.removeCallbacks(progressPoll)
                runCatching { completed.seekTo(0) }
                _state.value = _state.value.copy(playing = false, positionMs = 0L)
                savePosition(0L)
                chapter(1)
            }
            preparedPlayer.setOnErrorListener { failed, what, extra ->
                if (player === failed) {
                    savePosition(_state.value.positionMs)
                    _state.value = _state.value.copy(loading = false, playing = false,
                        error = "Android не смог воспроизвести этот файл (код $what/$extra)")
                    stopPlayer()
                }
                true
            }
            preparedPlayer.prepareAsync()
        } catch (e: Exception) {
            _state.value = _state.value.copy(loading = false, playing = false,
                entries = _state.value.entries.map { if (it.id == id) it.copy(missing = true) else it },
                error = "Файл недоступен. Проверьте носитель и обновите папки.")
            persist()
            stopPlayer()
        }
    }

    fun resume() {
        val p = player ?: return
        if (_state.value.loading) return
        try {
            if (!p.isPlaying) p.start()
            _state.value = _state.value.copy(playing = true, error = null)
            handler.removeCallbacks(progressPoll)
            handler.post(progressPoll)
        } catch (e: Exception) {
            _state.value = _state.value.copy(playing = false, error = e.localizedMessage ?: "Ошибка воспроизведения")
        }
    }

    fun pause() {
        if (_state.value.loading) {
            // Navigating away while prepareAsync is pending must not auto-start an invisible player.
            stopPlayer()
            _state.value = _state.value.copy(loading = false, playing = false)
            return
        }
        val p = player ?: return
        if (!(_state.value.playing)) return
        runCatching { p.pause() }
        handler.removeCallbacks(progressPoll)
        val pos = runCatching { p.currentPosition.toLong() }.getOrDefault(_state.value.positionMs)
        _state.value = _state.value.copy(playing = false, positionMs = pos)
        savePosition(pos)
    }

    fun seek(ms: Long) {
        if (_state.value.loading) return
        val limit = _state.value.durationMs
        val target = AudiobookFormatPolicy.seekTarget(ms, limit)
        runCatching { player?.seekTo(target.toInt()) }
        _state.value = _state.value.copy(positionMs = target)
        savePosition(target)
    }

    fun skip(deltaMs: Long) = seek(_state.value.positionMs + deltaMs)

    /** Rebase audiobook folder memberships together with library folder renames/moves. */
    fun rebaseFolder(oldPath: String, newPath: String) {
        fun rebase(path: String) = AudiobookFolderPolicy.rebase(path, oldPath, newPath) ?: path
        val current = _state.value
        val changedRoots = current.folders.filter { it.destination != rebase(it.destination) }.map { it.tree }.toSet()
        _state.value = current.copy(
            entries = current.entries.map {
                val source = if (it.tree in changedRoots) rebase(it.sourcePath) else it.sourcePath
                val primary = rebase(it.folderPath)
                it.copy(folderPath = primary, sourcePath = source,
                    linkedFolders = it.linkedFolders.map(::rebase).distinct().filterNot { path -> path == primary })
            },
            folders = current.folders.map { it.copy(destination = rebase(it.destination)) },
        )
        persist()
    }

    /** Copies add virtual references, never duplicate the media or its bookmark. */
    fun copyFolder(oldPath: String, newPath: String) {
        _state.value = _state.value.copy(entries = _state.value.entries.map { entry ->
            val links = entry.paths.mapNotNull { AudiobookFolderPolicy.rebase(it, oldPath, newPath) }
            if (links.isEmpty()) entry else entry.copy(
                linkedFolders = (entry.linkedFolders + links).distinct().filterNot { it == entry.folderPath },
            )
        })
        persist()
    }

    fun move(id: String, folderPath: String, from: String? = null) {
        val destination = AudiobookFolderPolicy.normalize(folderPath)
        _state.value = _state.value.copy(entries = _state.value.entries.map { entry ->
            when {
                entry.id != id -> entry
                from != null && from in entry.linkedFolders -> entry.copy(
                    linkedFolders = (entry.linkedFolders - from + destination).distinct().filterNot { it == entry.folderPath },
                )
                else -> entry.copy(folderPath = destination, linkedFolders = entry.linkedFolders - destination)
            }
        })
        persist()
    }

    fun remove(id: String) {
        if (_state.value.activeId == id) {
            pause()
            stopPlayer()
            _state.value = _state.value.copy(activeId = null, positionMs = 0L, durationMs = 0L, playing = false, loading = false)
        }
        val entry = _state.value.entries.firstOrNull { it.id == id } ?: return
        _state.value = _state.value.copy(entries = _state.value.entries.filterNot { it.id == id })
        persist()
        prefs.edit { remove("position:$id").remove("duration:$id") }
        if (entry.tree.isBlank()) trees.releaseUnused(entry.uri.toUri()) else syncTreeAccess()
    }

    fun close() { pause(); stopPlayer(); handler.removeCallbacks(progressPoll) }

    private fun stopPlayer() {
        handler.removeCallbacks(progressPoll)
        val previous = player
        player = null
        runCatching { previous?.reset() }
        runCatching { previous?.release() }
    }

    private fun savePosition(ms: Long) {
        val id = _state.value.activeId ?: return
        updateEntry(id, ms, _state.value.durationMs)
    }

    private fun updateEntry(id: String, pos: Long, length: Long) {
        val state = _state.value
        val index = state.entries.indexOfFirst { it.id == id }
        if (index < 0) return
        val entry = state.entries[index]
        val next = state.entries.toMutableList()
        next[index] = entry.copy(positionMs = pos, durationMs = length, missing = false)
        _state.value = state.copy(entries = next)
        // Do not serialize an entire folder on every five-second checkpoint.
        prefs.edit { putLong("position:$id", pos).putLong("duration:$id", length) }
        if (entry.missing) persist()
    }

    private fun restoredState(): AudiobookState {
        val entries = load()
        val active = prefs.getString("active", null)
        val selected = entries.firstOrNull { it.id == active } ?: entries.singleOrNull { it.positionMs > 0 }
        val folders = runCatching {
            val array = JSONArray(prefs.getString("folders", "[]"))
            (0 until array.length()).map { i ->
                val item = array.getJSONObject(i)
                AudioFolder(item.getString("tree"), item.getString("name"), item.getString("destination"))
            }
        }.getOrDefault(emptyList())
        return AudiobookState(entries, folders, selected?.id,
            positionMs = selected?.positionMs ?: 0, durationMs = selected?.durationMs ?: 0)
    }

    private fun persist() {
        val items = JSONArray()
        _state.value.entries.forEach { e ->
            items.put(JSONObject().put("id", e.id).put("uri", e.uri).put("name", e.name)
                .put("positionMs", e.positionMs).put("durationMs", e.durationMs)
                .put("folderPath", e.folderPath).put("tree", e.tree).put("sourcePath", e.sourcePath)
                .put("fingerprint", e.fingerprint).put("size", e.size).put("modified", e.modified)
                .put("missing", e.missing).put("links", JSONArray(e.linkedFolders)))
        }
        val folders = JSONArray()
        _state.value.folders.forEach { folder ->
            folders.put(JSONObject().put("tree", folder.tree).put("name", folder.name).put("destination", folder.destination))
        }
        prefs.edit {
            putString("books", items.toString())
            putString("folders", folders.toString())
            putString("active", _state.value.activeId)
        }
    }

    private fun load(): List<AudiobookEntry> = runCatching {
        val arr = JSONArray(prefs.getString("books", "[]"))
        (0 until arr.length()).mapNotNull { i ->
            val obj = arr.getJSONObject(i)
            val id = obj.optString("id")
            val uri = obj.optString("uri")
            if (id.isBlank() || uri.isBlank()) null else AudiobookEntry(
                id, uri, obj.optString("name", "Аудиокнига"),
                prefs.getLong("position:$id", obj.optLong("positionMs")).coerceAtLeast(0L),
                prefs.getLong("duration:$id", obj.optLong("durationMs")).coerceAtLeast(0L),
                obj.optString("folderPath", ""),
                tree = obj.optString("tree"),
                sourcePath = obj.optString("sourcePath", obj.optString("folderPath", "")),
                document = audioDocumentKey(uri.toUri()),
                fingerprint = obj.optString("fingerprint"),
                size = obj.optLong("size"),
                modified = obj.optLong("modified"),
                missing = obj.optBoolean("missing"),
                linkedFolders = obj.optJSONArray("links")?.let { links ->
                    List(links.length()) { index -> AudiobookFolderPolicy.normalize(links.optString(index)) }.distinct()
                }.orEmpty(),
            )
        }
    }.getOrDefault(emptyList())
}
