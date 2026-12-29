package com.kerneldroid.karchiver

import android.content.Context
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.toBitmap
import com.kerneldroid.karchiver.presentation.browser.glimpseSvgDecoder
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GlimpseSvgInstrumentedTest {
    @Test fun explicitDecoderRendersPixelArtExportWithCrispEdges() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val staged = File.createTempFile("glimpse-pixel-", ".svg", context.cacheDir)
        try {
            val blocks = (0 until 64 * 16).joinToString("") { n ->
                """<rect x="${n % 64}" y="${n / 64}" width="1" height="1" fill="#ff0000"/>"""
            }
            staged.writeText(
                """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"
                    width="1024" height="1024" shape-rendering="crispEdges">$blocks</svg>"""
            )
            val request = ImageRequest.Builder(context).data(staged).size(192, 192)
                .decoderFactory(glimpseSvgDecoder)
                .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED)
                .build()
            val result = SingletonImageLoader.get(context).execute(request)
            assertTrue(result.toString(), result is SuccessResult)
            val bitmap = (result as SuccessResult).image.toBitmap()
            assertEquals(192, bitmap.width)
            assertEquals(192, bitmap.height)
            assertEquals(Color.RED, bitmap.getPixel(96, 24))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(96, 120))
        } finally {
            staged.delete()
        }
    }

    @Test fun explicitDecoderRendersStyledSvgWithLongPrologue() = runBlocking {
        // Deliberately supply no SVG MIME signal to this explicit thumbnail
        // request; broker reads are allowed to stage content independently.
        val context = ApplicationProvider.getApplicationContext<Context>()
        val staged = File.createTempFile("glimpse-svg-", ".dat", context.cacheDir)
        try {
            staged.writeText(
                "<?xml version=\"1.0\"?>\n<!--" + " exporter ".repeat(300) + "-->\n" +
                    """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 80 40">
                       <style>.red { fill:#ff0000; }</style>
                       <rect class="red" width="80" height="40"/>
                       </svg>"""
            )
            val request = ImageRequest.Builder(context).data(staged).size(192, 192)
                .decoderFactory(glimpseSvgDecoder)
                .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED)
                .build()
            val result = SingletonImageLoader.get(context).execute(request)
            assertTrue(result.toString(), result is SuccessResult)
            val bitmap = (result as SuccessResult).image.toBitmap()
            assertEquals(192, bitmap.width)
            assertEquals(96, bitmap.height)
            assertEquals(Color.RED, bitmap.getPixel(96, 48))
        } finally {
            staged.delete()
        }
    }
}
