# Molt: checked single-frame Zstandard TAR

A verified file removal can fall *between* physical Zstandard blocks. Molt
retains the complete original compressed prefix up to the last usable block,
writes at most one raw block containing the remaining original TAR bytes up
to the next full member, and ends with a block encoding the two TAR EOF
records. The remaining file is standard Zstandard, not a private decoder
snapshot: its original history still lives in those retained blocks.

When present, the frame content checksum (low 32 bits of XXH64) is recomputed
over the exact retained TAR plus its terminator. A declared content size is
rewritten in the original field width; the explicit window descriptor (when present)
and checksum flags do not change. In a single-segment frame the effective window
follows the smaller FCS; the complete rewritten frame must still decode. A journaled cut binds this precise start-header transition and
trailer to the archive and already-published outputs. No source byte is
retired merely on the strength of a block header or the 32-bit checksum.
Each proposed frame is decoded and compared by SHA-256 to a replay of the
original TAR prefix, including headers and padding.

Limits: one verified data frame, no dictionary or GNU volume label; at most
1 GiB packed and decoded, 65,536 blocks, 128 KiB raw carry, supported native
window (up to 32 MiB). At most 32 candidate boundaries are surveyed per plan,
reduced with work size. Projected frames must shrink, comply with existing
ratio limits, and pass exact native decoding. This is not arbitrary damaged
stream repair. If there is no acceptable candidate, the already supported
whole-frame path remains. A newer binary can resume historical supported
checked/unchecked journals. Finish a newly active header-rewriting cut before
downgrading: an older binary does not understand it.

On a Linux host with the project's JNI library, GNU tar and stock zstd installed,
run `MoltZstdSizedRestartTest` for a real compressor/foreign-decoder round
trip. Set `MOLT_TEST_LARGE_ZSTD=1` to use a 526 MiB three-file checked input
instead of the ordinary six-megabyte fixture. The large test is host-only:
allow at least 3 GiB of scratch space; it generates its input locally.
