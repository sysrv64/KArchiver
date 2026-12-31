package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.elevation.OrdinarySpaceQuote

/** Only collapse numerically identical conservative rows, not independent
 * budgets or divergent capacities. The original quote remains unchanged. */
internal fun OrdinarySpaceQuote.hasIdenticalSharedRows(): Boolean {
    val cache = staging ?: return false
    return sharedUpperBound && destination.actor == cache.actor &&
        destination.requiredBytes == cache.requiredBytes &&
        destination.availableBytes == cache.availableBytes
}

/** First options frame uses completed classification, not guessed permission UI. */
internal fun initialExtractOptionsReady(
    baseResolved: Boolean,
    hasDestination: Boolean,
    routeResolved: Boolean,
    deletionChecked: Boolean,
    recoverySupported: Boolean,
    recoveryChecked: Boolean,
): Boolean = baseResolved && (!hasDestination || routeResolved) && deletionChecked &&
    (!recoverySupported || recoveryChecked)
