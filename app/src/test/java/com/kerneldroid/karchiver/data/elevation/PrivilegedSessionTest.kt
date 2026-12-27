package com.kerneldroid.karchiver.data.elevation

import android.os.IBinder
import java.io.File
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivilegedSessionTest {
    private fun binder(): IBinder = Proxy.newProxyInstance(
        javaClass.classLoader, arrayOf(IBinder::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "isBinderAlive" -> true
            "equals" -> proxy === args?.first()
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "test binder"
            else -> error(method.name)
        }
    } as IBinder

    @Test
    fun lateCallbacksBelongOnlyToTheirOwnBind() = runBlocking {
        val old = FsConnection()
        val current = FsConnection()
        val service = binder()
        old.onNullBinding(null)
        current.onServiceConnected(null, service)
        old.onServiceConnected(null, binder())
        old.onBindingDied(null)
        assertNull(old.awaitBinder())
        assertSame(service, current.awaitBinder())
        current.onServiceDisconnected(null)
        assertFalse(current.isLive(service))
        assertNull(current.awaitBinder())
    }

    @Test
    fun replacingManagerUidOrNightSessionInvalidatesOwnership() {
        val owner = Broker(binder(), 2000, 17L)
        assertTrue(owner.sameSessionAs(owner.copy()))
        assertFalse(owner.sameSessionAs(owner.copy(uid = 0)))
        assertFalse(owner.sameSessionAs(owner.copy(sessionId = 18L)))
        assertFalse(owner.sameSessionAs(owner.copy(sessionId = null)))
        assertFalse(owner.sameSessionAs(owner.copy(binder = binder())))
        assertFalse(owner.sameSessionAs(null))
    }

    @Test
    fun transportLossAllowsOneReadRetryAndNoMutationReplay() {
        assertEquals(listOf(1, 2), fsAttempts(readOnly = true).toList())
        assertEquals(listOf(1), fsAttempts(readOnly = false).toList())
    }

    @Test
    fun concurrentListingsKeepSeparateNameSetsAndOnlyEncodeRequestedPages() {
        var encoded = 0
        val first = DirectoryListing(arrayOf("z", "a", "b"), 2) {
            encoded++
            it
        }
        assertEquals(0, encoded)
        assertEquals(listOf("a", "b"), first.nextPage())
        assertEquals(2, encoded)
        val second = DirectoryListing(arrayOf("aa", "a"), 2) { it }
        assertEquals(listOf("a", "aa"), second.nextPage())
        assertEquals(listOf("z"), first.nextPage())
        assertEquals(emptyList<String>(), second.nextPage())
        assertEquals(emptyList<String>(), first.nextPage())
        assertEquals(3, encoded)
    }

    @Test
    fun incompletePageIsAnErrorEvenAfterValidEntries() {
        val cursor = DirectoryListing(arrayOf("a", "b"), 2) {
            if (it == "a") it else null
        }
        assertNull(cursor.nextPage())
    }

    @Test
    fun metadataPreservesNamesAndRejectsMalformedOrEscapingEntries() {
        val dir = File("/storage/emulated/0")
        fun entry(name: String) = decodeEntry(dir, listOf(name, "0", "32", "1000", "420").joinToString("\u0000"))
        val name = " 新\nline|→.zip "
        assertEquals(ElevatedEntry(File(dir, name), false, 32, 1000, 420), entry(name))
        for (invalid in listOf("", ".", "..", "a/b", "/etc", "a\u0000b")) assertNull(entry(invalid))
        assertNull(decodeEntry(dir, "abc\u00000\u0000x\u00001000\u0000420"))
    }

    @Test
    fun recursiveDeleteRejectsRootAndAmbiguousTargets() {
        for (path in listOf("/", "//", "/.", "/tmp/..", "/tmp/../x", "relative", "/a\u0000b")) {
            assertFalse(path, isDeletablePath(path))
        }
        assertTrue(isDeletablePath("/tmp/.hidden"))
    }

    @Test
    fun onlyExactUidZeroHandshakeIsAccepted() {
        assertTrue(isRootHandshake("nonce 0", "nonce"))
        for (line in listOf("nonce", "nonce 2000", "nonce 0 trailing", "old 0", "prefixnonce 0")) {
            assertFalse(isRootHandshake(line, "nonce"))
        }
    }

    @Test
    fun rootStatUsesNumericMetadataWithoutParsingTheFilename() {
        val file = File("/tmp/x\ny -> z")
        assertEquals(ElevatedEntry(file, false, 4294967297L, 1700000001000L, 420),
            parseRootStat(file, "81a4 4294967297 1700000001\n\n"))
        assertEquals(ElevatedEntry(file, true, 0L, 9000L, 493), parseRootStat(file, "41ed 4096 9"))
        assertNull(parseRootStat(file, "81a4 7 bad"))
        assertNull(parseRootStat(file, "81a4 7 ${Long.MAX_VALUE}"))
        assertNull(parseRootStat(file, "81a4 7 2\n81a4 8 3"))
    }
}
