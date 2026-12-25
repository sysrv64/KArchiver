package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.elevation.protectedPreviewPath
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class GlimpseReadBoundsTest {
    @Test fun smallRealPngCopiesExactlyAndIncorrectMetadataDoesNotReadTheRest() {
        val png = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO9Wl9sAAAAASUVORK5CYII="
        )
        val exact = ByteArrayOutputStream()
        assertTrue(copyGlimpseBytes(png.inputStream(), exact, png.size.toLong(), GLIMPSE_MAX_IMAGE) {})
        assertArrayEquals(png, exact.toByteArray())
        val oversized = ByteArrayOutputStream()
        assertFalse(copyGlimpseBytes((png + png).inputStream(), oversized, png.size.toLong(), png.size.toLong()) {})
        assertTrue(oversized.size() <= png.size)
        assertFalse(copyGlimpseBytes(png.inputStream(), ByteArrayOutputStream(), png.size + 1L, GLIMPSE_MAX_IMAGE) {})
        assertFalse(copyGlimpseBytes(png.inputStream(), ByteArrayOutputStream(), png.size.toLong(), 1) {})
    }

    @Test fun cancelledCopyDoesNotStageMoreData() {
        val output = ByteArrayOutputStream()
        var callbacks = 0
        val data = ByteArray(256 * 1024)
        try {
            copyGlimpseBytes(data.inputStream(), output, data.size.toLong(), GLIMPSE_MAX_IMAGE) {
                if (++callbacks == 2) throw CancellationException()
            }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(64 * 1024, output.size())
        }
    }

    @Test fun protectedBrokerScopesTheExactCurrentUserAndPackageTree() {
        assertTrue(protectedPreviewPath("/storage/emulated/0/Android/data/com.exteraless.app/cache/small.jpg", 10_001))
        assertTrue(protectedPreviewPath("/storage/emulated/10/Android/obb/com.example/video.mp4", 1_010_001))
        for (path in listOf(
            "/storage/emulated/10/Android/data/com.example/a.png",
            "/storage/emulated/0/Android/data/com.example/../private/secret.svg",
            "/storage/emulated/0/Android/data/com.example//icon.apk",
            "/storage/emulated/0/Android/media/com.example/a.png",
            "/storage/emulated/0/Download/com.example/a.jpg",
            "/data/user/0/com.example/a.png", "/sdcard/Android/data/com.example/a.png"
        )) assertFalse(path, protectedPreviewPath(path, 10_001))
    }
}
