# Progressive extraction inside one .tar.xz stream

Molt can retire a suffix of complete TAR entries within a single checked XZ
stream. This does not require the producer to concatenate separate XZ streams
or reset the LZMA2 dictionary at each file or proposed cut.

* **At an XZ block boundary:** keep previous complete blocks, then write a small
  independent LZMA2 block for the remaining TAR bytes and its two EOF records.
* **Inside an XZ block:** keep complete original LZMA2 chunks with their full
  history and finish that block with EOS, padding and the recomputed original
  check type (CRC32, CRC64 or SHA-256). The block header must not declare packed
  or unpacked lengths that would change. Plain LZMA2, standard Delta and BCJ
  chains are considered; a filter whose end flush changes even one retained
  byte cannot pass. There is no saved decoder state or unbounded replay file.
* In both cases rebuild the Index and Stream Footer from the actual retained
  layout. The native decoder verifies the projected XZ; SHA-256 of the whole
  decoded result must equal exactly the original TAR prefix plus the two zero
  records. Only the already-verified suffix entries are published. A confirmed
  intermediate archive is an ordinary .tar.xz, not a private decoder image.

The source must be one stream (up to 4 KiB trailing stream padding), at most
256 MiB packed / 1 GiB decoded, 256 blocks and 65,536 scanned chunk headers.
There must be 2–2048 TAR entries; optional projection work is separately
bounded and at most 16 candidate cuts are verified per open. A boundary
may carry at most 60 KiB of original TAR bytes to the next complete entry;
only strictly shrinking projections qualify. If this proof is unavailable,
the existing checked-frame or whole-output path remains. Standalone .xz
is distinct: that profile still requires concatenated independently checked
streams for partial-output staging.

The write-ahead journal binds the retained compressed bytes, overwritten window,
suffix, projected marker and published output hashes. Old-size recovery derives
the exact cut again from a reconstructed original; after truncation the verified
checkpoint and surviving archive are required. Finish the job before downgrading:
an older Molt does not recognize an active new XZ cut. This is recovery from a
process interruption, not repair of originally damaged compressed data.

Format references:
[XZ file format 1.2.1](https://tukaani.org/xz/xz-file-format-1.2.1.txt),
[LZMA2 control and chunk sizes](https://github.com/tukaani-project/xz/blob/v5.8.2/src/liblzma/lzma/lzma2_decoder.c).
