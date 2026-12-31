package com.kerneldroid.karchiver

import android.content.Context
import android.view.WindowManager
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kerneldroid.karchiver.data.IncomingUriResolver
import com.kerneldroid.karchiver.data.ShareStaging
import com.kerneldroid.karchiver.data.canStageForExternal
import com.kerneldroid.karchiver.data.safeFileProviderUri
import com.kerneldroid.karchiver.presentation.components.SecureWindowLeases
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShareIsolationInstrumentedTest {
    @Test
    fun dedicatedProviderSharesOnlyExplicitRegularFilesAndIsReadOnly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val privateCache = File(context.cacheDir, "private-${UUID.randomUUID()}").apply { writeText("cache") }
        val privateFile = File(context.filesDir, "private-${UUID.randomUUID()}").apply { writeText("private") }
        val request = ShareStaging.createRequest(context.cacheDir)
        val share = File(request, "sample.txt").apply { writeText("shared") }
        val external = File(requireNotNull(context.getExternalFilesDir(null)), "sample-${UUID.randomUUID()}.txt")
            .apply { writeText("public fixture") }
        val resolver = context.contentResolver
        val authority = "${context.packageName}.provider"
        try {
            for (file in listOf(privateCache, privateFile)) {
                assertFalse(canStageForExternal(context, file))
                assertTrue(runCatching { safeFileProviderUri(context, file) }.isFailure)
                assertTrue(runCatching { FileProvider.getUriForFile(context, authority, file) }.isFailure)
            }
            assertTrue(runCatching { safeFileProviderUri(context, request) }.isFailure)
            val uri = safeFileProviderUri(context, share)
            assertEquals("share_out", uri.pathSegments.first())
            assertEquals("shared", resolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() })
            assertTrue(runCatching { resolver.openFileDescriptor(uri, "w")?.close() }.isFailure)
            assertTrue(runCatching { resolver.delete(uri, null, null) }.isFailure)
            assertEquals("shared", share.readText())
            val publicUri = safeFileProviderUri(context, external)
            assertEquals("public fixture", resolver.openInputStream(publicUri)?.bufferedReader()?.use { it.readText() })
            assertEquals(external.canonicalFile, IncomingUriResolver.resolve(context, publicUri)?.canonicalFile)
            assertNull(IncomingUriResolver.resolve(context, uri))
        } finally {
            privateCache.delete()
            privateFile.delete()
            external.delete()
            ShareStaging.discard(context.cacheDir, share)
        }
    }

    @Test
    fun secureWindowLeasesRestoreOnlyTheirOwnFlag() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val window = activity.window
                val secureFlag = WindowManager.LayoutParams.FLAG_SECURE
                val initiallySecure = window.attributes.flags and secureFlag != 0
                fun secure() = window.attributes.flags and secureFlag != 0
                try {
                    window.clearFlags(secureFlag)
                    SecureWindowLeases.acquire(window)
                    SecureWindowLeases.acquire(window)
                    assertTrue(secure())
                    SecureWindowLeases.release(window)
                    assertTrue(secure())
                    SecureWindowLeases.release(window)
                    assertFalse(secure())
                    window.addFlags(secureFlag)
                    SecureWindowLeases.acquire(window)
                    SecureWindowLeases.release(window)
                    assertTrue(secure())
                } finally {
                    SecureWindowLeases.release(window)
                    SecureWindowLeases.release(window)
                    if (initiallySecure) window.addFlags(secureFlag) else window.clearFlags(secureFlag)
                }
            }
        }
    }
}
