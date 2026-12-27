use std::fs;
use std::path::Path;

use karchiver_rs::backend::{self, CompressionOptions};
use karchiver_rs::error::ArchiveError;
use karchiver_rs::format::Format;
use karchiver_rs::io_util::Limits;
use tempfile::tempdir;

fn expect_ambiguous(err: ArchiveError, part: &str) {
    assert!(
        matches!(&err, ArchiveError::Invalid(msg) if msg.starts_with(&format!("ambiguous {part}:"))),
        "expected an ambiguous volume error identifying {part}, got {err}"
    );
}

#[test]
fn numbered_7z_rejects_aliases_and_accepts_unique_mixed_padding() {
    let dir = tempdir().unwrap();
    let root = dir.path();
    let input = root.join("note.txt");
    fs::write(&input, b"normal seven zip split read").unwrap();
    let archive = root.join("single.7z");
    backend::compress(
        &[input],
        &archive,
        Format::SevenZ,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    let raw = fs::read(&archive).unwrap();
    let (head, tail) = raw.split_at(raw.len() / 2);
    let one = root.join("Work.7Z.001");
    let two = root.join("work.7z.02");
    let alias = root.join("work.7z.0002");
    fs::write(&one, head).unwrap();
    fs::write(&two, tail).unwrap();
    fs::write(root.join("work.7z.003.bak"), b"unrelated").unwrap();

    let out = root.join("good");
    backend::extract(&two, &out, Format::SevenZ, &Limits::default()).unwrap();
    assert_eq!(
        fs::read(out.join("note.txt")).unwrap(),
        b"normal seven zip split read"
    );

    fs::write(&alias, tail).unwrap();
    for selected in [&one, &two, &alias] {
        expect_ambiguous(
            backend::list(selected, Format::SevenZ).unwrap_err(),
            "split 7z segment 2",
        );
    }
    let bad = root.join("ambiguous");
    expect_ambiguous(
        backend::extract(&two, &bad, Format::SevenZ, &Limits::default()).unwrap_err(),
        "split 7z segment 2",
    );
    assert!(!bad.join("note.txt").exists());

    // This alias can only coexist with the original on a case-sensitive FS.
    fs::remove_file(&alias).unwrap();
    let case_alias = root.join("WORK.7Z.02");
    match fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&case_alias)
    {
        Ok(_) => {
            fs::write(&case_alias, tail).unwrap();
            expect_ambiguous(
                backend::list(&one, Format::SevenZ).unwrap_err(),
                "split 7z segment 2",
            );
        }
        Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => {}
        Err(err) => panic!("{err}"),
    }
}

#[test]
fn numbered_rar_rejects_two_files_claiming_the_same_part() {
    let dir = tempdir().unwrap();
    let root = dir.path();
    let one = root.join("set.part1.rar");
    let alias = root.join("SET.part01.RAR");
    let fixtures = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data");
    fs::copy(fixtures.join("rar_plain.rar"), &one).unwrap();
    assert!(!backend::list(&one, Format::Rar).unwrap().is_empty());

    // Both files are valid RARs. Picking either based on read_dir order would
    // successfully list an archive, but not necessarily the selected one.
    fs::copy(fixtures.join("rar_unicode.rar"), &alias).unwrap();
    for selected in [&one, &alias] {
        expect_ambiguous(
            backend::list(selected, Format::Rar).unwrap_err(),
            "RAR volume 1",
        );
    }
    let out = root.join("out");
    expect_ambiguous(
        backend::extract(&one, &out, Format::Rar, &Limits::default()).unwrap_err(),
        "RAR volume 1",
    );
    assert!(!out.exists() || out.read_dir().unwrap().next().is_none());
}

#[cfg(unix)]
#[test]
fn numbered_rar_keeps_distinct_non_utf8_basenames_separate() {
    use std::ffi::OsStr;
    use std::os::unix::ffi::OsStrExt;
    let dir = tempdir().unwrap();
    let set_a = dir.path().join(OsStr::from_bytes(b"set\xfe.part1.rar"));
    let set_b = dir.path().join(OsStr::from_bytes(b"set\xff.part1.rar"));
    let fixtures = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/data");
    for (fixture, target) in [("rar_plain.rar", &set_a), ("rar_unicode.rar", &set_b)] {
        fs::copy(fixtures.join(fixture), target).unwrap();
    }
    for (fixture, target) in [("rar_plain.rar", &set_a), ("rar_unicode.rar", &set_b)] {
        assert_eq!(
            backend::list(target, Format::Rar).unwrap(),
            backend::list(&fixtures.join(fixture), Format::Rar).unwrap()
        );
    }
}
