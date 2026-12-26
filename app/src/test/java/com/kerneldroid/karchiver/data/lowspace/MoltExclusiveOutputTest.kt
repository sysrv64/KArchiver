package com.kerneldroid.karchiver.data.lowspace

import android.os.Build
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltExclusiveOutputTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun exclusiveCreationRefusesExistingRegularAndSymlinkWithoutChanges() {
        val directory = tmp.newFolder().canonicalFile
        val existing = File(directory, "existing").apply { writeText("user payload") }
        val linked = File(directory, "link")
        Files.createSymbolicLink(linked.toPath(), existing.toPath())
        for (target in listOf(existing, linked)) {
            assertThrows(IOException::class.java) { MoltExclusiveOutput.create(target).close() }
            assertEquals("user payload", existing.readText())
            assertTrue(Files.isSymbolicLink(linked.toPath()))
        }
    }

    @Test fun copiedPathReplacementIsNeverRemovedWhileOriginalDescriptorIsOpen() {
        val directory = tmp.newFolder().canonicalFile
        val output = File(directory, "copy")
        val old = File(directory, "renamed-open-file")
        MoltExclusiveOutput.create(output).use { created ->
            created.stream.write("partial".toByteArray())
            created.sync()
            assertTrue(created.verifyNamed(7L))
            Files.move(output.toPath(), old.toPath(), StandardCopyOption.ATOMIC_MOVE)
            output.writeText("unrelated replacement")
            assertFalse(created.verifyNamed())
            assertFalse(created.removeIncompleteIfOwned())
            assertEquals("unrelated replacement", output.readText())
            assertEquals("partial", old.readText())
        }
        assertEquals("unrelated replacement", output.readText())
    }

    @Test fun onlyDescriptorBoundIdentityAuthorizesIncompleteCleanup() {
        val output = File(tmp.newFolder().canonicalFile, "partial")
        MoltExclusiveOutput.create(output).use { created ->
            created.stream.write(byteArrayOf(1, 2, 3))
            created.sync()
            assertTrue(created.verifyNamed(3))
            if (Build.VERSION.SDK_INT == 0) {
                // Host FileChannel lacks a supported FD accessor; a path stat
                // alone is deliberately insufficient for automatic unlink.
                assertFalse(created.removeIncompleteIfOwned())
                assertArrayEquals(byteArrayOf(1, 2, 3), output.readBytes())
            } else {
                assertTrue(created.removeIncompleteIfOwned())
                assertFalse(output.exists())
            }
        }
    }
}
