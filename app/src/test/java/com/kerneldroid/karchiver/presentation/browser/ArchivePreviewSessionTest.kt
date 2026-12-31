package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.FileSystemRepository
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ArchivePreviewSessionTest {
    @Test fun retryKeepsOwnerButReopeningSamePathCreatesNewOwner() {
        val scope = CoroutineScope(StandardTestDispatcher())
        val coordinator = ArchivePreviewCoordinator(scope, FileSystemRepository())
        val archive = File("/tmp/preview-session-test.zip")
        try {
            coordinator.openPreview(archive, "", null, "off")
            val original = coordinator.preview.value
            coordinator.openPreview(archive, "retry", null, "off")
            assertEquals(original.sessionId, coordinator.preview.value.sessionId)
            coordinator.closePreview()
            assertNull(coordinator.preview.value.file)
            coordinator.openPreview(archive, "", null, "off")
            assertNotEquals(original.sessionId, coordinator.preview.value.sessionId)
            val reopened = coordinator.preview.value
            coordinator.openPreview(File("/tmp/another-preview.zip"), "", null, "off")
            assertNotEquals(reopened.sessionId, coordinator.preview.value.sessionId)
        } finally {
            coordinator.closePreview()
            scope.cancel()
        }
    }
}
