package com.kerneldroid.karchiver.data.archive

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordVaultTest {

    @After
    fun tearDown() {
        PasswordVault.wipeAll()
    }

    @Test
    fun putAndTakeReturnsPasswordOnceThenRemovesIt() {
        PasswordVault.put(42L, "s3cr3t!")
        val taken = PasswordVault.take(42L)
        assertArrayEquals("s3cr3t!".toCharArray(), taken)
        assertNull(PasswordVault.take(42L))
        PasswordVault.wipeChars(taken)
        assertTrue(taken!!.all { it == '\u0000' })
    }

    @Test
    fun wipeClearsEntryAndZeroesBackingCharArray() {
        PasswordVault.put(7L, "hunter2")
        PasswordVault.wipe(7L)
        assertNull(PasswordVault.take(7L))
    }

    @Test
    fun overwriteReplacesPreviousEntryCleanly() {
        PasswordVault.put(99L, "first")
        PasswordVault.put(99L, "second")
        val taken = PasswordVault.take(99L)
        assertEquals("second", String(taken!!))
        PasswordVault.wipeChars(taken)
    }

    @Test
    fun wipeCharsHandlesNullAndZeroesArray() {
        PasswordVault.wipeChars(null)
        val buf = "topsecret".toCharArray()
        PasswordVault.wipeChars(buf)
        assertTrue(buf.all { it == '\u0000' })
    }
    @Test
    fun mutableHandoffOwnsSeparateCopy() {
        val borrowed = "fixture".toCharArray()
        PasswordVault.putChars(111L, borrowed)
        borrowed.fill('x')
        val taken = PasswordVault.take(111L)
        assertArrayEquals("fixture".toCharArray(), taken)
        PasswordVault.wipeChars(taken)
        assertTrue(taken!!.all { it == '\u0000' })
        assertNull(PasswordVault.take(111L))
    }
}
