use std::fs;
use std::path::Path;

use karchiver_rs::backend;
use karchiver_rs::backend::CompressionOptions;
use karchiver_rs::error::ArchiveError;
use karchiver_rs::format::Format;
use karchiver_rs::io_util::Limits;
use tempfile::tempdir;

fn make_tree(root: &Path) {
    fs::create_dir_all(root.join("sub")).unwrap();
    fs::write(root.join("hello.txt"), b"hello split zip").unwrap();
    fs::write(root.join("sub/nested.bin"), [10u8, 20, 30, 40, 250]).unwrap();
    fs::write(root.join("sub/empty.txt"), b"").unwrap();
}

fn build_zip_bytes(dir: &Path) -> Vec<u8> {
    let src = dir.join("src");
    make_tree(&src);
    let dest = dir.join("orig.zip");
    backend::compress(
        &[src],
        &dest,
        Format::Zip,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    fs::read(&dest).unwrap()
}

fn thirds(bytes: &[u8]) -> [&[u8]; 3] {
    let a = bytes.len() / 3;
    let b = 2 * bytes.len() / 3;
    [&bytes[..a], &bytes[a..b], &bytes[b..]]
}

fn assert_names(path: &Path) {
    let names = backend::list(path, Format::Zip).unwrap();
    assert!(names.iter().any(|e| e.ends_with("hello.txt")));
    assert!(names.iter().any(|e| e.ends_with("nested.bin")));
    let detailed = backend::list_detailed(path, Format::Zip).unwrap();
    assert_eq!(detailed.entries.len(), names.len());
    let report = backend::test_archive(path, Format::Zip, &Limits::default()).unwrap();
    assert!(report.ok(), "failures: {:?}", report.failures);
}

fn assert_tree(out: &Path) {
    let root = out.join("src");
    assert_eq!(
        fs::read_to_string(root.join("hello.txt")).unwrap(),
        "hello split zip"
    );
    assert_eq!(
        fs::read(root.join("sub/nested.bin")).unwrap(),
        [10u8, 20, 30, 40, 250]
    );
    assert_eq!(fs::read(root.join("sub/empty.txt")).unwrap(), b"");
}

#[test]
fn classic_split_list_test_extract_roundtrip() {
    let dir = tempdir().unwrap();
    let bytes = build_zip_bytes(dir.path());
    let [p1, p2, p3] = thirds(&bytes);
    fs::write(dir.path().join("arch.z01"), p1).unwrap();
    fs::write(dir.path().join("arch.z02"), p2).unwrap();
    fs::write(dir.path().join("arch.zip"), p3).unwrap();
    let via_final = dir.path().join("arch.zip");
    let via_first = dir.path().join("arch.z01");
    let via_middle = dir.path().join("arch.z02");
    assert_names(&via_final);
    assert_names(&via_first);
    assert_names(&via_middle);
    let out = dir.path().join("out");
    backend::extract(&via_first, &out, Format::Zip, &Limits::default()).unwrap();
    assert_tree(&out);
    let out2 = dir.path().join("out2");
    backend::extract(&via_final, &out2, Format::Zip, &Limits::default()).unwrap();
    assert_tree(&out2);
}

#[test]
fn dotted_split_list_test_extract_roundtrip() {
    let dir = tempdir().unwrap();
    let bytes = build_zip_bytes(dir.path());
    let [p1, p2, p3] = thirds(&bytes);
    fs::write(dir.path().join("arch.zip.001"), p1).unwrap();
    fs::write(dir.path().join("arch.zip.002"), p2).unwrap();
    fs::write(dir.path().join("arch.zip.003"), p3).unwrap();
    let via_first = dir.path().join("arch.zip.001");
    let via_last = dir.path().join("arch.zip.003");
    assert_names(&via_first);
    assert_names(&via_last);
    let out = dir.path().join("out");
    backend::extract(&via_first, &out, Format::Zip, &Limits::default()).unwrap();
    assert_tree(&out);
}

#[test]
fn classic_split_missing_middle_names_file() {
    let dir = tempdir().unwrap();
    let bytes = build_zip_bytes(dir.path());
    let [p1, _, p3] = thirds(&bytes);
    fs::write(dir.path().join("arch.z01"), p1).unwrap();
    fs::write(dir.path().join("arch.z03"), p3).unwrap();
    fs::write(dir.path().join("arch.zip"), b"tail").unwrap();
    let err = backend::list(&dir.path().join("arch.z01"), Format::Zip).unwrap_err();
    assert!(err.to_string().contains(".z02"), "unexpected error: {err}");
}

#[test]
fn classic_split_missing_final_names_file() {
    let dir = tempdir().unwrap();
    let bytes = build_zip_bytes(dir.path());
    let [p1, p2, _] = thirds(&bytes);
    fs::write(dir.path().join("arch.z01"), p1).unwrap();
    fs::write(dir.path().join("arch.z02"), p2).unwrap();
    let err = backend::list(&dir.path().join("arch.z01"), Format::Zip).unwrap_err();
    assert!(
        err.to_string().contains("arch.zip"),
        "unexpected error: {err}"
    );
}

#[test]
fn dotted_split_missing_middle_names_file() {
    let dir = tempdir().unwrap();
    let bytes = build_zip_bytes(dir.path());
    let [p1, _, p3] = thirds(&bytes);
    fs::write(dir.path().join("arch.zip.001"), p1).unwrap();
    fs::write(dir.path().join("arch.zip.003"), p3).unwrap();
    let err = backend::list(&dir.path().join("arch.zip.001"), Format::Zip).unwrap_err();
    assert!(err.to_string().contains(".002"), "unexpected error: {err}");
}

#[test]
fn split_parse_failure_reports_multidisk_unsupported() {
    let dir = tempdir().unwrap();
    fs::write(dir.path().join("arch.z01"), b"garbage bytes").unwrap();
    fs::write(dir.path().join("arch.zip"), b"more garbage bytes").unwrap();
    let err = backend::list(&dir.path().join("arch.z01"), Format::Zip).unwrap_err();
    assert!(
        matches!(err, ArchiveError::Unsupported(_)),
        "unexpected error: {err:?}"
    );
    assert!(
        err.to_string().contains("multi-disk"),
        "unexpected error: {err}"
    );
    let err2 = backend::extract(
        &dir.path().join("arch.z01"),
        &dir.path().join("out"),
        Format::Zip,
        &Limits::default(),
    )
    .unwrap_err();
    assert!(
        matches!(err2, ArchiveError::Unsupported(_)),
        "unexpected error: {err2:?}"
    );
}

#[test]
fn split_extension_routes_to_zip() {
    assert_eq!(Format::from_extension("arch.z01"), Some(Format::Zip));
    assert_eq!(Format::from_extension("arch.z02"), Some(Format::Zip));
    assert_eq!(Format::from_extension("arch.zip.001"), Some(Format::Zip));
    assert_eq!(Format::from_extension("arch.zip"), Some(Format::Zip));
    assert_eq!(Format::from_extension("arch.7z"), Some(Format::SevenZ));
}

fn pseudo_random_bytes(len: usize) -> Vec<u8> {
    let mut state: u64 = 0x9E37_79B9_7F4A_7C15;
    let mut out = Vec::with_capacity(len);
    for _ in 0..len {
        state = state.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
        out.push((state >> 56) as u8);
    }
    out
}

#[test]
fn create_split_zip_roundtrip_extract() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("payload");
    fs::create_dir_all(src.join("nested")).unwrap();
    let blob = pseudo_random_bytes(160 * 1024);
    fs::write(src.join("nested/data.bin"), &blob).unwrap();
    fs::write(src.join("note.txt"), b"split creation roundtrip").unwrap();

    let dest = dir.path().join("split_out.zip");
    let chunk = 64 * 1024;
    let opts = CompressionOptions {
        level: Some(1),
        split_size_bytes: Some(chunk),
        ..Default::default()
    };
    backend::compress(&[src], &dest, Format::Zip, &Limits::default(), &opts).unwrap();

    let p001 = dir.path().join("split_out.zip.001");
    let p002 = dir.path().join("split_out.zip.002");
    let p003 = dir.path().join("split_out.zip.003");
    assert!(p001.exists(), "expected split_out.zip.001 to be created");
    assert!(p002.exists(), "expected split_out.zip.002 to be created");
    assert!(p003.exists(), "expected split_out.zip.003 to be created");
    assert!(!dest.exists(), "split raw ZIP must not leave bare split_out.zip");
    assert_eq!(fs::metadata(&p001).unwrap().len(), chunk);
    assert_eq!(fs::metadata(&p002).unwrap().len(), chunk);

    let names = backend::list(&p001, Format::Zip).unwrap();
    assert!(names.iter().any(|n| n.ends_with("data.bin")));
    assert!(names.iter().any(|n| n.ends_with("note.txt")));

    let report = backend::test_archive(&p003, Format::Zip, &Limits::default()).unwrap();
    assert!(report.ok(), "failures: {:?}", report.failures);

    let out = dir.path().join("extracted");
    backend::extract(&p001, &out, Format::Zip, &Limits::default()).unwrap();
    assert_eq!(fs::read(out.join("payload/nested/data.bin")).unwrap(), blob);
    assert_eq!(
        fs::read_to_string(out.join("payload/note.txt")).unwrap(),
        "split creation roundtrip"
    );
}

