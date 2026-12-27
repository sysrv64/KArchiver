package com.kerneldroid.karchiver

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.data.elevation.PrivilegedFSService
import com.kerneldroid.karchiver.data.elevation.rootFolderMeasurementCommand
import com.kerneldroid.karchiver.data.elevation.decodeRootFolderMeasurement
import com.kerneldroid.karchiver.presentation.browser.BrowserViewModel
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BrowserPullMeasurementInstrumentedTest {
    @Test fun dragThenRefreshPublishesSizeForNonDownloadDirectory() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "p2r-${UUID.randomUUID()}")
        val nested = File(root, "Documents/Nested")
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        try {
            assertTrue(nested.mkdirs())
            File(nested, "sample.bin").writeBytes(ByteArray(8193))
            withContext(Dispatchers.Main) {
                val vm = ViewModelProvider(owner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java]
                vm.initialize(root.absolutePath, hideHidden = false, appContext = context)
                vm.ensureFolderSize(root, forceRecompute = true) // drag enters the information threshold
                vm.refresh(pullToRefresh = true, reusePullMeasurement = true) // release: reuse the gesture's scan
                val result = withTimeout(10_000) { vm.folderSize.first {
                    it.path == root.absolutePath && it.bytes != null && !it.isCalculating
                } }
                assertEquals(8193L, result.bytes)
                assertEquals(0, result.skipped)
                assertFalse(result.limited)
                // A new gesture must revalidate even when the folder timestamps are unchanged.
                val file = File(nested, "sample.bin")
                val oldTime = Files.getLastModifiedTime(nested.toPath())
                file.writeBytes(ByteArray(16389))
                Files.setLastModifiedTime(nested.toPath(), oldTime)
                vm.ensureFolderSize(root, forceRecompute = true)
                assertTrue(vm.folderSize.value.isCalculating)
                val updated = withTimeout(10_000) { vm.folderSize.first {
                    it.path == root.absolutePath && !it.isCalculating && it.bytes != null
                } }
                assertEquals(16389L, updated.bytes)
            }
        } finally {
            withContext(Dispatchers.Main) { owner.viewModelStore.clear() }
            root.deleteRecursively()
        }
    }

    @Test fun navigationDuringReleasedScanCannotPublishOldFolderIntoTheNewPane() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(requireNotNull(context.getExternalFilesDir(null)), "p2r-switch-${UUID.randomUUID()}")
        val a = File(root, "A")
        val b = File(root, "B")
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        try {
            assertTrue(a.mkdirs())
            assertTrue(b.mkdirs())
            repeat(96) { index ->
                File(a, "child-$index").apply { mkdir() }.resolve("old.bin").writeBytes(ByteArray(128))
            }
            File(b, "new.bin").writeBytes(ByteArray(17))
            withContext(Dispatchers.Main) {
                val vm = ViewModelProvider(owner, ViewModelProvider.NewInstanceFactory())[BrowserViewModel::class.java]
                vm.initialize(a.absolutePath, hideHidden = false, appContext = context)
                vm.ensureFolderSize(a, forceRecompute = true)
                vm.refresh(pullToRefresh = true, reusePullMeasurement = true)
                vm.navigateTo(b)
                withTimeout(10_000) { vm.state.first { it.currentDir == b && !it.isLoading } }
                vm.ensureFolderSize(b, forceRecompute = true)
                val result = withTimeout(10_000) {
                    vm.folderSize.first { it.path == b.absolutePath && !it.isCalculating && it.bytes != null }
                }
                assertEquals(17L, result.bytes)
                kotlinx.coroutines.delay(300L)
                assertEquals(b.absolutePath, vm.folderSize.value.path)
                assertEquals(17L, vm.folderSize.value.bytes)
            }
        } finally {
            withContext(Dispatchers.Main) { owner.viewModelStore.clear() }
            root.deleteRecursively()
        }
    }

    @Test fun serviceKeepsBrowseWireCompatibleAndReturnsNoFollowCursorForMeasurements() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(context.cacheDir, "p2r-${UUID.randomUUID()}").canonicalFile
        assertTrue(root.mkdir())
        try {
            val actual = File(root, "actual").apply { mkdir() }
            val link = File(root, "link")
            Files.createSymbolicLink(link.toPath(), actual.toPath())
            val service = PrivilegedFSService(context)
            val ordinary = requireNotNull(service.openDirectory(root.path, false)?.nextPage())
                .map { it.split('\u0000') }.associateBy { it.first() }
            assertEquals(5, ordinary.getValue("link").size)
            assertEquals("1", ordinary.getValue("link")[1])
            val measured = requireNotNull(service.openMeasurementDirectory(root.path)?.nextPage())
                .map { it.split('\u0000') }.associateBy { it.first() }
            assertEquals("0", measured.getValue("link")[1])
            assertEquals("1", measured.getValue("link")[5])
            assertEquals("0", measured.getValue("actual")[5])
            assertNull(service.openMeasurementDirectory(link.path))
            // Exercise Android's own shell and Toybox on an app-owned tree; no su is needed.
            val process = ProcessBuilder("/system/bin/sh", "-c", requireNotNull(rootFolderMeasurementCommand(root))).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(0, process.waitFor())
            assertEquals(true, requireNotNull(decodeRootFolderMeasurement(root, output))
                .single { it.file.name == "link" }.symbolicLink)
        } finally {
            File(root, "link").delete()
            root.deleteRecursively()
        }
    }
}
