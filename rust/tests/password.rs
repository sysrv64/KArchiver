use std::fs;

use karchiver_rs::backend;
use karchiver_rs::backend::CompressionOptions;
use karchiver_rs::error::ArchiveError;
use karchiver_rs::format::Format;
use karchiver_rs::io_util::Limits;

const PASSWORD: &str = "correct-horse-7";
const WRONG: &str = "wrong-password-0";

fn make_tree(root: &std::path::Path) {
    fs::create_dir_all(root.join("sub")).unwrap();
    fs::write(root.join("hello.txt"), b"hello secret world").unwrap();
    fs::write(root.join("sub/nested.bin"), [9u8, 8, 7, 6, 5]).unwrap();
}

fn is_wrong_password(e: &ArchiveError) -> bool {
    matches!(e, ArchiveError::WrongPassword(_))
}

fn is_password_required(e: &ArchiveError) -> bool {
    matches!(e, ArchiveError::PasswordRequired(_))
}

#[test]
fn zip_aes_roundtrip_with_correct_password() {
    let dir = tempfile::tempdir().unwrap();
    let src = dir.path().join("src");
    make_tree(&src);
    let dest = dir.path().join("secret.zip");
    backend::compress_with_password(
        std::slice::from_ref(&src),
        &dest,
        Format::Zip,
        &Limits::default(),
        PASSWORD,
        &CompressionOptions::default(),
    )
    .unwrap();

    let listing = backend::list_detailed(&dest, Format::Zip).unwrap();
    assert!(listing.encrypted);
    assert!(listing.entries.iter().any(|e| e.encrypted));

    let out = dir.path().join("out");
    backend::extract_with_password(&dest, &out, Format::Zip, &Limits::default(), PASSWORD).unwrap();
    assert_eq!(
        fs::read_to_string(out.join("src/hello.txt")).unwrap(),
        "hello secret world"
    );
    assert_eq!(
        fs::read(out.join("src/sub/nested.bin")).unwrap(),
        [9u8, 8, 7, 6, 5]
    );

    let report =
        backend::test_archive_with_password(&dest, Format::Zip, &Limits::default(), PASSWORD)
            .unwrap();
    assert!(report.ok());
    assert!(!report.password_required);
}

#[test]
fn zip_aes_wrong_password_is_typed() {
    let dir = tempfile::tempdir().unwrap();
    let src = dir.path().join("src");
    make_tree(&src);
    let dest = dir.path().join("secret.zip");
    backend::compress_with_password(
        std::slice::from_ref(&src),
        &dest,
        Format::Zip,
        &Limits::default(),
        PASSWORD,
        &CompressionOptions::default(),
    )
    .unwrap();

    let out = dir.path().join("out");
    match backend::extract_with_password(&dest, &out, Format::Zip, &Limits::default(), WRONG) {
        Err(e) if is_wrong_password(&e) => {}
        other => panic!("expected WrongPassword, got {other:?}"),
    }

    match backend::test_archive_with_password(&dest, Format::Zip, &Limits::default(), WRONG) {
        Err(e) if is_wrong_password(&e) => {}
        other => panic!("expected WrongPassword, got {other:?}"),
    }
}

#[test]
fn zip_aes_without_password_requires_password() {
    let dir = tempfile::tempdir().unwrap();
    let src = dir.path().join("src");
    make_tree(&src);
    let dest = dir.path().join("secret.zip");
    backend::compress_with_password(
        std::slice::from_ref(&src),
        &dest,
        Format::Zip,
        &Limits::default(),
        PASSWORD,
        &CompressionOptions::default(),
    )
    .unwrap();

    let out = dir.path().join("out");
    match backend::extract(&dest, &out, Format::Zip, &Limits::default()) {
        Err(e) if is_password_required(&e) => {}
        other => panic!("expected PasswordRequired, got {other:?}"),
    }

    match backend::test_archive(&dest, Format::Zip, &Limits::default()) {
        Err(e) if is_password_required(&e) => {}
        other => panic!("expected PasswordRequired, got {other:?}"),
    }
}

#[test]
fn sevenz_aes_roundtrip_with_correct_password() {
    let dir = tempfile::tempdir().unwrap();
    let src = dir.path().join("src");
    make_tree(&src);
    let dest = dir.path().join("secret.7z");
    backend::compress_with_password(
        std::slice::from_ref(&src),
        &dest,
        Format::SevenZ,
        &Limits::default(),
        PASSWORD,
        &CompressionOptions::default(),
    )
    .unwrap();

    match backend::list_detailed(&dest, Format::SevenZ) {
        Err(e) if is_password_required(&e) => {}
        other => panic!("expected PasswordRequired, got {other:?}"),
    }

    let listing = backend::list_detailed_with_password(&dest, Format::SevenZ, PASSWORD).unwrap();
    assert!(!listing.entries.is_empty());
    assert!(listing.encrypted);

    let out = dir.path().join("out");
    backend::extract_with_password(&dest, &out, Format::SevenZ, &Limits::default(), PASSWORD)
        .unwrap();
    assert_eq!(
        fs::read_to_string(out.join("src/hello.txt")).unwrap(),
        "hello secret world"
    );

    let report =
        backend::test_archive_with_password(&dest, Format::SevenZ, &Limits::default(), PASSWORD)
            .unwrap();
    assert!(report.ok());
    assert!(!report.password_required);
}