#[test]
fn create_split_zip_rejects_over_100_parts_and_cleans_up() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("big.bin");
    // 102 * 64 KiB of incompressible data guarantees > 100 segments at 64 KiB each.
    let blob = pseudo_random_bytes(102 * 64 * 1024);
    fs::write(&src, &blob).unwrap();

    let out_dir = dir.path().join("out");
    fs::create_dir_all(&out_dir).unwrap();
    let dest = out_dir.join("too_many.zip");
    let opts = CompressionOptions {
        level: Some(1),
        split_size_bytes: Some(64 * 1024),
        ..Default::default()
    };
    let err = backend::compress(&[src], &dest, Format::Zip, &Limits::default(), &opts)
        .unwrap_err();
    assert!(
        matches!(err, ArchiveError::Invalid(_)),
        "expected Invalid, got {err:?}"
    );
    assert!(
        err.to_string().contains("100 parts"),
        "unexpected error message: {err}"
    );
    let leftovers: Vec<_> = fs::read_dir(&out_dir)
        .unwrap()
        .flatten()
        .map(|e| e.file_name())
        .collect();
    assert!(
        leftovers.is_empty(),
        "partial files must be deleted on >100 parts abort, found: {leftovers:?}"
    );
}

#[test]
fn create_split_zip_rejects_chunk_below_minimum() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("a.txt");
    fs::write(&src, b"hello").unwrap();
    let dest = dir.path().join("small.zip");
    let opts = CompressionOptions {
        split_size_bytes: Some(1024),
        ..Default::default()
    };
    let err = backend::compress(&[src], &dest, Format::Zip, &Limits::default(), &opts)
        .unwrap_err();
    assert!(matches!(err, ArchiveError::Invalid(_)));
}

