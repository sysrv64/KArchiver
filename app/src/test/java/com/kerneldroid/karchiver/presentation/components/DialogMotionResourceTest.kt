package com.kerneldroid.karchiver.presentation.components

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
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
}
