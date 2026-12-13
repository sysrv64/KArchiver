package com.kerneldroid.karchiver.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
}
