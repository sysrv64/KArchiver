// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.data.space

import com.kerneldroid.karchiver.data.lowspace.LowSpaceZipEngine
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DirectSpaceBudgetTest {
    @get:Rule val tmp = TemporaryFolder()
    private val probe = TestSpaceProbe()

    @Test fun actualMountCanDifferFromItsParent() {
        val dir = tmp.newFolder("target").canonicalFile
        probe.onVolume = { if (it == dir) 18L else 12L }
        val budget = checkNotNull(probeDirectSpaceBudget(dir, probe = probe))
        assertEquals(18L, budget.device)
        assertEquals(12L, budget.identity.parentDevice)
        assertFalse(budget.identity.missingLeaf)
        assertEquals(4096L, budget.allocationUnit)
    }

    @Test fun oneMissingLeafUsesParentBudgetAndNeverCreatesIt() {
        val dir = File(tmp.root.canonicalFile, "uncreated")
        val missing = checkNotNull(probeDirectSpaceBudget(dir, probe = probe))
        assertTrue(missing.identity.missingLeaf)
        assertFalse(dir.exists())
        assertNull(probeDirectSpaceBudget(File(dir, "deeper"), probe = probe))
        assertNull(probeDirectSpaceBudget(dir, allowMissing = false, probe = probe))
        assertTrue(dir.mkdir())
        val created = checkNotNull(probeDirectSpaceBudget(dir, probe = probe))
        assertNotEquals(missing.identity, created.identity)
    }

    @Test fun symlinkCollisionNonemptyAndPermissionFailureAreUnknown() {
        val target = tmp.newFolder("out").canonicalFile
        val alias = File(tmp.root, "alias")
        Files.createSymbolicLink(alias.toPath(), target.toPath())
        assertNull(probeDirectSpaceBudget(alias, probe = probe))
        assertNull(probeDirectSpaceBudget(File(tmp.root, "OUT"), probe = probe))
        assertNull(probeDirectSpaceBudget(File(tmp.root, "OUT"), requireEmpty = false, probe = probe))
        File(target, "payload").writeText("keep")
        assertNull(probeDirectSpaceBudget(target, probe = probe))
        probe.onBudget = { throw java.io.IOException("denied") }
        assertNull(probeDirectSpaceBudget(target, requireEmpty = false, probe = probe))
    }

    @Test fun extractHereRequiresAllTopLevelNamesToBeDisjointAndStillCurrent() {
        val here = tmp.newFolder("downloads").canonicalFile
        val zip = File(here, "mail.zip").ordinaryZip("Photos/a" to "one", "readme" to "two")
        val contents = checkNotNull(LowSpaceZipEngine(File(tmp.root, "private")).inspectNormalContents(zip))
        File(here, "unrelated").mkdir()
        val shallow = checkNotNull(probeDirectSpaceBudget(here, requireEmpty = false, probe = probe, bindContents = true))
        val checked = checkNotNull(probeDirectSpaceBudget(here, probe = probe, contents = contents))
        assertEquals(shallow.locationIdentity, checked.locationIdentity)
        assertEquals(shallow.identity, checked.identity)
        // A different spelling of even one implicit top-level directory invalidates the proof.
        val clash = File(here, "ＰＨＯＴＯＳ")
        assertTrue(clash.mkdir())
        assertNull(probeDirectSpaceBudget(here, probe = probe, contents = contents))
        assertTrue(clash.delete())
        // Two same-inode snapshots cannot hide a collision created during the statvfs call.
        probe.onBudget = { File(here, "readme").writeText("keep"); SpaceBudget(123_456, 4096) }
        assertNull(probeDirectSpaceBudget(here, probe = probe, contents = contents))
        assertEquals("keep", File(here, "readme").readText())
    }

    @Test fun availableBlocksUseTheFundamentalUnitAndInvalidCountersCannotSayFits() {
        assertEquals(SpaceBudget(12_288L, 16_384L), checkedSpaceBudget(3, 4096, 16_384, false))
        assertEquals(SpaceBudget(0L, 4096L), checkedSpaceBudget(0, 4096, 4096, false))
        fun refused(available: Long, fragment: Long, transfer: Long, ro: Boolean = false) =
            assertTrue(runCatching { checkedSpaceBudget(available, fragment, transfer, ro) }.isFailure)
        refused(-1, 4096, 4096)
        refused(Long.MAX_VALUE, 4096, 4096)
        refused(1, 0, 4096)
        refused(1, 4096, 12345)
        refused(1, 4096, 4096, ro = true)
    }

    @Test fun refreshRejectsSwapsButCacheIdentityIgnoresUnrelatedWrites() {
        val target = tmp.newFolder("cache").canonicalFile
        val initial = checkNotNull(probeDirectSpaceBudget(target, false, false, probe))
        File(target, "one").writeText("new")
        val changed = checkNotNull(probeDirectSpaceBudget(target, false, false, probe))
        assertEquals(initial.identity, changed.identity)
        var mount = 1L
        probe.onVolume = { mount }
        probe.onBudget = { mount++; SpaceBudget(4096, 4096) }
        assertNull(probeDirectSpaceBudget(target, false, false, probe))
    }
}
