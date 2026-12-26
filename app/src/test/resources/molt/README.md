# Raw LZMA1 interoperability fixtures
The deterministic synthetic payload is reconstructed by `LowSpaceSevenZTest.streamsRawLzma1WithExactTerminalStateAndChainedFilters`. Both fixtures have an ordinary compression ratio below the default safety limit, despite testing output larger than 8 MiB.
- `lzma1-plain-noeos.bin`: LZMA encoder from lzma-rust2 0.26.1, preset 0, dictionary 4096, properties byte 0x5d, `LzmaWriter::new_no_header(..., false)` (no end marker).
- `lzma1-chained-eos.bin`: independent XZ Utils 5.8.1, `xz --format=raw --x86=start=8192 --delta=dist=5 --lzma1=dict=4KiB -c` (with end marker). The payload uses CALL instructions to a common destination, including operands that straddle decoder chunk boundaries.

- bcj2-large.7z: produced by zesven 3.2.0, Writer::create(...).options(WriteOptions::new().level(1).unwrap().bcj2()), adding the deterministic synthetic executable from streamsRealBcj2BranchExtentsAndRetainsTheirIndexAcrossCuts and a small second file. The large output is over 9 MiB and both CALL and JUMP operands occur throughout the stream.

- `bcj2-visible-aes.7z`: independently written by the official 7-Zip 25.01 CLI
  with four AES-protected BCJ2 input streams and visible names. The public test
  password is `Molt-BCJ2-test`. `make-bcj2-visible-aes.py` recreates the same
  payload/codec graph (IVs are random). 7-Zip's own extractor produced 8,389,315
  bytes, SHA-256 `8da486362fc6302ecaee7de33f03385f3ffcbea3f6ff61b840786350add6b6dc`.

- `bounded-index.7z`: 40 tiny stored paths and an LZMA-compressed index from
  official 7-Zip 25.01, reproducible with `make-bounded-index.py`.

- `payload-pack-crc.7z`: three independent LZMA2 folders with raw packed CRCs
  defined on the first and third. `make-payload-pack-crc.py` inserts the
  standard PackInfo checksum field into a real 7-Zip archive and verifies it
  using 7-Zip. The compressed payloads are unmodified.

### `pax-01-sparse.tar.gz`

GNU tar generated this synthetic fixture with `--format=pax --sparse
--sparse-version=0.1 --mtime='UTC 2020-01-01' --owner=0 --group=0
--pax-option=exthdr.name=%d/PaxHeaders/%f,delete=atime,delete=ctime`.
The four members are, in order:

1. `payload.dat` (3 MiB + 37): 16 KiB of A at offset 4096 and 16 KiB
   of B at offset 1 MiB + 123; the rest is sparse.
2. `hole.bin` (512 KiB): entirely sparse.
3. `nested/long-` + 170 copies of x + `.dat` (512 KiB): 8192 bytes of Z
   at offset 4096; the rest is sparse. GNU tar uses its fallback
   `GNUSparseFile.<pid>` PAX path alongside the real sparse name here.
4. `after.txt`: the literal bytes `after sparse member`.

Gzip wrapper created with `gzip -9n`. GNU tar's extracted bytes were
compared to the original files before including the fixture. PID digits
in generated metadata can differ on regeneration.

### `pax-10-truncated-alias.tar.gz`

GNU tar generated this fixture with the same reproducibility options as
above, except `--sparse-version=1.0` and archiving `.`. The directory
components are `метео-` followed by 26 copies of 層, then `прибор-`
followed by 48 copies of λ. It contains a 512 KiB file named `замер-`
followed by 50 copies of ж and `.bin`, with a single 8 KiB extent of Z
at offset 4096. The second file, `пустое-место.bin`, is an entirely
sparse 512 KiB file.

GNU tar puts the first 100 UTF-8 bytes of the directory path in the
member's ustar name field and PAX `path` record; the complete path is in
`GNU.sparse.name`. GNU tar restores both original paths and data. The
fixture was verified by extracting with GNU tar and comparing both files.
