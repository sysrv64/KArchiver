//! Regression tests for Round 4 security, correctness, and performance audit fixes.

use std::fs::{self, File};
use std::io::{Cursor, Write};
use std::sync::{Arc, Barrier};
use std::thread;

use karchiver_rs::backend::{self, CompressionOptions};
use karchiver_rs::content_search::{DEFAULT_MAX_BYTES, MAX_SEARCH_MATCHES};
use karchiver_rs::error::ArchiveError;
use karchiver_rs::format::Format;
use karchiver_rs::io_util::{Limits, TaskGuard, is_cancelled, request_cancel, set_file_mtime};
use tempfile::tempdir;

// ---------------------------------------------------------------------------
// CRITICAL #1: Extraction must NOT silently swallow I/O or corruption errors
// ---------------------------------------------------------------------------

#[test]
fn zip_extract_returns_err_on_corrupt_crc_and_cleans_partial_file() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("corrupt_crc.zip");
    {
        let f = File::create(&archive).unwrap();
        let mut zw = zip::ZipWriter::new(f);
        let opts = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Stored);
        zw.start_file("ok.txt", opts).unwrap();
        zw.write_all(b"healthy file").unwrap();
        zw.start_file("corrupt.bin", opts).unwrap();
        zw.write_all(&vec![0xABu8; 8192]).unwrap();
        zw.finish().unwrap();
    }

    // Flip 1 byte in the second entry's stored payload so CRC32 fails on read.
    let mut raw = fs::read(&archive).unwrap();
    let mut headers = Vec::new();
    let mut pos = 0usize;
    while let Some(rel) = raw[pos..]
        .windows(4)
        .position(|w| w == [0x50, 0x4B, 0x03, 0x04])
    {
        let off = pos + rel;
        headers.push(off);
        pos = off + 4;
    }
    assert_eq!(headers.len(), 2);
    let h = headers[1];
    let name_len = u16::from_le_bytes([raw[h + 26], raw[h + 27]]) as usize;
    let extra_len = u16::from_le_bytes([raw[h + 28], raw[h + 29]]) as usize;
    let data_off = h + 30 + name_len + extra_len;
    raw[data_off] ^= 0xFF;
    fs::write(&archive, &raw).unwrap();

    let out = dir.path().join("out");
    let err = backend::extract(&archive, &out, Format::Zip, &Limits::default());
    assert!(
        err.is_err(),
        "ZIP extraction must fail on corrupt CRC32 stream, got {err:?}"
    );
    assert!(
        !out.join("corrupt.bin").exists(),
        "partial corrupt output file must be removed"
    );
    fs::write(out.join("corrupt.bin"), b"existing data").unwrap();
    assert!(backend::extract(&archive, &out, Format::Zip, &Limits::default()).is_err());
    assert_eq!(fs::read(out.join("corrupt.bin")).unwrap(), b"existing data");
    assert_eq!(fs::read_dir(&out).unwrap().count(), 2);
}

#[test]
fn failed_extraction_preserves_existing_output_across_backends() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("payload");
    let data = vec![b'x'; 32 * 1024];
    fs::write(&src, &data).unwrap();
    let limits = Limits { read_budget: 1024, ..Limits::default() };
    for (ext, fmt) in [
        ("zip", Format::Zip),
        ("tar", Format::Tar),
        ("7z", Format::SevenZ),
        ("rar", Format::Rar),
        ("gz", Format::Gzip),
    ] {
        let archive = dir.path().join(format!("payload.{ext}"));
        backend::compress(
            std::slice::from_ref(&src),
            &archive,
            fmt,
            &Limits::default(),
            &CompressionOptions::default(),
        ).unwrap();
        let out = dir.path().join(format!("out-{ext}"));
        fs::create_dir(&out).unwrap();
        let target = out.join("payload");
        fs::write(&target, b"existing data").unwrap();
        assert!(backend::extract(&archive, &out, fmt, &limits).is_err(), "{ext}");
        assert_eq!(fs::read(&target).unwrap(), b"existing data", "{ext}");
        assert_eq!(fs::read_dir(&out).unwrap().count(), 1, "{ext}");
        backend::extract(&archive, &out, fmt, &Limits::default()).unwrap();
        assert_eq!(fs::read(&target).unwrap(), data, "{ext}");
        assert_eq!(fs::read_dir(&out).unwrap().count(), 1, "{ext}");
    }
}

