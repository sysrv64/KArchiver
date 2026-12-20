package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.presentation.browser.previewArchiveError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArchiveEditNoticeTest {

    @Test
    fun parsesUpgradedPreservedCappedAndWeakNotices() {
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
        assertEquals(
            ArchiveKdfNotice(ArchiveKdfNoticeKind.WEAK_DETECTED, effectivePower = 19, sourcePower = 8),
            parseArchiveEditSecurityNotice("7z_kdf_weak:8:19")
        )
    }

    @Test
    fun mapsDisabledKdfErrorToDedicatedSecurityString() {
        val err = RuntimeException("Security: rejected 7z archive with disabled key derivation (7zAES cycles_power=0x3F / raw password key)")
        assertEquals(R.string.archive_kdf_disabled_rejected, previewArchiveError(err))
    }

    @Test
    fun mapsExtendedTextExtensionsAwayFromOctetStream() {
        for (ext in listOf("go", "sql", "css", "properties", "env", "bash", "lua", "smali", "jsonl", "markdown")) {
            assertNotEquals(
                "application/octet-stream",
                FormatRegistry.forExtension(ext).mime
            )
        }
    }

    @Test
    fun rejectsBlankAndUnknownNotices() {
        assertNull(parseArchiveEditSecurityNotice(null))
        assertNull(parseArchiveEditSecurityNotice(""))
        assertNull(parseArchiveEditSecurityNotice("unknown:19"))
        assertNull(parseArchiveEditSecurityNotice("7z_kdf_preserved:notanumber"))
        assertNull(parseArchiveEditSecurityNotice("7z_kdf_weak:notanumber:19"))
    }
}
