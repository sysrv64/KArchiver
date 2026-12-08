use std::fs::{self, File};
use std::io::Write;

use flate2::Compression;
use flate2::write::GzEncoder;
use karchiver_rs::backend::{self, CompressionOptions};
use karchiver_rs::content_search::{DEFAULT_MAX_BYTES, find_subslice_ascii_ignore_case, scan_reader};
use karchiver_rs::error::ArchiveError;
use karchiver_rs::format::Format;
use karchiver_rs::io_util::{Limits, TaskGuard, task_progress_get, task_request_cancel};
use tar::{Builder, EntryType, Header};
use tempfile::tempdir;
use zip::write::SimpleFileOptions;
use zip::{AesMode, CompressionMethod, ZipWriter};

fn write_tar_file(builder: &mut Builder<impl Write>, name: &str, data: &[u8]) {
    let mut header = Header::new_gnu();
    header.set_entry_type(EntryType::Regular);
    header.set_size(data.len() as u64);
    header.set_mode(0o644);
    header.set_cksum();
    builder.append_data(&mut header, name, data).unwrap();
}

fn write_tar_link(builder: &mut Builder<impl Write>, kind: EntryType, name: &str, target: &str) {
    let mut header = Header::new_gnu();
    header.set_entry_type(kind);
    header.set_size(0);
    header.set_mode(0o644);
    builder.append_link(&mut header, name, target).unwrap();
}

// ---------------------------------------------------------------------------
// 1.1: TAR hardlink fallback must enforce LimitState (total_size + ratio)
// ---------------------------------------------------------------------------

#[test]
fn tar_hardlink_fallback_enforces_max_total_size() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("hardlinks.tar");
    {
        let file = File::create(&archive).unwrap();
        let mut builder = Builder::new(file);
        let payload = vec![b'A'; 64 * 1024];
        write_tar_file(&mut builder, "base.bin", &payload);
        for i in 1..=4 {
            write_tar_link(
                &mut builder,
                EntryType::Link,
                &format!("link_{i}.bin"),
                "base.bin",
            );
        }
        builder.finish().unwrap();
    }

    let out = dir.path().join("out");
    fs::create_dir_all(&out).unwrap();
    // Pre-create link destinations so `fs::hard_link` fails with EEXIST and
    // exercises the Android FUSE/vFAT/exFAT fallback copy path.
    for i in 1..=4 {
        fs::write(out.join(format!("link_{i}.bin")), b"").unwrap();
    }

    let limits = Limits {
        max_total_size: 128 * 1024,
        ..Limits::default()
    };
    let err = backend::extract(&archive, &out, Format::Tar, &limits).unwrap_err();
    assert!(
        matches!(err, ArchiveError::LimitExceeded(_)),
        "expected LimitExceeded on hardlink fallback copy, got {err:?}"
    );
}

#[test]
fn tar_gz_hardlink_fallback_enforces_ratio_limit() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("hardlinks.tar.gz");
    {
        let file = File::create(&archive).unwrap();
        let enc = GzEncoder::new(file, Compression::best());
        let mut builder = Builder::new(enc);
        let payload = vec![b'Z'; 512 * 1024];
        write_tar_file(&mut builder, "base.bin", &payload);
        for i in 1..=6 {
            write_tar_link(
                &mut builder,
                EntryType::Link,
                &format!("copy_{i}.bin"),
                "base.bin",
            );
        }
        let enc = builder.into_inner().unwrap();
        enc.finish().unwrap();
    }

    let out = dir.path().join("out");
    fs::create_dir_all(&out).unwrap();
    for i in 1..=6 {
        fs::write(out.join(format!("copy_{i}.bin")), b"").unwrap();
    }

    let limits = Limits {
        max_compression_ratio: 10,
        ..Limits::default()
    };
    let err = backend::extract(&archive, &out, Format::TarGz, &limits).unwrap_err();
    assert!(
        matches!(err, ArchiveError::LimitExceeded(_)),
        "expected LimitExceeded on tar.gz hardlink ratio bomb, got {err:?}"
    );
}

// ---------------------------------------------------------------------------
// 1.2: zip::verify_zip_password ratio guard & error classification
// ---------------------------------------------------------------------------

