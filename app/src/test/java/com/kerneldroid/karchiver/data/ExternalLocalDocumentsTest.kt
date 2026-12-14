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
            val error = assertThrows(ExternalSaveException::class.java) {
                ExternalLocalDocuments.overwriteInPlace(file, original, "a replacement long enough to fail".toByteArray())
            }
            assertTrue(error.invalidatesSession)
            if (file.stall) {
                assertEquals(ExternalSaveException.Outcome.UNVERIFIED, error.outcome)
            } else {
                assertEquals(ExternalSaveException.Outcome.ROLLED_BACK, error.outcome)
                assertArrayEquals(original, file.content)
            }
        }
    }

    @Test
    fun overwriteInPlaceReportsWhenOriginalCannotBeRestored() {
        val file = FakeFile(original).apply { failEverything = true }
        val error = assertThrows(ExternalSaveException::class.java) {
            ExternalLocalDocuments.overwriteInPlace(file, original, "replacement".toByteArray())
        }
        assertEquals(ExternalSaveException.Outcome.UNVERIFIED, error.outcome)
        assertTrue(error.cause is IOException)
    }

    // Provider classification (review I29-02 and I29-07).

    private fun role(
        authority: String?,
        path: String,
        served: String? = authority,
        pkg: String? = "com.android.providers.media.module",
        system: Boolean = true,
        userId: Int = 0,
        sdkInt: Int = 34
    ) = ExternalLocalDocuments.providerRole(authority, path.split('/').filter { it.isNotEmpty() }, served, pkg, system, userId, sdkInt)

    @Test
    fun mediaProviderUrisAreClassifiedBeforeTheirItemIsParsed() {
        listOf(
            "external/file/42",
            "external_primary/file/42",
            "external/images/media/42",
            "external/downloads/42",
            "internal/file/42",
            "external/file/42/extra",
            "external/file/abc",
            ""
        ).forEach { path ->
            assertEquals(path, ExternalProviderRole.MEDIA_STORE, role("media", path))
        }
        // Only the accepted item form is then editable.
        assertEquals(42L, ExternalLocalDocuments.mediaStoreFileItemId("media", listOf("external", "file", "42"), null, null))
        assertNull(ExternalLocalDocuments.mediaStoreFileItemId("media", listOf("external", "images", "42"), null, null))
        assertNull(ExternalLocalDocuments.mediaStoreFileItemId("media", listOf("external", "file", "42"), "x=1", null))
        assertNull(ExternalLocalDocuments.mediaStoreFileItemId("media", listOf("external", "file", "42"), null, "f"))
    }

    @Test
    fun mediaProviderFormsThatCannotBeEditedAreUnsupportedNotPathEditable() {
        assertEquals(ExternalProviderRole.UNSUPPORTED, role("0@media", "external/file/42"))
        assertEquals(ExternalProviderRole.UNSUPPORTED, role("10@media", "external/file/42", served = "media"))
        assertEquals(ExternalProviderRole.UNSUPPORTED, role("media", "external/file/42", system = false))
        assertEquals(
            "a provider that also serves media is never a path provider",
            ExternalProviderRole.UNSUPPORTED,
            role(
                "com.sec.android.app.myfiles.FileProvider",
                "device_storage/0/Documents/a.txt",
                served = "com.sec.android.app.myfiles.FileProvider;media",
                pkg = "com.sec.android.app.myfiles"
            )
        )
    }

    @Test
    fun indexedMediaStoreItemsAreEditableFromAndroid12AndReadOnlyBefore() {
        assertEquals(ExternalProviderRole.MEDIA_STORE, role("media", "external/file/42", sdkInt = 31))
        assertEquals(ExternalProviderRole.MEDIA_STORE, role("media", "external/file/42", sdkInt = 36))
        listOf(29, 30).forEach { sdk ->
            assertEquals("API $sdk", ExternalProviderRole.UNSUPPORTED, role("media", "external/file/42", sdkInt = sdk))
            assertEquals(
                "API $sdk keeps Samsung My Files path editing",
                ExternalProviderRole.VERIFIED_PATH,
                role(
                    "com.sec.android.app.myfiles.FileProvider",
                    "device_storage/0/Documents/a.txt",
                    pkg = "com.sec.android.app.myfiles",
                    sdkInt = sdk
                )
            )
        }
    }

    @Test
    fun onlySupportedSystemProvidersUseTheVerifiedPathRoute() {
        val myFiles = "com.sec.android.app.myfiles.FileProvider"
        val pkg = "com.sec.android.app.myfiles"
        assertEquals(ExternalProviderRole.VERIFIED_PATH, role(myFiles, "device_storage/0/Documents/a.txt", pkg = pkg))
        assertEquals(
            ExternalProviderRole.VERIFIED_PATH,
            role(myFiles, "device_storage/10/a.txt", pkg = pkg, userId = 10)
        )
        listOf(
            role(myFiles, "device_storage/0/Documents/a.txt", pkg = pkg, system = false),
            role(myFiles, "device_storage/0/Documents/a.txt", pkg = "com.example.impostor"),
            role(myFiles, "device_storage/150/Documents/a.txt", pkg = pkg),
            role(myFiles, "device_storage/0", pkg = pkg),
            role(myFiles, "sd_card/0/a.txt", pkg = pkg),
            role("0@$myFiles", "device_storage/0/Documents/a.txt", served = myFiles, pkg = pkg),
            role(myFiles, "device_storage/0/a.txt", served = "com.example.other", pkg = pkg),
            role("com.android.externalstorage.documents", "document/primary%3Aa.txt", pkg = "com.android.externalstorage"),
            role("com.example.files", "files/a.txt", pkg = "com.example.files"),
            role(null, "a.txt")
        ).forEach { assertEquals(ExternalProviderRole.UNSUPPORTED, it) }
    }

    // Bounded reads of a save baseline (review I29-03).

    private class GrowingSource(var data: ByteArray) {
        var reads = 0L
        var onRead: (Long) -> Unit = {}
        fun read(buf: ByteArray, off: Int, len: Int, pos: Long): Int {
            onRead(pos)
            reads += 1
            if (pos >= data.size) return 0
            val n = minOf(len, data.size - pos.toInt(), 3)
            System.arraycopy(data, pos.toInt(), buf, off, n)
            return n
        }
    }

    @Test
    fun readExactlyReturnsTheExpectedBytesInShortReads() {
        val source = GrowingSource("hello world".toByteArray())
        assertArrayEquals("hello world".toByteArray(), ExternalLocalDocuments.readExactly(11, 100, source::read))
        assertArrayEquals(ByteArray(0), ExternalLocalDocuments.readExactly(0, 100, GrowingSource(ByteArray(0))::read))
    }

    @Test
    fun readExactlyRefusesSizesBeyondTheLimitWithoutReading() {
        val source = GrowingSource(ByteArray(0))
        assertNull(ExternalLocalDocuments.readExactly(1L shl 40, 2L * 1024 * 1024, source::read))
        assertNull(ExternalLocalDocuments.readExactly(-1, 100, source::read))
        assertEquals(0L, source.reads)
    }

    @Test
    fun readExactlyDetectsGrowthAndShrinkageDuringTheRead() {
        val grows = GrowingSource("0123456789".toByteArray())
        grows.onRead = { pos -> if (pos >= 6) grows.data = "0123456789 and more".toByteArray() }
        assertNull(ExternalLocalDocuments.readExactly(10, 100, grows::read))

        val shrinks = GrowingSource("0123456789".toByteArray())
        shrinks.onRead = { pos -> if (pos >= 6) shrinks.data = "012345".toByteArray() }
        assertNull(ExternalLocalDocuments.readExactly(10, 100, shrinks::read))
    }

    // The mapped-path check shared by every MediaStore load and save check (review I29-02).

    @Test
    fun mappedMediaProviderPathRequiresTheDescriptorsFile() {
        val descriptor = LocalFileIdentity(device = 166, inode = 1908070, size = 11, modifiedSeconds = 1)
        val link = "/mnt/user/0/emulated/0/Documents/Rw-test2.txt"
        val mapped = "/storage/emulated/0/Documents/Rw-test2.txt"
        fun check(link: String, userId: Int = 0, at: (String) -> LocalFileIdentity?) =
            ExternalLocalDocuments.verifiedMediaProviderPath(link, root, userId, descriptor, at)

        val seen = mutableListOf<String>()
        assertEquals(mapped, check(link) { seen += it; descriptor.copy(size = 99, modifiedSeconds = 2) })
        assertEquals(listOf(mapped), seen)
        assertNull("wrong device", check(link) { descriptor.copy(device = 167) })
        assertNull("wrong inode", check(link) { descriptor.copy(inode = 1908071) })
        assertNull("missing, or a symlink (lstat is not a regular file)", check(link) { null })
        assertNull("another user", check("/mnt/user/0/emulated/150/Documents/Rw-test2.txt") { descriptor })
        assertNull("another user's root", check(link, userId = 10) { descriptor })
        // A direct link needs no mapping and is compared with the row by the caller.
        assertEquals(mapped, check(mapped) { error("not needed for a direct link") })
    }
}
