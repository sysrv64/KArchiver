package com.kerneldroid.karchiver.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArchiveEditNoticeTest {

    @Test
    fun parsesUpgradedPreservedAndCappedNotices() {
        assertEquals(
            ArchiveKdfNotice(ArchiveKdfNoticeKind.UPGRADED, effectivePower = 19, sourcePower = 8),
            parseArchiveEditSecurityNotice("7z_kdf_upgraded:8:19")
        )
        assertEquals(
            ArchiveKdfNotice(ArchiveKdfNoticeKind.PRESERVED, effectivePower = 22),
            parseArchiveEditSecurityNotice("7z_kdf_preserved:22")
        )
        assertEquals(
            ArchiveKdfNotice(ArchiveKdfNoticeKind.CAPPED, effectivePower = 30, sourcePower = 32),
            parseArchiveEditSecurityNotice("7z_kdf_capped:32:30")
        )
    }

    @Test
    fun rejectsBlankAndUnknownNotices() {
        assertNull(parseArchiveEditSecurityNotice(null))
        assertNull(parseArchiveEditSecurityNotice(""))
        assertNull(parseArchiveEditSecurityNotice("unknown:19"))
        assertNull(parseArchiveEditSecurityNotice("7z_kdf_preserved:notanumber"))
    }
}
