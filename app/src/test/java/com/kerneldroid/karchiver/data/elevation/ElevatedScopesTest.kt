package com.kerneldroid.karchiver.data.elevation

import com.kerneldroid.karchiver.data.FileSystemRepository
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ElevatedScopesTest {

    private class RecordingElevated(
        private val entries: Map<String, List<ElevatedEntry>> = emptyMap(),
        private val succeedOps: Boolean = true
    ) : ElevatedFS {
        val ops = mutableListOf<String>()

        override suspend fun listFiles(dir: File): List<File>? {
            ops.add("list:${dir.absolutePath}")
            return entries[dir.absolutePath]?.map { it.file }
        }

        override suspend fun listDetailed(dir: File): List<ElevatedEntry>? {
            ops.add("listDetailed:${dir.absolutePath}")
            return entries[dir.absolutePath]
        }

        override suspend fun deleteRecursively(targets: List<File>): Boolean {
            ops.add("delete:${targets.size}")
            return succeedOps
        }

        override suspend fun mkdirs(dir: File): Boolean {
            ops.add("mkdirs:${dir.absolutePath}")
            return succeedOps
        }

        override suspend fun chmod(path: File, mode: Int): Boolean {
            ops.add("chmod:${path.absolutePath}")
            return succeedOps
        }

        override suspend fun rename(src: File, dst: File): Boolean {
            ops.add("rename:${src.absolutePath}->${dst.absolutePath}")
            return succeedOps
        }

        override suspend fun setLastModified(path: File, millis: Long): Boolean {
            ops.add("mtime:${path.absolutePath}")
            return succeedOps
        }
    }

    @Test
    fun allEightScopeCombinationsEnforcedAcrossPathCategories() {
        val androidDataPaths = listOf(
            "/storage/emulated/0/Android/data",
            "/storage/emulated/0/Android/data/com.example.app/files",
            "/storage/emulated/0/Android/obb/com.example.game",
            "/sdcard/Android/data/com.foo",
            "/storage/ABCD-1234/Android/obb/pkg"
        )
        val systemPaths = listOf(
            "/",
            "/data",
            "/data/data/com.example.app",
            "/system",
            "/system/priv-app",
            "/vendor/etc/fstab",
            "/storage"
        )
        val userStoragePaths = listOf(
            "/storage/emulated/0/Download/archive.zip",
            "/sdcard/Documents/readme.txt",
            "/storage/emulated/0/Android/media/com.example"
        )

        for (androidData in listOf(false, true)) {
            for (system in listOf(false, true)) {
                for (writeAccess in listOf(false, true)) {
                    val scopes = ElevatedScopes(
                        androidData = androidData,
                        systemPaths = system,
                        writeAccess = writeAccess
                    )

                    for (p in androidDataPaths) {
                        assertEquals(
                            "read $p with $scopes",
                            androidData,
                            canUseElevatedForPath(p, write = false, scopes = scopes)
                        )
                        assertEquals(
                            "write $p with $scopes",
                            androidData && writeAccess,
                            canUseElevatedForPath(p, write = true, scopes = scopes)
                        )
                    }

                    for (p in systemPaths) {
                        assertEquals(
                            "read $p with $scopes",
                            system,
                            canUseElevatedForPath(p, write = false, scopes = scopes)
                        )
                        assertEquals(
                            "write $p with $scopes",
                            system && writeAccess,
                            canUseElevatedForPath(p, write = true, scopes = scopes)
                        )
                    }

                    for (p in userStoragePaths) {
                        assertTrue(
                            "read $p with $scopes",
                            canUseElevatedForPath(p, write = false, scopes = scopes)
                        )
                        assertEquals(
                            "write $p with $scopes",
                            writeAccess,
                            canUseElevatedForPath(p, write = true, scopes = scopes)
                        )
                    }
                }
            }
        }
    }

    @Test
    fun repositoryEnforcesReadOnlyAndPathScopes() {
        val fakeAndroidData = File("/storage/emulated/0/Android/data/com.demo")
        val fakeSystemDir = File("/system/etc")
        val engine = RecordingElevated(
            entries = mapOf(
                fakeAndroidData.absolutePath to listOf(
                    ElevatedEntry(File(fakeAndroidData, "save.dat"), false, 42L, 1000L, 0x1A4)
                ),
                fakeSystemDir.absolutePath to listOf(
                    ElevatedEntry(File(fakeSystemDir, "hosts"), false, 12L, 1000L, 0x1A4)
                )
            )
        )

        val repo = FileSystemRepository().apply {
            elevatedScopes = ElevatedScopes(
                androidData = true,
                systemPaths = false,
                writeAccess = false
            )
        }

        // Android/data read allowed; /system read blocked
        val dataItems = runBlocking { repo.listDir(fakeAndroidData, elevated = engine, elevatedFirst = true) }
        assertEquals(listOf("save.dat"), dataItems.map { it.name })

        val sysItems = runBlocking { repo.listDir(fakeSystemDir, elevated = engine, elevatedFirst = true) }
        assertFalse(engine.ops.contains("listDetailed:${fakeSystemDir.absolutePath}"))
        assertTrue(sysItems.isEmpty() || sysItems.none { it.name == "hosts" })

        // Write ops blocked when writeAccess = false
        val tmpDir = Files.createTempDirectory("karchiver-ro-test").toFile()
        val file = File(tmpDir, "a.txt").apply { writeText("hi") }
        val chmodResult = runBlocking { repo.chmod(file, 0x1A0, elevated = engine) }
        assertTrue(chmodResult.isSuccess)
        assertEquals("rw-r-----", java.nio.file.attribute.PosixFilePermissions.toString(
            Files.getPosixFilePermissions(file.toPath())
        ))
        assertFalse(engine.ops.any { it.startsWith("chmod:") })

        // Flip systemPaths = true and writeAccess = true
        repo.elevatedScopes = ElevatedScopes(androidData = false, systemPaths = true, writeAccess = true)
        assertFalse(repo.canUseElevatedForPath(fakeAndroidData.absolutePath, write = false))
        assertTrue(repo.canUseElevatedForPath(fakeSystemDir.absolutePath, write = true))
        val chmodAllowed = runBlocking { repo.chmod(file, 0x1A0, elevated = engine) }
        assertTrue(chmodAllowed.isSuccess)
        assertTrue(engine.ops.any { it.startsWith("chmod:") })
    }

    @Test
    fun elevationEngineMapsAllFourModes() {
        assertNull(elevationEngineFor("off"))
        assertNull(elevationEngineFor(""))
        assertEquals(ShizukuEngine, elevationEngineFor("shizuku"))
        assertEquals(NightzukuEngine, elevationEngineFor("nightzuku"))
        assertEquals(RootEngine, elevationEngineFor("root"))
    }

    @Test
    fun setLastModifiedUpdatesDirectFileAndRoutesProtectedPathsThroughElevated() {
        val tmpDir = Files.createTempDirectory("karchiver-mtime-test").toFile()
        val regularFile = File(tmpDir, "sample.txt").apply { writeText("hello") }
        val targetMillis = 1_700_000_000_000L
        val engine = RecordingElevated(succeedOps = true)
        val repo = FileSystemRepository().apply {
            elevatedScopes = ElevatedScopes(androidData = true, systemPaths = false, writeAccess = true)
        }

        // Regular writable file updates directly without touching elevated engine
        val directRes = runBlocking { repo.setLastModified(regularFile, targetMillis, elevated = engine) }
        assertTrue(directRes.isSuccess)
        assertTrue(kotlin.math.abs(regularFile.lastModified() - targetMillis) <= 2_000L)
        assertFalse(engine.ops.any { it.startsWith("mtime:") })

        // Protected Android/data path routes through elevated when writeAccess = true
        val protectedFile = File("/storage/emulated/0/Android/data/com.demo/save.dat")
        val elevatedRes = runBlocking { repo.setLastModified(protectedFile, targetMillis, elevated = engine) }
        assertTrue(elevatedRes.isSuccess)
        assertTrue(engine.ops.contains("mtime:${protectedFile.absolutePath}"))

        // Blocked when writeAccess = false
        repo.elevatedScopes = ElevatedScopes(androidData = true, systemPaths = false, writeAccess = false)
        val blockedRes = runBlocking { repo.setLastModified(protectedFile, targetMillis, elevated = engine) }
        assertTrue(blockedRes.isFailure)
    }
}
