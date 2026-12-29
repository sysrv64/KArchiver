package com.kerneldroid.karchiver.presentation.browser

import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import javax.xml.parsers.SAXParserFactory
import kotlin.math.abs
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler

/**
 * Conservative subset for a tiny, untrusted file-manager thumbnail. This is not a
 * general SVG viewer. Document bytes and drawing complexity are bounded before
 * passing the same bytes to the renderer. No XML entities or recursive resources.
 */
internal object SvgPreviewSafety {
    const val MAX_BYTES = 512 * 1024
    private const val MAX_DEPTH = 32
    private const val MAX_ELEMENTS = 2048
    private const val MAX_GEOMETRY = 64 * 1024
    private const val MAX_REFERENCE_COUNT = 128
    private const val NS = "http://www.w3.org/2000/svg"
    private const val XML_NS = "http://www.w3.org/XML/1998/namespace"
    private const val MAX_STYLESHEET = 4096
    private const val MAX_CSS_RULES = 32

    private val geometry = setOf(
        "x", "y", "x1", "y1", "x2", "y2", "cx", "cy", "r", "rx", "ry", "fx", "fy",
        "width", "height", "viewBox", "d", "points", "transform", "gradientTransform",
        "offset", "stroke-width", "stroke-dashoffset", "stroke-dasharray",
        "stroke-miterlimit", "font-size", "dx", "dy", "rotate", "opacity",
        "fill-opacity", "stroke-opacity", "stop-opacity"
    )
    private val presentation = setOf(
        "fill", "stroke", "fill-rule", "clip-rule", "stroke-linecap", "stroke-linejoin",
        "color", "display", "visibility", "stop-color", "text-anchor", "font-weight",
        "font-family", "font-style", "clip-path", "vector-effect", "shape-rendering"
    )
    private val structural = setOf("id", "class", "version", "preserveAspectRatio", "gradientUnits", "spreadMethod",
        "clipPathUnits", "role", "aria-label", "aria-hidden", "focusable")
    private val shapeRenderingHints = setOf("auto", "optimizeSpeed", "crispEdges", "geometricPrecision", "inherit")
    private val paintServers = setOf("linearGradient", "radialGradient")
    private val allowedTags = setOf(
        "svg", "g", "defs", "path", "rect", "circle", "ellipse", "line", "polyline",
        "polygon", "linearGradient", "radialGradient", "stop", "clipPath", "title", "desc", "text", "tspan", "style"
    )
    private val number = Regex("""[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?""")
    private val cssSelector = Regex("[.#]?[A-Za-z_][A-Za-z0-9_-]{0,63}")
    private val idPattern = Regex("""[A-Za-z_][A-Za-z0-9_.:-]{0,127}""")
    private val localUrl = Regex("""url\(\s*['"]?#([A-Za-z_][A-Za-z0-9_.:-]{0,127})['"]?\s*\)""", RegexOption.IGNORE_CASE)

