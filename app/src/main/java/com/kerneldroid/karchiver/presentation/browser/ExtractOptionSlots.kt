package com.kerneldroid.karchiver.presentation.browser

/** Pending checks reserve the ordinary option slots, but never authorize actions. */
internal enum class ExtractDisplayRoute { PENDING, DIRECT, DESCRIPTOR, UNAVAILABLE }

internal data class ExtractOptionSlots(
    val showMolt: Boolean,
    val enableMolt: Boolean,
    val showDelete: Boolean,
    val enableDelete: Boolean
)

internal fun extractOptionSlots(
    supportsMolt: Boolean,
    hasDestination: Boolean,
    route: ExtractDisplayRoute,
    routeIsCurrent: Boolean,
    deletionChecked: Boolean,
    hasDeletionPlan: Boolean
): ExtractOptionSlots {
    val showMolt = supportsMolt && hasDestination && route != ExtractDisplayRoute.UNAVAILABLE
    val directOrPending = route == ExtractDisplayRoute.DIRECT || route == ExtractDisplayRoute.PENDING
    val showDelete = hasDestination && directOrPending && (!deletionChecked || hasDeletionPlan)
    return ExtractOptionSlots(
        showMolt = showMolt,
        enableMolt = showMolt && routeIsCurrent && route != ExtractDisplayRoute.PENDING,
        showDelete = showDelete,
        enableDelete = showDelete && route == ExtractDisplayRoute.DIRECT && routeIsCurrent && hasDeletionPlan
    )
}
