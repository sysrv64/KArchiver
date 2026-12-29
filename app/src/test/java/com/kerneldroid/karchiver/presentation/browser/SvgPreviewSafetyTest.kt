package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SvgPreviewSafetyTest {
    private fun svg(inner: String, attrs: String = """width="40" height="60""""): String =
        """<svg xmlns="http://www.w3.org/2000/svg" $attrs>$inner</svg>"""

    private fun accepted(vararg docs: String) {
        docs.forEach { assertTrue(it.take(100), SvgPreviewSafety.validate(it.toByteArray())) }
    }

    private fun rejected(vararg docs: String) {
        docs.forEach { assertFalse(it.take(100), SvgPreviewSafety.validate(it.toByteArray())) }
    }

    @Test
    fun regularArtworkAndUtf8Text() {
        val path = svg("""<path d="M0 0L20 20" fill="none" stroke="black"/>""")
        accepted(
            path,
            "\uFEFF$path",
            """<?xml version="1.0" encoding="UTF-8"?>$path""",
            svg("""<text fill="black" font-size="16">Привет &amp; мир</text>"""),
            svg("""<rect style="fill:blue;stroke-width:2" width="30" height="10"/>"""),
            svg("""<rect width="30" height="40"/>""", """viewBox="0 0 40 60"""")
        )
    }

    @Test
    fun commonClassStylingAndXmlSpaceAreAdmittedWithoutResourceLoading() {
        val shape = """<rect class="fill-blue" width="30" height="10"/>"""
        accepted(
            svg("""<defs><style type="text/css">.fill-blue, #example { fill:#167cda; stroke-width:1; }</style></defs>$shape""",
                """viewBox="0 0 30 10" role="img" aria-label="Sample" xml:space="preserve""""),
            "<!--" + " exporter comments ".repeat(200) + "-->" + svg(shape)
        )
        rejected(
            svg("""<style>.fill-blue { fill: url(#gradient); }</style>$shape"""),
            svg("""<style>.fill-blue { clip-path: none; }</style>$shape"""),
            svg("""<style>g .fill-blue { fill: blue; }</style>$shape"""),
            svg("""<style>@import "external.css";</style>$shape"""),
            svg("""<style>.fill-blue { fill: blue !important; }</style>$shape"""),
            svg("<style>" + ".a { fill: blue; }".repeat(33) + "</style>"),
            svg("<style> " + " ".repeat(4096) + "</style>"),
            svg(shape, """viewBox="0 0 30 10" xml:base="relative/path"""")
        )
    }

    @Test
    fun pixelArtRenderingHintsAreAllowedWithoutOpeningResourceAccess() {
        val blocks = (0 until 804).joinToString("") { n ->
            """<rect x="${n % 64}" y="${n / 64}" width="1" height="1" fill="#31547a"/>"""
        }
        accepted(
            svg(blocks, """width="1024" height="1024" viewBox="0 0 64 64" shape-rendering="crispEdges"""" ),
            svg("""<g shape-rendering="geometricPrecision"><rect width="4" height="4"/></g>"""),
            svg("""<rect style="shape-rendering:optimizeSpeed;fill:#123456" width="4" height="4"/>"""),
            svg("""<style>.pixel { shape-rendering: crispEdges; }</style><rect class="pixel" width="4" height="4"/>""")
        )
        rejected(
            svg("<rect/>", """shape-rendering="unexpected-value""""),
            svg("<rect/>", """shape-rendering="url(#local)""""),
            svg("""<rect style="shape-rendering: url(https://example.invalid/a)" />""")
        )
    }

    @Test
    fun extremeRasterDimensionsNeverRoundDownToZero() {
        assertEquals(192 to 96, svgThumbnailDimensions(2f, 1f))
        assertEquals(1 to 192, svgThumbnailDimensions(0.001f, 1_000_000f))
        assertEquals(192 to 1, svgThumbnailDimensions(1_000_000f, 0.001f))
        assertEquals(192 to 192, svgThumbnailDimensions(0.1f, 0.1f))
    }

    @Test
    fun boundedLocalGradientAndClip() {
        accepted(
            svg("""<defs><linearGradient id="g"><stop offset="0%" stop-color="red"/></linearGradient><clipPath id="clip"><rect width="20" height="10"/></clipPath></defs><rect width="30" height="30" fill="url(#g)" clip-path="url(#clip)"/>""")
        )
        rejected(
            svg("""<rect width="1" height="1" fill="url(#missing)"/>"""),
            svg("""<defs><clipPath id="a"><path clip-path="url(#a)" d="M0 0L3 3"/></clipPath></defs><rect width="20" height="20" clip-path="url(#a)"/>"""),
            svg("""<g id="loop"><use href="#loop"/></g><use href="#loop"/>"""),
            svg("""<defs><pattern id="p"><rect width="1" height="1"/></pattern></defs>"""),
            svg("""<mask id="m"><rect width="1" height="1"/></mask>"""),
            svg("""<g id="x"/><ellipse id="x" rx="2" ry="1"/>""")
        )
    }

    @Test
    fun externalReferencesAndXmlFeaturesFailClosed() {
        rejected(
            "<!DOCTYPE svg>" + svg("<rect/>"),
            """<!DOCTYPE svg [<!ENTITY ext SYSTEM "file:///nonexistent">]>""" + svg("&ext;"),
            svg("""<rect style="fill:url(https://example.invalid/a)" width="30" height="10"/>"""),
            svg("""<use xmlns:xlink="http://www.w3.org/1999/xlink" xlink:href="#a"/>"""),
            svg("""<image href="data:image/png;base64,AAAA"/>"""),
            svg("""<image href="file:///nonexistent"/>"""),
            "<?xml-stylesheet href='file:///nonexistent'?>" + svg("<rect/>")
        )
    }

    @Test
    fun malformedXmlAndInvalidEncoding() {
        rejected(
            "<svg><g></svg>",
            """<?xml version="1.0" encoding="ISO-8859-1"?>""" + svg("<rect/>"),
            svg("\u0000")
        )
        assertFalse(SvgPreviewSafety.validate(svg("<rect/>").toByteArray() + byteArrayOf(0xc0.toByte(), 0x80.toByte())))
    }

    @Test
    fun capsBytesDepthNodesGeometryAndReferencesSeparately() {
        rejected(
            svg("<!--" + "x".repeat(SvgPreviewSafety.MAX_BYTES) + "-->"),
            svg("<g>".repeat(80) + "</g>".repeat(80)),
            svg("<g/>".repeat(2049)),
            svg("""<path d="M0 0""" + " L1 1".repeat(15_000) + """"/>"""),
            svg("""<rect x="1e309" width="4" height="4"/>"""),
            svg("<rect/>", """width="1000000000" height="1""""),
            svg("""<defs><linearGradient id="g"><stop offset="0%" stop-color="red"/></linearGradient></defs>""" +
                """<rect width="1" height="1" fill="url(#g)"/>""".repeat(129))
        )
    }
}
