#![cfg(all(feature = "isolated-zip-inspection", target_os = "linux"))]

use std::{fs, fs::File, os::fd::AsRawFd};

use karchiver_rs::{
    backend::{self, CompressionOptions, PreviewEntry, PreviewListing, inspection},
    format::Format,
    io_util::Limits,
};
use std::io::{Seek, SeekFrom};

fn read_catalog(data: &[u8]) -> PreviewListing {
    fn take<'a>(source: &mut &'a [u8], n: usize) -> &'a [u8] {
        let (part, rest) = source.split_at(n);
        *source = rest;
        part
    }
    let mut input = data;
    assert_eq!(take(&mut input, 5), b"KAI2\x02");
    let encrypted = take(&mut input, 1)[0] == 1;
    let count = u32::from_be_bytes(take(&mut input, 4).try_into().unwrap());
    let mut entries = Vec::new();
    for _ in 0..count {
        let name_len = u32::from_be_bytes(take(&mut input, 4).try_into().unwrap());
        let name = String::from_utf8(take(&mut input, name_len as usize).to_vec()).unwrap();
        let size = u64::from_be_bytes(take(&mut input, 8).try_into().unwrap());
        let modified = u64::from_be_bytes(take(&mut input, 8).try_into().unwrap());
        let mode = u32::from_be_bytes(take(&mut input, 4).try_into().unwrap());
        let flags = take(&mut input, 1)[0];
        entries.push(PreviewEntry {
            name,
            size,
            modified,
            mode,
            is_dir: flags & 1 != 0,
            encrypted: flags & 2 != 0,
        });
    }
    assert!(input.is_empty());
    PreviewListing { entries, encrypted }
}

fn assert_parity(expected: PreviewListing, actual: PreviewListing) {
    assert_eq!(actual.encrypted, expected.encrypted);
    assert_eq!(actual.entries.len(), expected.entries.len());
    for (a, e) in actual.entries.iter().zip(expected.entries.iter()) {
        assert_eq!(
            (&a.name, a.size, a.is_dir, a.encrypted, a.modified, a.mode),
            (
                &e.name,
                e.size,
                e.is_dir,
                e.encrypted,
                e.modified,
                e.mode & 0o777
            )
        );
    }
}

#[test]
fn all_single_descriptor_formats_reuse_backend_metadata() {
    let dir = tempfile::tempdir().unwrap();
    let src = dir.path().join("note.txt");
    fs::write(&src, "archive metadata fixture").unwrap();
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
            std::slice::from_ref(&src),
            &dest,
            format,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();
        let mut file = File::open(&dest).unwrap();
        file.seek(SeekFrom::Start(5)).unwrap();
        let mut result = vec![0; 16 * 1024];
        let used = inspection::inspect_fd(file.as_raw_fd(), &name, b"", &mut result)
            .unwrap_or_else(|e| panic!("{format:?}: {e}"));
        assert_eq!(
            file.stream_position().unwrap(),
            5,
            "{format:?} catalog cursor"
        );
        assert_parity(
            backend::list_detailed(&dest, format).unwrap(),
            read_catalog(&result[..used]),
        );
        assert!(file.metadata().is_ok());
    }
}

#[test]
fn encrypted_zip_and_header_encrypted_sevenz_rar_have_typed_password_results() {
    let dir = tempfile::tempdir().unwrap();
    let src = dir.path().join("note.txt");
    fs::write(&src, "private fixture").unwrap();
    let password = "test-correct-password";
    for format in [Format::Zip, Format::SevenZ, Format::Rar] {
        let name = format!("secret.{}", format.label());
        let dest = dir.path().join(&name);
        backend::compress_with_password(
            std::slice::from_ref(&src),
            &dest,
            format,
            &Limits::default(),
            password,
            &CompressionOptions::default(),
        )
        .unwrap();
        let mut file = File::open(&dest).unwrap();
        file.seek(SeekFrom::Start(11)).unwrap();
        let mut output = vec![0; 16 * 1024];
        let used =
            inspection::inspect_fd(file.as_raw_fd(), &name, password.as_bytes(), &mut output)
                .unwrap_or_else(|e| panic!("{format:?} correct: {e}"));
        assert!(read_catalog(&output[..used]).encrypted);
        output.fill(17);
        let wrong =
            inspection::inspect_fd(file.as_raw_fd(), &name, b"not-the-password", &mut output)
                .unwrap_err();
        assert_eq!(
            inspection::status(&wrong),
            inspection::WRONG_PASSWORD,
            "{format:?}: {wrong}"
        );
        assert!(output.iter().all(|&x| x == 17));
        assert_eq!(
            file.stream_position().unwrap(),
            11,
            "{format:?} failed probe"
        );
        if format != Format::Zip {
            let missing =
                inspection::inspect_fd(file.as_raw_fd(), &name, b"", &mut output).unwrap_err();
            assert_eq!(
                inspection::status(&missing),
                inspection::PASSWORD_REQUIRED,
                "{format:?}: {missing}"
            );
        }
    }
}

#[test]
fn descriptor_output_and_multipart_admission_are_fail_closed() {
    let dir = tempfile::tempdir().unwrap();
    let src = dir.path().join("note.txt");
    fs::write(&src, "test fixture").unwrap();
    let dest = dir.path().join("note.zip");
    backend::compress(
        &[src],
        &dest,
        Format::Zip,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    let mut output = [17; 1024];
    let file = File::open(&dest).unwrap();
    let writable = fs::OpenOptions::new()
        .read(true)
        .write(true)
        .open(&dest)
        .unwrap();
    for (fd, name, status) in [
        (writable.as_raw_fd(), "note.zip", inspection::INVALID),
        (file.as_raw_fd(), "note.7z.001", inspection::UNSUPPORTED),
        (file.as_raw_fd(), "note.part01.rar", inspection::UNSUPPORTED),
        (file.as_raw_fd(), "../note.zip", inspection::INVALID),
    ] {
        let error = inspection::inspect_fd(fd, name, b"", &mut output).unwrap_err();
        assert_eq!(inspection::status(&error), status);
        assert!(output.iter().all(|&x| x == 17));
    }
    let error =
        inspection::inspect_fd(file.as_raw_fd(), "note.zip", b"", &mut output[..10]).unwrap_err();
    assert_eq!(inspection::status(&error), inspection::LIMIT);
    assert!(output.iter().all(|&x| x == 17));
}
