# Molt: plain LZMA2 solid restart profile

Molt can project a single unencrypted, unfiltered LZMA2 solid 7z folder
when all nonempty regular members begin at verified full dictionary reset
chunks. The profile admits only one simple LZMA2 coder, no outer packed CRC,
no split source and no hidden names; limits are 64 MiB packed archive,
256 MiB decoded output, 64 members, a 32 MiB dictionary and 65,536 chunks.
Every member must begin at an actual dictionary reset; a range-coder reset
alone does not suffice. A continuous dictionary, misaligned or unproved
boundaries, or unsupported metadata retains existing whole-folder behavior.

Molt checks original member lengths and CRCs through the native decoder
before selecting the restart profile. For each independent decode it
supplies a virtual LZMA2 end marker without reading or accounting for an
extra physical byte. The exact compressed bytes consumed are committed
with SHA-256; the original stream's real terminal marker is authenticated
separately. Retained files are still represented by one solid folder.
Each cut writes exactly one new terminal marker and a replacement index,
with a corrected start header offset and CRC. Intermediate virtual markers
are not inserted into retained payloads. Reject a projection if any
retained prefix cannot shrink enough to cover the physical bytes retired.

The existing Molt recovery journal protects the new marker and index,
the previous trailer window and unchanged packed history. A pending
reversible cut must re-prove the original removed member set and
published bytes. After truncation, the original bytes cannot be recovered
by undo. Keep a backup and all recovery evidence until completion; don't
use downgrade as recovery.

These rules describe logical archive size, not guaranteed free space
returned by a particular filesystem. Actual extraction still checks the
destination's available capacity at runtime. No arbitrary restart inside
one member, shared-state LZMA2 snapshot, encrypted solid folder reclaim,
or filtered LZMA2 partial cut is claimed.

Format references: [7z format description](https://github.com/ip7z/7zip/blob/26.06/DOC/7zFormat.txt)
and [LZMA2 control/length semantics](https://github.com/tukaani-project/xz/blob/v5.8.2/src/liblzma/lzma/lzma2_decoder.c).
Fixture generation uses stock 7-Zip 26.06; see
[`make-lzma2-restart.py`](../app/src/test/resources/molt/make-lzma2-restart.py)
and [synthetic fixture documentation](../app/src/test/resources/molt/README.md).
No Hatch/HatchZip code is used.
