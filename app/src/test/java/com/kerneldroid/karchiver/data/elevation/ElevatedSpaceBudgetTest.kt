// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.data.elevation

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ElevatedSpaceBudgetTest {
    @get:Rule val tmp = TemporaryFolder()

    // Production never resolves a privileged utility from a writable destination or a caller's PATH.
    // Substitute only the trusted applet prefix for host GNU/Toybox fixture runs.
    private fun hostCommand(cmd: String): String {
        val production = "export LC_ALL=C PATH=/system/bin;"
        assertTrue(cmd.contains(production))
        return cmd.replace(production, "export LC_ALL=C;")
    }

    @Test fun admitsOnlySpecificCurrentUserDirectoriesAndKnownActors() {
        val external = "/storage/emulated/0/Android/data/example.app/archives"
        assertTrue(spaceDirectoryAllowed(external, 10001, 2000))
        assertTrue(spaceDirectoryAllowed("/storage/D6D5-C001/Android/obb/example.game", 10001, 0))
        assertTrue(spaceDirectoryAllowed("/storage/emulated/2/Android/obb/example.game/Maps", 210001, 2000))
        assertTrue(spaceDirectoryAllowed("/data/user/2/example.app/cache", 210001, 0))
        assertTrue(spaceDirectoryAllowed("/data/local/tmp/results", 10001, 0))
        assertFalse(spaceDirectoryAllowed("/data/user/2/example.app/cache", 210001, 2000))
        assertFalse(spaceDirectoryAllowed(external, 210001, 0))
        assertFalse(spaceDirectoryAllowed(external, 10001, 1000))
        assertFalse(spaceDirectoryAllowed(external, 0, 0))
        for (p in listOf("/", "/system/bin", "/proc/self/fd", "/data/user/1/example.app",
            "/storage/emulated/0/Android/data/com..example", "$external/../else", "$external//abc",
            "$external/line\nname", "$external/${"q".repeat(256)}")) {
            assertFalse(p, spaceDirectoryAllowed(p, 10001, 0))
        }
    }

    @Test fun availableIsNotFreeAndOnlyAvailableBlocksAreMultiplied() {
        val session = Any()
        fun decode(vararg values: Long) = decodeSpaceBudget("shizuku:2000", session, values)
        assertEquals(2048L, decode(7, 12, 2, 1000, 1024, 4096, 1)!!.availableBytes)
        assertEquals(4096L, decode(7, 12, 2, 1000, 1024, 4096, 1)!!.allocationUnit)
        assertEquals(0L, decode(7, 12, 0, 0, 4096, 4096, 1)!!.availableBytes)
        // Android 8.1 Toybox and modern stat swap these two fields.
        for (units in listOf("1024 4096", "4096 1024")) {
            val root = requireNotNull(parseRootSpaceAnswer("7 12 2 1000 $units 1", session))
            assertEquals(2048L, root.availableBytes)
            assertEquals(4096L, root.allocationUnit)
        }
        assertNull(decode(7, 0, 2, 1000, 4096, 4096, 0))
        assertNull(decode(7, 12, -1, 1000, 4096, 4096, 0))
        assertNull(decode(7, 12, 1001, 1000, 4096, 4096, 0))
        assertNull(decode(7, 12, 1, 1000, 4096, 12288, 0))
        assertNull(decode(7, 12, Long.MAX_VALUE, Long.MAX_VALUE, 4096, 4096, 0))
        for (s in listOf("not a budget", "7 12 2 10 4096 4096 -1", "7 12 2 10 4096 4096 1 trailing",
            "7 12 2 10 4096 4096 1\n7 12 2 10 4096 4096 1")) assertNull(parseRootSpaceAnswer(s, session))
    }

    @Test fun spaceRefreshBindsDirectoryStateAllocationAndSessionButNotLiveFreeBytes() {
        val session = Any()
        fun observe(state: Int, blocks: Int, owner: Any = session) =
            parseRootSpaceAnswer("7 12 $blocks 400 1024 4096 $state", owner)!!
        assertEquals(observe(0, 0).identity, observe(0, 120).identity)
        assertNotEquals(observe(0, 0).identity, observe(1, 0).identity)
        assertNotEquals(observe(1, 0).identity, observe(2, 0).identity)
        assertNotEquals(observe(1, 0).identity, observe(1, 0, Any()).identity)
        assertFalse(observe(2, 5).identity.freshTarget)
    }

    /** No privileged account is needed to exercise the exact read-only shell observation. */
    @Test fun actualShellSeesSelectedFilesystemAndDoesNotCreateMissingDirectory() {
        assumeTrue(File("/bin/sh").canExecute() && File("/usr/bin/stat").canExecute())
        val parent = tmp.newFolder("архивы ' [1] (2026) $").canonicalFile
        val folder = File(parent, "выход ' [2] $")
        val session = Any()
        fun read(dir: File): ElevatedSpaceBudget? {
            val command = rootSpaceCommand(dir) ?: return null
            val p = ProcessBuilder("/bin/sh", "-c", hostCommand(command)).start()
            val out = p.inputStream.bufferedReader().use { it.readText() }
            return if (p.waitFor() == 0) parseRootSpaceAnswer(out, session) else null
        }
        val missing = requireNotNull(read(folder))
        assertTrue(missing.identity.missing)
        assertEquals((Files.getAttribute(parent.toPath(), "unix:ino") as Number).toLong(), missing.inode)
        assertEquals((Files.getAttribute(parent.toPath(), "unix:dev") as Number).toLong(), missing.device)
        assertFalse(folder.exists())
        assertTrue(folder.mkdir())
        val empty = requireNotNull(read(folder))
        assertTrue(empty.identity.freshTarget)
        assertFalse(empty.identity.missing)
        assertNotEquals(missing.inode, empty.inode)
        File(folder, ".previous").writeText("preserve")
        assertFalse(requireNotNull(read(folder)).identity.freshTarget)
        assertEquals("preserve", File(folder, ".previous").readText())
        val link = File(parent, "alias")
        Files.createSymbolicLink(link.toPath(), folder.toPath())
        assertNull(read(link))
        assertNull(read(File(link, "missing")))
        val dangling = File(parent, "dangling")
        Files.createSymbolicLink(dangling.toPath(), File(parent, "absent").toPath())
        assertNull(read(dangling))
        assertNull(read(File(folder, ".previous")))
        assertNull(read(File(parent, "never/created")))
        assertNull(rootSpaceCommand(File("relative")))
        assertNull(rootSpaceCommand(File(parent, "line\nbreak")))
    }
    @Test fun oldFindWithoutQuitCannotMistakeListingFailureForEmptyDirectory() {
        assumeTrue(File("/bin/sh").canExecute() && File("/usr/bin/find").canExecute())
        val root = tmp.newFolder().canonicalFile
        val target = File(root, "target").apply { mkdir() }
        val bin = File(root, "bin").apply { mkdir() }
        File(bin, "find").apply {
            writeText("""
                #!/bin/sh
                for arg in "${'$'}@"; do [ "${'$'}arg" = -quit ] && exit 1; done
                [ "${'$'}DENY_TEST_FIND" = 1 ] && exit 1
                exec /usr/bin/find "${'$'}@"
            """.trimIndent())
            check(setExecutable(true))
        }
        fun read(deny: Boolean): ElevatedSpaceBudget? {
            val command = hostCommand(requireNotNull(rootSpaceCommand(target)))
            val pb = ProcessBuilder("/bin/sh", "-c", command)
            pb.environment()["PATH"] = "${bin.path}:${pb.environment()["PATH"]}"
            pb.environment()["DENY_TEST_FIND"] = if (deny) "1" else "0"
            val process = pb.start()
            val text = process.inputStream.bufferedReader().use { it.readText() }
            return if (process.waitFor() == 0) parseRootSpaceAnswer(text, root) else null
        }
        assertTrue(requireNotNull(read(false)).identity.freshTarget)
        assertNull(read(true))
        File(target, ".existing").writeText("preserve")
        assertFalse(requireNotNull(read(false)).identity.freshTarget)
        assertEquals("preserve", File(target, ".existing").readText())
    }

    @Test fun actualShellChecksProtectedFileIdentityWithoutCopyingIt() {
        assumeTrue(File("/bin/sh").canExecute() && File("/usr/bin/stat").canExecute())
        val parent = tmp.newFolder().canonicalFile
        val archive = File(parent, "source ' [2026] $.zip").apply { writeBytes(byteArrayOf(0, 1, 2, 3)) }
        val session = Any()
        fun read(file: File): RootSpaceFile? {
            val p = ProcessBuilder("/bin/sh", "-c", hostCommand(rootSpaceSourceCommand(file) ?: return null)).start()
            val out = p.inputStream.bufferedReader().use { it.readText() }
            return if (p.waitFor() == 0) parseRootSpaceFile(out, session) else null
        }
        val result = requireNotNull(read(archive))
        assertEquals(4L, result.length)
        assertEquals((Files.getAttribute(archive.toPath(), "unix:ino") as Number).toLong(), result.inode)
        val alias = File(parent, "alias")
        Files.createSymbolicLink(alias.toPath(), archive.toPath())
        assertNull(read(alias))
        val link = File(parent, "linked")
        Files.createLink(link.toPath(), archive.toPath())
        assertNull(read(archive))
        assertNull(read(File(parent, "missing")))
        assertArrayEquals(byteArrayOf(0, 1, 2, 3), archive.readBytes())
    }
    @Test fun inaccessibleLeafIsNotMisclassifiedAsConfirmedMissing() {
        assumeTrue(File("/bin/sh").canExecute())
        val root = tmp.newFolder().canonicalFile
        val target = File(root, "new")
        val bin = File(root, "bin").apply { mkdir() }
        File(bin, "stat").apply {
            writeText("#!/bin/sh\nprintf '%s\\n' 'stat: access: Permission denied' >&2\nexit 1\n")
            check(setExecutable(true))
        }
        val pb = ProcessBuilder("/bin/sh", "-c", hostCommand(requireNotNull(rootSpaceCommand(target))))
        pb.environment()["PATH"] = "${bin.path}:${pb.environment()["PATH"]}"
        val p = pb.start()
        assertNotEquals(0, p.waitFor())
        assertEquals("", p.inputStream.bufferedReader().use { it.readText() })
        assertFalse(target.exists())
    }
}