#[test]
fn sevenz_aes_wrong_password_is_typed() {
    let dir = tempfile::tempdir().unwrap();
    let src = dir.path().join("src");
    make_tree(&src);
    let dest = dir.path().join("secret.7z");
    backend::compress_with_password(
        std::slice::from_ref(&src),
        &dest,
        Format::SevenZ,
        &Limits::default(),
        PASSWORD,
        &CompressionOptions::default(),
    )
    .unwrap();

    match backend::list_detailed_with_password(&dest, Format::SevenZ, WRONG) {
        Err(e) if is_wrong_password(&e) => {}
        other => panic!("expected WrongPassword, got {other:?}"),
    }

    let out = dir.path().join("out");
    match backend::extract_with_password(&dest, &out, Format::SevenZ, &Limits::default(), WRONG) {
        Err(e) if is_wrong_password(&e) => {}
        other => panic!("expected WrongPassword, got {other:?}"),
    }

    match backend::test_archive_with_password(&dest, Format::SevenZ, &Limits::default(), WRONG) {
        Err(e) if is_wrong_password(&e) => {}
        other => panic!("expected WrongPassword, got {other:?}"),
    }
}

#[test]
fn empty_password_behaves_like_no_password() {
    let dir = tempfile::tempdir().unwrap();
    let src = dir.path().join("src");
    make_tree(&src);
    let dest = dir.path().join("plain.zip");
    backend::compress_with_password(
        std::slice::from_ref(&src),
        &dest,
        Format::Zip,
        &Limits::default(),
        "",
        &CompressionOptions::default(),
    )
    .unwrap();
    let listing = backend::list_detailed(&dest, Format::Zip).unwrap();
    assert!(!listing.encrypted);
    let report =
        backend::test_archive_with_password(&dest, Format::Zip, &Limits::default(), "").unwrap();
    assert!(report.ok());
}

#[test]
fn password_for_tar_is_unsupported() {
    let dir = tempfile::tempdir().unwrap();
    let src = dir.path().join("src");
    make_tree(&src);
    let dest = dir.path().join("out.tar.gz");
    match backend::compress_with_password(
        std::slice::from_ref(&src),
        &dest,
        Format::TarGz,
        &Limits::default(),
        PASSWORD,
        &CompressionOptions::default(),
    ) {
        Err(ArchiveError::Unsupported(_)) => {}
        other => panic!("expected Unsupported, got {other:?}"),
    }
}

#[test]
fn sevenz_aes_unencrypted_header_lists_without_password_but_protects_data() {
    let dir = tempfile::tempdir().unwrap();
    let src = dir.path().join("src");
    make_tree(&src);
    let dest = dir.path().join("visible-list.7z");
    let opts = CompressionOptions {
        level: None,
        encrypt_header: false,
        ..Default::default()
    };
    backend::compress_with_password(
        std::slice::from_ref(&src),
        &dest,
        Format::SevenZ,
        &Limits::default(),
        PASSWORD,
        &opts,
    )
    .unwrap();

    // Header is NOT encrypted, so listing without password succeeds (Issue #25).
    let listing = backend::list_detailed(&dest, Format::SevenZ).unwrap();
    assert!(!listing.entries.is_empty());
    assert!(listing.encrypted);
    let file_entries: Vec<_> = listing.entries.iter().filter(|e| !e.is_dir).collect();
    assert!(!file_entries.is_empty());
    assert!(
        file_entries.iter().all(|e| e.encrypted),
        "all file entries in data-encrypted 7z must report encrypted=true: {:?}",
        file_entries
    );

    // Extraction without password must fail with PasswordRequired.
    let out_no_pw = dir.path().join("out_no_pw");
    match backend::extract(&dest, &out_no_pw, Format::SevenZ, &Limits::default()) {
        Err(e) if is_password_required(&e) => {}
        other => panic!("expected PasswordRequired, got {other:?}"),
    }

    // Extraction with wrong password must fail with WrongPassword.
    let out_wrong = dir.path().join("out_wrong");
    match backend::extract_with_password(&dest, &out_wrong, Format::SevenZ, &Limits::default(), WRONG) {
        Err(e) if is_wrong_password(&e) => {}
        other => panic!("expected WrongPassword, got {other:?}"),
    }

    // Extraction with right password succeeds.
    let out_ok = dir.path().join("out_ok");
    backend::extract_with_password(&dest, &out_ok, Format::SevenZ, &Limits::default(), PASSWORD)
        .unwrap();
    assert_eq!(
        fs::read_to_string(out_ok.join("src/hello.txt")).unwrap(),
        "hello secret world"
    );
}
