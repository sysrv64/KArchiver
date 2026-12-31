package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.RustBridge
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Exercise the actual JNI ABI when the host native library is loaded. */
class MoltNativeMetadataTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun configuredHostLibraryMustActuallyLoad() {
        assumeTrue(System.getProperty("karchiver.requireHostNative") == "true")
        assertTrue("CI requested the host JNI library: " + RustBridge.loadError, RustBridge.isLoaded())
    }

    @Test fun xzIndexRoundTripsTheIndependentCheckedFixture() {
        assumeTrue(RustBridge.isLoaded())
        // The footer/index of the stock XZ frame in MoltTarFrameTest.
        val bytes = "000191018050000000a0eaa9b1c467fb020000000004595a"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val index = bytes.copyOfRange(0, 12)
        val footer = bytes.copyOfRange(12, bytes.size)
        assertEquals(12, RustBridge.lowspaceXzIndexSize(footer))
        assertArrayEquals(longArrayOf(4, 145, 10_240), RustBridge.lowspaceXzReadIndex(index, footer))
        assertArrayEquals(bytes, RustBridge.lowspaceXzEncodeIndex(longArrayOf(145, 10_240), 4))
        assertEquals(-1, RustBridge.lowspaceXzIndexSize(byteArrayOf()))
        assertNull(RustBridge.lowspaceXzReadIndex(index.copyOfRange(0, 8), footer))
        assertNull(RustBridge.lowspaceXzEncodeIndex(longArrayOf(145, 10_240), 0))
        assertNull(RustBridge.lowspaceXzEncodeIndex(longArrayOf(-1, 10_240), 4))
        assertNull(RustBridge.lowspaceXzEncodeIndex(LongArray(514) { 1 }, 4))
    }

    @Test fun allocationEvidenceRemainsBoundToSelectedFile() {
        assumeTrue(RustBridge.isLoaded() && System.getProperty("os.name") == "Linux")
        val file = File(tmp.newFolder().canonicalFile, "fixture").apply {
            writeBytes(ByteArray(16 * 1024) { 31 })
        }
        val bytes = file.readBytes()
        val id = directNamedIdentity(file)
        assertTrue(RustBridge.lowspacePartialAllocatedBytes(file.path, id.device, id.inode) >= 0)
        assertEquals(-1L, RustBridge.lowspacePartialAllocatedBytes(file.path, id.device, id.inode + 1))
        assertFalse(RustBridge.lowspacePartialDenseSource(file.path, id.device, id.inode, 1))
        val unit = RustBridge.lowspacePartialDirectoryUnit(file.parentFile!!.path)
        assertTrue(unit in 4096L..1024L * 1024L && unit and (unit - 1L) == 0L)
        assertArrayEquals(bytes, file.readBytes())
    }
}
