package com.kerneldroid.karchiver.presentation.browser

import coil3.annotation.ExperimentalCoilApi
import coil3.asImage
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.svg.Svg
import coil3.toBitmap
import kotlin.math.roundToInt
import kotlinx.coroutines.runInterruptible
import okio.Buffer

private const val SVG_THUMBNAIL_PX = 192

internal fun svgThumbnailDimensions(width: Float, height: Float): Pair<Int, Int> {
    require(width.isFinite() && height.isFinite() && width > 0f && height > 0f)
    val longest = maxOf(width, height)
    fun scale(value: Float) = (value / longest * SVG_THUMBNAIL_PX)
        .roundToInt().coerceIn(1, SVG_THUMBNAIL_PX)
    return scale(width) to scale(height)
}

/** Only installed on explicit .svg requests, both direct and provider-staged.
 * A provider's MIME metadata or a long legal XML prologue cannot bypass the
 * gate or mistakenly send a declared SVG to the default image decoder. */
@OptIn(ExperimentalCoilApi::class)
internal val glimpseSvgDecoder = Decoder.Factory { result, _, _ ->
    Decoder {
        runInterruptible {
            val bytes = result.source.source().use { source ->
                require(!source.request(SvgPreviewSafety.MAX_BYTES.toLong() + 1)) {
                    "SVG thumbnail exceeds input limit"
                }
                source.readByteArray()
            }
            require(SvgPreviewSafety.validate(bytes)) { "Unsupported SVG thumbnail" }
            val svg = Svg.Parser.DEFAULT.parse(Buffer().write(bytes))
            val intrinsicWidth = svg.width
            val intrinsicHeight = svg.height
            fun intrinsic(value: Float): Boolean = value.isFinite() &&
                (value <= 0f || value in 0.001f..1_000_000f)
            require(intrinsic(intrinsicWidth) && intrinsic(intrinsicHeight))
            val box = svg.viewBox
            val bounds = box?.let {
                require(listOf(it.left, it.top, it.right, it.bottom).all { coordinate -> coordinate.isFinite() })
                val width = it.right - it.left
                val height = it.bottom - it.top
                require(width in 0.001f..1_000_000f && height in 0.001f..1_000_000f)
                width to height
            }
            val width = bounds?.first ?: intrinsicWidth.takeIf { it > 0f } ?: 1f
            val height = bounds?.second ?: intrinsicHeight.takeIf { it > 0f } ?: 1f
            val (rasterWidth, rasterHeight) = svgThumbnailDimensions(width, height)
            if (box == null && intrinsicWidth > 0f && intrinsicHeight > 0f) {
                svg.viewBox = Svg.ViewBox(0f, 0f, intrinsicWidth, intrinsicHeight)
            }
            svg.width("100%")
            svg.height("100%")
            DecodeResult(
                image = svg.asImage(rasterWidth, rasterHeight).toBitmap().asImage(),
                isSampled = false
            )
        }
    }
}
