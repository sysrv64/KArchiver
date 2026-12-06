package com.kerneldroid.karchiver.presentation.components

import org.junit.Assert.assertEquals
import org.junit.Test

class PasswordErrorClassifierTest {

    @Test
    fun classifiesWrongPasswordVariants() {
        assertEquals(PasswordErrorKind.WRONG, classifyPasswordMessage("extractWithPassword failed: wrong password: incorrect password"))
        assertEquals(PasswordErrorKind.WRONG, classifyPasswordMessage("Invalid password for entry"))
        assertEquals(PasswordErrorKind.WRONG, classifyPasswordMessage("bad password"))
    }

    @Test
    fun classifiesPasswordRequiredVariants() {
        assertEquals(PasswordErrorKind.REQUIRED, classifyPasswordMessage("listArchiveDetailed failed: password required: archive header is encrypted"))
        assertEquals(PasswordErrorKind.REQUIRED, classifyPasswordMessage("archive requires a password"))
    }

    @Test
    fun ignoresUnrelatedErrors() {
        assertEquals(PasswordErrorKind.NONE, classifyPasswordMessage("i/o error: permission denied"))
        assertEquals(PasswordErrorKind.NONE, classifyPasswordMessage(null))
    }
}
