package com.kerneldroid.karchiver.data

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalLocalDocumentsTest {

    private val root = "/storage/emulated/0"

    @Test
    fun acceptsRegularPathsInPrimarySharedStorage() {
        assertEquals(
            "/storage/emulated/0/Documents/notes.txt",
            ExternalLocalDocuments.sharedStoragePath("/storage/emulated/0/Documents/notes.txt", root)
        )
        assertEquals(
            "/storage/emulated/0/readme.md",
            ExternalLocalDocuments.sharedStoragePath("/storage/emulated/0/readme.md", "$root/")
        )
        assertEquals(
            "/storage/emulated/10/Download/a.txt",
            ExternalLocalDocuments.sharedStoragePath("/storage/emulated/10/Download/a.txt", "/storage/emulated/10")
        )
    }

    @Test
    fun rejectsPathsOutsidePrimarySharedStorage() {
        listOf(
            "/storage/emulated/10/Documents/notes.txt",
            "/storage/emulated/00/Documents/notes.txt",
            "/storage/1234-ABCD/notes.txt",
            "/data/media/0/Documents/notes.txt",
            "/mnt/user/0/emulated/0/Documents/notes.txt",
            "/mnt/pass_through/0/emulated/0/Documents/notes.txt",
            "/data/data/com.example/cache/snapshot.txt",
            "/data/user/0/com.kerneldroid.karchiver/cache/incoming/a/notes.txt",
            "/system/etc/hosts",
            "pipe:[12345]",
            "socket:[12345]",
            "anon_inode:[memfd]",
            "Documents/notes.txt",
            "",
            root,
            "$root/"
        ).forEach { path ->
            assertNull(path, ExternalLocalDocuments.sharedStoragePath(path, root))
        }
    }

    @Test
    fun rejectsAppManagedDirectoriesInAnyCase() {
        listOf(
            "$root/Android/data/com.example/files/notes.txt",
            "$root/Android/obb/com.example/main.obb",
            "$root/android/DATA/com.example/notes.txt",
            "$root/ANDROID/media/com.example/notes.txt",
            "$root/Android"
        ).forEach { path ->
            assertNull(path, ExternalLocalDocuments.sharedStoragePath(path, root))
        }
        assertEquals(
            "$root/Documents/Android/notes.txt",
            ExternalLocalDocuments.sharedStoragePath("$root/Documents/Android/notes.txt", root)
        )
    }

    @Test
    fun rejectsTraversalAndAmbiguousSegments() {
        listOf(
            "$root/Documents/../Android/data/x.txt",
            "$root/../0/Documents/x.txt",
            "$root/Documents/./x.txt",
            "$root//Documents/x.txt",
            "$root/Documents/",
            "$root/Documents/x.txt (deleted)",
            "$root/Documents/x\u0000.txt"
        ).forEach { path ->
            assertNull(path, ExternalLocalDocuments.sharedStoragePath(path, root))
        }
    }

    @Test
    fun rejectsUnusableRoots() {
        assertNull(ExternalLocalDocuments.sharedStoragePath("/storage/emulated/0/a.txt", ""))
        assertNull(ExternalLocalDocuments.sharedStoragePath("/storage/emulated/0/a.txt", "storage/emulated/0"))
    }

    @Test
    fun mapsMediaProviderUserViewToPrimaryStorage() {
        assertEquals(
            "/storage/emulated/0/Documents/Rw-test2.txt",
            ExternalLocalDocuments.mediaProviderDescriptorPath("/mnt/user/0/emulated/0/Documents/Rw-test2.txt", root, 0)
        )
        assertEquals(
            "/storage/emulated/0/Documents/notes.txt",
            ExternalLocalDocuments.mediaProviderDescriptorPath("/storage/emulated/0/Documents/notes.txt", root, 0)
        )
        assertEquals(
            "/storage/emulated/10/a.txt",
            ExternalLocalDocuments.mediaProviderDescriptorPath("/mnt/user/10/emulated/10/a.txt", "/storage/emulated/10", 10)
        )
    }

    @Test
    fun rejectsMediaProviderViewsOfOtherUsersOrLocations() {
        listOf(
            "/mnt/user/0/emulated/150/Documents/a.txt",
            "/mnt/user/150/emulated/150/Documents/a.txt",
            "/mnt/user/150/emulated/0/Documents/a.txt",
            "/mnt/user/0/emulated/0/Android/data/x/a.txt",
            "/mnt/user/0/emulated/0/../0/Documents/a.txt",
            "/mnt/user/0/emulated/0//Documents/a.txt",
            "/mnt/user/0/emulated/0/Documents/a.txt (deleted)",
            "/mnt/user/0/emulated/0/",
            "/mnt/user/0/emulated/0",
            "/mnt/pass_through/0/emulated/0/Documents/a.txt",
            "/mnt/media_rw/1234-5678/a.txt",
            "/data/media/0/Documents/a.txt",
            "/mnt/user/0/1234-5678/a.txt"
        ).forEach { path ->
            assertNull(path, ExternalLocalDocuments.mediaProviderDescriptorPath(path, root, 0))
        }
        assertNull(ExternalLocalDocuments.mediaProviderDescriptorPath("/mnt/user/0/emulated/0/a.txt", "/storage/emulated/10", 10))
        assertNull(ExternalLocalDocuments.mediaProviderDescriptorPath("/mnt/user/0/emulated/0/a.txt", "/sdcard", 0))
        assertNull(ExternalLocalDocuments.mediaProviderDescriptorPath("/mnt/user/0/emulated/0/a.txt", root, -1))
    }

    @Test
    fun identityRequiresDeviceAndInode() {
        val base = LocalFileIdentity(device = 93, inode = 1610007, size = 40, modifiedSeconds = 100)
        assertTrue(base.sameFileAs(base.copy(size = 41, modifiedSeconds = 200)))
        assertFalse(base.sameFileAs(base.copy(device = 64820)))
        assertFalse(base.sameFileAs(base.copy(inode = 1610008)))
        assertFalse(base == base.copy(size = 41))
        assertFalse(base == base.copy(modifiedSeconds = 101))
    }

    @Test
    fun contentHashDetectsEqualSizeChanges() {
        val a = ExternalLocalDocuments.sha256("abc".toByteArray())
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", a)
        assertFalse(a == ExternalLocalDocuments.sha256("abd".toByteArray()))
    }

    @Test
    fun acceptsOnlyMediaStoreFileItemUris() {
        assertEquals(42L, ExternalLocalDocuments.mediaStoreFileItemId("media", listOf("external", "file", "42"), null, null))
        assertEquals(
            1000013197L,
            ExternalLocalDocuments.mediaStoreFileItemId("media", listOf("external_primary", "file", "1000013197"), null, null)
        )
        listOf(
            "10@media" to listOf("external", "file", "42"),
            "media2" to listOf("external", "file", "42"),
            "com.example.media" to listOf("external", "file", "42"),
            null to listOf("external", "file", "42"),
            "media" to listOf("external", "file"),
            "media" to listOf("external", "file", "42", "x"),
            "media" to listOf("external", "images", "media", "42"),
            "media" to listOf("external", "downloads", "42"),
            "media" to listOf("internal", "file", "42"),
            "media" to listOf("1234-abcd", "file", "42"),
            "media" to listOf("external", "file", "0"),
            "media" to listOf("external", "file", "-1"),
            "media" to listOf("external", "file", "4a"),
            "media" to listOf("external", "file", ""),
            "media" to listOf("external", "file", "1234567890123456789")
        ).forEach { (authority, segments) ->
            assertNull("$authority $segments", ExternalLocalDocuments.mediaStoreFileItemId(authority, segments, null, null))
        }
        assertNull(ExternalLocalDocuments.mediaStoreFileItemId("media", listOf("external", "file", "42"), "a=b", null))
        assertNull(ExternalLocalDocuments.mediaStoreFileItemId("media", listOf("external", "file", "42"), null, "frag"))
    }

    private val document = MediaStoreRow(
        id = 42,
        volumeName = "external_primary",
        relativePath = "Documents/notes/",
        displayName = "todo.md",
        dataPath = "/storage/emulated/0/Documents/notes/todo.md",
        isPending = false,
        isTrashed = false,
        mediaType = ExternalLocalDocuments.MEDIA_TYPE_DOCUMENT
    )

    @Test
    fun acceptsConsistentMediaStoreDocumentRows() {
        assertEquals("/storage/emulated/0/Documents/notes/todo.md", ExternalLocalDocuments.mediaStoreDocumentPath(document, 42, root))
        assertEquals(
            "/storage/emulated/0/Documents/notes/todo.md",
            ExternalLocalDocuments.mediaStoreDocumentPath(document.copy(mediaType = ExternalLocalDocuments.MEDIA_TYPE_NONE), 42, root)
        )
        assertEquals(
            "/storage/emulated/0/top.txt",
            ExternalLocalDocuments.mediaStoreDocumentPath(
                document.copy(relativePath = "/", displayName = "top.txt", dataPath = "/storage/emulated/0/top.txt"),
                42,
                root
            )
        )
    }

    @Test
    fun rejectsIneligibleOrInconsistentMediaStoreRows() {
        listOf(
            document.copy(id = 43),
            document.copy(isPending = true),
            document.copy(isTrashed = true),
            document.copy(volumeName = "1234-abcd"),
            document.copy(volumeName = null),
            document.copy(mediaType = 1),
            document.copy(mediaType = 2),
            document.copy(mediaType = 3),
            document.copy(mediaType = 5),
            document.copy(displayName = null),
            document.copy(displayName = ""),
            document.copy(displayName = ".."),
            document.copy(displayName = "a/todo.md"),
            document.copy(relativePath = null),
            document.copy(relativePath = "Documents/notes"),
            document.copy(dataPath = null),
            document.copy(dataPath = "/storage/emulated/0/Documents/notes/other.md"),
            document.copy(dataPath = "/storage/emulated/0/Documents/notes/.pending-1-todo.md"),
            document.copy(dataPath = "/storage/1234-ABCD/Documents/notes/todo.md"),
            document.copy(
                relativePath = "Android/media/com.example/",
                dataPath = "/storage/emulated/0/Android/media/com.example/todo.md"
            ),
            document.copy(relativePath = "Documents/../Android/data/", dataPath = "/storage/emulated/0/Documents/../Android/data/todo.md")
        ).forEach { row ->
            assertNull(row.toString(), ExternalLocalDocuments.mediaStoreDocumentPath(row, 42, root))
        }
    }

    @Test
    fun sessionBindingsUseInstanceIdentity() {
        val bindings = SessionBindings<Key, String>()
        val first = Key("content://media/external/file/42")
        val second = Key("content://media/external/file/42")
        assertEquals(first, second)
        assertNotSame(first, second)
        bindings.put(first, "first baseline")
        assertNull(bindings.get(second))
        bindings.put(second, "second baseline")
        bindings.put(first, "first after save")
        assertEquals("first after save", bindings.get(first))
        assertEquals("second baseline", bindings.get(second))
        assertEquals(2, bindings.size())
        assertSame("first after save", bindings.get(first))
    }

    @Test
    fun sessionBindingsForgetCollectedSessions() {
        val bindings = SessionBindings<Key, String>()
        val kept = Key("kept")
        bindings.put(kept, "kept")
        repeat(100) { bindings.put(Key("transient-$it"), "transient") }
        var remaining = bindings.size()
        repeat(50) {
            if (remaining == 1) return@repeat
            System.gc()
            Thread.sleep(10)
            remaining = bindings.size()
        }
        assertEquals(1, remaining)
        assertEquals("kept", bindings.get(kept))
    }

    private data class Key(val uri: String)

    private class FakeFile(initial: ByteArray) : PositionalFile {
        var content = initial.copyOf()
        var maxChunk = Int.MAX_VALUE
        var failWriteAfterBytes = -1
        var failTruncate = false
        var failSync = false
        var failEverything = false
        var stall = false
        private var writtenBytes = 0

        override fun write(bytes: ByteArray, offset: Int, count: Int, position: Long): Int {
            if (failEverything) throw IOException("device gone")
            if (stall) return 0
            val n = minOf(count, maxChunk)
            if (failWriteAfterBytes >= 0 && writtenBytes + n > failWriteAfterBytes) {
                val partial = (failWriteAfterBytes - writtenBytes).coerceAtLeast(0)
                place(bytes, offset, partial, position)
                writtenBytes += partial
                failWriteAfterBytes = -1
                throw IOException("ENOSPC")
            }
            place(bytes, offset, n, position)
            writtenBytes += n
            return n
        }

        private fun place(bytes: ByteArray, offset: Int, count: Int, position: Long) {
            val end = position.toInt() + count
            if (end > content.size) content = content.copyOf(end)
            System.arraycopy(bytes, offset, content, position.toInt(), count)
        }

        override fun truncate(length: Long) {
            if (failEverything) throw IOException("device gone")
            if (failTruncate) {
                failTruncate = false
                throw IOException("EIO")
            }
            content = content.copyOf(length.toInt())
        }

        override fun sync() {
            if (failEverything) throw IOException("device gone")
            if (failSync) {
                failSync = false
                throw IOException("EIO")
            }
        }
    }

    private val original = "original line one\noriginal line two\n".toByteArray()

    @Test
    fun overwriteInPlaceWritesShorterAndLongerContentWithShortWrites() {
        val file = FakeFile(original).apply { maxChunk = 3 }
        ExternalLocalDocuments.overwriteInPlace(file, original, "short".toByteArray())
        assertArrayEquals("short".toByteArray(), file.content)
        val longer = "a considerably longer replacement than the original content".toByteArray()
        ExternalLocalDocuments.overwriteInPlace(file, "short".toByteArray(), longer)
        assertArrayEquals(longer, file.content)
    }

    @Test
    fun overwriteInPlaceRestoresOriginalAfterWriteTruncateOrSyncFailure() {
        listOf<FakeFile.() -> Unit>(
            { failWriteAfterBytes = 4 },
            { failTruncate = true },
            { failSync = true },
            { stall = true }
        ).forEach { inject ->
            val file = FakeFile(original).apply(inject)
            val error = assertThrows(IOException::class.java) {
                ExternalLocalDocuments.overwriteInPlace(file, original, "a replacement long enough to fail".toByteArray())
            }
            if (file.stall) {
                assertEquals("Saving failed and the original content could not be restored", error.message)
            } else {
                assertEquals("Saving failed and the original content was restored", error.message)
                assertArrayEquals(original, file.content)
            }
        }
    }

    @Test
    fun overwriteInPlaceReportsWhenOriginalCannotBeRestored() {
        val file = FakeFile(original).apply { failEverything = true }
        val error = assertThrows(IOException::class.java) {
            ExternalLocalDocuments.overwriteInPlace(file, original, "replacement".toByteArray())
        }
        assertEquals("Saving failed and the original content could not be restored", error.message)
    }
}
