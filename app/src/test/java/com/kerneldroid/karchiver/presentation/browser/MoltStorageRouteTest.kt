package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.assertEquals
import org.junit.Test

class MoltStorageRouteTest {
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
