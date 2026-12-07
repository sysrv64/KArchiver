use std::fs::{self, File};
use std::io::Write;

use flate2::Compression;
use flate2::write::GzEncoder;
use karchiver_rs::backend::{self, CompressionOptions};
use karchiver_rs::content_search::{DEFAULT_MAX_BYTES, scan_reader, snippet};
use karchiver_rs::error::ArchiveError;
use karchiver_rs::format::{self, Format};
use karchiver_rs::io_util::{
    Limits, MAX_LOG_BYTES, NameHintGuard, TaskGuard, log_warn, safe_link_target, set_log_path,
    task_progress_get, task_request_cancel,
};
use tempfile::tempdir;

// ---------------------------------------------------------------------------
// 1.1.3 — AES-256 ZIP edit password validation, list password, dir meta, ./
// ---------------------------------------------------------------------------

#[test]
fn zip_aes_edit_rejects_wrong_password_without_corrupting_archive() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("src");
    fs::create_dir_all(&src).unwrap();
    fs::write(src.join("secret.txt"), b"top secret payload").unwrap();
    let archive = dir.path().join("enc.zip");
    backend::compress_with_password(
        std::slice::from_ref(&src),
        &archive,
        Format::Zip,
        &Limits::default(),
        "right-pass",
        &CompressionOptions::default(),
    )
    .unwrap();

    let extra = dir.path().join("extra.txt");
    fs::write(&extra, b"extra data").unwrap();

    assert!(matches!(
        backend::add_files_with_password(&archive, Format::Zip, &[extra], "", b"wrong-pass"),
        Err(ArchiveError::WrongPassword(_))
    ));
    assert!(matches!(
        backend::delete_entries_with_password(
            &archive,
            Format::Zip,
            &["src/secret.txt".to_string()],
            b"wrong-pass"
        ),
        Err(ArchiveError::WrongPassword(_))
    ));
    assert!(matches!(
        backend::rename_entry_with_password(
            &archive,
            Format::Zip,
            "src/secret.txt",
            "src/moved.txt",
            b"wrong-pass"
        ),
        Err(ArchiveError::WrongPassword(_))
    ));

    // Original archive must remain intact and extractable with the right password.
    let out = dir.path().join("out");
    backend::extract_with_password(&archive, &out, Format::Zip, &Limits::default(), "right-pass")
        .unwrap();
    assert_eq!(
        fs::read_to_string(out.join("src/secret.txt")).unwrap(),
        "top secret payload"
    );
}

#[test]
fn zip_list_detailed_with_password_validates_password() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("a.txt");
    fs::write(&src, b"classified").unwrap();
    let archive = dir.path().join("enc.zip");
    backend::compress_with_password(
        &[src],
        &archive,
        Format::Zip,
        &Limits::default(),
        "good-pw",
        &CompressionOptions::default(),
    )
    .unwrap();

    assert!(matches!(
        backend::list_detailed_with_password(&archive, Format::Zip, "bad-pw"),
        Err(ArchiveError::WrongPassword(_))
    ));
    let listing = backend::list_detailed_with_password(&archive, Format::Zip, "good-pw").unwrap();
    assert!(listing.encrypted);
    assert_eq!(listing.entries.len(), 1);
}

