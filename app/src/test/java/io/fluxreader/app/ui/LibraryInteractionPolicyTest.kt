package io.fluxreader.app.ui

import io.fluxreader.app.data.LibraryGroupMode
import org.junit.Assert.*
import org.junit.Test

class LibraryInteractionPolicyTest {
    @Test fun folderAndLibraryCountersUseRussianNumberForms() {
        for (number in listOf(1, 21, 101)) assertEquals("$number книга", libraryBookCount(number))
        for (number in listOf(2, 4, 22, 104)) assertEquals("$number книги", libraryBookCount(number))
        for (number in listOf(0, 5, 11, 12, 14, 111)) assertEquals("$number книг", libraryBookCount(number))
    }

    @Test fun firstLongPressSelectsButDoesNotOpenTheGroupMenu() {
        val result = LibraryInteractionPolicy.longPressBook(emptySet(), false, "one")
        assertEquals(setOf("one"), result.selectedIds)
        assertFalse(result.showActions)
    }

    @Test fun longPressInSelectionKeepsTheWholeGroupAndIncludesThePressedBook() {
        val selected = setOf("one", "two")
        assertEquals(selected, LibraryInteractionPolicy.longPressBook(selected, true, "one").selectedIds)
        val result = LibraryInteractionPolicy.longPressBook(selected, true, "three")
        assertEquals(setOf("one", "two", "three"), result.selectedIds)
        assertTrue(result.showActions)
    }

    @Test fun additionsUseTheOpenFolderEvenWhenOtherViewsRememberAnOldPath() {
        assertEquals("Книги/Фэнтези", LibraryInteractionPolicy.destinationFolder(LibraryGroupMode.FOLDER, " /Книги//Фэнтези/ "))
        assertEquals("", LibraryInteractionPolicy.destinationFolder(LibraryGroupMode.NONE, "Книги/Фэнтези"))
        assertEquals("", LibraryInteractionPolicy.destinationFolder(LibraryGroupMode.FOLDER, ""))
    }

    @Test fun selectedSubtreesAreProcessedOnlyOnce() {
        assertEquals(listOf("Книги", "Аудио"), LibraryInteractionPolicy.topLevelFolders(
            linkedSetOf(" /Книги/ ", "Книги/Фэнтези", "книги", "Аудио", "")))
    }

    @Test fun folderTransferExcludesEverySelectedSubtreeButKeepsTheirParent() {
        assertEquals(listOf("", "Книги", "Другое"), LibraryInteractionPolicy.folderDestinations(
            listOf("", "Книги", "Книги/Один", "Книги/Один/Вложенная", "Книги/Два", "Другое"),
            setOf("Книги/Один", "Книги/Два")))
    }

}
