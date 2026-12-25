package com.kerneldroid.karchiver.presentation.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ThumbnailIdentityTest {
    @Test
    fun previewCacheKeyTracksPathSizeMtimeAndDecoderKind() {
        val key = thumbnailMemoryKey("/tmp/a.svg", 100, 32, true)
        assertEquals(key, thumbnailMemoryKey("/tmp/a.svg", 100, 32, true))
        assertNotEquals(key, thumbnailMemoryKey("/tmp/b.svg", 100, 32, true))
        assertNotEquals(key, thumbnailMemoryKey("/tmp/a.svg", 100, 33, true))
        assertNotEquals(key, thumbnailMemoryKey("/tmp/a.svg", 101, 32, true))
        assertNotEquals(key, thumbnailMemoryKey("/tmp/a.svg", 100, 32, false))
    }
}
