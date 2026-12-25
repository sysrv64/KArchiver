# Raw LZMA1 interoperability fixtures
The deterministic synthetic payload is reconstructed by `LowSpaceSevenZTest.streamsRawLzma1WithExactTerminalStateAndChainedFilters`. Both fixtures have an ordinary compression ratio below the default safety limit, despite testing output larger than 8 MiB.
- `lzma1-plain-noeos.bin`: LZMA encoder from lzma-rust2 0.26.1, preset 0, dictionary 4096, properties byte 0x5d, `LzmaWriter::new_no_header(..., false)` (no end marker).
- `lzma1-chained-eos.bin`: independent XZ Utils 5.8.1, `xz --format=raw --x86=start=8192 --delta=dist=5 --lzma1=dict=4KiB -c` (with end marker). The payload uses CALL instructions to a common destination, including operands that straddle decoder chunk boundaries.

- bcj2-large.7z: produced by zesven 3.2.0, Writer::create(...).options(WriteOptions::new().level(1).unwrap().bcj2()), adding the deterministic synthetic executable from streamsRealBcj2BranchExtentsAndRetainsTheirIndexAcrossCuts and a small second file. The large output is over 9 MiB and both CALL and JUMP operands occur throughout the stream.
