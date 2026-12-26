package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MoltNumberedPathGuardTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun newNumberedSiblingCannotBeCreatedByAnArchiveMemberOrItsAncestor() {
        val root = tmp.newFolder()
        val zip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { out ->
                out.putNextEntry(ZipEntry("guard.zip.999/child.txt"))
                out.write(ByteArray(256) { it.toByte() }); out.closeEntry()
            }
        }.toByteArray()
        val parts = (zip.indices step 64).map { offset ->
            File(root, "guard.zip.${(offset / 64 + 1).toString().padStart(3, '0')}").apply {
                writeBytes(zip.copyOfRange(offset, minOf(zip.size, offset + 64)))
            }
        }
        val source = parts.first()
        val identity = MoltSplitArchiveAccess.namedIdentity(source)
        val before = parts.map(File::readBytes)
        val engine = LowSpaceZipEngine(tmp.newFolder())
        val result = engine.run(source, root, false)
        assertEquals(result.toString(), LowSpaceFailure.OVERWRITE_CONFLICT, (result as LowSpaceRunResult.Failed).failure)
        assertFalse(File(root, "guard.zip.999").exists())
        assertEquals(identity, MoltSplitArchiveAccess.namedIdentity(source))
        parts.forEachIndexed { i, part -> assertArrayEquals(before[i], part.readBytes()) }
        val nestedDestination = File(root, "guard.zip.999/child")
        val badDest = engine.run(source, nestedDestination, false)
        assertEquals(LowSpaceFailure.OVERWRITE_CONFLICT, (badDest as LowSpaceRunResult.Failed).failure)
        assertFalse(nestedDestination.parentFile!!.exists())
    }

    @Test fun rawAndNativeStemsReserveAllNumericAliasesButNotUnrelatedPaths() {
        val parent = tmp.newFolder()
        val native = File(parent, "stock.part01.rar")
        assertTrue(MoltSplitArchiveAccess.containsRecordedName(native, File(parent, "stock.part02.rar"), 3))
        assertTrue(MoltSplitArchiveAccess.reservesNumberedPath(native, File(parent, "STOCK.part00099.RAR/descendant")))
        assertFalse(MoltSplitArchiveAccess.reservesNumberedPath(native, File(parent, "unrelated.part99.rar/descendant")))
        assertFalse(MoltSplitArchiveAccess.reservesNumberedPath(native, File(parent, "child/stock.part99.rar")))
        val raw = File(parent, "stock.7z.001")
        assertTrue(MoltSplitArchiveAccess.reservesNumberedPath(raw, File(parent, "stock.7z.99999/sub")))
    }
}
