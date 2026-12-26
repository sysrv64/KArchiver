package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LowSpaceSevenZEmptyTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun fixture(name: String) =
        checkNotNull(javaClass.getResourceAsStream("/molt/empty-sevenZ-$name.7z")).use { it.readBytes() }

    @Test fun emptyIndexNeverMasksAnUnownedPayloadOrDeletesInput() {
        if (!LowSpaceRustBridge.isAvailable()) return
        val stock = fixture("stock")
        val canonical = LowSpaceSevenZ.prefix(32, LowSpaceSevenZ.emptyIndex) + LowSpaceSevenZ.emptyIndex
        val protected = fixture("protected")
        val orphan = "orphan".toByteArray()
        val malformed = LowSpaceSevenZ.prefix(32L + orphan.size, LowSpaceSevenZ.emptyIndex) +
            orphan + LowSpaceSevenZ.emptyIndex
        val headerless = LowSpaceSevenZ.prefix(32L + orphan.size, byteArrayOf()) + orphan
        for ((bytes, expected) in listOf(
            stock to LowSpaceFailure.EMPTY, canonical to LowSpaceFailure.EMPTY,
            protected to LowSpaceFailure.EMPTY, malformed to LowSpaceFailure.SOLID_ARCHIVE_UNSUPPORTED,
            headerless to LowSpaceFailure.SOLID_ARCHIVE_UNSUPPORTED
        )) {
            val archive = tmp.newFile().apply { writeBytes(bytes) }
            val dest = tmp.newFolder()
            val engine = LowSpaceZipEngine(tmp.newFolder())
            val pw = if (bytes === protected) "molt-empty-test".toCharArray() else null
            if (bytes === protected) {
                assertEquals(LowSpaceFailure.PASSWORD_REQUIRED, engine.inspect(archive, dest).failure)
                assertEquals(LowSpaceFailure.WRONG_PASSWORD,
                    engine.inspect(archive, dest, password = "wrong".toCharArray()).failure)
            }
            val plan = engine.inspect(archive, dest, password = pw)
            assertFalse(plan.toString(), plan.eligible)
            assertEquals(expected, plan.failure)
            val result = engine.run(archive, dest, deleteEmptyZip = true, password = pw)
            assertEquals(expected, (result as LowSpaceRunResult.Failed).failure)
            assertArrayEquals(bytes, archive.readBytes())
            assertTrue(dest.listFiles()!!.isEmpty())
            assertNull(engine.loadPendingJob())
        }
    }
}
