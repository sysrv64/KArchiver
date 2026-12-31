# Molt native boundary

The shipped Android application uses the existing Molt write-ahead log,
transaction ordering, decode verification, per-format support and recovery.
Changing the transaction owner requires parity for the supported formats,
cancellation, crash recovery, SAF/direct storage, and output durability.
This change does not attempt that migration.

- The experimental Rust transaction (rust/src/lowspace.rs) remains
  available to the existing host tests and fuzz targets, but is not compiled
  for an Android target. The unused experimental inspection, extraction,
  restore and hole-punch directory test JNI calls have been removed.
- The active operations (atomic no-clobber rename, identity-checked timestamp
  and pinned-descriptor hole punch) have a small native module. The shared
  archive readers use the existing optimized CRC32 dependency. Hole punching
  rejects an overflow or a complete block interval beyond current EOF.
- XZ index and footer handling runs in bounded, pure Rust. It accepts at
  most 256 records and an 8 KiB index, requires canonical VLI/CRC/flags and
  accepts only the pre-existing checked XZ profiles. It neither opens a file
  nor approves a cut. The Kotlin caller still performs the existing verified
  decode and exact retained-prefix proof.
- Partial-frame allocation evidence is read-only native code using the same
  device/inode/length/allocated-block/SEEK_HOLE policy on Android and Linux.
  Ambiguous or unavailable evidence cannot fund source retirement. The
  JVM does not spawn system utilities for these probes.

References: upstream HatchZip Android and core at 191a866 were reviewed for
the distinction between descriptor handling, transaction ownership and native
archive logic. No upstream code was copied. KArchiver's established
transaction and journal are intentionally preserved.

Test native metadata and the retained host experimental engine with
cargo test --locked from rust/. The JVM tests
MoltNativeMetadataTest and MoltXzProjectionTest exercise the host JNI
library; the latter also requires the stock XZ tool. They do not replace
the Android device release gate.
