package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.archive.CooperativeArchiveBusyException
import com.kerneldroid.karchiver.data.archive.CooperativeForeground
import com.kerneldroid.karchiver.data.archive.TaskManager
import com.kerneldroid.karchiver.data.archive.TaskStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal data class LowSpaceProcessOutcome(
    val result: LowSpaceRunResult,
    val sourceIdentity: String? = null
)

internal data class LowSpaceProcess(
    val id: Long,
    val progress: StateFlow<LowSpaceProgress>,
    val outcome: Deferred<LowSpaceProcessOutcome>,
)

internal object LowSpaceProcessRunner {
    // Independent of the browser composition so opening Processes does not cancel extraction.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(
        title: String,
        destination: String,
        initial: LowSpaceProgress,
        genericError: String,
        cleanup: () -> Unit,
        attachForeground: suspend (Long) -> Unit,
        run: suspend (progress: (LowSpaceProgress) -> Unit, shouldPause: () -> Boolean) -> LowSpaceProcessOutcome,
    ): LowSpaceProcess {
        val id = TaskManager.createCooperativeExtract(title, destination)
        val progress = MutableStateFlow(initial)
        val outcome = CompletableDeferred<LowSpaceProcessOutcome>()
        scope.launch {
            var status = TaskStatus.FAILED
            var message: String? = genericError
            var result = LowSpaceProcessOutcome(LowSpaceRunResult.Failed(LowSpaceFailure.IO_ERROR))
            var cancelled: CancellationException? = null
            try {
                attachForeground(id)
                TaskManager.markRunning(id)
                val completed = run(
                    { step ->
                        progress.value = step
                        if (step.bytesTotal > 0L) {
                            TaskManager.updateProgress(
                                id, step.bytesDone.coerceIn(0L, step.bytesTotal), step.bytesTotal
                            )
                        }
                    },
                    { TaskManager.isCancelled(id) },
                )
                status = when (completed.result) {
                    is LowSpaceRunResult.Completed -> TaskStatus.DONE
                    is LowSpaceRunResult.Paused -> TaskStatus.PAUSED
                    is LowSpaceRunResult.Failed -> TaskStatus.FAILED
                }
                message = if (status == TaskStatus.FAILED) genericError else null
                result = completed
            } catch (e: CancellationException) {
                status = TaskStatus.CANCELLED
                message = null
                cancelled = e
            } catch (_: CooperativeArchiveBusyException) {
                result = LowSpaceProcessOutcome(LowSpaceRunResult.Failed(LowSpaceFailure.ARCHIVE_SERVICE_BUSY))
            } catch (_: Exception) {
                // Do not publish a raw local path or password-related exception in Processes.
            } finally {
                try {
                    cleanup()
                } finally {
                    CooperativeForeground.release(id)
                    TaskManager.markFinished(id, status, message)
                    if (cancelled != null) outcome.cancel(cancelled) else outcome.complete(result)
                }
            }
        }
        return LowSpaceProcess(id, progress, outcome)
    }
}
