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
    requiredSourceRoute: LowSpaceRoute? = null,
): LowSpaceRoute = when {
    !directOutput || forceProviderOutput -> LowSpaceRoute.NONE
    // Once a journal or a completed inspection names its actor, storage
    // availability may narrow it but must never silently switch the actor.
    requiredSourceRoute == LowSpaceRoute.DIRECT ->
        if (!forceProviderSource && directSource) LowSpaceRoute.DIRECT else LowSpaceRoute.NONE
    requiredSourceRoute == LowSpaceRoute.SAF_SOURCE ->
        if (safSource) LowSpaceRoute.SAF_SOURCE else LowSpaceRoute.NONE
    requiredSourceRoute == LowSpaceRoute.PRIVILEGED_SOURCE ->
        if (!forceProviderSource && privilegedSource) LowSpaceRoute.PRIVILEGED_SOURCE else LowSpaceRoute.NONE
    requiredSourceRoute == LowSpaceRoute.NONE -> LowSpaceRoute.NONE
    safSource -> LowSpaceRoute.SAF_SOURCE
    forceProviderSource -> LowSpaceRoute.NONE
    directSource -> LowSpaceRoute.DIRECT
    privilegedSource -> LowSpaceRoute.PRIVILEGED_SOURCE
    else -> LowSpaceRoute.NONE
}

internal fun savedLowSpaceActor(identity: String): String? = when {
    identity.startsWith("saf:") -> "saf"
    identity.startsWith("shizuku:2000:") -> "shizuku:2000"
    identity.startsWith("shizuku:0:") -> "shizuku:0"
    identity.startsWith("nightzuku:2000:") -> "nightzuku:2000"
    identity.startsWith("nightzuku:0:") -> "nightzuku:0"
    else -> null
}

/** This only selects a route. Its actual descriptor must still prove the full recorded identity. */
internal fun requiredMoltSourceRoute(identity: String?): LowSpaceRoute? =
    identity?.let {
        when (savedLowSpaceActor(it)) {
            "saf" -> LowSpaceRoute.SAF_SOURCE
            null -> LowSpaceRoute.DIRECT
            else -> LowSpaceRoute.PRIVILEGED_SOURCE
        }
    }

/** A saved broker actor may not be silently replaced by a different UID/provider. */
internal fun moltRecordedActorCompatible(identity: String?, elevationMode: String): Boolean =
    when (identity?.let(::savedLowSpaceActor)) {
        "shizuku:2000" -> elevationMode == "shizuku"
        "shizuku:0" -> elevationMode == "shizuku" || elevationMode == "root"
        "nightzuku:2000" -> elevationMode == "nightzuku"
        "nightzuku:0" -> elevationMode == "nightzuku" || elevationMode == "root"
        else -> true // Direct and SAF source authorization is classified separately.
    }

/** Android 9/10 can already grant direct access to the current user's emulated
 * application data. Never infer access to another user, volume or system path
 * from this legacy exception; actual OS read/write checks remain mandatory. */
internal fun moltLegacyDirectDataPath(canonicalPath: String, sdk: Int, appUid: Int): Boolean {
    if (sdk !in 28..29 || appUid < 10_000 || !canonicalPath.startsWith('/') ||
        canonicalPath.any { it.isISOControl() }) return false
    val parts = canonicalPath.removePrefix("/").split('/')
    if (parts.size < 6 || parts.any { it.isEmpty() || it == "." || it == ".." }) return false
    return parts[0] == "storage" && parts[1] == "emulated" &&
        parts[2] == (appUid / 100_000).toString() && parts[3] == "Android" &&
        parts[4] in setOf("data", "obb") &&
        Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+").matches(parts[5])
}
