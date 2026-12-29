package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.FileSystemRepository
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NameCollisionErrorTest {

    @Test
    fun archiveOpMessageMapsFileAlreadyExistsException() {
        val messageRes = archiveOpMessageImpl(
            e = FileAlreadyExistsException("/tmp/temp"),
            successText = R.string.browser_renamed,
            failureText = R.string.browser_could_not_rename
        )
        assertEquals(R.string.browser_name_already_exists, messageRes)
    }

    @Test
    fun nameCollisionCheckHandlesCreateAndCaseOnlyRename() {
        val existing = setOf("temp", "temp.txt")
        assertTrue(nameCollidesWithExisting("temp", existing))
        assertFalse(nameCollidesWithExisting("unique.txt", existing))
        assertFalse(nameCollidesWithExisting("", existing))
        assertTrue(nameCollidesWithExisting("temp", existing, selfName = "temp.txt"))
        assertFalse(nameCollidesWithExisting("temp.txt", existing, selfName = "temp.txt"))
        assertFalse(nameCollidesWithExisting("TEMP.TXT", existing, selfName = "temp.txt"))
    }

    @Test
    fun nameCollisionCheckDoesNotIgnoreDistinctCaseVariant() {
        val existing = setOf("temp.txt", "TEMP.TXT")
        assertTrue(nameCollidesWithExisting("TEMP.TXT", existing, selfName = "temp.txt"))
        assertTrue(nameCollidesWithExisting("temp.txt", existing, selfName = "TEMP.TXT"))
        assertFalse(nameCollidesWithExisting("temp.txt", existing, selfName = "temp.txt"))
        assertFalse(nameCollidesWithExisting("TEMP.TXT", existing, selfName = "TEMP.TXT"))
        assertFalse(nameCollidesWithExisting("Temp.txt", existing, selfName = "temp.txt"))
        assertTrue(nameCollidesWithExisting("TEMP.TXT", existing))
        assertFalse(nameCollidesWithExisting("Temp.txt", existing))
    }

    @Test
    fun repositoryReturnsFileAlreadyExistsExceptionForCreateAndRenameCollisions() = runBlocking {
        val tempDir = Files.createTempDirectory("karchiver-collision-test").toFile()
        try {
            val repo = FileSystemRepository()
            val folder = File(tempDir, "temp")
            val file = File(tempDir, "temp.txt")
            assertTrue(folder.mkdir())
            assertTrue(file.createNewFile())

            val createFolderRes = repo.createDirectory(tempDir, "temp")
            assertTrue(createFolderRes.exceptionOrNull() is FileAlreadyExistsException)

            val createFileRes = repo.createFile(tempDir, "temp")
            assertTrue(createFileRes.exceptionOrNull() is FileAlreadyExistsException)

            val renameRes = repo.renameExact(file, "temp")
            assertTrue(renameRes.exceptionOrNull() is FileAlreadyExistsException)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
