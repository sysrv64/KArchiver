# Molt: verified cuts inside compressed TAR streams

Molt removes already published suffix members while preserving a standard
compressed archive containing the remaining prefix. No decoder-internal
snapshot is persisted. The retained compressed history stays in the archive;
a bounded format-specific end marker and, where needed, carry bytes, CRC,
index or size field make the shorter archive independently readable. Molt
still checks the original full source, logical member SHA-256s, exact decoded
prefix including TAR headers/padding, two EOF records and physical source size
before authorizing a shrinking cut.

## GZIP (DEFLATE)

The historical byte-aligned Z_SYNC_FLUSH profile is unchanged. In addition,
a bounded grammar walk over RFC 1951 stored, fixed and dynamic Huffman blocks
identifies natural block boundaries at any bit alignment. The walk counts
decoded extents and validates basic syntax, but **does not authorize a cut**.
Each candidate is independently inflated from the original stream start with a
synthetic final stored block. The original low bits of its boundary byte are
retained; a valid final block, CRC32 and ISIZE are generated. The canonical
gzip header remains unchanged, including supported RFC 1952 optional fields
(up to 128 KiB). The independent full native pass verifies the exact target
TAR prefix and EOF, including up to 32 KiB of exact preceding TAR record
carry when needed.

Natural blocks: source ≤512 MiB, decoded TAR ≤1 GiB, at most 32,768 block
headers, 32 Mi Huffman symbol operations, and 8 Mi aggregate decoder-table
slots allocated during the optional grammar walk. At most 16 additional
candidate proofs, bounded by 1 GiB per packed/decoded proof budget and scaled
by entry count against a 64 GiB repeated-work ceiling. The historical flush
profile retains its original smaller caps (128 MiB packed, 256 MiB work,
16 candidates and 4 KiB carry); old reproducible cuts are kept.

## BZIP2

For one verified BZIP2 data stream, the block magic and combined CRC nominate
internal bit positions; **the marker scan itself is never a proof**. Every
accepted projection independently decodes the original retained blocks, a
new bounded terminal block holding the exact TAR carry and EOF, and a newly
computed combined CRC. All eight bit alignments are covered. Original
compression-level limits constrain the carried bytes (77,952–717,952 bytes,
depending on BZIP2 level). The carry is re-encoded by the existing native
BZIP2 dependency; it is never accepted on the basis of CRC alone.

The optional BZIP2 probe limits packed input to 128 MiB and 4,096 block
candidates; its work admission requires three times (packed + decoded) to
fit within 512 MiB, so the practical combined bound is about 170.7 MiB.
At most 128 potential cuts and 4 MiB total transient carry buffer bytes
are admitted; selected candidate count also follows the work budget.

## XZ and Zstandard

See [XZ projections](MOLT-XZ-PROJECTIONS.md) and
[checked Zstandard frames](MOLT-ZSTD-BLOCKS.md).

## Transaction and compatibility

The private write-ahead journal binds the source, replaced physical window,
retained history and exact durable outputs. Larger projected trailer windows
are charged as temporary old/new journal allocations and checked against live
space. For a checked Zstandard content-size transition the WAL also binds the
old and replacement frame header separately. A torn old-size source can be
reconstructed for proof, rolled back where permitted, or replayed; after the
physical truncate, retired bytes cannot be recovered from the shorter source.

A newly active projection may be rejected by an older Molt build. Finish or
roll back the pending job with the same or a compatible newer build before
downgrading. A committed standard remainder can be read by standard decoders.
Unsupported formats, missing useful boundaries, unmatched prefix proofs,
arbitrary continuously coded single-file outputs, oversized profiles and
unchecked original damage are not turned into speculative partial cuts.
Use the existing independent-frame or atomic whole-output path instead.

Reference specifications: [RFC 1951](https://www.rfc-editor.org/rfc/rfc1951),
[RFC 1952](https://www.rfc-editor.org/rfc/rfc1952),
[XZ file format](https://tukaani.org/xz/xz-file-format-1.2.1.txt),
[RFC 8878](https://www.rfc-editor.org/rfc/rfc8878).
No Hatch/HatchZip implementation is used in these projections.