    fun validate(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return false
        return try {
            val text = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
            // XML declaration is optional; do not permit the second parser to
            // interpret our checked UTF-8 snapshot as a different encoding.
            if (text.indexOf('\u0000') >= 0 || text.contains("<!DOCTYPE") ||
                text.contains("<!ENTITY")) return false
            if (text.startsWith("<?xml")) {
                val end = text.indexOf("?>")
                if (end < 0 || end > 256) return false
                val declaration = text.substring(0, end)
                val encoding = Regex("""encoding\s*=\s*(['"])(.*?)\1""").find(declaration)?.groupValues?.get(2)
                if (encoding != null && !encoding.equals("UTF-8", ignoreCase = true)) return false
            }
            val gate = Gate()
            val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }
                .newSAXParser().xmlReader
            // The lexical no-DOCTYPE check above is independent of parser-specific
            // feature support; the entity resolver additionally refuses resolution.
            reader.contentHandler = gate
            reader.errorHandler = gate
            reader.entityResolver = { _, _ -> throw SAXException("External SVG entity") }
            reader.parse(InputSource(StringReader(text)))
            gate.complete()
        } catch (_: Exception) {
            false
        }
    }

    private class Gate : DefaultHandler() {
        private val ancestors = ArrayList<String>()
        private val ids = HashMap<String, String>()
        private val references = ArrayList<Pair<String, String>>()
        private var count = 0
        private var geometryChars = 0
        private var textChars = 0
        private var cssCharacters = 0
        private var cssRules = 0
        private var stylesheet: StringBuilder? = null

        fun complete(): Boolean = count > 0 && ancestors.isEmpty() && references.all { (kind, id) ->
            if (kind == "clip-path") ids[id] == "clipPath" else ids[id] in paintServers
        }

        private fun expect(condition: Boolean) {
            if (!condition) throw SAXException("Unsupported SVG thumbnail")
        }

        override fun processingInstruction(target: String, data: String) {
            throw SAXException("SVG processing instruction")
        }

        override fun error(e: SAXParseException) { throw e }
        override fun fatalError(e: SAXParseException) { throw e }

        override fun startElement(uri: String, localName: String, qName: String, attrs: Attributes) {
            expect(uri.isEmpty() || uri == NS)
            expect(stylesheet == null && localName in allowedTags)
            expect(if (ancestors.isEmpty()) localName == "svg" else localName != "svg")
            expect(++count <= MAX_ELEMENTS && ancestors.size < MAX_DEPTH && attrs.length <= 32)
            val clip = localName == "clipPath" || "clipPath" in ancestors
            // A clip definition must itself be reference-free: nested clip
            // definitions, href, use, external CSS and arbitrary images are denied.
            expect(!(localName == "clipPath" && "clipPath" in ancestors))
            if (ancestors.lastOrNull() in paintServers) expect(localName in setOf("stop", "title", "desc"))
            if (localName in paintServers || localName == "stop") expect(!clip)
            if (localName == "clipPath") expect("defs" in ancestors)
            if (localName == "stop") expect(ancestors.lastOrNull() in paintServers)
            if (localName == "style") {
                expect(ancestors.lastOrNull() in setOf("svg", "defs") && !clip)
                stylesheet = StringBuilder()
            }
            for (i in 0 until attrs.length) {
                val name = attrs.getLocalName(i)
                val value = attrs.getValue(i)
                if (attrs.getURI(i) == XML_NS && name == "space" && localName != "style") {
                    expect(value == "preserve" || value == "default")
                    continue
                }
                expect(attrs.getURI(i).isEmpty())
                if (localName == "style") {
                    expect(name == "type" && value == "text/css")
                    continue
                }
                when (name) {
                    "id" -> {
                        expect(idPattern.matches(value))
                        expect(ids.put(value, localName) == null)
                    }
                    "style" -> {
                        expect(value.length <= 2048)
                        declarations(value, clip, fromStylesheet = false)
                    }
                    in geometry, in presentation, in structural -> attr(name, value, clip)
                    else -> expect(false)
                }
            }
            ancestors.add(localName)
        }

        private fun declarations(value: String, clip: Boolean, fromStylesheet: Boolean) {
            for (part in value.split(';')) {
                if (part.isBlank()) continue
                expect(':' in part)
                val prop = part.substringBefore(':').trim()
                val token = part.substringAfter(':').trim()
                expect(prop in presentation || prop in geometry && prop != "d" && prop != "points")
                if (fromStylesheet) {
                    // Rules apply to multiple elements (including clips). Do not
                    // let a selector introduce fragment chains or any resources.
                    expect(prop != "clip-path" && !token.contains("url", ignoreCase = true) &&
                        token.none { it in "{}!<>" })
                }
                attr(prop, token, clip)
            }
        }

        private fun stylesheet(css: String) {
            var start = 0
            while (start < css.length) {
                if (css[start].isWhitespace()) { start++; continue }
                val open = css.indexOf('{', start)
                expect(open >= start)
                val close = css.indexOf('}', open + 1)
                expect(close > open && ++cssRules <= MAX_CSS_RULES)
                val selectors = css.substring(start, open).split(',')
                expect(selectors.size <= 8 && selectors.all { cssSelector.matches(it.trim()) })
                declarations(css.substring(open + 1, close), clip = false, fromStylesheet = true)
                start = close + 1
            }
        }

        private fun attr(name: String, value: String, clip: Boolean) {
            expect(value.length <= if (name in geometry) MAX_GEOMETRY else 2048)
            // Pixel-art exporters commonly use crispEdges. This is a finite
            // rendering hint, not a resource reference or executable feature.
            if (name == "shape-rendering") expect(value.trim() in shapeRenderingHints)
            if (name in geometry) {
                geometryChars += value.length
                expect(geometryChars <= MAX_GEOMETRY)
                expect(number.findAll(value).all { match ->
                    match.value.toDoubleOrNull()?.let {
                        it.isFinite() && abs(it) <= 1_000_000.0 &&
                            (name != "stroke-dasharray" || it == 0.0 || abs(it) >= 0.01)
                    } == true
                })
            }
            // Reject CSS escapes, external/embedded resource schemes and CSS
            // imports. The only accepted resource syntax is a simple local
            // gradient or clip fragment; target types are checked after parsing.
            val lower = value.lowercase(Locale.ROOT)
            expect('\\' !in value && '@' !in value && !lower.contains("://") &&
                !lower.contains("data:") && !lower.contains("file:") && !lower.contains("javascript:") &&
                !lower.contains("/*"))
            if (lower.contains("url")) {
                val ref = localUrl.matchEntire(value.trim())
                expect(ref != null && name in setOf("fill", "stroke", "clip-path") && !clip)
                expect(references.size < MAX_REFERENCE_COUNT)
                references.add(name to ref!!.groupValues[1])
            }
        }

        override fun endElement(uri: String, localName: String, qName: String) {
            expect(ancestors.removeAt(ancestors.lastIndex) == localName)
            if (localName == "style") {
                stylesheet(checkNotNull(stylesheet).toString())
                stylesheet = null
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            stylesheet?.let {
                cssCharacters += length
                expect(cssCharacters <= MAX_STYLESHEET)
                it.append(ch, start, length)
            }
            textChars += length
            expect(textChars <= 32 * 1024)
        }
    }
}
