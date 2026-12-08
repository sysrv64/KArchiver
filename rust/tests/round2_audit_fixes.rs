use std::fs::File;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;

use karchiver_rs::backend::{self, CompressionOptions};
use karchiver_rs::error::ArchiveError;
use karchiver_rs::format::Format;
use karchiver_rs::io_util::{Limits, TaskGuard, task_request_cancel};
use tempfile::tempdir;

#[cfg(unix)]
use std::os::fd::AsRawFd;

fn make_sample_tree(root: &Path) -> std::path::PathBuf {
    let src = root.join("sample");
    std::fs::create_dir_all(src.join("sub")).unwrap();
    std::fs::write(src.join("hello.txt"), b"hello round2 needle\nsecond line\n").unwrap();
    std::fs::write(src.join("sub/data.txt"), b"nested data payload").unwrap();
    src
}

// ---------------------------------------------------------------------------
// 1.1 — FD duplication without /proc/self/fd/<N> (seekable + pipe + RAR)
// ---------------------------------------------------------------------------

#[cfg(unix)]
#[test]
fn fd_seekable_zip_7z_targz_gz_rar_work_and_keep_caller_fd_open() {
    let dir = tempdir().unwrap();
    let src = make_sample_tree(dir.path());
    let single_src = dir.path().join("single.txt");
    std::fs::write(&single_src, b"single stream needle line\n").unwrap();

    let cases = [
        ("test.zip", Format::Zip, vec![src.clone()]),
        ("test.7z", Format::SevenZ, vec![src.clone()]),
        ("test.tar.gz", Format::TarGz, vec![src.clone()]),
        ("test.rar", Format::Rar, vec![src.clone()]),
        ("single.txt.gz", Format::Gzip, vec![single_src]),
    ];

    for (fname, fmt, sources) in cases {
        let archive = dir.path().join(fname);
        backend::compress(
            &sources,
            &archive,
            fmt,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();

        let mut file = File::open(&archive).unwrap();
        let raw_fd = file.as_raw_fd();

        // list_detailed_from_fd
        let listing = backend::list_detailed_from_fd(raw_fd, None, Some(fname)).unwrap();
        assert!(!listing.entries.is_empty(), "{fname}: expected entries");

        // test_archive_from_fd
        let report =
            backend::test_archive_from_fd(raw_fd, &Limits::default(), None, Some(fname)).unwrap();
        assert!(report.ok(), "{fname}: test_archive_from_fd failed: {report:?}");

        // search_content_from_fd
        let matches =
            backend::search_content_from_fd(raw_fd, "needle", false, None, 1024 * 1024, Some(fname))
                .unwrap();
        assert_eq!(matches.len(), 1, "{fname}: expected 1 content match");

        // extract_from_fd
        let out = dir.path().join(format!("out_{fname}"));
        backend::extract_from_fd(raw_fd, &out, &Limits::default(), None, Some(fname)).unwrap();
        if fmt == Format::Gzip {
            assert_eq!(
                std::fs::read(out.join("single.txt")).unwrap(),
                b"single stream needle line\n"
            );
        } else {
            assert_eq!(
                std::fs::read(out.join("sample/hello.txt")).unwrap(),
                b"hello round2 needle\nsecond line\n"
            );
        }

        // Caller's File FD must still be valid and readable!
        file.seek(SeekFrom::Start(0)).unwrap();
        let mut probe = [0u8; 2];
        assert_eq!(file.read(&mut probe).unwrap(), 2);
    }
}

#[cfg(unix)]
#[test]
fn fd_non_seekable_pipe_spools_zip_targz_and_rar() {
    let dir = tempdir().unwrap();
    let src = make_sample_tree(dir.path());

    for (fname, fmt) in [
        ("pipe.zip", Format::Zip),
        ("pipe.tar.gz", Format::TarGz),
        ("pipe.rar", Format::Rar),
    ] {
        let archive = dir.path().join(fname);
        backend::compress(
            std::slice::from_ref(&src),
            &archive,
            fmt,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();
        let bytes = std::fs::read(&archive).unwrap();

        let (rx, mut tx) = std::io::pipe().unwrap();
        let writer = std::thread::spawn(move || {
            tx.write_all(&bytes).unwrap();
        });

        let out = dir.path().join(format!("pipe_out_{fname}"));
        backend::extract_from_fd(rx.as_raw_fd(), &out, &Limits::default(), None, Some(fname))
            .unwrap();
        writer.join().unwrap();

        assert_eq!(
            std::fs::read(out.join("sample/hello.txt")).unwrap(),
            b"hello round2 needle\nsecond line\n"
        );
    }
}

#[test]
fn fd_invalid_descriptor_returns_io_error() {
    let dir = tempdir().unwrap();
    let res = backend::extract_from_fd(-1, dir.path(), &Limits::default(), None, Some("a.zip"));
    assert!(matches!(res, Err(ArchiveError::Io(_))));
}

// ---------------------------------------------------------------------------
// 1.3 — TaskGuard::new / task_request_cancel race
// ---------------------------------------------------------------------------

#[test]
fn cancel_before_task_guard_aborts_extract_immediately() {
    let dir = tempdir().unwrap();
    let src = make_sample_tree(dir.path());
    let archive = dir.path().join("c.zip");
    backend::compress(
        &[src],
        &archive,
        Format::Zip,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();

    let task_id: i64 = 998_877_665;
    // Cancel arrives BEFORE worker enters TaskGuard::new(task_id)!
    task_request_cancel(task_id);
    let out = dir.path().join("out");
    let res = {
        let _guard = TaskGuard::new(task_id);
        backend::extract(&archive, &out, Format::Zip, &Limits::default())
    };
    assert!(
        matches!(res, Err(ArchiveError::Cancelled)),
        "expected Cancelled, got {res:?}"
    );
}

// ---------------------------------------------------------------------------
// 1.4 — Preserve 7z header encryption on edit
// ---------------------------------------------------------------------------

#[test]
fn sevenz_edit_preserves_encrypted_headers() {
    let dir = tempdir().unwrap();
    let src = make_sample_tree(dir.path());
    let archive = dir.path().join("secret.7z");
    let pw = "top-secret-pw";

    backend::compress_with_password(
        &[src],
        &archive,
        Format::SevenZ,
        &Limits::default(),
        pw,
        &CompressionOptions {
            level: Some(1),
            encrypt_header: true,
            split_size_bytes: None,
        },
    )
    .unwrap();

    // Confirm headers are initially encrypted.
    assert!(matches!(
        backend::list_detailed(&archive, Format::SevenZ),
        Err(ArchiveError::PasswordRequired(_))
    ));

    // 1) Rename entry with password
    backend::rename_entry_with_password(
        &archive,
        Format::SevenZ,
        "sample/hello.txt",
        "sample/renamed.txt",
        pw.as_bytes(),
    )
    .unwrap();
    assert!(
        matches!(
            backend::list_detailed(&archive, Format::SevenZ),
            Err(ArchiveError::PasswordRequired(_))
        ),
        "rename must preserve 7z header encryption"
    );

    // 2) Add file with password
    let extra = dir.path().join("extra.txt");
    std::fs::write(&extra, b"added").unwrap();
    backend::add_files_with_password(
        &archive,
        Format::SevenZ,
        &[extra],
        "sample",
        pw.as_bytes(),
    )
    .unwrap();
    assert!(
        matches!(
            backend::list_detailed(&archive, Format::SevenZ),
            Err(ArchiveError::PasswordRequired(_))
        ),
        "add_files must preserve 7z header encryption"
    );

    // 3) Delete entry with password
    backend::delete_entries_with_password(
        &archive,
        Format::SevenZ,
        &["sample/sub/data.txt".to_string()],
        pw.as_bytes(),
    )
    .unwrap();
    assert!(
        matches!(
            backend::list_detailed(&archive, Format::SevenZ),
            Err(ArchiveError::PasswordRequired(_))
        ),
        "delete_entries must preserve 7z header encryption"
    );

    // Listing WITH password still works and reflects all edits.
    let listing = backend::list_detailed_with_password(&archive, Format::SevenZ, pw).unwrap();
    let names: Vec<&str> = listing.entries.iter().map(|e| e.name.as_str()).collect();
    assert!(names.contains(&"sample/renamed.txt"));
    assert!(names.contains(&"sample/extra.txt"));
    assert!(!names.contains(&"sample/sub/data.txt"));
}

// ---------------------------------------------------------------------------
// 1.5 — ZIP add_files directory preservation & self-archive exclusion
// ---------------------------------------------------------------------------

#[test]
fn zip_add_files_preserves_existing_directory_entry() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("mydir");
    std::fs::create_dir_all(&src).unwrap();
    std::fs::write(src.join("a.txt"), b"aaa").unwrap();

    let archive = dir.path().join("dirs.zip");
    backend::compress(
        std::slice::from_ref(&src),
        &archive,
        Format::Zip,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();

    // Re-add the same directory `mydir` (now containing a new file b.txt).
    std::fs::write(src.join("b.txt"), b"bbb").unwrap();
    backend::add_files(&archive, Format::Zip, &[src], "").unwrap();

    let listing = backend::list_detailed(&archive, Format::Zip).unwrap();
    let has_mydir = listing
        .entries
        .iter()
        .any(|e| e.is_dir && e.name.trim_end_matches('/') == "mydir");
    assert!(
        has_mydir,
        "re-adding existing directory must not drop its directory entry: {:?}",
        listing.entries
    );
    assert!(listing.entries.iter().any(|e| e.name == "mydir/b.txt"));
}

#[test]
fn zip_and_tar_add_files_exclude_self_archive() {
    let dir = tempdir().unwrap();
    let work = dir.path().join("work");
    std::fs::create_dir_all(&work).unwrap();
    let seed = work.join("seed.txt");
    std::fs::write(&seed, b"seed").unwrap();

    // ZIP inside `work`
    let zip_arch = work.join("self.zip");
    backend::compress(
        std::slice::from_ref(&seed),
        &zip_arch,
        Format::Zip,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    backend::add_files(&zip_arch, Format::Zip, std::slice::from_ref(&work), "").unwrap();
    let zip_list = backend::list_detailed(&zip_arch, Format::Zip).unwrap();
    assert!(
        zip_list.entries.iter().all(|e| !e.name.ends_with("self.zip")),
        "zip must not add itself recursively: {:?}",
        zip_list.entries
    );

    // TAR inside `work`
    let tar_arch = work.join("self.tar");
    backend::compress(
        std::slice::from_ref(&seed),
        &tar_arch,
        Format::Tar,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    backend::add_files(&tar_arch, Format::Tar, std::slice::from_ref(&work), "").unwrap();
    let tar_list = backend::list_detailed(&tar_arch, Format::Tar).unwrap();
    assert!(
        tar_list.entries.iter().all(|e| !e.name.ends_with("self.tar")),
        "tar must not add itself recursively: {:?}",
        tar_list.entries
    );
}

// ---------------------------------------------------------------------------
// 1.6 — ZIP partial file cleanup, archive-level ratio, CRC accounting
// ---------------------------------------------------------------------------

#[test]
fn zip_extract_removes_partial_file_on_fatal_limit_error() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("big.zip");
    {
        let f = File::create(&archive).unwrap();
        let mut zw = zip::ZipWriter::new(f);
        let opts = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Stored);
        zw.start_file("partial.bin", opts).unwrap();
        zw.write_all(&vec![0x42u8; 512 * 1024]).unwrap();
        zw.finish().unwrap();
    }
    let out = dir.path().join("out");
    let limits = Limits {
        max_entry_size: 1024 * 1024,
        max_total_size: 1024 * 1024,
        read_budget: 64 * 1024,
        ..Limits::default()
    };
    let err = backend::extract(&archive, &out, Format::Zip, &limits);
    assert!(matches!(err, Err(ArchiveError::LimitExceeded(_))));
    assert!(
        !out.join("partial.bin").exists(),
        "partial output file must be removed on fatal LimitExceeded"
    );
}

#[test]
fn zip_archive_level_ratio_blocks_multi_entry_floor_bypass() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("bomb.zip");
    {
        let f = File::create(&archive).unwrap();
        let mut zw = zip::ZipWriter::new(f);
        let opts = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Deflated)
            .compression_level(Some(9));
        // 16 x 512 KiB zero entries: each entry is <= 1 MiB per-entry floor,
        // but total uncompressed is 8 MiB from ~10 KiB compressed (~800x ratio).
        let zeros = vec![0u8; 512 * 1024];
        for i in 0..16 {
            zw.start_file(format!("z{i:02}.bin"), opts).unwrap();
            zw.write_all(&zeros).unwrap();
        }
        zw.finish().unwrap();
    }
    let limits = Limits {
        max_compression_ratio: 50,
        ..Limits::default()
    };
    let out = dir.path().join("out");
    let err = backend::extract(&archive, &out, Format::Zip, &limits);
    assert!(
        matches!(err, Err(ArchiveError::LimitExceeded(_))),
        "extract must reject multi-entry zip bomb, got {err:?}"
    );
    let test_err = backend::test_archive(&archive, Format::Zip, &limits);
    assert!(
        matches!(test_err, Err(ArchiveError::LimitExceeded(_))),
        "test_archive must reject multi-entry zip bomb, got {test_err:?}"
    );
}

#[test]
fn zip_crc_failure_still_accounts_bytes_against_budget() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("badcrc.zip");
    {
        let f = File::create(&archive).unwrap();
        let mut zw = zip::ZipWriter::new(f);
        let opts = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Stored);
        let payload = vec![0xAAu8; 40 * 1024];
        for i in 0..4 {
            zw.start_file(format!("corrupt{i}.bin"), opts).unwrap();
            zw.write_all(&payload).unwrap();
        }
        zw.finish().unwrap();
    }
    // Corrupt 1 byte inside each stored payload so every entry triggers a CRC32
    // mismatch at EOF (after reading all 40 KiB of each entry).
    let mut raw = std::fs::read(&archive).unwrap();
    let mut pos = 0usize;
    let mut flipped = 0usize;
    while let Some(rel) = raw[pos..].windows(4).position(|w| w == [0x50, 0x4B, 0x03, 0x04]) {
        let header_off = pos + rel;
        let name_len = u16::from_le_bytes([raw[header_off + 26], raw[header_off + 27]]) as usize;
        let extra_len = u16::from_le_bytes([raw[header_off + 28], raw[header_off + 29]]) as usize;
        let data_off = header_off + 30 + name_len + extra_len;
        if data_off < raw.len() {
            raw[data_off] ^= 0xFF;
            flipped += 1;
        }
        pos = data_off.saturating_add(1);
    }
    assert_eq!(flipped, 4);
    std::fs::write(&archive, &raw).unwrap();

    // 4 x 40 KiB = 160 KiB > max_total_size (100 KiB). Even though every entry
    // fails CRC32, accounting bytes read must trip LimitExceeded!
    let limits = Limits {
        max_entry_size: 1024 * 1024,
        max_total_size: 100 * 1024,
        read_budget: 100 * 1024,
        ..Limits::default()
    };
    let out = dir.path().join("out");
    // Round 4: extract aborts immediately on the first CRC32 mismatch instead of
    // silently swallowing it (so delete-after-extract can never lose user data).
    let extract_err = backend::extract(&archive, &out, Format::Zip, &limits);
    assert!(
        extract_err.is_err(),
        "extract must fail on CRC32 mismatch, got {extract_err:?}"
    );
    // test_archive continues scanning across corrupt entries to collect all
    // failures, and must still account bytes read against the budget.
    let test_err = backend::test_archive(&archive, Format::Zip, &limits);
    assert!(
        matches!(test_err, Err(ArchiveError::LimitExceeded(_))),
        "repeated CRC-failing entries in test_archive must still hit LimitExceeded, got {test_err:?}"
    );
}

