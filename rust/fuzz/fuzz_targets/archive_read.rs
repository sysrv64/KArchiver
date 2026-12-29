#![no_main]
use karchiver_rs::{backend, lowspace, sift, Format, Limits};
use libfuzzer_sys::fuzz_target;
use std::{fs, sync::atomic::AtomicBool};

// Read-only robustness testing: generated archive fixture bytes and mutations are
// never extracted, published, reclaimed, or passed to external applications.
const FORMATS: &[Format] = &[Format::Zip, Format::SevenZ, Format::Tar, Format::TarGz,
    Format::TarBz2, Format::TarXz, Format::TarZst, Format::TarLz4, Format::Rar,
    Format::Gzip, Format::Bzip2, Format::Xz, Format::Zstd, Format::Lz4];

fuzz_target!(|data: &[u8]| {
    let Some((&selector, payload)) = data.split_first() else { return; };
    if payload.len() > 65536 { return; }
    let format = FORMATS[selector as usize % FORMATS.len()];
    let dir = tempfile::tempdir().unwrap();
    let file = dir.path().join(format!("input.{}", format.label()));
    fs::write(&file, payload).unwrap();
    let limits = Limits { max_entry_size: 1024 * 1024, max_total_size: 2 * 1024 * 1024,
        max_entries: 64, max_compression_ratio: 1000, read_budget: 16 * 1024 * 1024 };
    // Parse failures are expected. Panics, sanitizer findings and timeouts fail the run.
    let _ = backend::list_detailed(&file, format);
    if let Ok(report) = backend::test_archive(&file, format, &limits) {
        assert!(report.failures.len() <= backend::MAX_TEST_FAILURES);
    }
    let query = r#"{"needles":["fixture"],"memberBytes":65536,"totalBytes":262144,"includeIndex":true}"#;
    if let Ok(result) = sift::scan_json(fs::File::open(&file).unwrap(), file.to_str().unwrap(), query, &AtomicBool::new(false)) {
        assert!(serde_json::from_str::<serde_json::Value>(&result).is_ok());
    }
    let plan_limits = lowspace::LowSpaceLimits { max_entries: 64, max_entry_bytes: 1024 * 1024,
        max_total_bytes: 2 * 1024 * 1024, writer_threads: 1, ..Default::default() };
    let _ = lowspace::inspect_lowspace(&file, &plan_limits);
    assert_eq!(fs::read(&file).unwrap(), payload, "read-only operations changed original input");
});
