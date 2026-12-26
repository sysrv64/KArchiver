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
}
