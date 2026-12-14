package com.kerneldroid.karchiver

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.kerneldroid.karchiver.data.ExternalEditHooks
import com.kerneldroid.karchiver.data.KArchiverTextBackend
import com.kerneldroid.karchiver.data.isSystemDocumentProvider
import com.kerneldroid.karchiver.externaldocs.ExternalDocumentLaunchActivity
import com.kerneldroid.karchiver.externaldocs.ExternalDocumentTestProvider
import com.kerneldroid.karchiver.text.api.TextAccessMode
import com.kerneldroid.karchiver.text.api.TextDocumentSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExternalTextLegacyInstrumentedTest {

    @Test
    fun readGrantedDocumentsStayReadOnlyBeforeAndroid11() {
        assumeTrue("All files access exists from Android 11", Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
        val uri = ExternalDocumentTestProvider.buildOwnUri("$testPackage.externaldocs", "legacy.txt", "legacy payload")
        context.startActivity(
            Intent()
                .setClassName(testPackage, ExternalDocumentLaunchActivity::class.java.name)
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_URI, uri.toString())
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_ACTION, ExternalDocumentLaunchActivity.GRANT_TO_PACKAGE)
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_GRANT, ExternalDocumentLaunchActivity.GRANT_READ)
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_TARGET_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        val deadline = System.currentTimeMillis() + 10_000L
        while (!canOpen(context, uri)) {
            assertTrue("grant not received", System.currentTimeMillis() < deadline)
            Thread.sleep(100)
        }
        val backend = KArchiverTextBackend(context, { it.packageName == testPackage }, ExternalEditHooks.NONE)
        val doc = runBlocking {
            backend.loadDocument(TextDocumentSource.UriDocument(uri.toString(), "legacy.txt", canWrite = false))
        }.getOrThrow()
        assertEquals(TextAccessMode.SAF_READ_ONLY, doc.accessMode)
        assertEquals("legacy payload", String(doc.bytes))
        assertTrue(runBlocking { backend.saveDocument(doc.source, "overwrite".toByteArray()) }.isFailure)
        context.startActivity(
            Intent()
                .setClassName(testPackage, ExternalDocumentLaunchActivity::class.java.name)
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_URI, uri.toString())
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_ACTION, ExternalDocumentLaunchActivity.REVOKE_FROM_PACKAGE)
                .putExtra(ExternalDocumentLaunchActivity.EXTRA_TARGET_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun canOpen(context: Context, uri: Uri): Boolean =
        runCatching { context.contentResolver.openFileDescriptor(uri, "r")?.close() != null }.getOrDefault(false)
}
