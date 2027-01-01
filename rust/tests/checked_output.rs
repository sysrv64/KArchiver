//! Benign local ZIP fixture covers the normal extraction output entry point.
#![cfg(any(target_os = "linux", target_os = "android"))]
use karchiver_rs::{backend, format::Format, io_util::Limits};
use std::fs;
use std::io::Write;

#[test]
fn standard_zip_writes_normal_directory_and_rejects_an_alias_destination() {
    let temp = tempfile::tempdir().unwrap();
    let archive = temp.path().join("notes.zip");
    let mut zip = zip::ZipWriter::new(fs::File::create(&archive).unwrap());
    zip.start_file("notes/first.txt", zip::write::SimpleFileOptions::default())
        .unwrap();
    zip.write_all(b"my notes").unwrap();
    zip.finish().unwrap();
    let normal = temp.path().join("normal");
    backend::extract(&archive, &normal, Format::Zip, &Limits::default()).unwrap();
    assert_eq!(
        fs::read(normal.join("notes/first.txt")).unwrap(),
        b"my notes"
    );
    let alternate = temp.path().join("alternate");
    fs::create_dir(&alternate).unwrap();
    let alias = temp.path().join("alias");
    std::os::unix::fs::symlink(&alternate, &alias).unwrap();
    assert!(backend::extract(&archive, &alias, Format::Zip, &Limits::default()).is_err());
    assert_eq!(fs::read_dir(&alternate).unwrap().count(), 0);
}
