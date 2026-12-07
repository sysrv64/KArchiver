package com.kerneldroid.karchiver.data.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafFsRenameDocIdTest {

    @Test
    fun acceptsNestedRootLevelAndExactDocumentIds() {
        assertTrue(SafFs.matchesRenamedDocId("primary:Download/archive.zip", "archive.zip"))
        assertTrue(SafFs.matchesRenamedDocId("XXXX-XXXX:archive.zip", "archive.zip"))
        assertTrue(SafFs.matchesRenamedDocId("archive.zip", "archive.zip"))
    }

    @Test
    fun rejectsDisambiguatedOrDifferentNames() {
        assertFalse(SafFs.matchesRenamedDocId("XXXX-XXXX:archive (1).zip", "archive.zip"))
        assertFalse(SafFs.matchesRenamedDocId("primary:Download/other.zip", "archive.zip"))
        assertFalse(SafFs.matchesRenamedDocId("primary:Download/myarchive.zip", "archive.zip"))
    }
}
