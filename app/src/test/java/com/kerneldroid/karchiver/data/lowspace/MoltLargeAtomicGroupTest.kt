package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.GZIPOutputStream

class MoltLargeAtomicGroupTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun wrappedTarCanVerifyMoreThanFiveHundredTwelveRecordsAtomically() {
        assumeTrue("Requires real Rust JNI", RustBridge.isLoaded())
        val source = tmp.newFile("many.tar.gz")
        val out = tmp.newFolder("out")
        val count = 1025
        GZIPOutputStream(source.outputStream()).use { gzip ->
            for (i in 0 until count) {
                val header = ByteArray(512)
                fun field(at: Int, text: String) {
                    text.toByteArray(Charsets.US_ASCII).copyInto(header, at)
                }
                field(0, "file-%04d".format(java.util.Locale.ROOT, i))
                field(100, "0000644\u0000")
                field(108, "0000000\u0000")
                field(116, "0000000\u0000")
                field(124, "00000000000\u0000")
                field(136, "00000000000\u0000")
                repeat(8) { header[148 + it] = 32 }
                header[156] = '0'.code.toByte()
                field(257, "ustar\u0000")
                field(263, "00")
                field(148, "%06o\u0000 ".format(java.util.Locale.ROOT, header.sumOf { it.toInt() and 255 }))
                gzip.write(header)
            }
            gzip.write(ByteArray(1024))
        }
        val engine = LowSpaceZipEngine(tmp.newFolder("journal"))
        val plan = engine.inspect(source, out)
        assertTrue(plan.toString(), plan.eligible)
        assertEquals(count, plan.fileCount)
        val result = engine.run(source, out)
        assertTrue(result.toString(), result is LowSpaceRunResult.Completed)
        assertEquals(count, out.listFiles()!!.size)
        for (i in 0 until count) {
            val file = File(out, "file-%04d".format(java.util.Locale.ROOT, i))
            assertTrue(file.isFile && file.length() == 0L)
        }
        assertFalse(source.exists())
        assertNull(engine.loadPendingJob())
    }
}
