package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MoltHardeningTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun blockBytesSaturatesInsteadOfOverflowingNegative() {
        assertEquals(0L, LowSpaceZipEngine.blockBytes(0L))
        assertEquals(0L, LowSpaceZipEngine.blockBytes(-10L))
        assertEquals(4096L, LowSpaceZipEngine.blockBytes(1L))
        assertEquals(4096L, LowSpaceZipEngine.blockBytes(4096L))
        assertEquals(8192L, LowSpaceZipEngine.blockBytes(4097L))
        assertEquals(Long.MAX_VALUE, LowSpaceZipEngine.blockBytes(Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, LowSpaceZipEngine.blockBytes(Long.MAX_VALUE - 10L))
        assertEquals(Long.MAX_VALUE, LowSpaceZipEngine.blockBytes(Long.MAX_VALUE - 4094L))
    }

    @Test fun quarantineAndClearRemovePartialPresenceMarker() {
        val jdir = tmp.newFolder("molt-journal")
        val partialPresence = File(jdir, MoltPartialJournal.PRESENCE)
        val tmpPartialPresence = File(jdir, "${MoltPartialJournal.PRESENCE}.tmp")
        partialPresence.writeText("marker")
        tmpPartialPresence.writeText("tmp-marker")

        val journal = LowSpaceZipJournal(jdir)
        journal.quarantine()
        assertFalse(partialPresence.exists())
        assertFalse(tmpPartialPresence.exists())
        assertFalse(journal.hasPending())

        partialPresence.writeText("marker2")
        tmpPartialPresence.writeText("tmp-marker2")
        journal.clear()
        assertFalse(partialPresence.exists())
        assertFalse(tmpPartialPresence.exists())
        assertFalse(journal.hasPending())
    }
}