// ---------------------------------------------------------------------------
// 1.7 — High-level 7z compression roundtrip with capped LZMA2 MT memory
// ---------------------------------------------------------------------------

#[test]
fn sevenz_high_level_compression_roundtrip() {
    let dir = tempdir().unwrap();
    let src = make_sample_tree(dir.path());
    let archive = dir.path().join("lvl9.7z");
    backend::compress(
        &[src],
        &archive,
        Format::SevenZ,
        &Limits::default(),
        &CompressionOptions {
            level: Some(9),
            encrypt_header: false,
            split_size_bytes: None,
        },
    )
    .unwrap();
    let out = dir.path().join("out");
    backend::extract(&archive, &out, Format::SevenZ, &Limits::default()).unwrap();
    assert_eq!(
        std::fs::read(out.join("sample/hello.txt")).unwrap(),
        b"hello round2 needle\nsecond line\n"
    );
}

// ---------------------------------------------------------------------------
// 1.8 — Split ZIP rollback & stale tail cleanup
// ---------------------------------------------------------------------------

#[test]
fn split_zip_removes_stale_tail_volumes() {
    let dir = tempdir().unwrap();
    let dest = dir.path().join("split.zip");

    // First create a larger incompressible payload -> ~5 split parts at 64 KiB.
    let big = dir.path().join("big.bin");
    let mut rng_state: u64 = 0x9E37_79B9_7F4A_7C15;
    let mut big_bytes = vec![0u8; 300 * 1024];
    for b in &mut big_bytes {
        rng_state = rng_state.wrapping_mul(6364136223846793005).wrapping_add(1);
        *b = (rng_state >> 33) as u8;
    }
    std::fs::write(&big, &big_bytes).unwrap();
    backend::compress(
        &[big],
        &dest,
        Format::Zip,
        &Limits::default(),
        &CompressionOptions {
            level: Some(1),
            encrypt_header: false,
            split_size_bytes: Some(64 * 1024),
        },
    )
    .unwrap();
    assert!(dir.path().join("split.zip.004").is_file());
    assert!(dir.path().join("split.zip.005").is_file());

    // Now overwrite with a smaller 2-part split archive (~100 KiB).
    let small = dir.path().join("small.bin");
    std::fs::write(&small, &big_bytes[..100 * 1024]).unwrap();
    backend::compress(
        &[small],
        &dest,
        Format::Zip,
        &Limits::default(),
        &CompressionOptions {
            level: Some(1),
            encrypt_header: false,
            split_size_bytes: Some(64 * 1024),
        },
    )
    .unwrap();

    assert!(dir.path().join("split.zip.001").is_file());
    assert!(dir.path().join("split.zip.002").is_file());
    assert!(!dir.path().join("split.zip.003").exists());
    assert!(!dir.path().join("split.zip.004").exists());
    assert!(!dir.path().join("split.zip.005").exists());

    let out = dir.path().join("out");
    backend::extract(&dir.path().join("split.zip.001"), &out, Format::Zip, &Limits::default())
        .unwrap();
    assert_eq!(std::fs::read(out.join("small.bin")).unwrap().len(), 100 * 1024);
}

