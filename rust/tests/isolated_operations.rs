#![cfg(all(feature = "isolated-zip-inspection", target_os = "linux"))]

use karchiver_rs::{
    backend::{self, CompressionOptions, inspection},
    format::Format,
    io_util::Limits,
};
use std::io::{Seek, SeekFrom};
use std::{fs, fs::File, os::fd::AsRawFd};

fn operate(
    file: &File,
    name: &str,
    password: &[u8],
    operation: i32,
    member: &str,
    max: u64,
    output: &mut [u8],
) -> Result<usize, karchiver_rs::error::ArchiveError> {
    inspection::inspect_operation_fd(
        file.as_raw_fd(),
        name,
        password,
        operation,
        member,
        max,
        output,
    )
}

fn verify_json(data: &[u8], entry_count: usize, size: usize) {
    let report: serde_json::Value = serde_json::from_slice(data).unwrap();
    assert_eq!(report["ok"], true, "{report}");
    assert_eq!(report["entries"], entry_count);
    assert_eq!(report["totalSize"], size);
    assert_eq!(report["passwordRequired"], false);
    assert_eq!(report["failures"], serde_json::json!([]));
}

#[test]
fn member_bytes_and_verification_use_all_fourteen_real_formats() {
    let dir = tempfile::tempdir().unwrap();
    let source = dir.path().join("note.txt");
    let payload = b"fixture: hello\0world\xff\n";
    fs::write(&source, payload).unwrap();
    for format in [
        Format::Zip,
        Format::SevenZ,
        Format::Tar,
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
        let name = format!("note.txt.{}", format.label());
        let dest = dir.path().join(&name);
        backend::compress(
            std::slice::from_ref(&source),
            &dest,
            format,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();
        let mut file = File::open(&dest).unwrap();
        file.seek(SeekFrom::Start(5)).unwrap();
        let listing = backend::list_detailed(&dest, format).unwrap();
        let member = listing.entries.iter().find(|e| !e.is_dir).unwrap();
        let mut buffer = vec![0x5a; 4096];
        let used = operate(
            &file,
            &name,
            b"",
            inspection::OP_MEMBER,
            &member.name,
            payload.len() as u64,
            &mut buffer,
        )
        .unwrap_or_else(|e| panic!("{format:?} member: {e}"));
        assert_eq!(
            file.stream_position().unwrap(),
            5,
            "{format:?} member cursor"
        );
        assert_eq!(&buffer[..used], payload, "{format:?}");
        assert!(buffer[used..].iter().all(|&x| x == 0x5a));
        buffer.fill(0x5a);
        let used = operate(
            &file,
            &name,
            b"",
            inspection::OP_VERIFY,
            "",
            4096,
            &mut buffer,
        )
        .unwrap_or_else(|e| panic!("{format:?} verify: {e}"));
        assert_eq!(
            file.stream_position().unwrap(),
            5,
            "{format:?} verify cursor"
        );
        verify_json(&buffer[..used], 1, payload.len());
        assert!(buffer[used..].iter().all(|&x| x == 0x5a));
        assert!(file.metadata().is_ok());
    }
}

#[test]
fn protected_member_and_verify_have_typed_password_errors() {
    let dir = tempfile::tempdir().unwrap();
    let source = dir.path().join("note.txt");
    let payload = b"protected data";
    fs::write(&source, payload).unwrap();
    let password = "local-test-password";
    for format in [Format::Zip, Format::SevenZ, Format::Rar] {
        let name = format!("secret.{}", format.label());
        let dest = dir.path().join(&name);
        backend::compress_with_password(
            std::slice::from_ref(&source),
            &dest,
            format,
            &Limits::default(),
            password,
            &CompressionOptions::default(),
        )
        .unwrap();
        let file = File::open(&dest).unwrap();
        let mut output = vec![0x5a; 4096];
        for (op, member) in [
            (inspection::OP_MEMBER, "note.txt"),
            (inspection::OP_VERIFY, ""),
        ] {
            let used = operate(
                &file,
                &name,
                password.as_bytes(),
                op,
                member,
                4096,
                &mut output,
            )
            .unwrap_or_else(|e| panic!("{format:?} op {op}: {e}"));
            if op == inspection::OP_MEMBER {
                assert_eq!(&output[..used], payload);
            } else {
                verify_json(&output[..used], 1, payload.len());
            }
            for (bad, status) in [
                (b"".as_slice(), inspection::PASSWORD_REQUIRED),
                (b"bad".as_slice(), inspection::WRONG_PASSWORD),
            ] {
                output.fill(0x5a);
                let e = operate(&file, &name, bad, op, member, 4096, &mut output).unwrap_err();
                assert_eq!(inspection::status(&e), status, "{format:?} op {op}: {e}");
                assert!(output.iter().all(|&x| x == 0x5a));
            }
        }
    }
}

#[test]
fn empty_member_is_success_and_failed_operations_never_publish_prefixes() {
    let dir = tempfile::tempdir().unwrap();
    let source = dir.path().join("empty.txt");
    fs::write(&source, b"").unwrap();
    let dest = dir.path().join("empty.zip");
    backend::compress(
        std::slice::from_ref(&source),
        &dest,
        Format::Zip,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    let file = File::open(&dest).unwrap();
    let mut output = [0x5a; 128];
    assert_eq!(
        operate(
            &file,
            "empty.zip",
            b"",
            inspection::OP_MEMBER,
            "empty.txt",
            0,
            &mut output
        )
        .unwrap(),
        0
    );
    assert!(output.iter().all(|&x| x == 0x5a));
    for (operation, member, max, expected) in [
        (
            inspection::OP_MEMBER,
            "missing.txt",
            16,
            inspection::INVALID,
        ),
        (inspection::OP_VERIFY, "", 2, inspection::LIMIT),
        (9, "", 16, inspection::INVALID),
        (inspection::OP_VERIFY, "", 129, inspection::LIMIT),
    ] {
        let error =
            operate(&file, "empty.zip", b"", operation, member, max, &mut output).unwrap_err();
        assert_eq!(inspection::status(&error), expected, "{error}");
        assert!(output.iter().all(|&x| x == 0x5a));
    }
    let writable = fs::OpenOptions::new()
        .read(true)
        .write(true)
        .open(&dest)
        .unwrap();
    let error = operate(
        &writable,
        "empty.zip",
        b"",
        inspection::OP_VERIFY,
        "",
        128,
        &mut output,
    )
    .unwrap_err();
    assert_eq!(inspection::status(&error), inspection::INVALID);
    assert!(output.iter().all(|&x| x == 0x5a));
}

#[test]
fn member_limit_is_exact_for_nonempty_files() {
    let dir = tempfile::tempdir().unwrap();
    let source = dir.path().join("note.txt");
    fs::write(&source, b"data").unwrap();
    let dest = dir.path().join("note.txt.gz");
    backend::compress(
        &[source],
        &dest,
        Format::Gzip,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    let file = File::open(&dest).unwrap();
    let mut output = [0x5a; 10];
    let error = operate(
        &file,
        "note.txt.gz",
        b"",
        inspection::OP_MEMBER,
        "note.txt",
        3,
        &mut output,
    )
    .unwrap_err();
    assert_eq!(inspection::status(&error), inspection::LIMIT);
    assert!(output.iter().all(|&x| x == 0x5a));
}

#[test]
fn ordinary_checksum_damage_is_not_reported_as_success() {
    use std::io::Write;
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("checksum.zip");
    let payload = b"unique checksum fixture payload";
    let mut writer = zip::ZipWriter::new(File::create(&path).unwrap());
    writer
        .start_file(
            "note.txt",
            zip::write::SimpleFileOptions::default()
                .compression_method(zip::CompressionMethod::Stored),
        )
        .unwrap();
    writer.write_all(payload).unwrap();
    writer.finish().unwrap();
    let mut bytes = fs::read(&path).unwrap();
    let offset = bytes
        .windows(payload.len())
        .position(|x| x == payload)
        .unwrap();
    bytes[offset] ^= 1;
    fs::write(&path, bytes).unwrap();
    let file = File::open(&path).unwrap();
    let mut output = [0x5a; 4096];
    assert!(
        operate(
            &file,
            "checksum.zip",
            b"",
            inspection::OP_MEMBER,
            "note.txt",
            4096,
            &mut output
        )
        .is_err()
    );
    assert!(output.iter().all(|&x| x == 0x5a));
    let used = operate(
        &file,
        "checksum.zip",
        b"",
        inspection::OP_VERIFY,
        "",
        4096,
        &mut output,
    )
    .unwrap();
    let report: serde_json::Value = serde_json::from_slice(&output[..used]).unwrap();
    assert_eq!(report["ok"], false);
    assert!(!report["failures"].as_array().unwrap().is_empty());
}
