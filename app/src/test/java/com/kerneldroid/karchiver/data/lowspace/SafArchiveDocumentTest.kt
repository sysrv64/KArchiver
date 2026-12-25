package com.kerneldroid.karchiver.data.lowspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SafArchiveDocumentTest {
    @Test fun resolvesOnlyDescendantsOnTheGrantedVolume() {
        assertEquals("primary:Books/a b.zip", archiveDocumentId("primary:Books", "primary", "Books/a b.zip"))
        assertEquals("AB-CD:x.tar", archiveDocumentId("AB-CD:", "ab-cd", "x.tar"))
        assertNull(archiveDocumentId("AB-CD:", "primary", "x.tar"))
        for (path in listOf("Books", "Books2/x.zip", "Books/../x.zip", "Books//x.zip", "/Books/a")) {
            assertNull(path, archiveDocumentId("primary:Books", "primary", path))
        }
    }
}
