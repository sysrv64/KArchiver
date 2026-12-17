package com.kerneldroid.karchiver.data

import java.io.File
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TransferCancellationTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun cancellingCallingCoroutineStopsTheNextChunkWithoutExplicitCallback() = runBlocking {
        val src = File(tmp.newFolder("source"), "data").apply { writeBytes(ByteArray(200_000)) }
        val dest = tmp.newFolder("dest")
        val resident = File(dest, "data").apply { writeText("original") }
        var chunks = 0
        val transfer = launch {
            FileSystemRepository().copy(listOf(src), dest, onProgress = { done, _ ->
                if (done > 0L && ++chunks == 1) cancel()
            })
        }
        transfer.join()
        assertTrue(transfer.isCancelled)
        assertEquals(1, chunks)
        assertEquals("original", resident.readText())
        assertEquals(listOf("data"), dest.list()!!.toList())
    }

    @Test
    fun cancellationCanStopANativeBatchBeforeMovingTheNextSource() = runBlocking {
        val src = tmp.newFolder("source")
        val files = List(3) { File(src, "$it").apply { writeText("$it") } }
        val dest = tmp.newFolder("dest")
        val transfer = launch {
            FileSystemRepository().cut(files, dest, onProgress = { done, _ -> if (done > 0) cancel() })
        }
        transfer.join()
        assertTrue(transfer.isCancelled)
        assertEquals(listOf("0"), dest.list()!!.toList())
        assertEquals("1", files[1].readText())
        assertEquals("2", files[2].readText())
    }
}