#[test]
fn zip_edit_preserves_directory_mtime_and_mode_and_matches_dot_slash() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("meta.zip");
    let custom_dt = zip::DateTime::from_date_and_time(2022, 5, 10, 14, 30, 0).unwrap();
    {
        let file = File::create(&archive).unwrap();
        let mut zw = zip::ZipWriter::new(file);
        let dir_opts = zip::write::SimpleFileOptions::default()
            .unix_permissions(0o700)
            .last_modified_time(custom_dt);
        zw.add_directory("keepdir/", dir_opts).unwrap();
        zw.start_file(
            "./remove_me.txt",
            zip::write::SimpleFileOptions::default(),
        )
        .unwrap();
        zw.write_all(b"bye").unwrap();
        zw.start_file(
            "keepdir\\hello.txt",
            zip::write::SimpleFileOptions::default(),
        )
        .unwrap();
        zw.write_all(b"hi").unwrap();
        zw.finish().unwrap();
    }

    backend::delete_entries(&archive, Format::Zip, &["remove_me.txt".to_string()]).unwrap();
    let listing = backend::list_detailed(&archive, Format::Zip).unwrap();
    assert!(!listing.entries.iter().any(|e| e.name.contains("remove_me")));
    let keep = listing
        .entries
        .iter()
        .find(|e| e.is_dir && e.name.trim_end_matches('/') == "keepdir")
        .expect("keepdir must exist");
    assert_eq!(keep.mode, 0o700, "directory mode must be preserved");
    assert!(keep.modified > 0, "directory mtime must be preserved");
    let orig_mtime = keep.modified;

    backend::rename_entry(&archive, Format::Zip, "keepdir/hello.txt", "keepdir/world.txt")
        .unwrap();
    let listing2 = backend::list_detailed(&archive, Format::Zip).unwrap();
    let keep2 = listing2
        .entries
        .iter()
        .find(|e| e.is_dir && e.name.trim_end_matches('/') == "keepdir")
        .unwrap();
    assert_eq!(keep2.mode, 0o700);
    assert_eq!(keep2.modified, orig_mtime);
    assert!(listing2.entries.iter().any(|e| e.name == "keepdir/world.txt"));
}

// ---------------------------------------------------------------------------
// 1.2.1 — Symlink chain escape + TAR hardlink exfiltration
// ---------------------------------------------------------------------------

#[cfg(unix)]
#[test]
fn safe_link_target_blocks_chained_and_reverse_symlinks() {
    let dir = tempdir().unwrap();
    let root = fs::canonicalize(dir.path()).unwrap();
    let sub = root.join("sub");
    fs::create_dir_all(&sub).unwrap();

    // Reverse-order chain: s1 does not exist yet, s2 -> s1/../../etc/passwd
    let s2 = sub.join("s2");
    assert!(matches!(
        safe_link_target(&root, &s2, "s1/../../etc/passwd"),
        Err(ArchiveError::Security(_))
    ));

    // Forward chain: s1 -> .. then s2 -> s1/../../etc/passwd
    let s1 = sub.join("s1");
    safe_link_target(&root, &s1, "..").unwrap();
    std::os::unix::fs::symlink("..", &s1).unwrap();
    assert!(matches!(
        safe_link_target(&root, &s2, "s1/../../etc/passwd"),
        Err(ArchiveError::Security(_))
    ));
}

#[cfg(unix)]
#[test]
fn tar_extract_blocks_chained_symlink_and_hardlink_to_symlink() {
    let dir = tempdir().unwrap();

    // 1) Chained symlink TAR
    let chain_tar = dir.path().join("chain.tar");
    {
        let file = File::create(&chain_tar).unwrap();
        let mut b = tar::Builder::new(file);

        let mut h_dir = tar::Header::new_gnu();
        h_dir.set_entry_type(tar::EntryType::Directory);
        h_dir.set_mode(0o755);
        h_dir.set_size(0);
        h_dir.set_cksum();
        b.append_data(&mut h_dir, "sub", std::io::empty()).unwrap();

        let mut h1 = tar::Header::new_gnu();
        h1.set_entry_type(tar::EntryType::Symlink);
        h1.set_size(0);
        h1.set_mode(0o777);
        b.append_link(&mut h1, "sub/s1", "..").unwrap();

        let mut h2 = tar::Header::new_gnu();
        h2.set_entry_type(tar::EntryType::Symlink);
        h2.set_size(0);
        h2.set_mode(0o777);
        b.append_link(&mut h2, "sub/s2", "s1/../../etc/passwd")
            .unwrap();
        b.finish().unwrap();
    }
    let out1 = dir.path().join("out_chain");
    let res = backend::extract(&chain_tar, &out1, Format::Tar, &Limits::default());
    assert!(
        matches!(res, Err(ArchiveError::Security(_))),
        "chained symlink TAR must be rejected, got {res:?}"
    );
    assert!(!out1.join("sub/s2").exists());

    // 2) TAR hardlink targeting a symlink
    let hard_tar = dir.path().join("hard.tar");
    {
        let file = File::create(&hard_tar).unwrap();
        let mut b = tar::Builder::new(file);

        let mut h_sym = tar::Header::new_gnu();
        h_sym.set_entry_type(tar::EntryType::Symlink);
        h_sym.set_size(0);
        h_sym.set_mode(0o777);
        b.append_link(&mut h_sym, "sym", "nonexistent").unwrap();

        let mut h_link = tar::Header::new_gnu();
        h_link.set_entry_type(tar::EntryType::Link);
        h_link.set_size(0);
        h_link.set_mode(0o644);
        b.append_link(&mut h_link, "steal", "sym").unwrap();
        b.finish().unwrap();
    }
    let out2 = dir.path().join("out_hard");
    let res2 = backend::extract(&hard_tar, &out2, Format::Tar, &Limits::default());
    assert!(
        matches!(res2, Err(ArchiveError::Security(_))),
        "hardlink to symlink must be rejected, got {res2:?}"
    );
    assert!(!out2.join("steal").exists());
}

