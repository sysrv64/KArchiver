#![no_main]
use karchiver_rs::{backend, Format, Limits};
use libfuzzer_sys::fuzz_target;
use std::fs;

// Only newly created, bounded, ordinary inputs; no user files or untrusted paths.
const FORMATS: &[Format] = &[Format::Zip, Format::SevenZ, Format::Tar, Format::TarGz,
    Format::TarBz2, Format::TarXz, Format::TarZst, Format::TarLz4, Format::Rar,
    Format::Gzip, Format::Bzip2, Format::Xz, Format::Zstd, Format::Lz4];

fuzz_target!(|data: &[u8]| {
    let Some((&selector, payload)) = data.split_first() else { return; };
    if payload.len() > 8192 { return; }
    let format = FORMATS[selector as usize % FORMATS.len()];
    let dir = tempfile::tempdir().expect("isolated input directory");
    // The original content and empty/nested entries provide a strict lossless oracle.
    let src = if format.is_single_stream() { dir.path().join("item.bin") } else { dir.path().join("tree") };
    if format.is_single_stream() {
        fs::write(&src, payload).unwrap();
    } else {
        fs::create_dir_all(src.join("nested")).unwrap();
        fs::write(src.join("payload.bin"), payload).unwrap();
        fs::write(src.join("nested/empty.txt"), b"").unwrap();
        fs::write(src.join("nested/данные space.txt"), b"roundtrip fixture").unwrap();
    }
    // Single-stream backends may derive names from the archive basename.
    let stem = if format.is_single_stream() { "item.bin" } else { "archive" };
    let archive = dir.path().join(format!("{stem}.{}", format.label()));
    let limits = Limits { max_entry_size: 1024 * 1024, max_total_size: 2 * 1024 * 1024,
        max_entries: 32, max_compression_ratio: 1000, read_budget: 8 * 1024 * 1024 };
    let options = backend::CompressionOptions { level: Some(1), ..Default::default() };
    backend::compress(&[src.clone()], &archive, format, &limits, &options).unwrap();
    assert!(archive.metadata().unwrap().len() > 0);
    let report = backend::test_archive(&archive, format, &limits).unwrap();
    assert!(report.ok(), "generated archive did not verify: {format:?}");
    let out = dir.path().join("extracted");
    backend::extract(&archive, &out, format, &limits).unwrap();
    if format.is_single_stream() {
        assert_eq!(fs::read(out.join("item.bin")).unwrap(), payload);
        assert_eq!(fs::read_dir(&out).unwrap().count(), 1);
    } else {
        assert_eq!(fs::read(out.join("tree/payload.bin")).unwrap(), payload);
        assert_eq!(fs::read(out.join("tree/nested/empty.txt")).unwrap(), b"");
        assert_eq!(fs::read(out.join("tree/nested/данные space.txt")).unwrap(), b"roundtrip fixture");
        assert_eq!(fs::read_dir(out.join("tree")).unwrap().count(), 2);
        assert_eq!(fs::read_dir(out.join("tree/nested")).unwrap().count(), 2);
        assert_eq!(fs::read_dir(&out).unwrap().count(), 1);
    }
});
