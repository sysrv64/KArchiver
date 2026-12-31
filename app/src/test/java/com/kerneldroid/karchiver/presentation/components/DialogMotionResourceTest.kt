package com.kerneldroid.karchiver.presentation.components

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The native window itself must never scale, translate or rotate during a content remeasure. */
class DialogMotionResourceTest {
    private val resourceRoot = sequenceOf(File("src/main/res"), File("app/src/main/res"))
        .first { it.isDirectory }

    @Test fun windowEnterAndExitAreNonzeroDurationOpacityOnly() {
        val xml = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder()
        val android = "http://schemas.android.com/apk/res/android"
        for ((name, from, to) in listOf(
            Triple("enter", "0.0", "1.0"), Triple("exit", "1.0", "0.0")
        )) {
            val animation = xml.parse(File(resourceRoot, "anim/karchiver_dialog_$name.xml")).documentElement
            assertEquals("alpha", animation.localName)
            assertEquals(from, animation.getAttributeNS(android, "fromAlpha"))
            assertEquals(to, animation.getAttributeNS(android, "toAlpha"))
            assertTrue(animation.getAttributeNS(android, "duration").toInt() > 0)
            assertEquals(0, animation.getElementsByTagName("*").length)
        }
    }

    @Test fun bothThemesUseTheSameWindowMotionStyle() {
        val xml = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder()
        for (qualifier in listOf("values", "values-night")) {
            val styles = xml.parse(File(resourceRoot, "$qualifier/themes.xml"))
                .getElementsByTagName("style")
            val dialog = (0 until styles.length).map { styles.item(it) }
                .filterIsInstance<org.w3c.dom.Element>()
                .single { it.getAttribute("name") == "Theme.KArchiver.Dialog" }
            val items = dialog.getElementsByTagName("item")
            assertTrue((0 until items.length).map { items.item(it) }
                .filterIsInstance<org.w3c.dom.Element>()
                .any {
                    it.getAttribute("name") == "android:windowAnimationStyle" &&
                        it.textContent.trim() == "@style/Animation.KArchiver.Dialog"
                })
        }
    }

    private val sourceRoot = sequenceOf(File("src/main/java"), File("app/src/main/java"))
        .first { it.isDirectory }
        .resolve("com/kerneldroid/karchiver/presentation")

    // These are source-level contracts supplementing the Compose layout tests;
    // there is intentionally no claim about rendered bounds from a JVM test.
    @Test fun sharedDialogUsesFixedViewportHostWithoutFixedBodyHeight() {
        val source = sourceRoot.resolve("components/StableAlertDialog.kt").readText()
        val host = source.substringAfter("internal fun SmoothDialogHost(")
            .substringBefore("/** Material 3 alert card")
        val alert = source.substringAfter("internal fun StableAlertDialog(")
            .substringBefore("internal fun DialogScrollColumn(")
        val scrollColumn = source.substringAfter("internal fun DialogScrollColumn(")
            .substringBefore("internal fun StableNameSupportingText(")
        assertTrue(host.contains("usePlatformDefaultWidth = false"))
        assertTrue(host.contains("FixedViewportDialogWindowEffect()"))
        assertTrue(source.contains("WindowManager.LayoutParams.MATCH_PARENT"))
        assertTrue(alert.contains("SmoothDialogHost("))
        assertTrue(alert.contains("animateContentSize("))
        assertFalse(alert.contains("stableHeight"))
        assertFalse(alert.contains("fillMaxSize("))
        assertFalse(alert.contains(".height("))
        assertFalse(scrollColumn.contains("preferredHeight"))
        assertFalse(scrollColumn.contains(".height("))
        assertFalse(scrollColumn.contains("fillMaxHeight("))
        assertTrue(scrollColumn.contains(".verticalScroll("))
    }

    @Test fun dialogOptionsUseVerticalSpringInsideFixedViewportWindow() {
        val extract = sourceRoot.resolve("browser/BrowserExtractFlows.kt").readText()
        val optionalContent = extract.substringAfter("internal fun ExtractOptionVisibility(")
            .substringBefore("/** Explain route availability")
        assertTrue(optionalContent.contains("fadeIn("))
        assertTrue(optionalContent.contains("fadeOut("))
        assertTrue(optionalContent.contains("expandVertically("))
        assertTrue(optionalContent.contains("shrinkVertically("))
        assertFalse(extract.contains("stableHeight ="))
        assertFalse(extract.contains("Modifier.fillMaxSize()"))
    }

}
