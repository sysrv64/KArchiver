package com.kerneldroid.karchiver.presentation.browser

import java.io.File

internal enum class BrowserPane {
    A, B;

    fun other() = if (this == A) B else A
}

/** A view-model role switch changes the toolbar owner, not either physical route. */
internal data class PaneRoutes(
    val active: BrowserPane,
    val activeDirectory: File,
    val inactiveDirectory: File?
) {
    fun directoryOf(pane: BrowserPane): File? =
        if (pane == active) activeDirectory else inactiveDirectory
}

internal data class PaneNavigationTicket(val pane: BrowserPane, val from: File, val generation: Long)

/**
 * Main-thread navigation ownership. A suspended request belongs to its physical
 * pane until superseded or hidden/discarded, regardless of toolbar role.
 */
internal class PaneNavigationOwner {
    private val generations = LongArray(BrowserPane.entries.size)

    fun begin(pane: BrowserPane, from: File): PaneNavigationTicket =
        PaneNavigationTicket(pane, from, ++generations[pane.ordinal])

    fun invalidate(pane: BrowserPane) {
        ++generations[pane.ordinal]
    }

    fun accepts(ticket: PaneNavigationTicket, routes: PaneRoutes): Boolean =
        generations[ticket.pane.ordinal] == ticket.generation &&
            routes.directoryOf(ticket.pane) == ticket.from

    fun claim(ticket: PaneNavigationTicket, routes: PaneRoutes): Boolean {
        if (!accepts(ticket, routes)) return false
        invalidate(ticket.pane)
        return true
    }
}
