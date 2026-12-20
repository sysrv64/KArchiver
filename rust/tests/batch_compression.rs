//! Exercise user selections across multiple folders via the public backend.
use std::fs;
use std::path::Path;

use karchiver_rs::backend::{self, CompressionOptions};
use karchiver_rs::format::Format;
use karchiver_rs::io_util::Limits;
use tempfile::tempdir;

fn check_selection(format: Format, output: &str) {
    let tmp = tempdir().unwrap();
    let root = tmp.path();
    for parent in ["a", "b", "c"] {
        fs::create_dir_all(root.join(parent).join("notes.old")).unwrap();
    }
    let mut sources = Vec::new();
    for (name, body) in [
        ("a/report.txt", "alpha"),
        ("b/report.txt", "beta"),
        ("c/report (1).txt", "reserved"),
    ] {
        let path = root.join(name);
        fs::write(&path, body).unwrap();
        sources.push(path);
    }
    for parent in ["a", "b"] {
        let folder = root.join(parent).join("notes.old");
        fs::write(folder.join("body"), parent).unwrap();
        sources.push(folder);
    }
    let dest = root.join(output);
    let limits = Limits::default();
    backend::compress(
        &sources,
        &dest,
        format,
        &limits,
        &CompressionOptions::default(),
    )
    .unwrap();
    let extracted = root.join("restored");
    backend::extract(&dest, &extracted, format, &limits).unwrap();
    for (name, body) in [
        ("report.txt", "alpha"),
        ("report (2).txt", "beta"),
        ("report (1).txt", "reserved"),
        ("notes.old/body", "a"),
        ("notes.old (1)/body", "b"),
    ] {
        assert_eq!(fs::read_to_string(extracted.join(name)).unwrap(), body);
    }
}

#[test]
fn zip_preserves_same_named_selections() {
    check_selection(Format::Zip, "batch.zip");
}

#[test]
fn tar_preserves_same_named_selections() {
    check_selection(Format::Tar, "batch.tar");
}

#[test]
fn seven_z_preserves_same_named_selections() {
    check_selection(Format::SevenZ, "batch.7z");
}

#[test]
fn rar_preserves_same_named_selections() {
    check_selection(Format::Rar, "batch.rar");
}

#[test]
fn long_multibyte_names_keep_their_suffix_inside_the_name_limit() {
    let tmp = tempdir().unwrap();
    let root = tmp.path();
    let name = format!("{}.txt", "界".repeat(83));
    let mut src = Vec::new();
    for dir in ["a", "b"] {
        fs::create_dir(root.join(dir)).unwrap();
        let path = root.join(dir).join(&name);
        fs::write(&path, dir).unwrap();
        src.push(path);
    }
    let entries = backend::collect_sources(&src, &[], &Limits::default()).unwrap();
    assert_eq!(entries[0].name, name);
    assert!(entries[1].name.len() <= 255);
    assert!(entries[1].name.ends_with(" (1).txt"));
}

#[test]
fn keep_both_reserves_case_variants_for_portable_extraction() {
    let tmp = tempdir().unwrap();
    let root = tmp.path();
    let mut src = Vec::new();
    for (dir, name) in [("a", "File"), ("b", "file"), ("c", "File (1)")] {
        fs::create_dir(root.join(dir)).unwrap();
        let path = root.join(dir).join(name);
        fs::write(&path, dir).unwrap();
        src.push(path);
    }
    let entries = backend::collect_sources(&src, &[], &Limits::default()).unwrap();
    assert_eq!(entries[1].name, "file (2)");
    assert_eq!(entries[2].name, "File (1)");
}

#[test]
fn legal_long_output_name_does_not_lengthen_the_temporary_leaf() {
    let tmp = tempdir().unwrap();
    let src = tmp.path().join("input.txt");
    fs::write(&src, "hello").unwrap();
    let dest = tmp.path().join(format!("{}.zip", "a".repeat(251)));
    backend::compress(
        &[src],
        &dest,
        Format::Zip,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    assert_eq!(backend::list(&dest, Format::Zip).unwrap(), ["input.txt"]);
}

fn assert_preserved(source: &Path, format: Format) {
    fs::write(source, "original bytes").unwrap();
    let result = backend::compress(
        &[source.to_owned()],
        source,
        format,
        &Limits::default(),
        &CompressionOptions::default(),
    );
    assert_eq!(
        fs::read_to_string(source).ok().as_deref(),
        Some("original bytes")
    );
    assert!(result.is_err());
}

#[test]
fn explicit_archive_output_as_input_is_rejected_before_writing() {
    let tmp = tempdir().unwrap();
    assert_preserved(&tmp.path().join("out.zip"), Format::Zip);
}

#[test]
fn explicit_single_stream_output_as_input_is_rejected_before_writing() {
    let tmp = tempdir().unwrap();
    assert_preserved(&tmp.path().join("out.gz"), Format::Gzip);
}

#[test]
fn archiving_into_a_selected_folder_still_excludes_only_the_output() {
    let tmp = tempdir().unwrap();
    let root = tmp.path().join("in");
    fs::create_dir(&root).unwrap();
    let dest = root.join("out.zip");
    fs::write(root.join("note"), "text").unwrap();
    fs::write(&dest, "previous archive").unwrap();
    backend::compress(
        &[root],
        &dest,
        Format::Zip,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    let names = backend::list(&dest, Format::Zip).unwrap();
    assert!(names.iter().any(|s| s == "in/note"));
    assert!(!names.iter().any(|s| s == "in/out.zip"));
}

#[test]
fn edits_do_not_guess_a_conflict_suffix_over_an_existing_entry() {
    let tmp = tempdir().unwrap();
    let reserved = tmp.path().join("report (1).txt");
    fs::write(&reserved, "keep").unwrap();
    let mut sources = Vec::new();
    for home in ["a", "b"] {
        let dir = tmp.path().join(home);
        fs::create_dir(&dir).unwrap();
        let entry = dir.join("report.txt");
        fs::write(&entry, home).unwrap();
        sources.push(entry);
    }
    for (format, filename) in [
        (Format::Zip, "out.zip"),
        (Format::Tar, "out.tar"),
        (Format::SevenZ, "out.7z"),
    ] {
        let dest = tmp.path().join(filename);
        backend::compress(
            std::slice::from_ref(&reserved),
            &dest,
            format,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();
        let original = fs::read(&dest).unwrap();
        assert!(backend::add_files(&dest, format, &sources, "").is_err());
        assert!(fs::read(&dest).unwrap() == original);
    }
}

#[test]
fn equal_names_scale_and_stay_in_selection_order() {
    let tmp = tempdir().unwrap();
    let entry = tmp.path().join(".note");
    fs::write(&entry, "sample").unwrap();
    let entries = backend::collect_sources(&vec![entry; 1024], &[], &Limits::default()).unwrap();
    assert_eq!(entries.len(), 1024);
    assert_eq!(entries[1023].name, ".note (1023)");
}