#[test]
fn filtered_sevenz_counts_unselected_entries() {
    let dir = tempdir().unwrap();
    let first = dir.path().join("first.txt");
    let second = dir.path().join("second.txt");
    fs::write(&first, b"first").unwrap();
    fs::write(&second, b"second").unwrap();
    let archive = dir.path().join("archive.7z");
    backend::compress(
        &[first, second],
        &archive,
        Format::SevenZ,
        &Limits::default(),
        &CompressionOptions::default(),
    ).unwrap();
    let result = backend::extract_filtered_with_limits(
        &archive,
        Format::SevenZ,
        &["second.txt".into()],
        &dir.path().join("out"),
        &Limits { max_entries: 1, ..Limits::default() },
        b"",
    );
    assert!(matches!(result, Err(ArchiveError::LimitExceeded(_))));
}

#[test]
fn tar_extract_returns_err_on_corrupt_stream() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("payload.bin");
    let mut data = Vec::with_capacity(32 * 1024);
    let mut s: u64 = 0x1234_5678_9ABC_DEF0;
    for _ in 0..(32 * 1024) {
        s = s.wrapping_mul(6364136223846793005).wrapping_add(1);
        data.push((s >> 32) as u8);
    }
    fs::write(&src, &data).unwrap();
    let archive = dir.path().join("corrupt.tar.gz");
    backend::compress(&[src], &archive, Format::TarGz, &Limits::default(), &CompressionOptions::default()).unwrap();

    // Corrupt mid-stream deflate payload bytes so decompression fails during extraction.
    let mut raw = fs::read(&archive).unwrap();
    let mid = raw.len() / 2;
    for b in &mut raw[mid..mid + 16] {
        *b ^= 0xFF;
    }
    fs::write(&archive, &raw).unwrap();

    let out = dir.path().join("out");
    let err = backend::extract(&archive, &out, Format::TarGz, &Limits::default());
    assert!(
        err.is_err(),
        "TAR.GZ extraction must return Err on corrupt stream, got {err:?}"
    );
}

#[test]
fn rar_extract_returns_err_when_output_creation_fails() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("hello.txt");
    fs::write(&src, b"hello rar world").unwrap();
    let archive = dir.path().join("sample.rar");
    backend::compress(&[src], &archive, Format::Rar, &Limits::default(), &CompressionOptions::default()).unwrap();

    // Pre-create a directory at the exact output file path so create_output_file fails with EEXIST/EISDIR.
    let out = dir.path().join("out");
    fs::create_dir_all(out.join("hello.txt")).unwrap();

    let err = backend::extract(&archive, &out, Format::Rar, &Limits::default());
    assert!(
        err.is_err(),
        "RAR extraction must propagate output creation errors instead of returning Ok(())"
    );
}

// ---------------------------------------------------------------------------
// HIGH #4: Zip-bomb limits on tar list/list_detailed/search/edit, 7z test
//          ../bomb, and MAX_SEARCH_MATCHES across all 4 backends
// ---------------------------------------------------------------------------

#[test]
fn tar_list_detailed_search_and_edit_reject_zip_bomb() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("bomb.tar.zst");

    // 16 MiB of zeros in a tar.zst compresses to ~1 KiB (ratio > 10,000x >> 1,000x default limit).
    {
        let f = File::create(&archive).unwrap();
        let enc = zstd::stream::write::Encoder::new(f, 3).unwrap();
        let mut tb = tar::Builder::new(enc);
        let zeros = vec![0u8; 16 * 1024 * 1024];
        let mut header = tar::Header::new_gnu();
        header.set_size(zeros.len() as u64);
        header.set_mode(0o644);
        header.set_cksum();
        tb.append_data(&mut header, "bomb.bin", Cursor::new(zeros))
            .unwrap();
        let enc = tb.into_inner().unwrap();
        enc.finish().unwrap();
    }

    let list_err = backend::list(&archive, Format::TarZst);
    assert!(
        matches!(list_err, Err(ArchiveError::LimitExceeded(_))),
        "tar::list must reject zip-bomb with LimitExceeded, got {list_err:?}"
    );

    let detailed_err = backend::list_detailed(&archive, Format::TarZst);
    assert!(
        matches!(detailed_err, Err(ArchiveError::LimitExceeded(_))),
        "tar::list_detailed must reject zip-bomb with LimitExceeded, got {detailed_err:?}"
    );

    let file = File::open(&archive).unwrap();
    let detailed_file_err = backend::tar::list_detailed_from_file(file, Format::TarZst);
    assert!(
        matches!(detailed_file_err, Err(ArchiveError::LimitExceeded(_))),
        "tar::list_detailed_from_file must reject zip-bomb with LimitExceeded, got {detailed_file_err:?}"
    );

    let search_err = backend::search_content(
        &archive,
        Format::TarZst,
        "needle",
        false,
        None,
        DEFAULT_MAX_BYTES,
    );
    assert!(
        matches!(search_err, Err(ArchiveError::LimitExceeded(_))),
        "tar::search_content must reject zip-bomb with LimitExceeded, got {search_err:?}"
    );

    let edit_err = backend::delete_entries(&archive, Format::TarZst, &["nonexistent".to_string()]);
    assert!(
        matches!(edit_err, Err(ArchiveError::LimitExceeded(_))),
        "tar edit_tar must reject zip-bomb with LimitExceeded, got {edit_err:?}"
    );
}