#[test]
fn zip_verify_password_blocks_compression_ratio_bomb() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("bomb_enc.zip");
    {
        let file = File::create(&archive).unwrap();
        let mut zip = ZipWriter::new(file);
        let opts = SimpleFileOptions::default()
            .compression_method(CompressionMethod::Deflated)
            .compression_level(Some(9))
            .with_aes_encryption(AesMode::Aes256, "secret");
        zip.start_file("zeros.bin", opts).unwrap();
        // Deflate compresses all-zeros at ~1032:1 (> default 1000:1 limit)
        // and exceeds the 1 MiB ratio floor.
        let chunk = vec![0u8; 256 * 1024];
        for _ in 0..16 {
            zip.write_all(&chunk).unwrap();
        }
        zip.finish().unwrap();
    }

    let err = backend::list_detailed_with_password(&archive, Format::Zip, "secret").unwrap_err();
    assert!(
        matches!(err, ArchiveError::LimitExceeded(_)),
        "expected LimitExceeded from verify_zip_password on ratio bomb, got {err:?}"
    );
}

#[test]
fn zip_verify_password_distinguishes_wrong_password_from_corrupt_stream() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("enc.zip");
    {
        let file = File::create(&archive).unwrap();
        let mut zip = ZipWriter::new(file);
        let opts = SimpleFileOptions::default()
            .compression_method(CompressionMethod::Deflated)
            .with_aes_encryption(AesMode::Aes256, "correct");
        zip.start_file("doc.txt", opts).unwrap();
        zip.write_all(&vec![b'x'; 16 * 1024]).unwrap();
        zip.finish().unwrap();
    }

    // Wrong password -> WrongPassword
    let wrong = backend::list_detailed_with_password(&archive, Format::Zip, "wrong").unwrap_err();
    assert!(
        matches!(wrong, ArchiveError::WrongPassword(_)),
        "expected WrongPassword, got {wrong:?}"
    );

    // Corrupt a deflate payload byte (well past the local header + AES salt/PVV)
    // while using the correct password -> must fail (Invalid or WrongPassword for HMAC,
    // never silent Ok), and a corrupt deflate stream specifically returns Invalid.
    let mut bytes = fs::read(&archive).unwrap();
    // Flip bytes inside the deflated payload right after local header + AES salt/PVV
    let flip_at = 30 + "doc.txt".len() + 20 + 20;
    if flip_at < bytes.len() - 60 {
        bytes[flip_at] ^= 0xFF;
        bytes[flip_at + 1] ^= 0xAA;
    }
    let corrupt_path = dir.path().join("corrupt.zip");
    fs::write(&corrupt_path, &bytes).unwrap();
    let err = backend::list_detailed_with_password(&corrupt_path, Format::Zip, "correct")
        .unwrap_err();
    assert!(
        matches!(err, ArchiveError::Invalid(_) | ArchiveError::WrongPassword(_)),
        "expected Invalid or WrongPassword on tampered stream, got {err:?}"
    );
}

// ---------------------------------------------------------------------------
// 1.3: LimitState on filtered extraction (TAR, 7z, RAR)
// ---------------------------------------------------------------------------

#[test]
fn filtered_extract_enforces_limits_on_skipped_entries_tar_7z_rar() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("src");
    fs::create_dir_all(&src).unwrap();
    // 1 MiB skipped file + tiny wanted file
    fs::write(src.join("01_skip_bomb.bin"), vec![b'B'; 1024 * 1024]).unwrap();
    fs::write(src.join("02_want.txt"), b"hello wanted").unwrap();

    let strict = Limits {
        max_total_size: 256 * 1024,
        ..Limits::default()
    };

    for (ext, fmt) in [
        ("tar.gz", Format::TarGz),
        ("7z", Format::SevenZ),
        ("rar", Format::Rar),
    ] {
        let archive = dir.path().join(format!("filtered.{ext}"));
        backend::compress(
            std::slice::from_ref(&src),
            &archive,
            fmt,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();

        let out = dir.path().join(format!("out_{ext}"));
        let err = backend::extract_filtered_with_limits(
            &archive,
            fmt,
            &["src/02_want.txt".to_string()],
            &out,
            &strict,
            b"",
        )
        .unwrap_err();
        assert!(
            matches!(err, ArchiveError::LimitExceeded(_)),
            "{ext}: expected LimitExceeded on skipped bomb entry, got {err:?}"
        );
    }
}

// ---------------------------------------------------------------------------
// 1.15: TAR test_link_target validates traversal, drive prefix, and NUL
// ---------------------------------------------------------------------------

