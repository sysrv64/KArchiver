use std::fs;
use std::path::Path;

use karchiver_rs::backend::{self, CompressionOptions};
use karchiver_rs::error::ArchiveError;
use karchiver_rs::format::{self, Format};
use karchiver_rs::io_util::{IO_BUF_CAP, Limits};
use tempfile::tempdir;

/// Deterministic incompressible payload spanning multiple 256 KiB `fast_copy` buffers
/// with an unaligned tail to exercise partial final reads.
fn deterministic_incompressible(len: usize) -> Vec<u8> {
    let mut state: u64 = 0x9E37_79B9_7F4A_7C15;
    let mut out = vec![0u8; len];
    for b in &mut out {
        state ^= state >> 12;
        state ^= state << 25;
        state ^= state >> 27;
        let mixed = state.wrapping_mul(0x2545_F491_4F6C_DD1D);
        *b = (mixed >> 56) as u8;
    }
    out
}

/// Deterministic compressible payload with unique line indices so any chunk
/// duplication, drop, or reordering across 256 KiB boundaries is caught.
fn deterministic_compressible(min_len: usize) -> Vec<u8> {
    let mut out = Vec::with_capacity(min_len + 128);
    let mut idx: u32 = 0;
    while out.len() < min_len {
        let line = format!(
            "record={idx:06} status=OK padding=AAAAAAAAAAAAAAAAAAAAAAAAAAAA\n"
        );
        out.extend_from_slice(line.as_bytes());
        idx += 1;
    }
    out
}

// ---------------------------------------------------------------------------
// 1. Unicode / Cyrillic / CJK / spaces / special-character filenames roundtrip
// ---------------------------------------------------------------------------