#[test]
fn sevenz_test_rejects_traversal_bomb_with_limit_exceeded() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("traversal_bomb.7z");

    {
        let mut writer = zesven::Writer::create_path(&archive).unwrap();
        let payload = vec![0u8; 2 * 1024 * 1024];
        writer
            .add_bytes(zesven::ArchivePath::new("xx/bomb.bin").unwrap(), &payload)
            .unwrap();
        let _ = writer.finish().unwrap();

        let mut raw = std::fs::read(&archive).unwrap();
        let needle: Vec<u8> = "xx/bomb.bin"
            .encode_utf16()
            .flat_map(u16::to_le_bytes)
            .collect();
        let replacement: Vec<u8> = "../bomb.bin"
            .encode_utf16()
            .flat_map(u16::to_le_bytes)
            .collect();
        let pos = raw
            .windows(needle.len())
            .position(|w| w == needle.as_slice())
            .expect("expected uncompressed UTF-16LE filename in 7z header");
        raw[pos..pos + replacement.len()].copy_from_slice(&replacement);

        let next_header_offset = u64::from_le_bytes(raw[12..20].try_into().unwrap()) as usize;
        let next_header_size = u64::from_le_bytes(raw[20..28].try_into().unwrap()) as usize;
        let header_start = 32 + next_header_offset;
        let mut hasher = zesven::streaming::Crc32Sink::new();
        std::io::Write::write_all(&mut hasher, &raw[header_start..header_start + next_header_size])
            .unwrap();
        let next_header_crc = hasher.finalize();
        raw[28..32].copy_from_slice(&next_header_crc.to_le_bytes());
        let mut start_hasher = zesven::streaming::Crc32Sink::new();
        std::io::Write::write_all(&mut start_hasher, &raw[12..32]).unwrap();
        let start_header_crc = start_hasher.finalize();
        raw[8..12].copy_from_slice(&start_header_crc.to_le_bytes());
        std::fs::write(&archive, raw).unwrap();
    }

    let limits = Limits {
        max_entry_size: 1024 * 1024,
        max_total_size: 256 * 1024,
        read_budget: 256 * 1024,
        max_compression_ratio: 100,
        ..Limits::default()
    };
    let res = backend::test_archive(&archive, Format::SevenZ, &limits);
    assert!(
        matches!(res, Err(ArchiveError::LimitExceeded(_))),
        "sevenz::test must enforce limits while draining ../bomb entry, got {res:?}"
    );
}

#[test]
fn search_content_caps_matches_at_max_search_matches() {
    let dir = tempdir().unwrap();
    let total_files = MAX_SEARCH_MATCHES + 25;

    // Build a ZIP with > 1000 matching files.
    let zip_path = dir.path().join("many.zip");
    {
        let f = File::create(&zip_path).unwrap();
        let mut zw = zip::ZipWriter::new(f);
        let opts = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Stored);
        for i in 0..total_files {
            zw.start_file(format!("f_{i:04}.txt"), opts).unwrap();
            zw.write_all(b"hit needle here\n").unwrap();
        }
        zw.finish().unwrap();
    }
    let zip_matches = backend::search_content(
        &zip_path,
        Format::Zip,
        "needle",
        false,
        None,
        DEFAULT_MAX_BYTES,
    )
    .unwrap();
    assert_eq!(zip_matches.len(), MAX_SEARCH_MATCHES);

    // Build a TAR with > 1000 matching files.
    let tar_path = dir.path().join("many.tar");
    {
        let f = File::create(&tar_path).unwrap();
        let mut tb = tar::Builder::new(f);
        let body = b"hit needle here\n";
        for i in 0..total_files {
            let mut header = tar::Header::new_gnu();
            header.set_size(body.len() as u64);
            header.set_mode(0o644);
            header.set_cksum();
            tb.append_data(&mut header, format!("f_{i:04}.txt"), &body[..])
                .unwrap();
        }
        tb.finish().unwrap();
    }
    let tar_matches = backend::search_content(
        &tar_path,
        Format::Tar,
        "needle",
        false,
        None,
        DEFAULT_MAX_BYTES,
    )
    .unwrap();
    assert_eq!(tar_matches.len(), MAX_SEARCH_MATCHES);
}

