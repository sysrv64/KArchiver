package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.isolation.ArchiveInspectionStatus
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import com.kerneldroid.karchiver.presentation.components.PasswordErrorKind
import com.kerneldroid.karchiver.presentation.components.classifyPasswordError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IsolatedPreviewPresentationTest {
    @Test
    fun allInspectionOutcomesHaveDistinctLocalizedMessages() {
        val messages = mapOf(
            ArchiveInspectionStatus.INVALID to R.string.browser_isolation_invalid,
            ArchiveInspectionStatus.PASSWORD_REQUIRED to R.string.browser_password_required,
            ArchiveInspectionStatus.WRONG_PASSWORD to R.string.browser_wrong_password,
            ArchiveInspectionStatus.LIMIT to R.string.browser_isolation_limit,
            ArchiveInspectionStatus.UNSUPPORTED to R.string.browser_isolation_unsupported,
            ArchiveInspectionStatus.FAILED to R.string.browser_isolation_failed,
            ArchiveInspectionStatus.CANCELLED to R.string.browser_cancelled,
            ArchiveInspectionStatus.BUSY to R.string.browser_isolation_busy,
            ArchiveInspectionStatus.TIMEOUT to R.string.browser_isolation_timeout,
            ArchiveInspectionStatus.UNAVAILABLE to R.string.browser_isolation_unavailable,
            ArchiveInspectionStatus.INTERRUPTED to R.string.browser_isolation_interrupted,
        )
        assertEquals(ArchiveInspectionStatus.entries.toSet(), messages.keys)
        assertEquals(messages.size, messages.values.toSet().size)
        messages.forEach { (status, expected) ->
            val error = IsolatedInspectionException(status)
            assertEquals(expected, previewArchiveError(error))
            assertFalse(isArchiveAccessDenied(error))
        }
        assertTrue(isArchiveAccessDenied(SecurityException("Storage access denied")))
    }

    @Test
    fun onlyCredentialOutcomesPromptForPassword() {
        ArchiveInspectionStatus.entries.forEach { status ->
            val expected = when (status) {
                ArchiveInspectionStatus.PASSWORD_REQUIRED -> PasswordErrorKind.REQUIRED
                ArchiveInspectionStatus.WRONG_PASSWORD -> PasswordErrorKind.WRONG
                else -> PasswordErrorKind.NONE
            }
            assertEquals(expected, classifyPasswordError(IsolatedInspectionException(status)))
        }
    }

    @Test
    fun retryIsAnExplicitActionOnlyForTransientInspectionOutcomes() {
        val retryable = setOf(
            ArchiveInspectionStatus.BUSY, ArchiveInspectionStatus.TIMEOUT,
            ArchiveInspectionStatus.UNAVAILABLE, ArchiveInspectionStatus.INTERRUPTED,
            ArchiveInspectionStatus.FAILED,
        )
        ArchiveInspectionStatus.entries.forEach { status ->
            assertEquals(status in retryable, canRetryIsolatedPreview(isolatedPreviewError(status)))
        }
        assertFalse(canRetryIsolatedPreview(null))
        assertFalse(canRetryIsolatedPreview(R.string.archive_access_unavailable))
    }
}
