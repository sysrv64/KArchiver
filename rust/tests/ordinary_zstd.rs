use std::fs;
use std::io::{Cursor, Read};
use std::path::Path;

use karchiver_rs::{
    Format,
    backend::{self, CompressionOptions},
    io_util::Limits,
};
use tempfile::tempdir;

fn assert_checked_frame(bytes: &[u8]) {
    assert_eq!(&bytes[..4], &[0x28, 0xb5, 0x2f, 0xfd]);
    // RFC 8878: bit 2 of the frame descriptor indicates the content checksum.
    assert_ne!(bytes[4] & 4, 0);
}

fn assert_verify_fails(path: &Path, format: Format) {
    if let Ok(report) = backend::test_archive(path, format, &Limits::default()) {
        assert!(!report.ok(), "{format:?}: changed checksum passed Verify");
    }

    // The descriptor worker is the default Android 10+ verifier. Check that
    // it reports the same failure instead of interpreting a valid prefix as
    // a verified archive.
    #[cfg(all(feature = "isolated-zip-inspection", target_os = "linux"))]
    {
        use karchiver_rs::backend::inspection;
        use std::os::fd::AsRawFd;

        let file = fs::File::open(path).unwrap();
        let mut output = vec![0; 4096];
        if let Ok(used) = inspection::inspect_operation_fd(
            file.as_raw_fd(),
            path.file_name().unwrap().to_str().unwrap(),
            b"",
            inspection::OP_VERIFY,
            "",
            4096,
            &mut output,
        ) {
            let report: serde_json::Value = serde_json::from_slice(&output[..used]).unwrap();
            assert_eq!(report["ok"], false, "{format:?}: worker passed Verify");
        }
    }
}

#[test]
fn new_standalone_zstd_streams_have_verified_content_checksums() {
    let temp = tempdir().unwrap();
    let source = temp.path().join("note.txt");
    let payload = b"lossless Zstandard content\n";
    fs::write(&source, payload).unwrap();
    let path = temp.path().join("note.txt.zst");

    for input in [payload.as_slice(), b""] {
        fs::write(&source, input).unwrap();
        backend::compress(
            std::slice::from_ref(&source),
            &path,
            Format::Zstd,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();

        let mut packed = fs::read(&path).unwrap();
        assert_checked_frame(&packed);
        assert_eq!(zstd::decode_all(Cursor::new(&packed)).unwrap(), input);
        let report = backend::test_archive(&path, Format::Zstd, &Limits::default()).unwrap();
        assert!(report.ok());
        assert_eq!(report.total_size, input.len() as u64);

        // Damage only the checksum of a disposable frame. Valid frame syntax
        // and decoded size must not turn a checksum error into success.
        *packed.last_mut().unwrap() ^= 1;
        fs::write(&path, &packed).unwrap();
        assert_verify_fails(&path, Format::Zstd);
        let out = temp.path().join("out");
        assert!(backend::extract(&path, &out, Format::Zstd, &Limits::default()).is_err());
        assert!(!out.join("note.txt").exists());
        fs::remove_file(&path).unwrap();
    }
}

#[test]
fn tar_zstd_creation_and_edit_both_write_checked_frames() {
    let temp = tempdir().unwrap();
    let source = temp.path().join("note.txt");
    let payload = b"retained TAR entry";
    fs::write(&source, payload).unwrap();
    let path = temp.path().join("files.tar.zst");
    backend::compress(
        std::slice::from_ref(&source),
        &path,
        Format::TarZst,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();

    let created = fs::read(&path).unwrap();
    assert_checked_frame(&created);
    let raw_tar = zstd::decode_all(Cursor::new(created)).unwrap();
    assert_eq!(raw_tar.len() % 512, 0);

    backend::rename_entry(&path, Format::TarZst, "note.txt", "renamed.txt").unwrap();
    let mut edited = fs::read(&path).unwrap();
    assert_checked_frame(&edited);
    assert_eq!(
        backend::list(&path, Format::TarZst).unwrap(),
        ["renamed.txt"]
    );
    assert_eq!(
        backend::read_entry_bytes(&path, Format::TarZst, "renamed.txt", b"", 128).unwrap(),
        payload
    );
    assert!(
        backend::test_archive(&path, Format::TarZst, &Limits::default())
            .unwrap()
            .ok()
    );

    *edited.last_mut().unwrap() ^= 1;
    fs::write(&path, &edited).unwrap();
    assert_verify_fails(&path, Format::TarZst);
    // Editing must not replace the source when its checked outer frame fails.
    assert!(backend::rename_entry(&path, Format::TarZst, "renamed.txt", "bad.txt").is_err());
    assert_eq!(fs::read(&path).unwrap(), edited);
}

#[test]
fn preexisting_unchecked_and_concatenated_zstd_frames_remain_compatible() {
    let temp = tempdir().unwrap();
    let path = temp.path().join("data.zst");
    let a = b"legacy frame ";
    let b = b"second frame";
    let unchecked = zstd::encode_all(Cursor::new(a), 3).unwrap();
    assert_eq!(unchecked[4] & 4, 0);
    let mut packed = unchecked.clone();
    packed.extend(zstd::encode_all(Cursor::new(b), 3).unwrap());

    for (bytes, expected) in [
        (&unchecked, a.to_vec()),
        (&packed, [a.as_slice(), b].concat()),
    ] {
        fs::write(&path, bytes).unwrap();
        assert_eq!(
            backend::read_entry_bytes(&path, Format::Zstd, "data", b"", 128).unwrap(),
            expected
        );
        let report = backend::test_archive(&path, Format::Zstd, &Limits::default()).unwrap();
        assert!(report.ok());
        assert_eq!(report.total_size, expected.len() as u64);
    }
}

#[test]
fn high_level_streams_fit_the_existing_bounded_reader_window() {
    let temp = tempdir().unwrap();
    let source = temp.path().join("data.bin");
    // Deterministic mixed data; no external fixtures or excessive output ratio.
    let mut state = 0x1234_5678u32;
    let payload: Vec<u8> = (0..512 * 1024)
        .map(|i| {
            state = state.wrapping_mul(1664525).wrapping_add(1013904223);
            if i % 2 == 0 {
                (state >> 24) as u8
            } else {
                (i % 251) as u8
            }
        })
        .collect();
    fs::write(&source, &payload).unwrap();
    for level in [21, 22] {
        for (format, suffix) in [(Format::Zstd, "zst"), (Format::TarZst, "tar.zst")] {
            let path = temp.path().join(format!("level{level}.{suffix}"));
            backend::compress(
                std::slice::from_ref(&source),
                &path,
                format,
                &Limits::default(),
                &CompressionOptions {
                    level: Some(level),
                    ..Default::default()
                },
            )
            .unwrap();
            let packed = fs::read(&path).unwrap();
            assert_checked_frame(&packed);
            let mut decoder = zstd::stream::read::Decoder::new(Cursor::new(&packed)).unwrap();
            decoder.window_log_max(25).unwrap();
            let mut decoded = Vec::new();
            decoder.read_to_end(&mut decoded).unwrap();
            if format == Format::Zstd {
                assert_eq!(decoded, payload);
            } else {
                let mut archive = tar::Archive::new(Cursor::new(decoded));
                let mut entries = archive.entries().unwrap();
                let mut entry = entries.next().unwrap().unwrap();
                let mut content = Vec::new();
                entry.read_to_end(&mut content).unwrap();
                assert_eq!(content, payload);
                assert!(entries.next().is_none());
            }
            assert!(
                backend::test_archive(&path, format, &Limits::default())
                    .unwrap()
                    .ok()
            );
        }
    }
}
