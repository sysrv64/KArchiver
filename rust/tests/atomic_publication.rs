//! Ordinary concurrency: an editor or second file manager can finish first.
use karchiver_rs::io_util::AtomicFile;
use std::fs;
use tempfile::tempdir;

#[test]
fn new_destination_is_not_overwritten_if_it_appears_during_compression() {
    let temp = tempdir().unwrap();
    let path = temp.path().join("archive.zip");
    let staged = AtomicFile::new(&path).unwrap();
    fs::write(staged.path(), "candidate").unwrap();
    fs::write(&path, "previously completed job").unwrap();
    assert!(staged.commit().is_err());
    assert_eq!(
        fs::read_to_string(&path).unwrap(),
        "previously completed job"
    );
    assert_eq!(fs::read_dir(temp.path()).unwrap().count(), 1);
}

#[test]
fn concurrent_replacement_at_the_same_length_is_preserved() {
    let temp = tempdir().unwrap();
    let path = temp.path().join("notes.tar");
    fs::write(&path, "old").unwrap();
    let staged = AtomicFile::new(&path).unwrap();
    fs::write(staged.path(), "candidate").unwrap();
    let other = temp.path().join("other");
    fs::write(&other, "new").unwrap();
    fs::rename(&other, &path).unwrap();
    assert!(staged.commit().is_err());
    assert_eq!(fs::read_to_string(&path).unwrap(), "new");
}

#[test]
fn concurrent_change_in_place_is_preserved() {
    let temp = tempdir().unwrap();
    let path = temp.path().join("notes.7z");
    fs::write(&path, "old").unwrap();
    let staged = AtomicFile::new(&path).unwrap();
    fs::write(staged.path(), "candidate").unwrap();
    fs::write(&path, "updated draft").unwrap();
    assert!(staged.commit().is_err());
    assert_eq!(fs::read_to_string(&path).unwrap(), "updated draft");
}

#[test]
fn regular_updates_still_replace_an_unchanged_archive() {
    let temp = tempdir().unwrap();
    let path = temp.path().join("notes.zip");
    fs::write(&path, "old").unwrap();
    let staged = AtomicFile::new(&path).unwrap();
    fs::write(staged.path(), "new").unwrap();
    let _ = fs::read(&path).unwrap();
    staged.commit().unwrap();
    assert_eq!(fs::read_to_string(&path).unwrap(), "new");
}