#[test]
fn unicode_and_special_filenames_roundtrip_across_formats() {
    let cases: &[(&str, &[u8])] = &[
        ("документы/отчёт 2026.txt", "Привет, архиватор!".as_bytes()),
        (
            "資料/日本語ファイル (最終版).txt",
            "圧縮と展開のテストデータ".as_bytes(),
        ),
        (
            "dir with spaces/file [v1.2] + #tag & (copy) @2026!.bin",
            &[0x00, 0xFF, 0x10, 0x20, 0x7F, 0x80, 0xFE],
        ),
        (
            "café/naïve_résumé_🚀.txt",
            "crème brûlée — naïve".as_bytes(),
        ),
    ];

    for (format, archive_name) in [
        (Format::Zip, "unicode.zip"),
        (Format::SevenZ, "unicode.7z"),
        (Format::TarZst, "unicode.tar.zst"),
        (Format::Rar, "unicode.rar"),
    ] {
        let dir = tempdir().unwrap();
        let src = dir.path().join("src");
        for (rel, content) in cases {
            let full = src.join(rel);
            fs::create_dir_all(full.parent().unwrap()).unwrap();
            fs::write(&full, content).unwrap();
        }

        let archive = dir.path().join(archive_name);
        backend::compress(
            std::slice::from_ref(&src),
            &archive,
            format,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap_or_else(|e| panic!("{archive_name}: compress failed: {e}"));

        let listed = backend::list(&archive, format)
            .unwrap_or_else(|e| panic!("{archive_name}: list failed: {e}"));
        for (rel, _) in cases {
            let expected = format!("src/{rel}");
            assert!(
                listed.iter().any(|entry| entry == &expected),
                "{archive_name}: expected entry {expected:?} in listing {listed:?}"
            );
        }

        let out = dir.path().join("out");
        backend::extract(&archive, &out, format, &Limits::default())
            .unwrap_or_else(|e| panic!("{archive_name}: extract failed: {e}"));

        for (rel, expected_content) in cases {
            let extracted_path = out.join("src").join(rel);
            assert!(
                extracted_path.is_file(),
                "{archive_name}: missing extracted file {}",
                extracted_path.display()
            );
            let actual = fs::read(&extracted_path)
                .unwrap_or_else(|e| panic!("{archive_name}: read {rel} failed: {e}"));
            assert_eq!(
                actual.as_slice(),
                *expected_content,
                "{archive_name}: content mismatch for {rel}"
            );
        }
    }
}

// ---------------------------------------------------------------------------
// 2. Multi-buffer streaming integrity (> 600 KiB across multiple 256 KiB chunks)
// ---------------------------------------------------------------------------

#[test]
fn multi_buffer_streaming_integrity_across_formats() {
    // Each payload exceeds 2.5x IO_BUF_CAP (256 KiB) with an unaligned tail.
    let target_len = IO_BUF_CAP * 2 + 128 * 1024 + 137; // 640 KiB + 137 B
    assert!(target_len > 600 * 1024);

    let incompressible = deterministic_incompressible(target_len);
    let compressible = deterministic_compressible(target_len);

    let fast_opts = CompressionOptions {
        level: Some(1),
        ..Default::default()
    };

    for (format, archive_name) in [
        (Format::Zip, "stream.zip"),
        (Format::TarGz, "stream.tar.gz"),
        (Format::TarZst, "stream.tar.zst"),
        (Format::SevenZ, "stream.7z"),
        (Format::Rar, "stream.rar"),
    ] {
        let dir = tempdir().unwrap();
        let src = dir.path().join("payload");
        fs::create_dir_all(&src).unwrap();
        fs::write(src.join("incompressible.bin"), &incompressible).unwrap();
        fs::write(src.join("compressible.txt"), &compressible).unwrap();

        let archive = dir.path().join(archive_name);
        backend::compress(
            std::slice::from_ref(&src),
            &archive,
            format,
            &Limits::default(),
            &fast_opts,
        )
        .unwrap_or_else(|e| panic!("{archive_name}: compress failed: {e}"));

        let out = dir.path().join("out");
        backend::extract(&archive, &out, format, &Limits::default())
            .unwrap_or_else(|e| panic!("{archive_name}: extract failed: {e}"));

        let got_incomp = fs::read(out.join("payload/incompressible.bin")).unwrap();
        assert_eq!(
            got_incomp.len(),
            incompressible.len(),
            "{archive_name}: incompressible length mismatch"
        );
        assert_eq!(
            got_incomp, incompressible,
            "{archive_name}: incompressible byte-for-byte mismatch"
        );

        let got_comp = fs::read(out.join("payload/compressible.txt")).unwrap();
        assert_eq!(
            got_comp.len(),
            compressible.len(),
            "{archive_name}: compressible length mismatch"
        );
        assert_eq!(
            got_comp, compressible,
            "{archive_name}: compressible byte-for-byte mismatch"
        );
    }
}

// ---------------------------------------------------------------------------
// 3. Empty files + deeply nested empty directories preservation
// ---------------------------------------------------------------------------

#[test]
fn empty_files_and_deeply_nested_empty_dirs_preserved() {
    let empty_dirs = [
        "empty_leaf",
        "deep/a/b/c/d/e/empty_nested",
        "sibling_empty",
    ];
    let empty_files = ["zero_root.txt", "deep/a/b/zero_mid.bin"];

    for (format, archive_name) in [
        (Format::Zip, "empties.zip"),
        (Format::Tar, "empties.tar"),
        (Format::SevenZ, "empties.7z"),
    ] {
        let dir = tempdir().unwrap();
        let src = dir.path().join("tree");
        for d in empty_dirs {
            fs::create_dir_all(src.join(d)).unwrap();
        }
        for f in empty_files {
            let p = src.join(f);
            fs::create_dir_all(p.parent().unwrap()).unwrap();
            fs::write(&p, b"").unwrap();
        }

        let archive = dir.path().join(archive_name);
        backend::compress(
            std::slice::from_ref(&src),
            &archive,
            format,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap_or_else(|e| panic!("{archive_name}: compress failed: {e}"));

        let listing = backend::list_detailed(&archive, format)
            .unwrap_or_else(|e| panic!("{archive_name}: list_detailed failed: {e}"));
        for f in empty_files {
            let expected = format!("tree/{f}");
            let entry = listing
                .entries
                .iter()
                .find(|e| e.name == expected)
                .unwrap_or_else(|| {
                    panic!("{archive_name}: missing empty file {expected:?} in listing")
                });
            assert!(!entry.is_dir, "{archive_name}: {expected} flagged as dir");
            assert_eq!(entry.size, 0, "{archive_name}: {expected} non-zero size");
        }
        assert!(
            listing.entries.iter().any(|e| e.is_dir),
            "{archive_name}: expected directory entries in detailed listing"
        );

        let out = dir.path().join("out");
        backend::extract(&archive, &out, format, &Limits::default())
            .unwrap_or_else(|e| panic!("{archive_name}: extract failed: {e}"));

        for f in empty_files {
            let extracted = out.join("tree").join(f);
            assert!(
                extracted.is_file(),
                "{archive_name}: missing empty file {}",
                extracted.display()
            );
            assert_eq!(
                fs::read(&extracted).unwrap().len(),
                0,
                "{archive_name}: empty file {f} became non-empty"
            );
        }

        for d in empty_dirs {
            let extracted = out.join("tree").join(d);
            assert!(
                extracted.is_dir(),
                "{archive_name}: missing empty directory {}",
                extracted.display()
            );
            assert_eq!(
                fs::read_dir(&extracted).unwrap().count(),
                0,
                "{archive_name}: directory {d} should remain empty"
            );
        }
    }
}

// ---------------------------------------------------------------------------
// 4. Corrupted / truncated / garbage archive inputs return typed Err cleanly
// ---------------------------------------------------------------------------

fn assert_typed_corruption_err(err: ArchiveError, ctx: &str) {
    assert!(
        matches!(
            err,
            ArchiveError::Io(_) | ArchiveError::Invalid(_) | ArchiveError::Backend(_)
        ),
        "{ctx}: expected typed Io/Invalid/Backend error, got {err:?}"
    );
}

fn build_sample_archive(dir: &Path, format: Format, name: &str) -> std::path::PathBuf {
    let src = dir.join(format!("src_{name}"));
    fs::create_dir_all(&src).unwrap();
    fs::write(src.join("alpha.bin"), deterministic_incompressible(32 * 1024)).unwrap();
    fs::write(src.join("beta.txt"), deterministic_compressible(16 * 1024)).unwrap();
    let dest = dir.join(name);
    backend::compress(
        std::slice::from_ref(&src),
        &dest,
        format,
        &Limits::default(),
        &CompressionOptions {
            level: Some(1),
            ..Default::default()
        },
    )
    .unwrap();
    dest
}

#[test]
fn corrupted_truncated_and_garbage_archives_return_typed_errors() {
    let garbage: Vec<u8> = (0u8..192)
        .map(|i| i.wrapping_mul(37).wrapping_add(13))
        .collect();

    for (format, name) in [
        (Format::Zip, "sample.zip"),
        (Format::SevenZ, "sample.7z"),
        (Format::TarGz, "sample.tar.gz"),
        (Format::TarZst, "sample.tar.zst"),
        (Format::Rar, "sample.rar"),
    ] {
        let dir = tempdir().unwrap();

        // (a) Random garbage bytes
        let garbage_path = dir.path().join(format!("garbage_{name}"));
        fs::write(&garbage_path, &garbage).unwrap();

        let list_err = backend::list(&garbage_path, format)
            .expect_err(&format!("{name}: garbage list should fail"));
        assert_typed_corruption_err(list_err, &format!("{name} garbage list"));

        let detailed_err = backend::list_detailed(&garbage_path, format)
            .expect_err(&format!("{name}: garbage list_detailed should fail"));
        assert_typed_corruption_err(detailed_err, &format!("{name} garbage list_detailed"));

        if !format.is_tar() {
            let err = backend::extract(
                &garbage_path,
                &dir.path().join("out_garbage"),
                format,
                &Limits::default(),
            )
            .expect_err(&format!("{name}: garbage extract should fail"));
            assert_typed_corruption_err(err, &format!("{name} garbage extract"));
        } else {
            let report = backend::test_archive(&garbage_path, format, &Limits::default()).unwrap();
            assert!(!report.ok(), "{name}: garbage test_archive should report failure");
        }

        // (b) 0-byte empty file (must not panic; container formats reject with typed Err)
        let empty_path = dir.path().join(format!("empty_{name}"));
        fs::write(&empty_path, b"").unwrap();
        if !format.is_tar() {
            let err = backend::extract(
                &empty_path,
                &dir.path().join("out_empty"),
                format,
                &Limits::default(),
            )
            .expect_err(&format!("{name}: empty extract should fail"));
            assert_typed_corruption_err(err, &format!("{name} empty extract"));
        } else {
            // Empty compressed tar streams either fail cleanly or yield 0 entries without panicking.
            if let Ok(entries) = backend::list(&empty_path, format) {
                assert!(entries.is_empty(), "{name}: 0-byte file cannot contain entries");
            }
        }

        // (c) Truncated valid archive (cut at half length)
        let valid = build_sample_archive(dir.path(), format, name);
        let raw = fs::read(&valid).unwrap();
        let cut_path = dir.path().join(format!("truncated_{name}"));
        fs::write(&cut_path, &raw[..raw.len() / 2]).unwrap();

        let trunc_list_err = backend::list(&cut_path, format)
            .expect_err(&format!("{name}: truncated list should fail"));
        assert_typed_corruption_err(trunc_list_err, &format!("{name} truncated list"));

        if !format.is_tar() {
            let err = backend::extract(
                &cut_path,
                &dir.path().join("out_trunc"),
                format,
                &Limits::default(),
            )
            .expect_err(&format!("{name}: truncated extract should fail"));
            assert_typed_corruption_err(err, &format!("{name} truncated extract"));
        } else {
            let report = backend::test_archive(&cut_path, format, &Limits::default()).unwrap();
            assert!(!report.ok(), "{name}: truncated test_archive should report failure");
        }

        // (d) Structural / stream byte corruption
        // ZIP intentionally skips individual corrupt entries while continuing healthy ones,
        // so corrupt its central-directory/EOCD tail; for stream/solid containers corrupt mid-stream.
        let mut flipped = raw;
        let (start, end) = if format == Format::Zip {
            let tail_start = flipped.len().saturating_sub(24);
            let tail_end = flipped.len().saturating_sub(4);
            (tail_start, tail_end)
        } else if format.is_tar() {
            // Corrupt immediately after the outer magic bytes to break stream framing/headers
            // (raw zstd blocks for incompressible data do not fail on payload bitflips without checksums).
            (8.min(flipped.len()), 24.min(flipped.len()))
        } else {
            let mid = flipped.len() / 2;
            (mid, mid.saturating_add(16).min(flipped.len()))
        };
        for b in &mut flipped[start..end] {
            *b ^= 0xFF;
        }
        let corrupt_path = dir.path().join(format!("corrupt_{name}"));
        fs::write(&corrupt_path, &flipped).unwrap();

        if !format.is_tar() {
            let err = backend::extract(
                &corrupt_path,
                &dir.path().join("out_corrupt"),
                format,
                &Limits::default(),
            )
            .expect_err(&format!("{name}: corrupted archive extract should fail"));
            assert_typed_corruption_err(err, &format!("{name} corrupted extract"));
        } else {
            let err = backend::list(&corrupt_path, format)
                .expect_err(&format!("{name}: corrupted stream list should fail"));
            assert_typed_corruption_err(err, &format!("{name} corrupted list"));
        }
    }
}

// ---------------------------------------------------------------------------
// 5. Magic-byte detection when file extension is intentionally wrong / missing
// ---------------------------------------------------------------------------

#[test]
fn magic_byte_detection_overrides_wrong_or_missing_extensions() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("src");
    fs::create_dir_all(&src).unwrap();
    let expected = b"magic-byte detection payload 12345";
    fs::write(src.join("check.txt"), expected).unwrap();

    // Container formats: magic must win over unknown, missing, and wrong archive extensions.
    for (format, real_name, aliases) in [
        (
            Format::Zip,
            "real.zip",
            &["renamed.bin", "no_extension_zip", "disguised.tar"][..],
        ),
        (
            Format::SevenZ,
            "real.7z",
            &["renamed.dat", "no_extension_7z", "disguised.zip"][..],
        ),
        (
            Format::Rar,
            "real.rar",
            &["renamed.tmp", "no_extension_rar", "disguised.tar.xz"][..],
        ),
        (
            Format::Tar,
            "real.tar",
            &["tar_renamed.dat", "no_extension_tar"][..],
        ),
    ] {
        let archive = dir.path().join(real_name);
        backend::compress(
            std::slice::from_ref(&src),
            &archive,
            format,
            &Limits::default(),
            &CompressionOptions {
                level: Some(1),
                ..Default::default()
            },
        )
        .unwrap();

        for (i, alias) in aliases.iter().enumerate() {
            let disguised = dir.path().join(alias);
            fs::copy(&archive, &disguised).unwrap();

            let detected = format::detect(&disguised)
                .unwrap_or_else(|e| panic!("{alias}: detect failed: {e}"));
            assert_eq!(
                detected, format,
                "{alias}: expected {format:?}, detected {detected:?}"
            );

            // End-to-end verify extraction succeeds using the detected format.
            let out = dir.path().join(format!("out_{real_name}_{i}"));
            backend::extract(&disguised, &out, detected, &Limits::default())
                .unwrap_or_else(|e| panic!("{alias}: extract with detected {detected:?} failed: {e}"));
            assert_eq!(
                fs::read(out.join("src/check.txt")).unwrap(),
                expected,
                "{alias}: extracted payload mismatch"
            );
        }
    }

    // Outer stream compressors renamed to unknown/missing extensions detect outer codec magic.
    for (source_format, real_name, alias, expected_magic_format) in [
        (Format::TarGz, "real.tar.gz", "gz_stream.bin", Format::Gzip),
        (Format::TarZst, "real.tar.zst", "zst_stream_noext", Format::Zstd),
    ] {
        let archive = dir.path().join(real_name);
        backend::compress(
            std::slice::from_ref(&src),
            &archive,
            source_format,
            &Limits::default(),
            &CompressionOptions {
                level: Some(1),
                ..Default::default()
            },
        )
        .unwrap();
        let disguised = dir.path().join(alias);
        fs::copy(&archive, &disguised).unwrap();
        assert_eq!(format::detect(&disguised).unwrap(), expected_magic_format);
    }

    // Unrecognised bytes with unknown or missing extension return Unsupported.
    let unknown = dir.path().join("mystery.bin");
    fs::write(&unknown, b"plain text not an archive").unwrap();
    assert!(matches!(
        format::detect(&unknown),
        Err(ArchiveError::Unsupported(_))
    ));
}
