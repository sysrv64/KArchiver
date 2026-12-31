package com.kerneldroid.karchiver.presentation.browser

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class PaneNavigationOwnerTest {
    private val a = File("/browser/a")
    private val b = File("/browser/b")
    private val childA = File(a, "child")
    private val childB = File(b, "child")

    @Test fun independentBackAndFolderRequestsKeepTheirPhysicalOwnerAcrossHandoffs() {
        val owner = PaneNavigationOwner()
        val backA = owner.begin(BrowserPane.A, childA)
        val openB = owner.begin(BrowserPane.B, b)
        val before = PaneRoutes(BrowserPane.A, childA, b)
        val switched = PaneRoutes(BrowserPane.B, b, childA)
        assertTrue(owner.accepts(backA, before))
        assertTrue(owner.accepts(openB, before))
        assertTrue(owner.accepts(backA, switched))
        assertTrue(owner.accepts(openB, switched))

        // Completing B changes only its directory. A's accepted Back is still valid.
        val afterB = PaneRoutes(BrowserPane.B, childB, childA)
        assertFalse(owner.accepts(openB, afterB))
        assertTrue(owner.accepts(backA, afterB))
        val afterBoth = PaneRoutes(BrowserPane.B, childB, a)
        assertFalse(owner.accepts(backA, afterBoth))
    }

    @Test fun foldingCancelsOnlyThePaneThatBecameHidden() {
        val owner = PaneNavigationOwner()
        val pendingA = owner.begin(BrowserPane.A, a)
        val pendingB = owner.begin(BrowserPane.B, b)
        owner.invalidate(BrowserPane.A)
        val foldedToB = PaneRoutes(BrowserPane.B, b, a)
        assertFalse(owner.accepts(pendingA, foldedToB))
        assertTrue(owner.accepts(pendingB, foldedToB))
        // Re-expanding does not resurrect a queued callback for hidden A.
        assertFalse(owner.accepts(pendingA, PaneRoutes(BrowserPane.A, a, childB)))
    }

    @Test fun supersessionIsPerPaneEvenWhenBothRoutesAreIdentical() {
        val owner = PaneNavigationOwner()
        val firstA = owner.begin(BrowserPane.A, a)
        val firstB = owner.begin(BrowserPane.B, a)
        val secondA = owner.begin(BrowserPane.A, a)
        val routes = PaneRoutes(BrowserPane.B, a, a)
        assertFalse(owner.accepts(firstA, routes))
        assertTrue(owner.accepts(secondA, routes))
        assertTrue(owner.accepts(firstB, routes))
    }

    @Test fun sameDirectoryNavigationIsClaimedAtMostOnce() {
        val owner = PaneNavigationOwner()
        val ticket = owner.begin(BrowserPane.A, a)
        val routes = PaneRoutes(BrowserPane.A, a, a)
        assertTrue(owner.claim(ticket, routes))
        assertFalse(owner.claim(ticket, routes))
        assertTrue(owner.claim(owner.begin(BrowserPane.A, a), routes))
    }

    @Test fun disabledPaneCannotPublishAndFreshPaneDoesNotAcceptItsOldCallbacks() {
        val owner = PaneNavigationOwner()
        val pending = owner.begin(BrowserPane.B, a)
        assertFalse(owner.accepts(pending, PaneRoutes(BrowserPane.A, a, null)))
        owner.invalidate(BrowserPane.B)
        assertFalse(owner.accepts(pending, PaneRoutes(BrowserPane.A, a, a)))
    }
}
