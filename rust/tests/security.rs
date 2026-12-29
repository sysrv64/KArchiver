use std::fs;
use std::io::Write;
use std::path::Path;

use karchiver_rs::backend;
use karchiver_rs::format::Format;
use karchiver_rs::io_util::{Limits, sanitize_entry_name};
use tempfile::tempdir;

fn make_zip_with_entry(path: &Path, entry_name: &str, data: &[u8]) {
    let file = fs::File::create(path).unwrap();
    let mut zip = zip::ZipWriter::new(file);
    let opts = zip::write::SimpleFileOptions::default();
    zip.start_file(entry_name, opts).unwrap();
    zip.write_all(data).unwrap();
    zip.finish().unwrap();
}

#[test]
fn rejects_all_path_traversal_variants() {
    for bad in [
        "../escape.txt",
        "a/../../escape.txt",
        "..\\escape.txt",
        "a\\..\\..\\escape.txt",
        "/etc/passwd",
        "\\Windows\\System32\\cmd.exe",
        "C:evil.txt",
        "./x:x",
        "././C:/evil.txt",
        ".\\C:\\evil.txt",
        "dir/file\0.txt",
        "",
    ] {
        assert!(
            sanitize_entry_name(bad).is_err(),
            "expected security rejection for {bad:?}"
        );
    }
}

#[test]
fn corrupt_xz_tar_test_does_not_hang_on_failed_lzma2_header() {
    // Regression for fuzz timeout: valid XZ stream + block header followed by
    // an LZMA2 chunk header (0xE0) whose props decode fails; subsequent reads
    // must fuse instead of spinning inside lzma_rust2::Lzma2Reader::read.
    let dir = tempdir().unwrap();
    let archive = dir.path().join("corrupt.tar.xz");
    let mut payload = vec![
        0xfd, 0x37, 0x7a, 0x58, 0x5a, 0x00, 0x00, 0x04, 0xe6, 0xd6, 0xb4, 0x46, // XZ stream header
        0x02, 0x00, 0x21, 0x01, 0x16, 0x00, 0x00, 0x00, 0x74, 0x2f, 0xe5, 0xa3, // XZ block header
        0xe0, 0x27, 0x65, 0x64, 0x20, 0x74, 0x6f, // LZMA2 chunk with invalid props / truncated RC
    ];
    payload.extend_from_slice(&[0u8; 32]);
    fs::write(&archive, &payload).unwrap();
    let report = backend::test_archive(&archive, Format::TarXz, &Limits::default()).unwrap();
    assert!(!report.ok(), "corrupt tar.xz must report test failure");
}

#[test]
fn rejects_zip_bomb_compression_ratio() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("bomb.zip");
    let zeros = vec![0u8; 2 * 1024 * 1024];
    make_zip_with_entry(&archive, "zeros.bin", &zeros);

    let strict_limits = Limits {
        max_compression_ratio: 50,
        ..Default::default()
    };
    let out = dir.path().join("out");
    let res = backend::extract(&archive, &out, Format::Zip, &strict_limits);
    assert!(res.is_err(), "zip bomb ratio guard must reject 1000:1 entry");
}

#[test]
fn rejects_total_extracted_bytes_overflow() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("big.zip");
    let payload = vec![b'A'; 512 * 1024];
    make_zip_with_entry(&archive, "big.bin", &payload);

    let strict_limits = Limits {
        max_total_size: 128 * 1024,
        ..Default::default()
    };
    let out = dir.path().join("out");
    let res = backend::extract(&archive, &out, Format::Zip, &strict_limits);
    assert!(res.is_err(), "max_total_size must abort oversized extraction");
}

#[test]
fn rejects_tar_parent_traversal() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("evil.tar");
    {
        let file = fs::File::create(&archive).unwrap();
        let mut builder = tar::Builder::new(file);
        let mut header = tar::Header::new_gnu();
        let data = b"escaped";
        header.set_size(data.len() as u64);
        header.set_mode(0o644);
        let raw = header.as_mut_bytes();
        let bad_name = b"../tar_escape.txt";
        raw[..bad_name.len()].copy_from_slice(bad_name);
        header.set_cksum();
        builder.append(&header, &data[..]).unwrap();
        builder.finish().unwrap();
    }

    let out = dir.path().join("out");
    let res = backend::extract(&archive, &out, Format::Tar, &Limits::default());
    assert!(res.is_err(), "tar traversal must be rejected");
    assert!(!dir.path().join("tar_escape.txt").exists());
}

#[test]
fn rejects_write_through_existing_symlink() {
    let dir = tempdir().unwrap();
    let outside = dir.path().join("outside");
    fs::create_dir_all(&outside).unwrap();
    let out = dir.path().join("out");
    fs::create_dir_all(&out).unwrap();
    #[cfg(unix)]
    std::os::unix::fs::symlink(&outside, out.join("link")).unwrap();

    let archive = dir.path().join("sym.zip");
    make_zip_with_entry(&archive, "link/pwned.txt", b"boom");

    let res = backend::extract(&archive, &out, Format::Zip, &Limits::default());
    assert!(res.is_err(), "extracting through pre-existing symlink must fail");
    assert!(!outside.join("pwned.txt").exists());
}