#[test]
fn split_zip_rolls_back_committed_parts_on_midway_failure() {
    let dir = tempdir().unwrap();
    let dest = dir.path().join("rollback.zip");

    let big = dir.path().join("data.bin");
    let mut rng_state: u64 = 0x1234_5678_9ABC_DEF0;
    let mut data = vec![0u8; 150 * 1024];
    for b in &mut data {
        rng_state = rng_state.wrapping_mul(6364136223846793005).wrapping_add(1);
        *b = (rng_state >> 33) as u8;
    }
    std::fs::write(&big, &data).unwrap();

    // Place a non-empty directory at rollback.zip.002 so renaming part 2 fails!
    let blocker = dir.path().join("rollback.zip.002");
    std::fs::create_dir_all(&blocker).unwrap();
    std::fs::write(blocker.join("keep"), b"x").unwrap();

    let res = backend::compress(
        &[big],
        &dest,
        Format::Zip,
        &Limits::default(),
        &CompressionOptions {
            level: Some(1),
            encrypt_header: false,
            split_size_bytes: Some(64 * 1024),
        },
    );
    assert!(res.is_err(), "commit over non-empty dir must fail");
    assert!(
        !dir.path().join("rollback.zip.001").exists(),
        "already-committed part .001 must be rolled back on failure"
    );
}