// ---------------------------------------------------------------------------
// MEDIUM #11: Preserve source mtime when creating ZIP and RAR archives
// ---------------------------------------------------------------------------

#[test]
fn zip_compress_and_add_files_preserve_source_mtime() {
    let dir = tempdir().unwrap();
    // 2022-06-15 12:34:56 UTC in milliseconds (even seconds for DOS timestamp precision).
    let target_ms: u64 = 1_655_296_496_000;

    let src1 = dir.path().join("first.txt");
    fs::write(&src1, b"first file").unwrap();
    set_file_mtime(&src1, target_ms).unwrap();

    let archive = dir.path().join("mtime.zip");
    backend::compress(&[src1], &archive, Format::Zip, &Limits::default(), &CompressionOptions::default()).unwrap();

    let listing = backend::list_detailed(&archive, Format::Zip).unwrap();
    let e1 = listing
        .entries
        .iter()
        .find(|e| e.name == "first.txt")
        .expect("first.txt missing");
    assert!(
        e1.modified.abs_diff(target_ms) <= 2_000,
        "ZIP compress must preserve mtime within 2s DOS granularity: expected {target_ms}, got {}",
        e1.modified
    );

    // Also verify add_files preserves mtime.
    let target2_ms: u64 = 1_680_000_000_000; // 2023-03-28 10:40:00 UTC
    let src2 = dir.path().join("second.txt");
    fs::write(&src2, b"second file").unwrap();
    set_file_mtime(&src2, target2_ms).unwrap();

    backend::add_files(&archive, Format::Zip, &[src2], "").unwrap();
    let listing2 = backend::list_detailed(&archive, Format::Zip).unwrap();
    let e2 = listing2
        .entries
        .iter()
        .find(|e| e.name == "second.txt")
        .expect("second.txt missing");
    assert!(
        e2.modified.abs_diff(target2_ms) <= 2_000,
        "ZIP add_files must preserve mtime within 2s DOS granularity: expected {target2_ms}, got {}",
        e2.modified
    );
}

#[test]
fn rar_compress_preserves_source_mtime() {
    let dir = tempdir().unwrap();
    let target_ms: u64 = 1_655_296_496_000;

    let src = dir.path().join("dated.txt");
    fs::write(&src, b"dated rar content").unwrap();
    set_file_mtime(&src, target_ms).unwrap();

    let archive = dir.path().join("mtime.rar");
    backend::compress(&[src], &archive, Format::Rar, &Limits::default(), &CompressionOptions::default()).unwrap();

    let listing = backend::list_detailed(&archive, Format::Rar).unwrap();
    let entry = listing
        .entries
        .iter()
        .find(|e| e.name == "dated.txt")
        .expect("dated.txt missing");
    assert!(
        entry.modified.abs_diff(target_ms) <= 2_000,
        "RAR compress must preserve mtime: expected {target_ms}, got {}",
        entry.modified
    );
}

// ---------------------------------------------------------------------------
// MEDIUM #12: Concurrent TaskGuard::for_id(0) calls never collide on TASKS[0]
// ---------------------------------------------------------------------------

#[test]
fn task_guard_for_id_zero_isolated_across_concurrent_threads() {
    let barrier = Arc::new(Barrier::new(2));
    let b1 = Arc::clone(&barrier);
    let b2 = Arc::clone(&barrier);

    let t1 = thread::spawn(move || {
        let g = TaskGuard::for_id(0);
        let id = g.id();
        assert!(id < 0, "for_id(0) must allocate negative ephemeral ID, got {id}");
        b1.wait();
        // Cancel thread 1's task only.
        request_cancel();
        assert!(is_cancelled());
        b1.wait();
        id
    });

    let t2 = thread::spawn(move || {
        let g = TaskGuard::for_id(0);
        let id = g.id();
        assert!(id < 0, "for_id(0) must allocate negative ephemeral ID, got {id}");
        b2.wait();
        // Wait for thread 1 to cancel its own task.
        b2.wait();
        assert!(
            !is_cancelled(),
            "cancelling one task_id=0 call must NOT cancel another concurrent task_id=0 call"
        );
        id
    });

    let id1 = t1.join().unwrap();
    let id2 = t2.join().unwrap();
    assert_ne!(id1, id2, "concurrent for_id(0) guards must receive distinct IDs");
}
