package com.kerneldroid.karchiver.data.lowspace

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MoltPublishedOutputTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun ctimeOnlyChange(file: File) {
        // Model the observed Android first-read ctime settlement on a real
        // Unix filesystem, without changing the file's inode, mtime or bytes.
        val permissions = Files.getPosixFilePermissions(file.toPath())
        Thread.sleep(10)
        val toggled = permissions.toMutableSet().apply {
            if (!remove(PosixFilePermission.OWNER_EXECUTE)) add(PosixFilePermission.OWNER_EXECUTE)
        }
        Files.setPosixFilePermissions(file.toPath(), toggled)
        Files.setPosixFilePermissions(file.toPath(), permissions)
    }

    @Test fun ctimeMaySettleBeforeHashButNotAfterTheFenceWasCaptured() {
        val content = byteArrayOf(9, 8, 7, 6)
        val file = tmp.newFile("published").canonicalFile.apply { writeBytes(content) }
        val old = MoltPublishedOutput.read(file, false)
        val settled = MoltPublishedOutput.beforeHash(file, false, settleFirstRead = true) { ctimeOnlyChange(file) }
        assertNotEquals(old, settled)
        assertEquals(settled, MoltPublishedOutput.read(file, false))
        assertArrayEquals(content, file.readBytes())
        ctimeOnlyChange(file)
        assertNotEquals(settled, MoltPublishedOutput.read(file, false))
    }

    @Test fun firstReadCannotSettleReplacementInodeOrDifferentSizeOrMtime() {
        val file = tmp.newFile("published").canonicalFile.apply { writeText("first") }
        fun rejected(change: () -> Unit) {
            val error = assertThrows(LowSpaceException::class.java) {
                MoltPublishedOutput.beforeHash(file, false, settleFirstRead = true, afterFirstReadForTest = change)
            }
            assertEquals(LowSpaceFailure.VERIFY_FAILED, error.failure)
        }
        rejected { file.appendText(" larger") }
        rejected { Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(file.lastModified() - 10_000L)) }
        rejected {
            val previous = File(file.parentFile, "old-output")
            val bytes = file.readBytes()
            val time = Files.getLastModifiedTime(file.toPath())
            Files.move(file.toPath(), previous.toPath())
            file.writeBytes(bytes)
            Files.setLastModifiedTime(file.toPath(), time)
        }
    }

    @Test fun directoriesAndNonAndroidReadsKeepTheirOriginalFence() {
        val folder = tmp.newFolder().canonicalFile
        val file = tmp.newFile("file").canonicalFile.apply { writeText("bytes") }
        assertEquals(MoltPublishedOutput.read(folder, true),
            MoltPublishedOutput.beforeHash(folder, true, settleFirstRead = true) { error("Do not read a directory as a file") })
        assertEquals(MoltPublishedOutput.read(file, false),
            MoltPublishedOutput.beforeHash(file, false, settleFirstRead = false) { error("Do not add work to other platforms") })
    }

    @Test fun pinnedHashMatchesExactStampedRegularFileAndHonorsCancellation() {
        val data = ByteArray(128 * 1024 + 3) { (it % 251).toByte() }
        val file = tmp.newFile("hash-output").canonicalFile.apply { writeBytes(data) }
        val stamp = MoltPublishedOutput.beforeHash(file, false, settleFirstRead = false)
        assertEquals(sha256Hex(data), MoltPublishedOutput.hashPinned(file, data.size.toLong(), {}, stamp))
        assertEquals(stamp, MoltPublishedOutput.read(file, false))
        val cancelled = assertThrows(LowSpaceException::class.java) {
            MoltPublishedOutput.hashPinned(file, data.size.toLong(), {
                throw LowSpaceException(LowSpaceFailure.CANCELLED, "paused")
            }, stamp)
        }
        assertEquals(LowSpaceFailure.CANCELLED, cancelled.failure)
    }

    @Test fun failedAndroidDirectoryWritebackIsNotRetriedOnANewDescriptor() {
        val dir = tmp.newFolder("directory")
        val writeback = java.io.IOException("delayed I/O error")
        val error = assertThrows(LowSpaceException::class.java) {
            fsyncDir(dir, onAndroid = true) { throw writeback }
        }
        assertEquals(LowSpaceFailure.IO_ERROR, error.failure)
        assertSame(writeback, error.cause)
        // The host would let a new descriptor sync this same directory.
        fsyncDir(dir, onAndroid = false) { fail("Not an Android writeback") }
        val link = File(dir.parentFile, "dir-link")
        Files.createSymbolicLink(link.toPath(), dir.toPath())
        assertEquals(LowSpaceFailure.IO_ERROR, assertThrows(LowSpaceException::class.java) {
            fsyncDir(link)
        }.failure)
    }

    @Test fun onlyMatchingBytesAreSyncedAndTheNameIsFencedAfterSync() {
        val bytes = "saved output".toByteArray()
        val file = tmp.newFile("durable").canonicalFile.apply { writeBytes(bytes) }
        val expected = sha256Hex(bytes)
        val wrong = sha256Hex("other".toByteArray())
        assertEquals(expected, MoltPublishedOutput.hashPinned(file, bytes.size.toLong(), {},
            syncIfDigest = wrong, sync = { fail("Do not sync a conflicting output") }))

        val original = File(file.parentFile, "original")
        val error = assertThrows(LowSpaceException::class.java) {
            MoltPublishedOutput.hashPinned(file, bytes.size.toLong(), {}, syncIfDigest = expected, sync = { pinned ->
                assertEquals(directNamedIdentity(file).toString(), pinned.identity)
                assertTrue("Host writeback requires a writable channel", pinned.writable)
                pinned.sync()
                Files.move(file.toPath(), original.toPath())
                file.writeBytes(bytes)
            })
        }
        assertEquals(LowSpaceFailure.VERIFY_FAILED, error.failure)
        assertArrayEquals(bytes, original.readBytes())
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun pinnedHashRefusesSameLengthSubstituteBeforeOpenOrAfterPinning() {
        for (afterOpen in listOf(false, true)) {
            val folder = tmp.newFolder()
            val file = File(folder, "published").canonicalFile.apply { writeText("wrong bytes") }
            val old = File(folder, "old")
            val stamp = MoltPublishedOutput.beforeHash(file, false, settleFirstRead = false)
            val time = Files.getLastModifiedTime(file.toPath())
            val substitute = {
                Files.move(file.toPath(), old.toPath())
                file.writeText("right bytes")
                Files.setLastModifiedTime(file.toPath(), time)
                Unit
            }
            val error = assertThrows(LowSpaceException::class.java) {
                MoltPublishedOutput.hashPinned(file, 11L, {}, stamp,
                    beforeOpenForTest = if (afterOpen) ({}) else substitute,
                    afterOpenForTest = if (afterOpen) substitute else ({}))
            }
            assertEquals(LowSpaceFailure.VERIFY_FAILED, error.failure)
            assertEquals("wrong bytes", old.readText())
            assertEquals("right bytes", file.readText())
        }
    }

    @Test fun fifoSubstitutionBetweenStampAndOpenFailsWithoutReadingThePipe() {
        val mkfifo = listOf(File("/usr/bin/mkfifo"), File("/bin/mkfifo")).firstOrNull { it.canExecute() }
        org.junit.Assume.assumeTrue(mkfifo != null)
        val file = tmp.newFile("published").canonicalFile.apply { writeText("data") }
        val old = File(file.parentFile, "old-output")
        val stamp = MoltPublishedOutput.beforeHash(file, false, settleFirstRead = false)
        val error = assertThrows(LowSpaceException::class.java) {
            MoltPublishedOutput.hashPinned(file, 4L, {}, stamp, beforeOpenForTest = {
                Files.move(file.toPath(), old.toPath())
                val process = ProcessBuilder(checkNotNull(mkfifo).path, file.path).start()
                assertEquals(0, process.waitFor())
                assertFalse(Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            })
        }
        assertEquals(LowSpaceFailure.VERIFY_FAILED, error.failure)
        assertEquals("data", old.readText())
        assertFalse(Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

}