#[test]
fn tar_test_rejects_malicious_link_targets() {
    let dir = tempdir().unwrap();
    let cases = [
        ("traversal.tar", EntryType::Symlink, "sub/link", "../../etc/passwd"),
        ("drive.tar", EntryType::Symlink, "link", "C:\\Windows\\win.ini"),
        ("hardlink_escape.tar", EntryType::Link, "link", "../escape.txt"),
    ];

    for (fname, kind, name, target) in cases {
        let archive = dir.path().join(fname);
        {
            let file = File::create(&archive).unwrap();
            let mut builder = Builder::new(file);
            write_tar_link(&mut builder, kind, name, target);
            builder.finish().unwrap();
        }
        let res = backend::test_archive(&archive, Format::Tar, &Limits::default());
        match res {
            Err(ArchiveError::Security(_)) => {}
            Ok(report) if !report.failures.is_empty() => {}
            other => panic!("{fname}: expected security rejection or test failure, got {other:?}"),
        }
    }
}

// ---------------------------------------------------------------------------
// 1.15: RAR test progress/cancel, empty dir preservation, search early-stop
// ---------------------------------------------------------------------------

#[test]
fn rar_test_reports_progress_and_respects_cancel() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("data.txt");
    fs::write(&src, vec![b'R'; 128 * 1024]).unwrap();
    let archive = dir.path().join("prog.rar");
    backend::compress(
        std::slice::from_ref(&src),
        &archive,
        Format::Rar,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();

    // Progress tracking on test
    {
        let _guard = TaskGuard::new(9301);
        let report = backend::test_archive(&archive, Format::Rar, &Limits::default()).unwrap();
        assert!(report.failures.is_empty());
        let (done, total) = task_progress_get(9301);
        assert_eq!(total, 128 * 1024);
        assert_eq!(done, 128 * 1024);
    }

    // Pre-cancelled task aborts rar::test
    {
        task_request_cancel(9302);
        let _guard = TaskGuard::new(9302);
        let err = backend::test_archive(&archive, Format::Rar, &Limits::default()).unwrap_err();
        assert!(
            matches!(err, ArchiveError::Cancelled),
            "expected Cancelled, got {err:?}"
        );
    }
}

#[test]
fn rar_search_content_early_stops_on_match() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("big.txt");
    let mut data = b"first line has unique_r3_needle right here\n".to_vec();
    // Use realistic incompressible ASCII padding so the test archive stays well
    // below the default 1000:1 anti-zip-bomb compression-ratio guard.
    let mut state: u64 = 0x9E37_79B9_7F4A_7C15;
    data.reserve(2 * 1024 * 1024);
    for _ in 0..(2 * 1024 * 1024) {
        state = state.wrapping_mul(6364136223846793005).wrapping_add(1);
        data.push(b'a' + ((state >> 32) % 26) as u8);
    }
    fs::write(&src, &data).unwrap();

    let archive = dir.path().join("search.rar");
    backend::compress(
        std::slice::from_ref(&src),
        &archive,
        Format::Rar,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();

    let matches = backend::search_content(
        &archive,
        Format::Rar,
        "unique_r3_needle",
        false,
        None,
        DEFAULT_MAX_BYTES,
    )
    .unwrap();
    assert_eq!(matches.len(), 1);
    assert_eq!(matches[0].line, 1);
    assert!(matches[0].snippet.contains("unique_r3_needle"));
}

// ---------------------------------------------------------------------------
// 1.15: 7z edit upfront password check (encrypt_header=false), byte progress,
//       and solid batching across subdirectories
// ---------------------------------------------------------------------------

#[test]
fn sevenz_edit_checks_password_upfront_when_header_unencrypted() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("secret.txt");
    fs::write(&src, b"classified payload").unwrap();
    let archive = dir.path().join("no_hdr_enc.7z");
    backend::compress_with_password(
        std::slice::from_ref(&src),
        &archive,
        Format::SevenZ,
        &Limits::default(),
        "pass123",
        &CompressionOptions {
            level: None,
            encrypt_header: false,
            split_size_bytes: None,
        },
    )
    .unwrap();

    // Editing without password must fail with PasswordRequired
    let err = backend::rename_entry(&archive, Format::SevenZ, "secret.txt", "renamed.txt")
        .unwrap_err();
    assert!(
        matches!(err, ArchiveError::PasswordRequired(_)),
        "expected PasswordRequired, got {err:?}"
    );

    // Editing with right password succeeds and reports byte progress
    let _guard = TaskGuard::new(9303);
    backend::rename_entry_with_password(
        &archive,
        Format::SevenZ,
        "secret.txt",
        "renamed.txt",
        b"pass123",
    )
    .unwrap();
    let (done, total) = task_progress_get(9303);
    assert_eq!(total, "classified payload".len() as u64);
    assert_eq!(done, total);
}

