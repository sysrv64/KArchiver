//! Host tests of the same descriptor-only Sift entry point used by worker JNI.
#![cfg(all(feature = "isolated-zip-inspection", target_os = "linux"))]

use karchiver_rs::{
    ArchiveError,
    sift::{MAX_ISOLATED_QUERY_BYTES, scan_isolated_fd, scan_json},
};
use serde_json::{Value, json};
use std::io::{Seek, SeekFrom};
use std::{
    fs::{File, OpenOptions},
    io::{Cursor, Write},
    os::fd::AsRawFd,
    path::Path,
    sync::atomic::AtomicBool,
};

const CONTENT: &[u8] = "alpha\nПривет beta\n".as_bytes();
const NAME: &str = "docs/ordinary.txt";

fn zip(path: &Path) {
    let mut writer = zip::ZipWriter::new(File::create(path).unwrap());
    writer
        .start_file(
            NAME,
            zip::write::SimpleFileOptions::default()
                .compression_method(zip::CompressionMethod::Deflated),
        )
        .unwrap();
    writer.write_all(CONTENT).unwrap();
    writer.finish().unwrap();
}

fn tar(path: &Path) {
    let mut writer = tar::Builder::new(File::create(path).unwrap());
    let mut header = tar::Header::new_gnu();
    header.set_size(CONTENT.len() as u64);
    header.set_mode(0o644);
    header.set_mtime(1200);
    header.set_cksum();
    writer
        .append_data(&mut header, NAME, Cursor::new(CONTENT))
        .unwrap();
    writer.finish().unwrap();
}

fn sevenz(path: &Path) {
    let options = zesven::WriteOptions::new()
        .method(zesven::codec::CodecMethod::Lzma2)
        .level_clamped(1)
        .solid();
    let mut writer = zesven::Writer::create_path(path).unwrap().options(options);
    writer
        .add_bytes(zesven::ArchivePath::new(NAME).unwrap(), CONTENT)
        .unwrap();
    let _ = writer.finish().unwrap();
}

#[test]
fn ordinary_zip_tar_and_7z_match_the_existing_scanner() {
    let temp = tempfile::tempdir().unwrap();
    for (ext, fixture) in [("zip", zip as fn(&Path)), ("tar", tar), ("7z", sevenz)] {
        let hint = format!("ordinary.{ext}");
        let path = temp.path().join(&hint);
        fixture(&path);
        let original = std::fs::read(&path).unwrap();
        let mut file = File::open(&path).unwrap();
        file.seek(SeekFrom::Start(5)).unwrap();
        let cancel = AtomicBool::new(false);
        let request = json!({"needles":["привет", "alpha"], "includeIndex":true}).to_string();
        let mut output = vec![0; 64 * 1024];
        let bytes =
            scan_isolated_fd(file.as_raw_fd(), &hint, &request, &cancel, &mut output).unwrap();
        assert_eq!(file.stream_position().unwrap(), 5, "{hint} Sift cursor");
        let isolated: Value = serde_json::from_slice(&output[..bytes]).unwrap();
        let ordinary: Value = serde_json::from_str(
            &scan_json(File::open(&path).unwrap(), &hint, &request, &cancel).unwrap(),
        )
        .unwrap();
        assert_eq!(isolated, ordinary, "{hint}");
        assert_eq!(isolated["matches"].as_array().unwrap().len(), 2, "{hint}");
        assert_eq!(isolated["entries"][0]["name"], NAME, "{hint}");
        assert_eq!(std::fs::read(&path).unwrap(), original);
    }
}

#[test]
fn isolated_requires_read_only_fd_and_complete_bounded_json() {
    let temp = tempfile::tempdir().unwrap();
    let hint = "ordinary.zip";
    let path = temp.path().join(hint);
    zip(&path);
    let writable = OpenOptions::new()
        .read(true)
        .write(true)
        .open(&path)
        .unwrap();
    let file = File::open(&path).unwrap();
    let cancel = AtomicBool::new(false);
    let request = r#"{"includeIndex":true}"#;
    let mut output = [0; 1024];
    assert!(matches!(
        scan_isolated_fd(writable.as_raw_fd(), hint, request, &cancel, &mut output),
        Err(ArchiveError::Security(_))
    ));
    assert!(scan_isolated_fd(-1, hint, request, &cancel, &mut output).is_err());
    assert!(matches!(
        scan_isolated_fd(
            file.as_raw_fd(),
            hint,
            &" ".repeat(MAX_ISOLATED_QUERY_BYTES + 1),
            &cancel,
            &mut output
        ),
        Err(ArchiveError::LimitExceeded(_))
    ));
    let mut short = [0; 16];
    assert!(matches!(
        scan_isolated_fd(file.as_raw_fd(), hint, request, &cancel, &mut short),
        Err(ArchiveError::LimitExceeded(_))
    ));
    assert_eq!(short, [0; 16]);
    let cancel = AtomicBool::new(true);
    assert!(matches!(
        scan_isolated_fd(file.as_raw_fd(), hint, request, &cancel, &mut output),
        Err(ArchiveError::Cancelled)
    ));
}

