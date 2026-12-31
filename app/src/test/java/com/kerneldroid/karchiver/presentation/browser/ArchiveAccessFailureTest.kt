package com.kerneldroid.karchiver.presentation.browser

import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.AccessDeniedException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveAccessFailureTest {
    @Test
    fun explicitStorageDenialsHaveADistinctOutcome() {
        assertTrue(isArchiveAccessDenied(AccessDeniedException("archive.zip")))
        assertTrue(isArchiveAccessDenied(SecurityException("Access refused")))
        assertTrue(isArchiveAccessDenied(IOException("Permission denied")))
        assertTrue(isArchiveAccessDenied(IOException("i/o error: Permission denied (os error 13)")))
        assertTrue(isArchiveAccessDenied(IOException("i/o error: Operation not permitted (os error 1)")))
    }

    @Test
    fun unknownIoFailuresAndArchiveNamesDoNotImplyDeniedAccess() {
        assertFalse(isArchiveAccessDenied(IOException("Storage read/write failed")))
        assertFalse(isArchiveAccessDenied(FileNotFoundException("Missing archive.zip")))
        assertFalse(isArchiveAccessDenied(IOException("Cannot open Permission denied.zip")))
        assertFalse(isArchiveAccessDenied(IOException("Cannot open Operation not permitted")))
        assertFalse(isArchiveAccessDenied(IOException("CRC check failed")))
    }
}