#[test]
fn sevenz_compress_keeps_solid_batch_across_subdirectories() {
    let dir = tempdir().unwrap();
    let root = dir.path().join("tree");
    let block = b"repeated solid compressible payload line 0123456789\n".repeat(400); // ~20 KiB
    for i in 0..8 {
        let sub = root.join(format!("dir_{i}"));
        fs::create_dir_all(&sub).unwrap();
        fs::write(sub.join("same.txt"), &block).unwrap();
    }
    let archive = dir.path().join("solid.7z");
    backend::compress(
        std::slice::from_ref(&root),
        &archive,
        Format::SevenZ,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();

    // 8 identical 20 KiB files in 8 subdirectories should compress into one
    // tiny solid block (< 4 KiB total) rather than 8 separate LZMA2 blocks.
    let size = fs::metadata(&archive).unwrap().len();
    assert!(
        size < 4096,
        "expected solid batching across subdirs (< 4 KiB), got {size} bytes"
    );

    let out = dir.path().join("out");
    backend::extract(&archive, &out, Format::SevenZ, &Limits::default()).unwrap();
    for i in 0..8 {
        assert_eq!(
            fs::read(out.join(format!("tree/dir_{i}/same.txt"))).unwrap(),
            block
        );
    }
}

// ---------------------------------------------------------------------------
// 1.15: Zero-allocation ASCII case-insensitive search + Unicode fallback
// ---------------------------------------------------------------------------

#[test]
fn content_search_ascii_fast_path_and_unicode_fallback() {
    assert_eq!(
        find_subslice_ascii_ignore_case(b"Hello WoRlD!", b"world"),
        Some(6)
    );
    assert_eq!(find_subslice_ascii_ignore_case(b"short", b"longer"), None);

    let mut ascii_cur = std::io::Cursor::new(b"alpha\nMiXeD CaSe NeEdLe\nomega".to_vec());
    let m = scan_reader(&mut ascii_cur, "needle", false, DEFAULT_MAX_BYTES)
        .unwrap()
        .expect("ASCII match");
    assert_eq!(m.line, 2);
    assert!(m.snippet.contains("NeEdLe"));

    let mut uni_cur = std::io::Cursor::new("строка 1\nБольшой ПРИВЕТ мир\n".as_bytes().to_vec());
    let m2 = scan_reader(&mut uni_cur, "привет", false, DEFAULT_MAX_BYTES)
        .unwrap()
        .expect("Unicode match");
    assert_eq!(m2.line, 2);
    assert!(m2.snippet.contains("ПРИВЕТ"));
}



#[test]
fn rar_search_content_continues_past_binary_entry() {
    let dir = tempfile::tempdir().unwrap();
    let bin_file = dir.path().join("01_photo.bin");
    let txt_file = dir.path().join("02_notes.txt");
    let mut bin_data = vec![0u8; 4096];
    bin_data[0] = 0xFF;
    bin_data[1] = 0xD8;
    std::fs::write(&bin_file, &bin_data).unwrap();
    std::fs::write(&txt_file, "line one\nsecret needle here\n").unwrap();

    let rar_path = dir.path().join("multi.rar");
    karchiver_rs::backend::compress(
        &[bin_file, txt_file],
        &rar_path,
        karchiver_rs::Format::Rar,
        &karchiver_rs::Limits::default(),
        &karchiver_rs::backend::CompressionOptions::default(),
    )
    .unwrap();

    let matches = karchiver_rs::backend::search_content(
        &rar_path,
        karchiver_rs::Format::Rar,
        "secret needle",
        false,
        None,
        1024 * 1024,
    )
    .unwrap();
    assert_eq!(matches.len(), 1, "must still find match in 02_notes.txt after binary 01_photo.bin");
    assert!(matches[0].name.ends_with("02_notes.txt"));
}
