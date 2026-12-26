package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse

class MoltStorageRouteTest {
    @Test fun legacyDirectDataRequiresCanonicalCurrentUserPackageAndOnlyAndroidNineOrTen() {
        val firstUser = "/storage/emulated/0/Android/data/com.example.app/files/archive.zip"
        assertTrue(moltLegacyDirectDataPath(firstUser, 28, 10_123))
        assertTrue(moltLegacyDirectDataPath(firstUser, 29, 10_123))
        assertFalse(moltLegacyDirectDataPath(firstUser, 27, 10_123))
        assertFalse(moltLegacyDirectDataPath(firstUser, 30, 10_123))
        assertFalse(moltLegacyDirectDataPath(firstUser, 29, 1_010_123))
        val otherUser = "/storage/emulated/10/Android/obb/com.example.app"
        assertTrue(moltLegacyDirectDataPath(otherUser, 29, 1_010_123))
        assertFalse(moltLegacyDirectDataPath(otherUser, 29, 10_123))
        for (invalid in listOf(
            "/storage/emulated/0/Android/data",
            "/storage/emulated/0/Android/data/android/file.zip",
            "/storage/emulated/0/Android/data/com.example/../escape.zip",
            "/storage/ABCD-0123/Android/data/com.example.app",
            "/sdcard/Android/data/com.example.app",
            "/data/data/com.example.app",
            "/system/Android/data/com.example.app"
        )) assertFalse(invalid, moltLegacyDirectDataPath(invalid, 29, 10_123))
    }

    @Test fun savedBrokerIdentityRequiresTheSameProviderAndUidCapability() {
        assertTrue(moltRecordedActorCompatible("shizuku:2000:12:34", "shizuku"))
        assertFalse(moltRecordedActorCompatible("shizuku:2000:12:34", "root"))
        assertFalse(moltRecordedActorCompatible("shizuku:2000:12:34", "nightzuku"))
        assertTrue(moltRecordedActorCompatible("nightzuku:2000:12:34", "nightzuku"))
        assertFalse(moltRecordedActorCompatible("nightzuku:2000:12:34", "shizuku"))
        assertTrue(moltRecordedActorCompatible("shizuku:0:12:34", "root"))
        assertTrue(moltRecordedActorCompatible("nightzuku:0:12:34", "root"))
        assertFalse(moltRecordedActorCompatible("nightzuku:0:12:34", "shizuku"))
        assertTrue(moltRecordedActorCompatible("saf:com.android.externalstorage.documents:12:34", "off"))
        assertTrue(moltRecordedActorCompatible("12:34", "off"))
    }

    @Test fun providerOnlyDestinationIsUnavailableEvenWithAnAuthorizedSafSource() {
        assertEquals(
            LowSpaceRoute.NONE,
            chooseMoltStorageRoute(
                directOutput = true,
                forceProviderOutput = true,
                forceProviderSource = true,
                safSource = true,
                directSource = false,
                privilegedSource = false,
            )
        )
    }

    @Test fun providerOnlySourceHasNoDirectOrPrivilegedFallback() {
        assertEquals(
            LowSpaceRoute.NONE,
            chooseMoltStorageRoute(
                directOutput = true,
                forceProviderOutput = false,
                forceProviderSource = true,
                safSource = false,
                directSource = true,
                privilegedSource = true,
            )
        )
    }

    @Test fun safSourceAndDirectDestinationRemainSupported() {
        assertEquals(
            LowSpaceRoute.SAF_SOURCE,
            chooseMoltStorageRoute(
                directOutput = true,
                forceProviderOutput = false,
                forceProviderSource = true,
                safSource = true,
                directSource = false,
                privilegedSource = false,
            )
        )
    }

    private fun routeFor(
        identity: String?, forcedSource: Boolean = false,
        forcedOutput: Boolean = false, direct: Boolean = true,
        saf: Boolean = true, privileged: Boolean = true
    ): LowSpaceRoute = chooseMoltStorageRoute(
        directOutput = true,
        forceProviderOutput = forcedOutput,
        forceProviderSource = forcedSource,
        safSource = saf,
        directSource = direct,
        privilegedSource = privileged,
        requiredSourceRoute = requiredMoltSourceRoute(identity)
    )

    @Test fun recordedSafRemainsTheOnlyRouteAfterDirectPermissionReturns() {
        val identity = "saf:com.android.externalstorage.documents:12:34"
        assertEquals(LowSpaceRoute.SAF_SOURCE, routeFor(identity))
        assertEquals(LowSpaceRoute.NONE, routeFor(identity, saf = false))
        assertEquals(LowSpaceRoute.SAF_SOURCE, routeFor(identity, forcedSource = true))
    }

    @Test fun recordedPrivilegedActorIsNotReplacedByNewSafGrant() {
        for (actor in listOf("shizuku:2000", "shizuku:0", "nightzuku:2000", "nightzuku:0")) {
            val identity = "$actor:12:34"
            assertEquals(actor, savedLowSpaceActor(identity))
            assertEquals(LowSpaceRoute.PRIVILEGED_SOURCE, routeFor(identity))
            assertEquals(LowSpaceRoute.NONE, routeFor(identity, privileged = false))
            assertEquals(LowSpaceRoute.NONE, routeFor(identity, forcedSource = true))
            assertEquals(LowSpaceRoute.NONE, routeFor(identity, forcedOutput = true))
        }
    }

    @Test fun recordedDirectActorDoesNotFallBackToPrivilegedOrSafAfterRevocation() {
        val identity = "12:34"
        assertEquals(LowSpaceRoute.DIRECT, routeFor(identity))
        assertEquals(LowSpaceRoute.NONE, routeFor(identity, direct = false))
        assertEquals(LowSpaceRoute.NONE, routeFor(identity, forcedSource = true))
        assertEquals(LowSpaceRoute.NONE, routeFor(identity, forcedOutput = true))
    }

    @Test fun freshChoiceStillUsesExistingSafWithoutSwitchingProviderOnlyStorage() {
        assertEquals(LowSpaceRoute.SAF_SOURCE, routeFor(null))
        assertEquals(LowSpaceRoute.DIRECT, routeFor(null, saf = false))
        assertEquals(LowSpaceRoute.NONE, routeFor(null, saf = false, forcedSource = true))
    }
}
