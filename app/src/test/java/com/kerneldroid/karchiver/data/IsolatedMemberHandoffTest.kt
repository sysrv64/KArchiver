package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionPolicy
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import java.io.File
import java.nio.file.FileAlreadyExistsException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IsolatedMemberHandoffTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun writesOrdinaryNestedAndEmptyMembersWithoutReplacing() {
        val dir = tmp.newFolder()
        val content = "ordinary member".toByteArray()
        writeIsolatedHandoffMember(dir, "notes/first.txt", content)
        writeIsolatedHandoffMember(dir, "notes/empty.txt", ByteArray(0))
        assertArrayEquals(content, File(dir, "notes/first.txt").readBytes())
        assertEquals(0L, File(dir, "notes/empty.txt").length())
        assertThrows(FileAlreadyExistsException::class.java) {
            writeIsolatedHandoffMember(dir, "notes/first.txt", byteArrayOf(1))
        }
        assertArrayEquals(content, File(dir, "notes/first.txt").readBytes())
    }

    @Test fun selectionBudgetMatchesExistingMemberBounds() {
        val full = ArchiveInspectionPolicy.MAX_RESULT_BYTES.toLong()
        val four = (1..4).map { IsolatedHandoffMember("f$it", "f$it", full) }
        validateIsolatedHandoffMembers(four)
        assertEquals(ArchiveInspectionStatus.LIMIT,
            assertThrows(IsolatedInspectionException::class.java) {
                validateIsolatedHandoffMembers(four + IsolatedHandoffMember("extra", "extra", 1))
            }.status)
    }

    @Test fun conflictingOrdinaryOutputNamesAreRejectedBeforeReading() {
        val first = IsolatedHandoffMember("notes.txt", "notes.txt", 1)
        assertEquals(ArchiveInspectionStatus.INVALID,
            assertThrows(IsolatedInspectionException::class.java) {
                validateIsolatedHandoffMembers(listOf(first, first))
            }.status)
        validateIsolatedHandoffMembers(listOf(first, IsolatedHandoffMember("empty.txt", "empty.txt", 0)))
    }
}
