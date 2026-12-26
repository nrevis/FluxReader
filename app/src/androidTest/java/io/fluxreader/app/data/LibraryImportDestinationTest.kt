package io.fluxreader.app.data

import android.content.ContextWrapper
import android.content.Intent
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Process
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.fluxreader.app.audio.AudiobookController
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryImportDestinationTest {
    @Test fun filesAndExistingBooksAreAddedToTheRequestedSubfolderWithoutDuplicatingFiles() = runBlocking {
        val context = isolatedContext()
        val repository = LibraryRepository(context)
        val source = File(context.cacheDir, "Роман.txt").apply { writeText("Глава первая. Река медленно текла за лесом.") }
        val first = repository.importSource(contentUri(source), "Книги/Фэнтези")
        assertEquals(1, first.added)
        val book = repository.books.value.single()
        assertEquals(listOf("Книги/Фэнтези"), book.folderPaths)
        assertEquals(listOf(book), LibraryFolderTree.directBooks(repository.books.value, "Книги/Фэнтези"))
        assertTrue(LibraryFolderTree.directBooks(repository.books.value, "").isEmpty())

        val second = repository.importSource(contentUri(source), "Книги/На потом")
        assertEquals(0, second.added)
        assertEquals(1, second.linkedExisting)
        assertEquals(setOf("Книги/Фэнтези", "Книги/На потом"), repository.books.value.single().folderPaths.toSet())
        assertEquals(1, File(context.filesDir, "books").listFiles()!!.size)
    }

    @Test fun zipKeepsItsOwnHierarchyBelowTheOpenFolder() = runBlocking {
        val context = isolatedContext()
        val repository = LibraryRepository(context)
        val archive = File(context.cacheDir, "Сборник.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("Первая.txt")); zip.write("Первый рассказ. Ночь была тихой.".toByteArray()); zip.closeEntry()
            zip.putNextEntry(ZipEntry("Серия/Вторая.txt")); zip.write("Второй рассказ. Утро было ясным.".toByteArray()); zip.closeEntry()
        }
        val result = repository.importSource(contentUri(archive), "Книги/Избранное")
        assertEquals(result.toString(), 2, result.added)
        assertEquals(setOf("Книги/Избранное/Сборник", "Книги/Избранное/Сборник/Серия"),
            repository.books.value.flatMap { it.folderPaths }.toSet())
        assertTrue(LibraryFolderTree.directBooks(repository.books.value, "").isEmpty())
    }

    @Test fun rootImportAndNestedFolderCreationStillWork() = runBlocking {
        val context = isolatedContext()
        val repository = LibraryRepository(context)
        val source = File(context.cacheDir, "Корень.txt").apply { writeText("Корневая книга для проверки импорта.") }
        repository.importSource(contentUri(source))
        assertEquals(1, LibraryFolderTree.directBooks(repository.books.value, "").size)
        repository.createFolder("", "Книги")
        repository.createFolder("Книги", "Фэнтези")
        assertEquals("Книги/Фэнтези/Новое", repository.createFolder("Книги/Фэнтези", "Новое"))
        assertTrue(repository.folders.value.contains("Книги/Фэнтези/Новое"))
    }

    @Test fun importedDirectoryKeepsItsRootAndSubfoldersInsideTheDestination() = runBlocking {
        val isolated = isolatedContext()
        val repository = LibraryRepository(isolated)
        val uri = requestGrant()
        val result = repository.importFolder(uri, "Книги/Фэнтези")
        assertEquals(result.toString(), 2, result.added)
        assertEquals(0, result.skipped)
        assertFalse(result.temporaryGrant)
        assertEquals("Книги/Фэнтези/Каталог", repository.mainFolder.value?.destination)
        val book = repository.books.value.first()
        repository.updateReaderPosition(book.id, 0, 1, 0, 0.5f)
        repository.flushPendingPositions()
        // The checkpoint is written on an IO dispatcher, outside the UI thread.
        val deadline = android.os.SystemClock.elapsedRealtime() + 5000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (File(isolated.filesDir, "library.json").takeIf { it.isFile }?.readText()?.contains("\"progress\":0.5") == true) break
            Thread.sleep(25)
        }
        val reloaded = LibraryRepository(isolated)
        val before = reloaded.books.value.associateBy { it.id }
        assertEquals(0.5f, before.getValue(book.id).progress)
        val again = reloaded.refreshMainFolder()
        assertEquals(2, again.unchanged)
        assertEquals(0, again.added)
        assertEquals(before, reloaded.books.value.associateBy { it.id })
        reloaded.renameFolder("Книги/Фэнтези", "Сказки")
        assertEquals("Книги/Сказки/Каталог", reloaded.mainFolder.value?.destination)
        assertEquals(2, reloaded.refreshMainFolder().unchanged)
        reloaded.forgetMainFolder()
        assertNull(LibraryRepository(isolated).mainFolder.value)
        assertTrue(runCatching { reloaded.refreshMainFolder() }.isFailure)
        assertEquals(2, File(isolated.filesDir, "books").listFiles()!!.size)
        assertEquals(setOf("Книги/Фэнтези/Каталог", "Книги/Фэнтези/Каталог/Серия"),
            repository.books.value.flatMap { it.folderPaths }.toSet())
        assertTrue(LibraryFolderTree.directBooks(repository.books.value, "").isEmpty())
    }

    @Test fun groupedFolderCopyMoveAndRemovalPreserveBooksAndNestedPaths() = runBlocking {
        val context = isolatedContext()
        val repository = LibraryRepository(context)
        listOf("Один", "Два").forEachIndexed { index, name ->
            val file = File(context.cacheDir, "$name.txt").apply { writeText("Разная книга $index. Тихо шелестели листья.") }
            repository.importSource(contentUri(file), "Сборник/$name/Вложенная")
        }
        repository.createFolder("", "Назначение")
        val originalIds = repository.books.value.map { it.id }.toSet()
        val paths = setOf("Сборник/Один", "Сборник/Два")
        paths.forEach { repository.copyFolder(it, "Назначение") }
        assertEquals(originalIds, repository.books.value.map { it.id }.toSet())
        assertEquals(2, File(context.filesDir, "books").listFiles()!!.size)
        paths.forEach { repository.moveFolder(it, "Назначение") }
        assertTrue(repository.books.value.all { book -> book.folderPaths.all { it.startsWith("Назначение/") } })
        setOf("Назначение/Один", "Назначение/Два").forEach { repository.deleteFolder(it) }
        assertEquals(originalIds, repository.books.value.map { it.id }.toSet())
        assertTrue(repository.books.value.all { "Назначение/Вложенная" in it.folderPaths })
        assertEquals(2, File(context.filesDir, "books").listFiles()!!.size)
    }

    private fun requestGrant(): Uri {
        val uri = DocumentsContract.buildTreeDocumentUri("io.fluxreader.app.test.librarydocuments", "root")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(Intent().setComponent(ComponentName("io.fluxreader.app.test",
            "io.fluxreader.app.data.LibraryTestGrantActivity")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        for (attempt in 0 until 100) {
            if (context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED) break
            Thread.sleep(20)
        }
        return uri
    }

    @Test fun audioAndBooksShareOneGrantAndARescanKeepsTheLegacyChapterPosition() = runBlocking {
        val isolated = isolatedContext()
        val grants = SharedTreeAccess(isolated)
        val uri = requestGrant()
        val document = DocumentsContract.buildDocumentUri(uri.authority!!, "root/series/2.wav")
        val item = JSONObject().put("id", "old").put("uri", document.toString()).put("name", "2.wav")
            .put("positionMs", 11000L).put("durationMs", 52000L)
        val prefs = isolated.getSharedPreferences("audiobook_library_v1", 0)
        prefs.edit().putString("books", JSONArray().put(item).toString()).apply()
        val audio = AudiobookController(isolated, grants)
        val books = LibraryRepository(isolated, grants)
        books.importFolder(uri)
        audio.import(emptyList(), tree = uri)
        assertEquals(listOf("2.wav", "10.wav"), audio.state.value.entries.map { it.name })
        assertEquals("old", audio.state.value.activeId)
        assertEquals(11000L, audio.state.value.positionMs)
        assertEquals("Каталог/Серия", audio.state.value.entries.first().folderPath)
        books.forgetMainFolder()
        assertTrue(isolated.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission })
        audio.seek(28000)
        audio.close()
        val restored = AudiobookController(isolated, grants)
        restored.import(emptyList())
        assertEquals(2, restored.state.value.entries.size)
        assertEquals("old", restored.state.value.activeId)
        assertEquals(28000L, restored.state.value.entries.first().positionMs)
        assertEquals(28000L, restored.state.value.positionMs)
        val audioOnly = LibraryRepository(isolated, grants) { restored.state.value.entries.flatMap { it.paths } }
        restored.move("old", "Личные/Позже")
        val renamed = audioOnly.renameFolder("Личные", "Мои")
        restored.rebaseFolder("Личные", renamed)
        restored.import(emptyList())
        assertEquals("Мои/Позже", restored.state.value.entries.first { it.id == "old" }.folderPath)
        assertEquals("Каталог/Серия", restored.state.value.entries.first { it.id == "old" }.sourcePath)
        val copied = audioOnly.copyFolder("Мои", "")
        restored.copyFolder("Мои", copied)
        restored.import(emptyList())
        val linked = AudiobookController(isolated, grants).state.value.entries.first { it.id == "old" }
        assertEquals(setOf("Мои/Позже", "$copied/Позже"), linked.paths.toSet())
        assertEquals(28000L, linked.positionMs)
        assertEquals(2, restored.state.value.entries.size)
        restored.stopUpdating(uri.toString())
        assertTrue(restored.state.value.folders.isEmpty())
        assertTrue(isolated.contentResolver.persistedUriPermissions.any { it.uri == uri })
        restored.state.value.entries.forEach { restored.remove(it.id) }
        assertFalse(isolated.contentResolver.persistedUriPermissions.any { it.uri == uri })
        restored.close()
        prefs.edit().clear().apply()
    }

    private fun isolatedContext(): ContextWrapper {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(base.cacheDir, "updates/library-import-tests/${System.nanoTime()}").apply { mkdirs() }
        return object : ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int) =
                base.getSharedPreferences("test.${root.name}.$name", mode)
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        }
    }

    private fun contentUri(file: File): Uri {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return FileProvider.getUriForFile(context, "${context.packageName}.updates.fileprovider", file)
    }
}
