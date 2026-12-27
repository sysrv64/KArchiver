package com.kerneldroid.karchiver.data.search

import com.kerneldroid.karchiver.data.FileSystemRepository
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class SearchRoundGateTest {
    @Test fun elapsedRoundPausesAndResumeStartsFreshRound() = runBlocking {
        var now = 0L
        val gate = SearchRoundGate({ now }, roundNanos = 10)
        gate.checkpoint()
        now = 10
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { gate.checkpoint() }
        assertEquals(DeepSearchPhase.PAUSED, gate.phase.value)
        assertFalse(waiting.isCompleted)
        now = 100
        gate.resume()
        waiting.await()
        now = 109
        gate.checkpoint()
        now = 110
        val next = async(start = CoroutineStart.UNDISPATCHED) { gate.checkpoint() }
        assertEquals(DeepSearchPhase.PAUSED, gate.phase.value)
        next.cancelAndJoin()
        assertTrue(next.isCancelled)
    }

    @Test fun pausedTraversalRetainsSnapshotAndResumesWithoutRestartOrDuplicates() = runBlocking {
        val root = Files.createTempDirectory("sift-rounds").toFile()
        try {
            repeat(40) { File(root, "file-$it.txt").writeText("needle") }
            File(root, ".hidden.txt").writeText("needle")
            val gate = SearchRoundGate(roundNanos = Long.MAX_VALUE)
            val firstHit = CompletableDeferred<Unit>()
            val observed = java.util.concurrent.atomic.AtomicReference<DeepSearchResult>()
            val task = async {
                DeepSearch(FileSystemRepository()).runInteractive(
                    root, parseSearchQuery("content:needle"), SearchOptions(hideHidden = true), null, gate
                ) { snapshot ->
                    observed.set(snapshot)
                    if (snapshot.items.isNotEmpty() && !firstHit.isCompleted) {
                        gate.pause()
                        firstHit.complete(Unit)
                    }
                }
            }
            withTimeout(5_000) { firstHit.await(); gate.phase.first { it == DeepSearchPhase.PAUSED } }
            assertFalse(task.isCompleted)
            assertTrue(observed.get().items.isNotEmpty())
            gate.resume()
            val result = withTimeout(5_000) { task.await() }
            assertEquals(40, result.scanned)
            assertEquals(40, result.items.size)
            assertEquals(40, result.items.map { it.file }.toSet().size)
            assertFalse(result.capped)
        } finally { root.deleteRecursively() }
    }

    @Test fun cancelWhilePausedDoesNotNeedResume() = runBlocking {
        val root = Files.createTempDirectory("sift-cancel").toFile()
        try {
            File(root, "match.txt").writeText("needle")
            val gate = SearchRoundGate().apply { pause() }
            val task = async { DeepSearch(FileSystemRepository()).runInteractive(
                root, parseSearchQuery("content:needle"), SearchOptions(), null, gate
            ) {} }
            yield()
            withTimeout(5_000) { task.cancelAndJoin() }
            assertTrue(task.isCancelled)
        } finally { root.deleteRecursively() }
    }
}
