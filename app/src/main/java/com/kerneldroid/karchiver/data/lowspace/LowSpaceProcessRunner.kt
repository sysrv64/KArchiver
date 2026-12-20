package com.kerneldroid.karchiver.data.lowspace

import android.content.Context
import com.kerneldroid.karchiver.data.archive.ArchiveService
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
        context: Context? = null,
        run: suspend (progress: (LowSpaceProgress) -> Unit, shouldPause: () -> Boolean) -> LowSpaceProcessOutcome,
    ): LowSpaceProcess {
        val id = TaskManager.createCooperativeExtract(title, destination)
        val progress = MutableStateFlow(initial)
        val outcome = CompletableDeferred<LowSpaceProcessOutcome>()
        val appContext = context?.applicationContext
        scope.launch {
            var status = TaskStatus.FAILED
            var message: String? = genericError
            var result = LowSpaceProcessOutcome(LowSpaceRunResult.Failed(LowSpaceFailure.IO_ERROR))
            var cancelled: CancellationException? = null
            try {
                TaskManager.markRunning(id)
                if (appContext != null) {
                    runCatching { ArchiveService.attachCooperativeTask(appContext, id) }
                }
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
            } catch (_: Exception) {
                // Do not publish a raw local path or password-related exception in Processes.
            } finally {
                try {
                    cleanup()
                } finally {
                    TaskManager.markFinished(id, status, message)
                    if (cancelled != null) outcome.cancel(cancelled) else outcome.complete(result)
                }
            }
        }
        return LowSpaceProcess(id, progress, outcome)
    }
}
