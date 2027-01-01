package com.kerneldroid.karchiver.data.lowspace

import com.kerneldroid.karchiver.data.bestEffort
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Adapt the native push decoder to the existing forward-only TAR reader.
 * One worker owns the pinned compressed descriptor while this view is open;
 * only a fixed-size pipe and one skip buffer retain decoded data.
 */
internal class MoltTarInput private constructor(
    override val length: Long,
    private val input: PipedInputStream,
    private val producer: Thread,
    private val stopped: AtomicBoolean,
    private val outcome: AtomicReference<Result<MoltFrame>?>,
    private val isCancelled: () -> Boolean,
    val permitsVolumeLabel: Boolean
) : RandomAccessSource {
    private var position = 0L
    private val skip = ByteArray(CHUNK)

    private fun checkCancelled() {
        if (isCancelled()) throw LowSpaceException(LowSpaceFailure.CANCELLED, "Compressed TAR paused")
    }

    private fun read(buffer: ByteArray, offset: Int, count: Int): Int {
        checkCancelled()
        val n = input.read(buffer, offset, count)
        checkCancelled()
        if (n < 0) outcome.get()?.exceptionOrNull()?.let { throw it }
        if (n > 0) {
            if (n > length - position) throw LowSpaceException(
                LowSpaceFailure.VERIFY_FAILED, "Unexpected decoded TAR length"
            )
            position += n
        }
        return n
    }

    override fun readFully(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int) {
        if (offset < position || count < 0 || offset > length - count) throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid TAR read range")
        while (position < offset) {
            val n = read(skip, 0, minOf(skip.size.toLong(), offset - position).toInt())
            if (n <= 0) throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Incomplete TAR payload")
        }
        var done = 0
        while (done < count) {
            val n = read(buffer, dstOffset + done, count - done)
            if (n <= 0) throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Incomplete TAR metadata or payload")
            done += n
        }
    }

    /** The first zero header has already been read by the shared parser. */
    fun verifyTail(start: Long, maxPadding: Long): Long {
        if (position != start + 512L) throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Invalid TAR terminator position")
        while (true) {
            val n = read(skip, 0, skip.size)
            if (n < 0) break
            if (position - start > maxPadding) {
                throw LowSpaceException(LowSpaceFailure.UNSUPPORTED_METHOD, "Excessive TAR end padding")
            }
            if ((0 until n).any { skip[it] != 0.toByte() }) {
                throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Non-padding data follows the TAR terminator")
            }
        }
        if (position - start < 1024L || position % 512L != 0L) {
            throw LowSpaceException(LowSpaceFailure.BAD_FORMAT, "Incomplete TAR terminator")
        }
        return position
    }

    private fun joinProducer() {
        var interrupted = false
        while (producer.isAlive) {
            try {
                producer.join()
            } catch (_: InterruptedException) {
                // Closing the pipe wakes the writer. Do not return while it owns the
                // compressed descriptor, even if the caller is interrupted.
                interrupted = true
                stopped.set(true)
                bestEffort { input.close() }
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    /** Drain any unused member payload/padding and wait for native frame checksums. */
    fun finish(): MoltFrame {
        while (read(skip, 0, skip.size) >= 0) { /* discard already indexed bytes */ }
        joinProducer()
        checkCancelled()
        val proof = checkNotNull(outcome.get()).getOrThrow()
        if (position != proof.length) {
            proof.close()
            throw LowSpaceException(LowSpaceFailure.VERIFY_FAILED, "Incomplete decoded TAR")
        }
        return proof
    }

    override fun close() {
        stopped.set(true)
        try {
            input.close()
        } finally {
            joinProducer()
            skip.fill(0)
            // Proof objects are count-only; close is idempotent.
            outcome.get()?.getOrNull()?.close()
        }
    }

    companion object {
        private const val CHUNK = 64 * 1024

        fun open(
            kind: LowSpaceFormatKind,
            source: RandomAccessSource,
            limits: LowSpaceLimits,
            decodedLimit: Long,
            isCancelled: () -> Boolean
        ): MoltTarInput {
            val input = PipedInputStream(4 * CHUNK)
            val output = PipedOutputStream(input)
            val stopped = AtomicBoolean(false)
            val outcome = AtomicReference<Result<MoltFrame>?>(null)
            val worker = Thread({
                try {
                    outcome.set(runCatching {
                        MoltFrame.decode(
                            kind, source, limits,
                            isCancelled = { stopped.get() || isCancelled() },
                            consume = { bytes, off, count ->
                                output.write(bytes, off, count)
                                output.flush()
                            }
                        )
                    })
                } finally {
                    output.close()
                }
            }, "Molt-TAR-decoder")
            try {
                worker.start()
            } catch (e: Throwable) {
                output.close()
                input.close()
                throw e
            }
            return MoltTarInput(decodedLimit, input, worker, stopped, outcome, isCancelled,
                permitsVolumeLabel = kind == LowSpaceFormatKind.TAR_GZ)
        }
    }
}
