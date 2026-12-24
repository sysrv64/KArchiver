package com.kerneldroid.karchiver.presentation.browser

import coil3.annotation.ExperimentalCoilApi
import coil3.svg.Svg
import coil3.svg.SvgDecoder
import okio.Buffer

/** Per-request decoder only; never sniff SVG data from ordinary image thumbnails. */
@OptIn(ExperimentalCoilApi::class)
internal val glimpseSvgDecoder = SvgDecoder.Factory(
    parser = Svg.Parser { source ->
        // Read a bounded immutable snapshot, also catching a file that grew
        // since the directory listing. Validate exactly the bytes rendered.
        require(!source.request(SvgPreviewSafety.MAX_BYTES.toLong() + 1)) { "SVG thumbnail exceeds input limit" }
        val bytes = source.readByteArray()
        require(SvgPreviewSafety.validate(bytes)) { "Unsupported SVG thumbnail" }
        Svg.Parser.DEFAULT.parse(Buffer().write(bytes)).also { svg ->
            val box = svg.viewBox
            fun intrinsic(value: Float): Boolean = value.isFinite() &&
                (value <= 0f || value in 0.001f..1_000_000f)
            require(intrinsic(svg.width) && intrinsic(svg.height))
            if (box != null) {
                require(listOf(box.left, box.top, box.right, box.bottom).all { it.isFinite() })
                require(box.right - box.left in 0.001f..1_000_000f &&
                    box.bottom - box.top in 0.001f..1_000_000f)
            }
        }
    },
    renderToBitmap = true
)
