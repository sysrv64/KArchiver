package com.kerneldroid.karchiver.data.elevation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RootEngineParseTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parsesStandaloneMarkedLine() {
        assertEquals(0, parseMarkedExitCode("__KARCHIVER_MARK_abc 0", "__KARCHIVER_MARK_abc"))
    }

    @Test
    fun parsesGluedMarkedLine() {
        assertEquals(
            12,
            parseMarkedExitCode("partial output__KARCHIVER_MARK_abc 12", "__KARCHIVER_MARK_abc")
        )
    }

    @Test
    fun returnsNullWhenMarkAbsent() {
        assertNull(parseMarkedExitCode("plain output line", "__KARCHIVER_MARK_abc"))
    }

    @Test
    fun garbageExitCodeFallsBackToOne() {
        assertEquals(1, parseMarkedExitCode("__KARCHIVER_MARK_abc garbage", "__KARCHIVER_MARK_abc"))
    }

    @Test
    fun isOwnAppDataPathMatchesAnyAndroidUserId() {
        val pkg = "com.kerneldroid.karchiver"
        assertTrue(isOwnAppDataPathForPackage("/data/user/0/$pkg/cache/a.zip", pkg))
        assertTrue(isOwnAppDataPathForPackage("/data/user/10/$pkg/cache/a.zip", pkg))
        assertTrue(isOwnAppDataPathForPackage("/data/user/999/$pkg/files/x", pkg))
        assertTrue(isOwnAppDataPathForPackage("/data/data/$pkg/cache/a.zip", pkg))
        assertTrue(isOwnAppDataPathForPackage("/storage/emulated/0/Android/data/$pkg/cache/a", pkg))
        assertTrue(isOwnAppDataPathForPackage("/storage/emulated/10/Android/data/$pkg/files/b", pkg))

        assertFalse(isOwnAppDataPathForPackage("/data/user/10/${pkg}.evil/cache/a", pkg))
        assertFalse(isOwnAppDataPathForPackage("/data/user/abc/$pkg/cache/a", pkg))
        assertFalse(isOwnAppDataPathForPackage("/storage/emulated/0/Download/a.zip", pkg))
    }

    @Test
    fun isSameOrDescendantPathDetectsSelfAndSubdirectories() {
        val base = tempFolder.newFolder("srcDir")
        val child = File(base, "sub/nested")
        val sibling = File(tempFolder.root, "srcDir2")
        assertTrue(isSameOrDescendantPath(base, base))
        assertTrue(isSameOrDescendantPath(base, child))
        assertFalse(isSameOrDescendantPath(base, sibling))
    }

    @Test
    fun parseLsOutputPreservesLastEntryWithoutTrailingNewline() {
        val dir = File("/tmp/testdir")
        val withNewline = RootEngine.parseLsOutput(dir, "alpha.txt\nbeta/\n")
        assertEquals(listOf(File(dir, "alpha.txt"), File(dir, "beta")), withNewline)

        val truncatedNoNewline = RootEngine.parseLsOutput(dir, "alpha.txt\nbeta/")
        assertEquals(listOf(File(dir, "alpha.txt"), File(dir, "beta")), truncatedNoNewline)

        val detailedTruncated = RootEngine.parseLsDetailed(dir, "alpha.txt\nbeta/")
        assertEquals(2, detailedTruncated.size)
        assertEquals("alpha.txt", detailedTruncated[0].file.name)
        assertFalse(detailedTruncated[0].isDirectory)
        assertEquals("beta", detailedTruncated[1].file.name)
        assertTrue(detailedTruncated[1].isDirectory)
    }

    @Test
    fun isUnsupportedFlagDistinguishesBadFlagFromPermissionDenied() {
        assertTrue(RootEngine.isUnsupportedFlag("", "su: unrecognized option '--mount-master'"))
        assertTrue(RootEngine.isUnsupportedFlag("", "su: invalid option -- m"))
        assertFalse(RootEngine.isUnsupportedFlag("", "Permission denied"))
        assertFalse(RootEngine.isUnsupportedFlag("", ""))
    }
}
