package com.kerneldroid.karchiver.data.lowspace

/**
 * Bound the cumulative password work before any member can be published.
 *
 * Each encrypted visible record has an independent key derivation; native
 * solid replay can rederive earlier keys even when the requested member is
 * plaintext. Count the actual dictionary dependency chain, including visible
 * encrypted directory verifiers encountered in it. Four complete decode
 * passes allow preflight, staging, matching pre-existing outputs and
 * interrupted-cut recovery. This is an admission budget, not a time estimate.
 */
internal class MoltRarPasswordWork(
    private val archiveSolid: Boolean,
    private val maxWork: Long,
    private val label: String
) {
    private var chainActive = false
    private var chainWork = 0L
    private var spent = 0L

    private fun exceeded(): Nothing = throw LowSpaceException(
        LowSpaceFailure.UNSUPPORTED_ENCRYPTION,
        "$label password derivation and solid replay exceed the bounded work budget"
    )

    private fun extend(units: Long) {
        if (units > maxWork - chainWork) exceeded()
        chainWork += units
    }

    fun member(directory: Boolean, solidMember: Boolean, units: Long) {
        require(units >= 0L)
        val cost = when {
            !archiveSolid -> units
            directory -> {
                // A directory has no dictionary bytes. It does not reset
                // the current chain; a RAR5 password-verifier header can
                // nevertheless cost another KDF during subsequent replay.
                if (chainActive) extend(units)
                units
            }
            !solidMember -> {
                chainActive = true
                chainWork = units
                units
            }
            else -> {
                // The layout replay validator also rejects a missing reset.
                if (!chainActive) exceeded()
                extend(units)
                chainWork
            }
        }
        // Check subtraction/division before multiplication, even for a
        // malformed or synthetic caller with an extreme unit count.
        if (cost > (maxWork - spent) / PASSES) exceeded()
        spent += PASSES * cost
    }

    companion object {
        private const val PASSES = 4L
        // Match the hidden RAR5 payload-round budget; visible framing has
        // no additional encrypted-header derivation. Legacy RAR3/4 uses a
        // fixed 2^18 SHA1 derivation per salted member (8,192 such calls).
        internal const val RAR5_ROUNDS = 1L shl 29
        internal const val RAR4_CALLS = 8192L
        fun rar5(solid: Boolean) = MoltRarPasswordWork(solid, RAR5_ROUNDS, "RAR5")
        fun rar4(solid: Boolean) = MoltRarPasswordWork(solid, RAR4_CALLS, "RAR4")
        fun rar5Rounds(power: Int): Long {
            require(power in 0..20)
            return (1L shl power) + 32L
        }
    }
}
