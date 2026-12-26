package com.kerneldroid.karchiver.presentation.browser

internal enum class LowSpaceRoute { DIRECT, SAF_SOURCE, PRIVILEGED_SOURCE, NONE }

/** SAF or a privileged broker may open the source, never publish destination files. */
internal fun chooseMoltStorageRoute(
    directOutput: Boolean,
    forceProviderOutput: Boolean,
    forceProviderSource: Boolean,
    safSource: Boolean,
    directSource: Boolean,
    privilegedSource: Boolean,
): LowSpaceRoute = when {
    !directOutput || forceProviderOutput -> LowSpaceRoute.NONE
    safSource -> LowSpaceRoute.SAF_SOURCE
    forceProviderSource -> LowSpaceRoute.NONE
    directSource -> LowSpaceRoute.DIRECT
    privilegedSource -> LowSpaceRoute.PRIVILEGED_SOURCE
    else -> LowSpaceRoute.NONE
}