#[test]
fn ordinary_compressed_tar_single_stream_and_rar_fixtures_match() {
    use karchiver_rs::{
        Format, Limits,
        backend::{self, CompressionOptions},
    };
    let temp = tempfile::tempdir().unwrap();
    let source = temp.path().join("ordinary.txt");
    std::fs::write(&source, CONTENT).unwrap();
    for format in [
        Format::TarGz,
        Format::TarBz2,
        Format::TarXz,
        Format::TarZst,
        Format::TarLz4,
        Format::Gzip,
        Format::Bzip2,
        Format::Xz,
        Format::Zstd,
        Format::Lz4,
        Format::Rar,
    ] {
        let hint = format!("ordinary.txt.{}", format.label());
        let path = temp.path().join(&hint);
        backend::compress(
            std::slice::from_ref(&source),
            &path,
            format,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();
        let original = std::fs::read(&path).unwrap();
        let mut file = File::open(&path).unwrap();
        file.seek(SeekFrom::Start(5)).unwrap();
        let cancel = AtomicBool::new(false);
        let request = json!({"needles":["привет", "alpha"], "includeIndex":true}).to_string();
        let mut output = vec![0; 64 * 1024];
        let bytes = scan_isolated_fd(file.as_raw_fd(), &hint, &request, &cancel, &mut output)
            .unwrap_or_else(|error| panic!("{format:?}: {error}"));
        assert_eq!(file.stream_position().unwrap(), 5, "{hint} Sift cursor");
        let isolated: Value = serde_json::from_slice(&output[..bytes]).unwrap();
        let ordinary: Value = serde_json::from_str(
            &scan_json(File::open(&path).unwrap(), &hint, &request, &cancel).unwrap(),
        )
        .unwrap();
        assert_eq!(isolated, ordinary, "{hint}");
        assert_eq!(
            isolated["matches"].as_array().unwrap().len(),
            2,
            "{hint}: {isolated}"
        );
        assert_eq!(isolated["entries"][0]["name"], "ordinary.txt", "{hint}");
        assert_eq!(std::fs::read(&path).unwrap(), original);
    }
}

#[test]
fn many_small_zip_entries_do_not_exhaust_sift_read_budget() {
    let temp = tempfile::tempdir().unwrap();
    let hint = "foreground.zip";
    let path = temp.path().join(hint);
    let token = "foreground-content-marker";
    {
        let mut writer = zip::ZipWriter::new(File::create(&path).unwrap());
        let opts = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Deflated);
        for i in 0..256 {
            writer.start_file(format!("notes/item-{i}.txt"), opts).unwrap();
            let text = if i == 255 {
                format!("ordinary note {i}\n{token}")
            } else {
                format!("ordinary note {i}\n")
            };
            writer.write_all(text.as_bytes()).unwrap();
        }
        writer.finish().unwrap();
    }
    let request =
        json!({"needles":[token],"includeIndex":true,"hideHidden":true,"totalBytes":65536})
            .to_string();
    let mut file = File::open(&path).unwrap();
    file.seek(SeekFrom::Start(5)).unwrap();
    let cancel = AtomicBool::new(false);
    let mut output = vec![0; 128 * 1024];
    let bytes = scan_isolated_fd(file.as_raw_fd(), hint, &request, &cancel, &mut output).unwrap();
    assert_eq!(file.stream_position().unwrap(), 5);
    let isolated: Value = serde_json::from_slice(&output[..bytes]).unwrap();
    let ordinary: Value = serde_json::from_str(
        &scan_json(File::open(&path).unwrap(), hint, &request, &cancel).unwrap(),
    )
    .unwrap();
    assert_eq!(isolated, ordinary);
    assert_eq!(isolated["entries"].as_array().unwrap().len(), 256);
    assert_eq!(isolated["truncated"], false);
    assert_eq!(isolated["skippedLimit"], 0);
    let matches = isolated["matches"].as_array().unwrap();
    assert_eq!(matches.len(), 1);
    assert_eq!(matches[0]["name"], "notes/item-255.txt");
}

#[test]
fn foreground_zip64_catalog_and_background_search_have_independent_limits() {
    use karchiver_rs::backend::inspection::{MAX_ENTRIES, MAX_RESULT_BYTES, inspect_set};
    let temp = tempfile::tempdir().unwrap();
    let hint = "many.zip";
    let path = temp.path().join(hint);
    let opts = zip::write::SimpleFileOptions::default()
        .compression_method(zip::CompressionMethod::Stored);
    let mut output = vec![0; MAX_RESULT_BYTES];
    assert_eq!(MAX_ENTRIES, 65_536);
    for count in [MAX_ENTRIES, MAX_ENTRIES + 1] {
        let mut writer = zip::ZipWriter::new(std::io::BufWriter::new(File::create(&path).unwrap()));
        for i in 0..count {
            writer.start_file(format!("notes/{i}.txt"), opts).unwrap();
        }
        writer.finish().unwrap().flush().unwrap();
        let file = File::open(&path).unwrap();
        let fd = file.as_raw_fd();
        let result = inspect_set(&[fd], hint, b"", &mut output);
        if count > MAX_ENTRIES {
            assert!(matches!(result, Err(ArchiveError::LimitExceeded(_))));
            continue;
        }
        result.unwrap();
        assert_eq!(u32::from_be_bytes(output[6..10].try_into().unwrap()) as usize, count);
        let request = r#"{"includeIndex":true,"needles":[]}"#;
        let len = scan_isolated_fd(fd, hint, request, &AtomicBool::new(false), &mut output).unwrap();
        let report: Value = serde_json::from_slice(&output[..len]).unwrap();
        assert_eq!(report["truncated"], true);
        assert_eq!(report["skippedLimit"], 1);
        assert_eq!(report["entries"], json!([]));
    }
}
