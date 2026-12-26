package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.elevation.OrdinarySpaceQuote
import com.kerneldroid.karchiver.data.elevation.OrdinarySpaceRow
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserOrdinarySpaceTest {
    @Test fun settingAloneDoesNotMakeDirectExtractionElevated() {
        for (mode in listOf("off", "shizuku", "nightzuku", "root")) {
            assertEquals(OrdinarySpaceRoute.DIRECT, ordinarySpaceRoute(
                sourceDirect = true, targetDirect = true, sourceHasSafGrant = true, targetHasSafGrant = true,
                elevationMode = mode, sourceElevationAllowed = false, targetElevationAllowed = false,
            ))
        }
    }

    @Test fun protectedDestinationDoesNotReuseTheReadableSourceRoute() {
        for (mode in listOf("shizuku", "nightzuku", "root")) {
            assertEquals(OrdinarySpaceRoute.ELEVATED, ordinarySpaceRoute(
                sourceDirect = true, targetDirect = false, sourceHasSafGrant = false, targetHasSafGrant = false,
                elevationMode = mode, sourceElevationAllowed = false, targetElevationAllowed = true,
            ))
        }
        assertEquals(OrdinarySpaceRoute.UNAVAILABLE, ordinarySpaceRoute(
            sourceDirect = true, targetDirect = false, sourceHasSafGrant = false, targetHasSafGrant = false,
            elevationMode = "root", sourceElevationAllowed = true, targetElevationAllowed = false,
        ))
    }

    @Test fun documentFallbackAndDisabledElevationStayUnquoted() {
        assertEquals(OrdinarySpaceRoute.UNAVAILABLE, ordinarySpaceRoute(
            sourceDirect = false, targetDirect = true, sourceHasSafGrant = true, targetHasSafGrant = false,
            elevationMode = "shizuku", sourceElevationAllowed = true, targetElevationAllowed = true,
        ))
        assertEquals(OrdinarySpaceRoute.UNAVAILABLE, ordinarySpaceRoute(
            sourceDirect = true, targetDirect = false, sourceHasSafGrant = false, targetHasSafGrant = true,
            elevationMode = "root", sourceElevationAllowed = true, targetElevationAllowed = true,
        ))
        assertEquals(OrdinarySpaceRoute.UNAVAILABLE, ordinarySpaceRoute(
            sourceDirect = false, targetDirect = false, sourceHasSafGrant = false, targetHasSafGrant = false,
            elevationMode = "off", sourceElevationAllowed = true, targetElevationAllowed = true,
        ))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun multiVolumeRefreshPublishesOneCompleteSnapshotAndWithdrawsItWhenStale() = runTest {
        val output = OrdinarySpaceRow(File("/out"), "root:0", 500L, 150L, "out-id")
        val stage = OrdinarySpaceRow(File("/cache"), "app", 80L, 150L, "cache-id")
        val originalQuote = OrdinarySpaceQuote(output, stage)
        val changed = originalQuote.copy(staging = stage.copy(availableBytes = 200L))
        val updates = listOf(originalQuote, changed, null).iterator()
        val seen = mutableListOf<BrowserOrdinarySpaceResult>()
        val initial = BrowserOrdinarySpaceResult.Estimate(originalQuote) { updates.next() }
        observeBrowserOrdinarySpace(inspect = { initial }, publish = seen::add)
        assertEquals(listOf(initial, initial.copy(quote = changed), BrowserOrdinarySpaceResult.Stale), seen)
    }
}
