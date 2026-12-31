package com.kerneldroid.karchiver.data.isolation

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.IsolatedHandoffMember
import com.kerneldroid.karchiver.data.ShareStaging
import com.kerneldroid.karchiver.data.stageArchiveMembersIsolated
import com.kerneldroid.karchiver.data.readArchiveMemberIsolated
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Positive read/verify acceptance on ordinary archives in app-private storage. */
@RunWith(AndroidJUnit4::class)
class IsolatedArchiveReadAcceptanceInstrumentedTest {
    private fun root(): File {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && BuildConfig.ISOLATED_ZIP_INSPECTION)
        val context = ApplicationProvider.getApplicationContext<Context>()
        IsolatedZipInspector.attach(context)
        assertTrue("Native archive backend not available", RustBridge.isLoaded())
        return File(context.cacheDir, "read-beta-" + UUID.randomUUID()).apply { check(mkdir()) }
    }

    private class Snapshot(file: File) {
        private val length = file.length()
        private val modified = file.lastModified()
        private val digest = sha256(file)

        fun assertUnchanged(file: File) {
            assertEquals("Source length", length, file.length())
            assertEquals("Source modified time", modified, file.lastModified())
            assertArrayEquals("Source SHA-256", digest, sha256(file))
        }

        private fun sha256(file: File): ByteArray {
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    hash.update(buffer, 0, n)
                }
            }
            return hash.digest()
        }
    }

    private suspend fun assertVerify(
        repository: FileSystemRepository,
        archive: File,
        password: CharArray? = null,
        expected: JSONObject
    ) {
        assertTrue("Baseline verification did not pass: ${archive.name}", expected.getBoolean("ok"))
        val wire = ParcelFileDescriptor.open(archive, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            JSONObject(withTimeout(35_000) {
                IsolatedZipInspector.verifyDescriptor(descriptor, archive.name, password)
            })
        }
        assertTrue("Isolated verification did not pass: ${archive.name}", wire.getBoolean("ok"))
        assertEquals(expected.getInt("entries"), wire.getInt("entries"))
        assertEquals(expected.getLong("totalSize"), wire.getLong("totalSize"))
        assertFalse(wire.getBoolean("passwordRequired"))
        assertEquals(0, wire.getJSONArray("failures").length())

        val report = withTimeout(35_000) {
            repository.testArchive(archive, passwordChars = password?.copyOf()).getOrThrow()
        }
        assertTrue("Repository verification did not pass: ${archive.name}", report.ok)
        assertEquals(expected.getInt("entries"), report.entries)
        assertEquals(expected.getLong("totalSize"), report.totalSize)
        assertFalse(report.passwordRequired)
        assertTrue(report.failures.isEmpty())
    }

    @Test fun zipNestedMemberAndEmptyMemberMatchInBothReadPaths() = runBlocking {
        val root = root()
        try {
            val archive = File(root, "nested.zip")
            val members = linkedMapOf(
                "nested folder/notes β.txt" to "ordinary UTF-8 preview\n".toByteArray(Charsets.UTF_8),
                "nested folder/empty.txt" to ByteArray(0),
                "payload.bin" to ByteArray(1_024) { (it % 251).toByte() }
            )
            ZipOutputStream(archive.outputStream()).use { zip ->
                members.forEach { (name, content) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content)
                    zip.closeEntry()
                }
            }

            val snapshot = Snapshot(archive)
            val repository = FileSystemRepository()
            for ((name, expected) in members) {
                val direct = ParcelFileDescriptor.open(archive, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                    withTimeout(35_000) {
                        IsolatedZipInspector.readEntryDescriptor(
                            descriptor, archive.name, name, expected.size.toLong(), null
                        )
                    }
                }
                assertArrayEquals("Descriptor member $name", expected, direct)
                val routed = withTimeout(35_000) {
                    repository.readArchiveMemberIsolated(archive, name, expected.size.toLong(), null)
                }
                assertArrayEquals("Repository member $name", expected, routed)
                snapshot.assertUnchanged(archive)
            }
            assertVerify(repository, archive, expected = JSONObject(RustBridge.testArchive(72_101L, archive.absolutePath)))
            snapshot.assertUnchanged(archive)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun selectedMembersStageForAnOrdinaryPrivateHandoff() = runBlocking {
        val root = root()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val request = ShareStaging.createRequest(context.cacheDir)
        try {
            val archive = File(root, "handoff.zip")
            val content = "user-selected note".toByteArray()
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("folder/note.txt"))
                zip.write(content)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("folder/empty.txt"))
                zip.closeEntry()
            }
            val source = Snapshot(archive)
            withTimeout(95_000L) {
                FileSystemRepository().stageArchiveMembersIsolated(
                    archive, listOf(
                        IsolatedHandoffMember("folder/note.txt", "folder/note.txt", content.size.toLong()),
                        IsolatedHandoffMember("folder/empty.txt", "folder/empty.txt", 0L)
                    ), context.cacheDir, request, null, null, "off"
                )
            }
            assertArrayEquals(content, File(request, "folder/note.txt").readBytes())
            assertEquals(0L, File(request, "folder/empty.txt").length())
            source.assertUnchanged(archive)
        } finally {
            request.deleteRecursively()
            root.deleteRecursively()
        }
    }

    @Test fun encryptedZipWithCorrectPasswordRemainsReadableAndVerifiable() = runBlocking {
        val root = root()
        val password = "ordinary-test-password".toCharArray()
        val passwordBytes = "ordinary-test-password".toByteArray(Charsets.UTF_8)
        try {
            val payload = "ordinary encrypted member".toByteArray(Charsets.UTF_8)
            val file = File(root, "note.txt").apply { writeBytes(payload) }
            val archive = File(root, "encrypted.zip")
            assertEquals(RustBridge.CODE_OK, RustBridge.compressWithPasswordOptions(
                72_201L, arrayOf(file.absolutePath), archive.absolutePath, 3, passwordBytes, false
            ))
            val snapshot = Snapshot(archive)
            val repository = FileSystemRepository()
            val expected = JSONObject(RustBridge.testArchiveWithPassword(72_202L, archive.absolutePath, passwordBytes))
            val routed = withTimeout(35_000) {
                repository.readArchiveMemberIsolated(
                    archive, file.name, payload.size.toLong(), password.copyOf()
                )
            }
            assertArrayEquals(payload, routed)
            snapshot.assertUnchanged(archive)
            assertVerify(repository, archive, password, expected)
            snapshot.assertUnchanged(archive)
        } finally {
            password.fill('\u0000')
            passwordBytes.fill(0)
            root.deleteRecursively()
        }
    }

    @Test fun ordinaryArchiveVerificationMatchesExistingReport() = runBlocking {
        val root = root()
        try {
            val source = File(root, "fixture").apply { check(mkdir()) }
            File(source, "note.txt").writeText("ordinary multi-format verification")
            File(source, "empty.txt").writeBytes(ByteArray(0))
            val repository = FileSystemRepository()
            for ((index, ext) in listOf("zip", "7z", "tar", "tar.gz").withIndex()) {
                val archive = File(root, "fixture.$ext")
                assertEquals(ext, RustBridge.CODE_OK, RustBridge.compress(
                    72_300L + index, arrayOf(source.absolutePath), archive.absolutePath, 3
                ))
                val snapshot = Snapshot(archive)
                assertVerify(repository, archive, expected =
                    JSONObject(RustBridge.testArchive(72_400L + index, archive.absolutePath)))
                snapshot.assertUnchanged(archive)
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
