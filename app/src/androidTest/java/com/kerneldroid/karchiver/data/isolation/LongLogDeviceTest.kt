package com.kerneldroid.karchiver.data.isolation

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.text.api.KArchiverTextRuntime
import com.kerneldroid.karchiver.text.api.TextAccessMode
import com.kerneldroid.karchiver.text.api.TextDocumentSource
import com.kerneldroid.karchiver.text.api.TextSessionStore
import com.kerneldroid.karchiver.text.ui.KArchiverTextActivity
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LongLogDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun scrollsAcrossLargeLogWindowsWithoutChangingSource() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // App-specific external storage is private to this fixture and accepted
        // by the same local-file route used by the browser.
        val root = requireNotNull(context.getExternalFilesDir(null))
        val directory = java.nio.file.Files.createTempDirectory(root.toPath(), "long-log-").toFile()
        val file = File(directory, "large-fixture.log")
        val source = TextDocumentSource.LocalFile(file.canonicalPath, TextAccessMode.LOCAL_WRITABLE)
        try {
            file.bufferedWriter().use { writer ->
                repeat(2_048) { index ->
                    // 106 bytes per row. The marker at row 320 lies beyond
                    // the first 32 KiB decoded window.
                    writer.append("line-").append(index.toString().padStart(5, '0'))
                        .append(' ').append("x".repeat(94)).append('\n')
                }
            }
            assertTrue(file.length() > 128 * 1024)
            val before = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            val intent = KArchiverTextRuntime.createLaunchIntent(context, source)
            ActivityScenario.launch<KArchiverTextActivity>(intent).use {
                compose.waitUntil(timeoutMillis = 30_000) {
                    compose.onAllNodesWithText(file.name).fetchSemanticsNodes().isNotEmpty() &&
                        compose.onAllNodesWithText("line-00000", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(file.name).assertIsDisplayed()
                compose.onNodeWithTag("kt-long-log-list").assertIsDisplayed()

                var found = false
                for (attempt in 0 until 120) {
                    if (compose.onAllNodesWithText("line-00320", substring = true).fetchSemanticsNodes().isNotEmpty()) {
                        found = true
                        break
                    }
                    compose.onNodeWithTag("kt-long-log-list").performTouchInput {
                        swipeUp(startY = bottom * 0.75f, endY = bottom * 0.25f, durationMillis = 350)
                    }
                    compose.waitForIdle()
                }
                assertTrue("Scrolling must load and display data beyond the first 32 KiB window", found)
                compose.onNodeWithText("line-00320", substring = true).assertIsDisplayed()
            }
            assertArrayEquals(before, MessageDigest.getInstance("SHA-256").digest(file.readBytes()))
        } finally {
            TextSessionStore.remove(source.sessionKey)
            directory.deleteRecursively()
        }
    }
}
