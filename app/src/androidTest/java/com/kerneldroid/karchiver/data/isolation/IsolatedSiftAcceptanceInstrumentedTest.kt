package com.kerneldroid.karchiver.data.isolation

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.BuildConfig
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.search.SearchOptions
import com.kerneldroid.karchiver.data.search.SiftArchiveScanner
import com.kerneldroid.karchiver.data.search.SiftIndexCache
import com.kerneldroid.karchiver.data.search.parseIsolatedSiftReport
import com.kerneldroid.karchiver.data.search.parseSearchQuery
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject

@RunWith(AndroidJUnit4::class)
class IsolatedSiftAcceptanceInstrumentedTest {
    private fun fixtureRoot(): File {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && BuildConfig.ISOLATED_ZIP_INSPECTION)
        val context = ApplicationProvider.getApplicationContext<Context>()
        IsolatedZipInspector.attach(context)
        return File(context.cacheDir, "sift-isolation-" + UUID.randomUUID()).apply { check(mkdir()) }
    }

    private fun digest(file: File): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())

    @Test fun directAndTwoPassSiftPreserveOrdinaryUtf8Zip() = runBlocking {
        val root = fixtureRoot()
        try {
            val zip = File(root, "notes.zip")
            ZipOutputStream(zip.outputStream()).use { out ->
                for ((name, text) in listOf(
                    "docs/notes β.txt" to "ordinary search token\n",
                    ".hidden/secret.txt" to "ordinary search token\n"
                )) {
                    out.putNextEntry(ZipEntry(name))
                    out.write(text.toByteArray())
                    out.closeEntry()
                }
            }
            val before = digest(zip)
            val request = """{"needles":["token"],"includeIndex":true,"hideHidden":true,"totalBytes":65536}"""
            val direct = ParcelFileDescriptor.open(zip, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                withTimeout(35_000) {
                    parseIsolatedSiftReport(IsolatedZipInspector.siftDescriptor(fd, zip.name, request), 1, true, 65536, true)
                }
            }
            assertEquals(listOf("docs/notes β.txt"), direct.index.entries.map { it.name })
            assertEquals("docs/notes β.txt", direct.hits.single().name)
            val scanner = SiftArchiveScanner(FileSystemRepository(), SiftIndexCache())
            val query = parseSearchQuery("""entryregex:^docs/.*\.txt$ content:token""")
            repeat(2) {
                val hit = withTimeout(70_000) {
                    scanner.scan(zip, query, query.contentParts, SearchOptions(hideHidden = true), null)
                }
                assertTrue(hit.snippet.orEmpty().contains("docs/notes β.txt"))
                assertEquals(0, hit.limited)
            }
            assertArrayEquals(before, digest(zip))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun zipTarAndSevenZipUseSameSearchSemantics() = runBlocking {
        val root = fixtureRoot()
        try {
            val file = File(root, "note.txt").apply { writeText("ordinary Sift selection\n") }
            val scanner = SiftArchiveScanner(FileSystemRepository(), SiftIndexCache())
            val query = parseSearchQuery("entryext:txt content:selection")
            for ((index, ext) in listOf("zip", "tar", "7z").withIndex()) {
                val archive = File(root, "fixture.$ext")
                assertEquals(RustBridge.CODE_OK, RustBridge.compress(
                    73_100L + index, arrayOf(file.absolutePath), archive.absolutePath, 3
                ))
                val before = digest(archive)
                val outcome = withTimeout(35_000) {
                    scanner.scan(archive, query, query.contentParts, SearchOptions(), null)
                }
                assertTrue(ext, outcome.snippet.orEmpty().contains("ordinary Sift selection"))
                assertEquals(ext, 0, outcome.limited)
                assertArrayEquals(before, digest(archive))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun cancelledSearchThenForegroundReadsAndRepeatSearchKeepSourcePosition() = runBlocking {
        val root = fixtureRoot()
        try {
            val archive = File(root, "foreground.zip")
            val token = "foreground-content-marker"
            ZipOutputStream(archive.outputStream()).use { zip ->
                repeat(256) { i ->
                    zip.putNextEntry(ZipEntry("notes/item-$i.txt"))
                    zip.write(("ordinary note $i\n" + if (i == 255) token else "").toByteArray())
                    zip.closeEntry()
                }
            }
            val before = digest(archive)
            val request = """{"needles":["$token"],"includeIndex":true,"hideHidden":true,"totalBytes":65536}"""
            ParcelFileDescriptor.open(archive, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                val position = 3L
                Os.lseek(fd.fileDescriptor, position, OsConstants.SEEK_SET)
                val background = launch(start = CoroutineStart.UNDISPATCHED) {
                    IsolatedZipInspector.siftDescriptor(fd, archive.name, request)
                    awaitCancellation()
                }
                // A smoke check of normal caller cancellation and subsequent use,
                // not proof of the exact instant the remote parser started.
                delay(25)
                background.cancelAndJoin()
                assertTrue(background.isCancelled)
                val catalog = withTimeout(35_000) {
                    IsolatedZipInspector.inspectDescriptor(fd, archive.name, null)
                }
                assertEquals(256, catalog.entries.size)
                assertEquals(position, Os.lseek(fd.fileDescriptor, 0L, OsConstants.SEEK_CUR))
                val verify = JSONObject(withTimeout(35_000) {
                    IsolatedZipInspector.verifyDescriptor(fd, archive.name, null)
                })
                assertTrue(verify.getBoolean("ok"))
                assertEquals(position, Os.lseek(fd.fileDescriptor, 0L, OsConstants.SEEK_CUR))
                val hit = withTimeout(35_000) {
                    parseIsolatedSiftReport(
                        IsolatedZipInspector.siftDescriptor(fd, archive.name, request),
                        1, true, 65536, true
                    )
                }
                assertEquals("notes/item-255.txt", hit.hits.single().name)
                assertEquals(position, Os.lseek(fd.fileDescriptor, 0L, OsConstants.SEEK_CUR))
            }
            assertArrayEquals(before, digest(archive))
        } finally {
            root.deleteRecursively()
        }
    }

}