#[test]
fn split_keeps_unrelated_numbered_notes_and_ignores_them_when_reopening() {
    let dir = tempdir().unwrap();
    let input = dir.path().join("input");
    fs::write(&input, pseudo_random_bytes(100 * 1024)).unwrap();
    let dest = dir.path().join("reports.zip");
    let year = dir.path().join("reports.zip.2026");
    fs::write(&year, b"archive notes").unwrap();
    let opts = CompressionOptions {
        split_size_bytes: Some(64 * 1024),
        ..CompressionOptions::default()
    };
    backend::compress(&[input], &dest, Format::Zip, &Limits::default(), &opts).unwrap();
    assert_eq!(fs::read(&year).unwrap(), b"archive notes");
    let names = backend::list(&dir.path().join("reports.zip.001"), Format::Zip).unwrap();
    assert_eq!(names, ["input"]);
}

#[test]
fn split_never_overwrites_a_selected_input_part() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("vacation.zip.001");
    let original = pseudo_random_bytes(100 * 1024);
    fs::write(&src, &original).unwrap();
    let opts = CompressionOptions {
        split_size_bytes: Some(64 * 1024),
        ..CompressionOptions::default()
    };
    let result = backend::compress(
        std::slice::from_ref(&src), &dir.path().join("vacation.zip"),
        Format::Zip, &Limits::default(), &opts,
    );
    assert!(result.is_err());
    assert!(fs::read(&src).unwrap() == original);
    assert!(!dir.path().join("vacation.zip.002").exists());
}

#[test]
fn split_refuses_to_erase_an_ambiguous_third_sibling() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("report");
    fs::write(&src, pseudo_random_bytes(100 * 1024)).unwrap();
    let dest = dir.path().join("batch.zip");
    let opts = CompressionOptions {
        split_size_bytes: Some(64 * 1024),
        ..CompressionOptions::default()
    };
    let write = || backend::compress(std::slice::from_ref(&src), &dest, Format::Zip, &Limits::default(), &opts);
    write().unwrap();
    let first = dir.path().join("batch.zip.001");
    let second = dir.path().join("batch.zip.002");
    let unrelated = dir.path().join("batch.zip.003");
    let a = fs::read(&first).unwrap();
    let b = fs::read(&second).unwrap();
    fs::write(&unrelated, "unrelated").unwrap();
    fs::write(&src, pseudo_random_bytes(120 * 1024)).unwrap();
    assert!(write().is_err());
    assert_eq!(fs::read_to_string(unrelated).unwrap(), "unrelated");
    assert!(fs::read(first).unwrap() == a);
    assert!(fs::read(second).unwrap() == b);
}
