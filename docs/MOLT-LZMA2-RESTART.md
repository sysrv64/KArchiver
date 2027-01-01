# Molt: LZMA2 solid recovery groups

For a single ordinary solid 7z folder, Molt can retire a group of whole files
when its decoded end also ends an LZMA2 chunk. The next chunk **need not
reset the dictionary**. Files can share a chunk; a file can span many chunks.
Boundaries are obtained from the LZMA2 control/length fields and checked by
the native decoder. Plain streams also have a small verified tail fallback
(below). If neither profile qualifies, the ordinary whole folder remains atomic.

* **Independent reset:** decode a group from a proved full dictionary reset.
* **Continuous dictionary:** replay already retained compressed bytes from a
  selected earlier reset (or the stream start) and discard the already
  decoded prefix. No guessed initial dictionary, new external model, or
  decoder-specific state file is needed.
* **A single supported length-preserving filter:** replay from the original
  stream start so the filter sees the original history and instruction
  addresses. Actual stock Delta and x86 BCJ fixtures are tested. The
  truncated decode must reproduce the SHA-256 of **every** file through
  that boundary: a filter that flushes differently at the cut is not
  admitted. This is not a BCJ2 multi-stream implementation.

An ordinary full decode first verifies all original lengths and CRCs.
Individual packed intervals are hashed on the very input reads producing
those outputs. If declared, the original PackInfo CRC is checked including
the real end marker. As in earlier cuts, the rewritten standard index
omits this optional packed-stream CRC rather than applying it to different
bytes. Every retained file keeps its original CRC.
Each candidate truncated decode appends a **virtual** end marker to the
unchanged compressed prefix. Each extraction replay rechecks the exact
input interval digests again. The retained archive is still one normal
solid folder with its original filter graph, one real end marker and a
rebuilt index; no private state is needed to extract the remainder.

The source must be unsplit, unencrypted and have one LZMA2 coder with at
most one supported output filter. Limits: 256 MiB packed archive, 1 GiB
decoded folder, 32 MiB dictionary, 4,096 nonempty file entries, 65,536
chunk-header probes and 64 groups. A projection pass limits the sum of
its truncated-decode lengths to 2 GiB and candidate cut images to 4 GiB;
additional full verification and resumed passes are separate. Too many
candidates are coalesced; exceeding a hard limit falls back to the
existing whole-folder path. None of these bounds guarantees a runtime
or that a filesystem will immediately return space. Live destination
capacity is still checked.

The existing Molt journal protects the new marker and index, overwritten
bytes and unchanged packed history. Before truncation a still-reversible
cut must re-prove the removed file set and published bytes on recovery.
After truncation, the old bytes cannot be undone. Finish or roll back a
pending job with the same or a compatible newer build before downgrading:
older builds need not understand a pending cut at a new group boundary.

Format references: [7z format](https://github.com/ip7z/7zip/blob/26.06/DOC/7zFormat.txt)
and [LZMA2 controls](https://github.com/tukaani-project/xz/blob/v5.8.2/src/liblzma/lzma/lzma2_decoder.c).
Reproduce the stock 7-Zip 26.06 controls with
[make-lzma2-restart.py](../app/src/test/resources/molt/make-lzma2-restart.py)
and [make-lzma2-groups.py](../app/src/test/resources/molt/make-lzma2-groups.py).
No third-party extractor source is used in Molt's recovery implementation.

If the plain (unfiltered) stream has **no exact internal file/chunk
intersection**, a secondary profile can seal a file end after a chunk
starts. The original 4 KiB carry profile retains precedence; only if it has
no candidate does Molt consider carries of up to 32 KiB. Larger carries
consume more space, so the final image must still satisfy the existing
shrinkage and compression-ratio checks. This extended profile does not
change an existing exact or 4 KiB cut geometry. Those exact decoded bytes
are read during ordinary verification and written as a standard
uncompressed LZMA2 chunk, followed
by EOS and the index. The entire reconstructed prefix is decoded and its
file hashes compared before use. Carry and framing bytes are subtracted
from the forecast. On reversible recovery the complete replacement bytes
must match the regenerated carry, EOS and index, not just their metadata.
No more than 64 such tails are retained (at most 2 MiB plus framing in
memory); no large chunk is staged to disk. The retained archive remains
standard LZMA2, not a persisted decoder snapshot. The limit is a conservative
subset of the format's maximum uncompressed-chunk length.

BCJ2 has **four** ordered packed inputs (MAIN, CALL, JUMP and a range-coded
control stream), not one length-preserving postfilter. A MAIN dictionary
reset does not establish the corresponding positions or the control
decoder state in the other inputs. Keeping every old side stream while
truncating MAIN would also change their physical offsets. This path
never projects such a folder. The regression control verifies its two
solid members through the existing four-input decoder and confirms that
insufficient room leaves the source unchanged.
