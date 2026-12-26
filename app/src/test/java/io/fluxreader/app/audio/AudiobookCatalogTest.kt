package io.fluxreader.app.audio

import org.junit.Assert.*
import org.junit.Test

class AudiobookCatalogTest {
    private val source = AudioFolder("tree", "Книги", "Книги")
    private fun file(name: String, path: String = "Книги/Серия", hash: String = name) =
        AudioFile("uri:$name", "doc:$name", name, path, hash, 1024, 2000)
    private fun scan(vararg files: AudioFile) = AudioScan(source, files.toList())

    @Test fun naturalOrderAndChapterQueueStayInsideThePhysicalFolder() {
        val batch = scan(file("Глава 10.mp3"), file("Глава 02.mp3"), file("Глава 1.mp3"),
            file("Глава 9.mp3", "Книги/Повесть"), file("Глава 234567890123456789012345.mp3"))
        val loaded = AudiobookCatalog.merge(emptyList(), batch)
        val active = loaded.entries.first { it.name == "Глава 02.mp3" }
        val queue = AudiobookCatalog.chapters(loaded.entries, active.id)
        assertEquals(listOf("Глава 1.mp3", "Глава 02.mp3", "Глава 10.mp3", "Глава 234567890123456789012345.mp3"),
            queue.map { it.name })
        assertTrue(AudiobookCatalog.chapters(loaded.entries, "gone").isEmpty())
    }

    @Test fun aLegacyFileBecomesAChapterWithoutResettingItsBookmark() {
        val track = file("1.mp3")
        val old = AudiobookEntry("legacy", "standalone", track.name, 42000, 64000, document = track.document)
        val updated = AudiobookCatalog.merge(listOf(old), scan(track, file("2.mp3")))
        assertEquals(1, updated.added)
        val first = updated.entries.first()
        assertEquals("legacy", first.id)
        assertEquals(42000L, first.positionMs)
        assertEquals(64000L, first.durationMs)
        assertEquals(track.path, first.folderPath)
        assertEquals(2, AudiobookCatalog.chapters(updated.entries, old.id).size)
    }

    @Test fun duplicatesRenamesAndRescansKeepManualMoves() {
        val original = file("2.flac")
        val copy = file("0.flac", hash = original.fingerprint)
        val old = AudiobookCatalog.merge(emptyList(), scan(original)).entries.single().copy(
            positionMs = 7500L, folderPath = "Избранное")
        val duplicate = AudiobookCatalog.merge(listOf(old), scan(copy, original))
        assertEquals(old, duplicate.entries.single())
        assertEquals(0, duplicate.added)
        val changed = AudiobookCatalog.merge(duplicate.entries, scan(copy)).entries.single()
        assertEquals(old.id, changed.id)
        assertEquals(copy.uri, changed.uri)
        assertEquals(7500L, changed.positionMs)
        assertEquals("Избранное", changed.folderPath)
    }

    @Test fun disappearingFilesAndReconnectedStorageNeverDiscardProgress() {
        val chapter = file("chapter.m4b")
        val playing = AudiobookCatalog.merge(emptyList(), scan(chapter)).entries.single().copy(positionMs = 13000)
        val missing = AudiobookCatalog.merge(listOf(playing), scan())
        assertEquals(1, missing.missing)
        assertEquals(playing.copy(missing = true), missing.entries.single())
        val back = AudiobookCatalog.merge(missing.entries, scan(chapter))
        assertEquals(1, back.restored)
        assertEquals(0, back.added)
        assertEquals(playing, back.entries.single())
    }

    @Test fun changedContentAtTheSamePathDoesNotStealAChapterCheckpoint() {
        val chapter = file("chapter.mp3")
        val old = AudiobookCatalog.merge(emptyList(), scan(chapter)).entries.single().copy(positionMs = 13000)
        val update = AudiobookCatalog.merge(listOf(old), scan(chapter.copy(fingerprint = "different")))
        assertEquals(1, update.added)
        assertEquals(old.copy(missing = true), update.entries.first { it.missing })
        assertEquals(0L, update.entries.first { !it.missing }.positionMs)
    }

    @Test fun directDuplicateCannotReplaceTheOriginalGrant() {
        val original = file("original.mp3")
        val copy = file("copy.mp3", hash = original.fingerprint)
        val first = AudiobookCatalog.merge(emptyList(), AudioScan(null, listOf(original)))
        val repeated = AudiobookCatalog.merge(first.entries, AudioScan(null, listOf(copy)))
        assertEquals(first.entries, repeated.entries)
        assertEquals(0, repeated.added)
    }

    @Test fun backupFolderRecoversAMissingTrackInEitherOrder() {
        val track = file("1.wav")
        val initial = AudiobookCatalog.merge(emptyList(), scan(track)).entries.single().copy(positionMs = 8765)
        val backup = AudioScan(AudioFolder("backup", "Вторая", "Вторая"), listOf(track.copy(uri = "backup", document = "backup")))
        for (scans in listOf(listOf(backup, scan()), listOf(scan(), backup))) {
            var entries = AudiobookCatalog.markUnavailable(listOf(initial), scans)
            for (batch in scans) entries = AudiobookCatalog.merge(entries, batch).entries
            assertEquals(initial.id, entries.single().id)
            assertEquals(8765L, entries.single().positionMs)
            assertFalse(entries.single().missing)
            assertEquals("backup", entries.single().tree)
        }
    }

    @Test fun oneSourceDoesNotInvalidateAnotherOrCreateADuplicate() {
        val book = file("1.wav")
        val initial = AudiobookCatalog.merge(emptyList(), scan(book))
        val second = AudioScan(AudioFolder("other", "Other", "Other"), listOf(book.copy(uri = "other", document = "other")))
        assertEquals(initial.entries, AudiobookCatalog.merge(initial.entries, second).entries)
        val offline = AudiobookCatalog.merge(initial.entries, scan())
        val recovered = AudiobookCatalog.merge(offline.entries, second)
        assertEquals(1, recovered.restored)
        assertEquals("other", recovered.entries.single().tree)
        assertEquals(initial.entries.single().id, recovered.entries.single().id)
    }
}