// ---------------------------------------------------------------------------
// 1.9 — Full HMAC password verification beyond 64 KiB
// ---------------------------------------------------------------------------

#[test]
fn zip_verify_password_checks_full_hmac_beyond_64k() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("large_secret.bin");
    // 200 KiB incompressible data (> 64 KiB so old 64 KiB cap missed EOF HMAC!).
    let mut rng_state: u64 = 0xDEAD_BEEF_CAFE_BABE;
    let mut data = vec![0u8; 200 * 1024];
    for b in &mut data {
        rng_state = rng_state.wrapping_mul(6364136223846793005).wrapping_add(1);
        *b = (rng_state >> 33) as u8;
    }
    std::fs::write(&src, &data).unwrap();

    let archive = dir.path().join("aes.zip");
    let pw = "aes-hmac-password";
    backend::compress_with_password(
        &[src],
        &archive,
        Format::Zip,
        &Limits::default(),
        pw,
        &CompressionOptions::default(),
    )
    .unwrap();

    // Sanity check: unmodified archive verifies cleanly.
    backend::list_detailed_with_password(&archive, Format::Zip, pw).unwrap();

    // Tamper with a byte near the end of the encrypted entry (> 150 KiB in),
    // leaving the 2-byte PVV intact at the start of the entry!
    let mut raw = std::fs::read(&archive).unwrap();
    raw[180 * 1024] ^= 0x55;
    std::fs::write(&archive, &raw).unwrap();

    let err = backend::list_detailed_with_password(&archive, Format::Zip, pw);
    assert!(
        matches!(err, Err(ArchiveError::WrongPassword(_))),
        "tampered AES payload/HMAC beyond 64 KiB must fail verification, got {err:?}"
    );
}