// ---------------------------------------------------------------------------
// 1.2.2 — max_compression_ratio across single, tar, sevenz, and rar test
// ---------------------------------------------------------------------------

fn strict_ratio_limits() -> Limits {
    Limits {
        max_compression_ratio: 10,
        ..Limits::default()
    }
}

#[test]
fn ratio_limit_enforced_for_single_tar_sevenz_and_rar_test() {
    let dir = tempdir().unwrap();
    // 2 MiB of zeroes compresses to a few KiB (> 1 MiB floor, ratio >> 10).
    let zeros = vec![0u8; 2 * 1024 * 1024];
    let zero_file = dir.path().join("zeros.bin");
    fs::write(&zero_file, &zeros).unwrap();
    let strict = strict_ratio_limits();

    // Single-stream (.gz)
    let gz = dir.path().join("zeros.bin.gz");
    backend::compress(
        std::slice::from_ref(&zero_file),
        &gz,
        Format::Gzip,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    assert!(matches!(
        backend::extract(&gz, &dir.path().join("out_gz"), Format::Gzip, &strict),
        Err(ArchiveError::LimitExceeded(_))
    ));
    assert!(matches!(
        backend::test_archive(&gz, Format::Gzip, &strict),
        Err(ArchiveError::LimitExceeded(_))
    ));

    // Compressed TAR (.tar.gz)
    let tgz = dir.path().join("zeros.tar.gz");
    backend::compress(
        std::slice::from_ref(&zero_file),
        &tgz,
        Format::TarGz,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    assert!(matches!(
        backend::extract(&tgz, &dir.path().join("out_tgz"), Format::TarGz, &strict),
        Err(ArchiveError::LimitExceeded(_))
    ));
    assert!(matches!(
        backend::test_archive(&tgz, Format::TarGz, &strict),
        Err(ArchiveError::LimitExceeded(_))
    ));

    // 7z
    let sz = dir.path().join("zeros.7z");
    backend::compress(
        std::slice::from_ref(&zero_file),
        &sz,
        Format::SevenZ,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    assert!(matches!(
        backend::extract(&sz, &dir.path().join("out_7z"), Format::SevenZ, &strict),
        Err(ArchiveError::LimitExceeded(_))
    ));
    assert!(matches!(
        backend::test_archive(&sz, Format::SevenZ, &strict),
        Err(ArchiveError::LimitExceeded(_))
    ));

    // RAR test_archive enforces ratio, max_entry_size, and max_total_size
    let rar = dir.path().join("zeros.rar");
    backend::compress(
        std::slice::from_ref(&zero_file),
        &rar,
        Format::Rar,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    assert!(matches!(
        backend::test_archive(&rar, Format::Rar, &strict),
        Err(ArchiveError::LimitExceeded(_))
    ));
    let small_entry_limit = Limits {
        max_entry_size: 1024,
        ..Limits::default()
    };
    assert!(matches!(
        backend::test_archive(&rar, Format::Rar, &small_entry_limit),
        Err(ArchiveError::LimitExceeded(_))
    ));
}

// ---------------------------------------------------------------------------
// 1.3.4 — FD filename hint for .tar.* and single-stream
// ---------------------------------------------------------------------------

#[test]
fn name_hint_detects_tar_gz_and_sets_single_stream_output_name() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("report.txt");
    fs::write(&src, b"hello from fd").unwrap();

    // Extensionless file containing a .tar.gz
    let raw_tgz = dir.path().join("42");
    let tmp_tgz = dir.path().join("tmp.tar.gz");
    backend::compress(
        std::slice::from_ref(&src),
        &tmp_tgz,
        Format::TarGz,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    fs::rename(&tmp_tgz, &raw_tgz).unwrap();
    assert_eq!(
        format::detect_with_name(&raw_tgz, Some("backup.tar.gz")).unwrap(),
        Format::TarGz
    );

    // Extensionless file containing a single-stream .gz
    let raw_gz = dir.path().join("99");
    {
        let f = File::create(&raw_gz).unwrap();
        let mut enc = GzEncoder::new(f, Compression::default());
        enc.write_all(b"single stream payload").unwrap();
        enc.finish().unwrap();
    }
    let out = dir.path().join("out_single");
    {
        let _hint = NameHintGuard::new(Some("report.txt.gz".to_string()));
        let fmt = format::detect(&raw_gz).unwrap();
        assert_eq!(fmt, Format::Gzip);
        backend::extract(&raw_gz, &out, fmt, &Limits::default()).unwrap();
    }
    assert_eq!(
        fs::read_to_string(out.join("report.txt")).unwrap(),
        "single stream payload"
    );
    assert!(!out.join("99").exists());
}

// ---------------------------------------------------------------------------
// 1.3.5 — test_archive cancellation via TaskGuard::new(task_id)
// ---------------------------------------------------------------------------

#[test]
fn test_archive_is_cancellable_via_task_id() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("cancel_test.zip");
    {
        let file = File::create(&archive).unwrap();
        let mut zw = zip::ZipWriter::new(file);
        let opts = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Stored);
        let payload = vec![0x5Au8; 256 * 1024];
        for i in 0..200 {
            zw.start_file(format!("f{i:04}.bin"), opts).unwrap();
            zw.write_all(&payload).unwrap();
        }
        zw.finish().unwrap();
    }

    let task_id: i64 = 77_001;
    let archive_clone = archive.clone();
    let (tx, rx) = std::sync::mpsc::channel();
    let handle = std::thread::spawn(move || {
        let _guard = TaskGuard::new(task_id);
        let _ = tx.send(());
        backend::test_archive(&archive_clone, Format::Zip, &Limits::default())
    });
    rx.recv().unwrap();
    task_request_cancel(task_id);
    let res = handle.join().unwrap();
    assert!(
        matches!(res, Err(ArchiveError::Cancelled)),
        "expected Cancelled, got {res:?}"
    );
}

// ---------------------------------------------------------------------------
// 1.3.9 — extract_filtered_with_limits, Unicode search, TAR long links & ./
// ---------------------------------------------------------------------------

#[test]
fn extract_filtered_with_limits_respects_relaxed_limits() {
    let dir = tempdir().unwrap();
    let zero_file = dir.path().join("zeros.bin");
    fs::write(&zero_file, vec![0u8; 2 * 1024 * 1024]).unwrap();
    let archive = dir.path().join("bomb.zip");
    backend::compress(
        &[zero_file],
        &archive,
        Format::Zip,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();

    let strict = strict_ratio_limits();
    assert!(matches!(
        backend::extract_filtered_with_limits(
            &archive,
            Format::Zip,
            &["zeros.bin".to_string()],
            &dir.path().join("out_strict"),
            &strict,
            &[],
        ),
        Err(ArchiveError::LimitExceeded(_))
    ));

    let out_relaxed = dir.path().join("out_relaxed");
    backend::extract_filtered_with_limits(
        &archive,
        Format::Zip,
        &["zeros.bin".to_string()],
        &out_relaxed,
        &Limits::relaxed(),
        &[],
    )
    .unwrap();
    assert_eq!(
        fs::metadata(out_relaxed.join("zeros.bin")).unwrap().len(),
        2 * 1024 * 1024
    );
}

#[test]
fn content_search_unicode_case_insensitive_and_utf8_snippet() {
    let text = format!(
        "{}Привет Мир 🌍{}конец",
        "Ж".repeat(90),
        "漢字".repeat(60)
    );
    let mut cursor = std::io::Cursor::new(text.as_bytes());
    let m = scan_reader(&mut cursor, "привет мир", false, DEFAULT_MAX_BYTES)
        .unwrap()
        .expect("must match Cyrillic case-insensitively");
    assert_eq!(m.line, 1);
    assert!(m.snippet.contains("Привет Мир"));
    assert!(
        !m.snippet.contains('\u{FFFD}'),
        "snippet must never split multibyte UTF-8: {:?}",
        m.snippet
    );

    let emoji_line = "🔥".repeat(100);
    let s = snippet(emoji_line.as_bytes(), 123);
    assert!(!s.contains('\u{FFFD}'));
}

#[test]
fn tar_edit_normalizes_dot_slash_preserves_long_symlink_and_zst_roundtrips() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("long.tar.zst");
    let long_target = format!("{}/target.txt", "segment_".repeat(18));
    assert!(long_target.len() > 120);

    {
        let f = File::create(&archive).unwrap();
        let enc = zstd::stream::write::Encoder::new(f, 3).unwrap();
        let mut b = tar::Builder::new(enc);

        let mut h_del = tar::Header::new_gnu();
        h_del.set_entry_type(tar::EntryType::Regular);
        h_del.set_mode(0o644);
        h_del.set_size(3);
        h_del.set_cksum();
        b.append_data(&mut h_del, "./drop.txt", &b"abc"[..])
            .unwrap();

        let mut h_sym = tar::Header::new_gnu();
        h_sym.set_entry_type(tar::EntryType::Symlink);
        h_sym.set_mode(0o777);
        h_sym.set_size(0);
        b.append_link(&mut h_sym, "./long_link", &long_target)
            .unwrap();

        let enc = b.into_inner().unwrap();
        enc.finish().unwrap();
    }

    backend::delete_entries(&archive, Format::TarZst, &["drop.txt".to_string()]).unwrap();

    let f = File::open(&archive).unwrap();
    let dec = zstd::stream::read::Decoder::new(f).unwrap();
    let mut tar = tar::Archive::new(dec);
    let mut found_link: Option<String> = None;
    for entry in tar.entries().unwrap() {
        let e = entry.unwrap();
        let name = e.path().unwrap().to_string_lossy().into_owned();
        assert!(!name.contains("drop.txt"));
        if name.ends_with("long_link") {
            found_link = e.link_name().unwrap().map(|p| p.to_string_lossy().into_owned());
        }
    }
    assert_eq!(found_link.as_deref(), Some(long_target.as_str()));
}

// ---------------------------------------------------------------------------
// 1.4.4 — Log rotation bounds karchiver-rust.log
// ---------------------------------------------------------------------------

#[test]
fn log_warn_rotates_when_exceeding_max_size() {
    let dir = tempdir().unwrap();
    let log_file = dir.path().join("karchiver-rust.log");
    let rotated = dir.path().join("karchiver-rust.log.1");
    fs::write(&log_file, vec![b'x'; MAX_LOG_BYTES as usize]).unwrap();

    set_log_path(Some(log_file.clone()));
    log_warn("after rotation");
    set_log_path(None);

    assert!(rotated.exists(), "rotated .1 log file must exist");
    assert_eq!(fs::metadata(&rotated).unwrap().len(), MAX_LOG_BYTES);
    let current = fs::read_to_string(&log_file).unwrap();
    assert!(current.contains("after rotation"));
    assert!(current.len() < 1024);
}

// ---------------------------------------------------------------------------
// 1.4.5 — collect_sources fails fast inside WalkDir loop
// ---------------------------------------------------------------------------

#[test]
fn collect_sources_enforces_limits_inside_walkdir() {
    let dir = tempdir().unwrap();
    let tree = dir.path().join("tree");
    fs::create_dir_all(&tree).unwrap();
    for i in 0..10 {
        fs::write(tree.join(format!("f{i}.txt")), vec![b'a'; 100]).unwrap();
    }

    let entry_limit = Limits {
        max_entries: 3,
        ..Limits::default()
    };
    assert!(matches!(
        backend::collect_sources(std::slice::from_ref(&tree), &[], &entry_limit),
        Err(ArchiveError::LimitExceeded(_))
    ));

    let size_limit = Limits {
        max_total_size: 250,
        ..Limits::default()
    };
    assert!(matches!(
        backend::collect_sources(std::slice::from_ref(&tree), &[], &size_limit),
        Err(ArchiveError::LimitExceeded(_))
    ));
}

// ---------------------------------------------------------------------------
// 2.5 — RAR progress reporting and partial file cleanup
// ---------------------------------------------------------------------------

#[test]
fn rar_compress_reports_progress_for_task() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("data.bin");
    fs::write(&src, vec![0x42u8; 256 * 1024]).unwrap();
    let dest = dir.path().join("out.rar");
    let task_id: i64 = 77_002;
    let _guard = TaskGuard::new(task_id);
    backend::compress(
        &[src],
        &dest,
        Format::Rar,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    let (done, total) = task_progress_get(task_id);
    assert!(
        done > 0 || total > 0,
        "expected RAR compress to report progress, got ({done}, {total})"
    );
}

#[test]
fn rar_extract_removes_partial_file_on_limit_error() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("big.bin");
    fs::write(&src, vec![0x33u8; 64 * 1024]).unwrap();
    let archive = dir.path().join("big.rar");
    backend::compress(
        &[src],
        &archive,
        Format::Rar,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();

    let out = dir.path().join("out");
    let tight = Limits {
        max_total_size: 8 * 1024,
        ..Limits::default()
    };
    let res = backend::extract(&archive, &out, Format::Rar, &tight);
    assert!(matches!(res, Err(ArchiveError::LimitExceeded(_))));
    assert!(
        !out.join("big.bin").exists(),
        "partial output file must be deleted on error"
    );
}

#[test]
fn zip_split_preserves_preexisting_files_on_cancel() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("payload.bin");
    // Pseudo-random data > 128 KiB so it splits into >= 3 parts at 64 KiB
    let mut state: u64 = 0x1234_5678_9ABC_DEF0;
    let mut blob = Vec::with_capacity(192 * 1024);
    for _ in 0..(192 * 1024) {
        state = state
            .wrapping_mul(6364136223846793005)
            .wrapping_add(1442695040888963407);
        blob.push((state >> 56) as u8);
    }
    fs::write(&src, &blob).unwrap();

    let out_dir = dir.path().join("out");
    fs::create_dir_all(&out_dir).unwrap();
    let existing = out_dir.join("keep.zip.001");
    fs::write(&existing, b"pre-existing content").unwrap();

    let task_id: i64 = 77_003;
    let _guard = TaskGuard::new(task_id);
    task_request_cancel(task_id);
    let dest = out_dir.join("keep.zip");
    let opts = CompressionOptions {
        level: Some(1),
        split_size_bytes: Some(64 * 1024),
        ..Default::default()
    };
    let res = backend::compress(&[src], &dest, Format::Zip, &Limits::default(), &opts);
    assert!(matches!(res, Err(ArchiveError::Cancelled)));
    assert_eq!(
        fs::read(&existing).unwrap(),
        b"pre-existing content",
        "pre-existing file must not be deleted on aborted split"
    );
}

#[test]
fn sevenz_edit_normalizes_dot_slash_and_backslash() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("folder");
    fs::create_dir_all(&src).unwrap();
    fs::write(src.join("a.txt"), b"alpha").unwrap();
    fs::write(src.join("b.txt"), b"beta").unwrap();
    let archive = dir.path().join("test.7z");
    backend::compress(
        &[src],
        &archive,
        Format::SevenZ,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();

    backend::delete_entries(&archive, Format::SevenZ, &["./folder\\a.txt".to_string()]).unwrap();
    let names = backend::list(&archive, Format::SevenZ).unwrap();
    assert!(!names.iter().any(|n| n.ends_with("a.txt")));
    assert!(names.iter().any(|n| n.ends_with("b.txt")));
}

