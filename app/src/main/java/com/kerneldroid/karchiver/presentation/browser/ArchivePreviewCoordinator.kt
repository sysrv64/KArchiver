package com.kerneldroid.karchiver.presentation.browser

import com.kerneldroid.karchiver.data.bestEffort
import androidx.annotation.StringRes
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.archive.isArchiveCancellationMessage
import com.kerneldroid.karchiver.data.archive.ArchivePassword
import com.kerneldroid.karchiver.data.archive.withChars
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.RustBridge
import com.kerneldroid.karchiver.data.isolation.IsolatedInspectionException
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

internal class ArchivePreviewCoordinator(
    private val scope: CoroutineScope,
    private val repo: FileSystemRepository
) {
    private val _preview = MutableStateFlow(ArchivePreviewUiState())
    val preview: StateFlow<ArchivePreviewUiState> = _preview

    private val _verify = MutableStateFlow(VerifyUiState())
    val verify: StateFlow<VerifyUiState> = _verify

    private val _verifyActive = MutableStateFlow(false)
    val verifyActive: StateFlow<Boolean> = _verifyActive

    private var previewToken = 0
    private var previewJob: Job? = null
    private var previewPassword: ArchivePassword? = null
    private var verifyToken = 0
    private var verifyJob: Job? = null
    @Volatile private var verifyTaskId: Long = 0L

    fun openPreview(
        file: File,
        password: String,
        elevated: ElevatedFS?,
        elevationMode: String
    ) {
        val token = ++previewToken
        // Retrying a password belongs to the same visible preview. Closing
        // and reopening even the identical path creates a different owner.
        val sessionId = _preview.value.takeIf { it.file == file }?.sessionId ?: token
        previewJob?.cancel()
        previewPassword?.close()
        val secret = ArchivePassword.fromInput(password)
        previewPassword = secret
        _preview.value = ArchivePreviewUiState(file = file, isLoading = true, sessionId = sessionId)
        previewJob = scope.launch {
            val result = try {
                secret.withChars { chars ->
                    repo.previewArchive(file, elevated = elevated, elevationMode = elevationMode, passwordChars = chars)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            } catch (failure: LinkageError) {
                Result.failure(failure)
            } catch (failure: OutOfMemoryError) {
                Result.failure(failure)
            }
            if (token != previewToken) return@launch
            result.fold(
                onSuccess = { listing ->
                    val notice = RustBridge.consumeArchiveEditNotice(0L)
                    _preview.value = ArchivePreviewUiState(
                        file = file,
                        listing = listing,
                        passwordUsed = secret,
                        securityNotice = notice,
                        sessionId = sessionId
                    )
                },
                onFailure = { e ->
                    secret?.close()
                    previewPassword = null
                    _preview.value = ArchivePreviewUiState(file = file, error = previewArchiveError(e), sessionId = sessionId)
                }
            )
        }.also { job ->
            job.invokeOnCompletion { failure -> if (failure != null) secret?.close() }
        }
    }

    fun closePreview() {
        previewToken++
        previewJob?.cancel()
        previewJob = null
        previewPassword?.close()
        previewPassword = null
        _preview.value = ArchivePreviewUiState()
    }

    fun verifyArchive(
        file: File,
        password: String,
        elevated: ElevatedFS?,
        elevationMode: String
    ) {
        val prevTaskId = verifyTaskId
        if (prevTaskId != 0L) {
            bestEffort { RustBridge.cancelTask(prevTaskId) }
        }
        verifyJob?.cancel()
        val token = ++verifyToken
        val taskId = 0x4000_0000L + token
        verifyTaskId = taskId
        val secret = ArchivePassword.fromInput(password)
        _verify.value = VerifyUiState(file = file, isLoading = true, attempt = token)
        verifyJob = scope.launch {
            _verifyActive.value = true
            try {
                val result = secret.withChars { chars ->
                    repo.testArchive(
                        file,
                        elevated = elevated,
                        elevationMode = elevationMode,
                        taskId = taskId,
                        passwordChars = chars
                    )
                }
                result.fold(
                    onSuccess = { report ->
                        if (token == verifyToken) {
                            _verify.value = VerifyUiState(file = file, report = report, attempt = token)
                        }
                    },
                    onFailure = { e ->
                        if (token == verifyToken) {
                            _verify.value = VerifyUiState(file = file, error = verifyMessage(e), attempt = token)
                        }
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (token == verifyToken) {
                    _verifyActive.value = false
                    verifyTaskId = 0L
                }
            }
        }.also { job -> job.invokeOnCompletion { secret?.close() } }
    }

    fun closeVerify() {
        verifyToken++
        val tid = verifyTaskId
        verifyTaskId = 0L
        if (tid != 0L) {
            bestEffort { RustBridge.cancelTask(tid) }
        }
        verifyJob?.cancel()
        verifyJob = null
        _verify.value = VerifyUiState()
        _verifyActive.value = false
    }

    fun cancelActiveVerify() {
        val tid = verifyTaskId
        if (tid != 0L) {
            bestEffort { RustBridge.cancelTask(tid) }
        }
        verifyJob?.cancel()
        if (_verify.value.isLoading) {
            verifyToken++
            verifyTaskId = 0L
            _verify.value = VerifyUiState()
            _verifyActive.value = false
        }
    }

    @StringRes
    private fun verifyMessage(e: Throwable): Int {
        if (e is IsolatedInspectionException) return isolatedPreviewError(e.status)
        val msg = e.message ?: ""
        return when {
            msg.contains("0x3F", ignoreCase = true) ||
                msg.contains("disabled key derivation", ignoreCase = true) -> R.string.archive_kdf_disabled_rejected
            msg.contains("wrong password", ignoreCase = true) -> R.string.browser_wrong_password
            msg.contains("password required", ignoreCase = true) -> R.string.browser_password_required
            e is CancellationException || isArchiveCancellationMessage(msg) -> R.string.browser_cancelled
            else -> R.string.browser_verification_failed
        }
    }
}
