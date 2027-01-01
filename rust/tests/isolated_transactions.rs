#![cfg(all(feature = "isolated-zip-inspection", target_os = "linux"))]

use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom, Write};
use std::os::fd::AsRawFd;
use std::path::{Path, PathBuf};

use karchiver_rs::backend::inspection::transaction::Operation;
use karchiver_rs::backend::{self, CompressionOptions, inspection};
use karchiver_rs::format::Format;
use karchiver_rs::io_util::Limits;
use serde_json::json;

fn descriptors(paths: &[PathBuf]) -> (Vec<File>, Vec<i32>) {
    let files: Vec<_> = paths.iter().map(|path| File::open(path).unwrap()).collect();
    let fds = files.iter().map(AsRawFd::as_raw_fd).collect();
    (files, fds)
}

fn catalog(frame: &[u8]) -> Vec<(String, i64, i64)> {
    fn take<'a>(data: &mut &'a [u8], size: usize) -> &'a [u8] {
        let (head, tail) = data.split_at(size);
        *data = tail;
        head
    }
    let mut data = frame;
    assert_eq!(take(&mut data, 5), b"KAI2\x02");
    assert_eq!(take(&mut data, 1), &[0]);
    let count = u32::from_be_bytes(take(&mut data, 4).try_into().unwrap());
    let mut entries = Vec::new();
    for _ in 0..count {
        let len = u32::from_be_bytes(take(&mut data, 4).try_into().unwrap()) as usize;
        let name = String::from_utf8(take(&mut data, len).to_vec()).unwrap();
        let size = i64::from_be_bytes(take(&mut data, 8).try_into().unwrap());
        let modified = i64::from_be_bytes(take(&mut data, 8).try_into().unwrap());
        take(&mut data, 4);
        let flags = take(&mut data, 1)[0];
        entries.push((name, if flags & 1 != 0 { -1 } else { size }, modified));
    }
    assert!(data.is_empty());
    entries
}

fn extract_and_publish(paths: &[PathBuf], hint: &str, destination: &Path, selected: &[String]) {
    let (_files, fds) = descriptors(paths);
    let mut output = vec![0; 64 * 1024];
    let scratch = tempfile::tempfile().unwrap();
    let request = json!({"op": "extract", "names": selected, "relaxed": false}).to_string();
    let used = inspection::transaction::run(
        Operation::Extract,
        &fds,
        hint,
        b"",
        &request,
        scratch.as_raw_fd(),
        &mut output,
    )
    .unwrap_or_else(|error| panic!("{hint}: {error}"));
    let entries = catalog(&output[..used]);
    let names = entries.iter().map(|e| e.0.clone()).collect();
    let data = entries.iter().flat_map(|e| [e.1, e.2]).collect::<Vec<_>>();
    inspection::transaction::publish(
        scratch.as_raw_fd(),
        destination,
        paths,
        names,
        &data,
        selected,
        &[],
        false,
    )
    .unwrap();
    assert_eq!(scratch.metadata().unwrap().len(), 0);
}

#[test]
fn publisher_drains_only_anonymous_scratch_and_preserves_unaligned_ranges() {
    let root = tempfile::tempdir().unwrap();
    let out = root.path().join("out");
    let path = root.path().join("archive.zip");
    let mut scratch = tempfile::tempfile().unwrap();
    let data: Vec<u8> = (0..(9 * 1024 * 1024 + 17))
        .map(|i| (i % 251) as u8)
        .collect();
    fs::write(&path, &data).unwrap();
    scratch.write_all(&data).unwrap();
    let publish = |file: &File| {
        inspection::transaction::publish(
            file.as_raw_fd(),
            &out,
            std::slice::from_ref(&path),
            vec![
                "a".into(),
                "dir".into(),
                "dir/large".into(),
                "empty".into(),
                "tail".into(),
            ],
            &[3, 0, -1, 0, data.len() as i64 - 8, 0, 0, 0, 5, 0],
            &[],
            &[],
            false,
        )
    };
    let named = File::options().read(true).write(true).open(&path).unwrap();
    assert!(publish(&named).is_err());
    assert!(!out.exists());
    publish(&scratch).unwrap();
    assert_eq!(scratch.metadata().unwrap().len(), 0);
    assert_eq!(fs::read(out.join("a")).unwrap(), &data[..3]);
    assert_eq!(
        fs::read(out.join("dir/large")).unwrap(),
        &data[3..data.len() - 5]
    );
    assert_eq!(fs::read(out.join("tail")).unwrap(), &data[data.len() - 5..]);
    assert_eq!(fs::metadata(out.join("empty")).unwrap().len(), 0);
    assert_eq!(fs::read(path).unwrap(), data);
}

fn assert_read_and_verify(paths: &[PathBuf], hint: &str, member: &str, payload: &[u8]) {
    let (_files, fds) = descriptors(paths);
    let mut output = vec![0; 64 * 1024];
    let used = inspection::inspect_set(&fds, hint, b"", &mut output).unwrap();
    assert!(catalog(&output[..used]).iter().any(|e| e.0 == member));
    let max = output.len() as u64;
    let used = inspection::inspect_operation_set(
        &fds,
        hint,
        b"",
        inspection::OP_MEMBER,
        member,
        max,
        &mut output,
    )
    .unwrap();
    assert_eq!(&output[..used], payload);
    let used = inspection::inspect_operation_set(
        &fds,
        hint,
        b"",
        inspection::OP_VERIFY,
        "",
        max,
        &mut output,
    )
    .unwrap();
    let report: serde_json::Value = serde_json::from_slice(&output[..used]).unwrap();
    assert_eq!(report["ok"], true, "{report}");
}

#[test]
fn single_7z_and_tar_gz_catalog_verify_and_extract() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("note.txt");
    let payload = b"isolated transaction fixture";
    fs::write(&source, payload).unwrap();
    for (format, hint) in [
        (Format::SevenZ, "sample.7z"),
        (Format::TarGz, "sample.tar.gz"),
    ] {
        let archive = root.path().join(hint);
        backend::compress(
            std::slice::from_ref(&source),
            &archive,
            format,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();
        let paths = vec![archive];
        assert_read_and_verify(&paths, hint, "note.txt", payload);
        let out = root.path().join(format!("out-{hint}"));
        extract_and_publish(&paths, hint, &out, &["note.txt".into()]);
        assert_eq!(fs::read(out.join("note.txt")).unwrap(), payload);
    }
}

#[test]
fn split_sevenz_checks_all_parts() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("note.txt");
    let payload = b"content spread across sevenz volumes";
    fs::write(&source, payload).unwrap();
    let archive = root.path().join("sample.7z");
    backend::compress(
        std::slice::from_ref(&source),
        &archive,
        Format::SevenZ,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    let bytes = fs::read(&archive).unwrap();
    let parts: Vec<_> = (0..3)
        .map(|i| {
            let part = root.path().join(format!("sample.7z.{:03}", i + 1));
            fs::write(
                &part,
                &bytes[bytes.len() * i / 3..bytes.len() * (i + 1) / 3],
            )
            .unwrap();
            part
        })
        .collect();
    assert_read_and_verify(&parts, "sample.7z.001", "note.txt", payload);
    let out = root.path().join("split-out");
    extract_and_publish(&parts, "sample.7z.001", &out, &["note.txt".into()]);
    assert_eq!(fs::read(out.join("note.txt")).unwrap(), payload);
    let (_files, fds) = descriptors(&[parts[0].clone(), parts[2].clone()]);
    let mut output = vec![0; 64 * 1024];
    assert!(inspection::inspect_set(&fds, "sample.7z.001", b"", &mut output).is_err());
    let scratch = tempfile::tempfile().unwrap();
    assert!(
        inspection::transaction::run(
            Operation::Extract,
            &fds,
            "sample.7z.001",
            b"",
            r#"{"op":"extract","names":[],"relaxed":false}"#,
            scratch.as_raw_fd(),
            &mut output
        )
        .is_err()
    );
}

#[test]
fn split_rar_catalog_verify_read_and_extract() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("data.bin");
    let mut state = 0x1234_5678_9abc_def0u64;
    let payload: Vec<u8> = (0..160_000)
        .map(|_| {
            state = state.wrapping_mul(6364136223846793005).wrapping_add(1);
            (state >> 56) as u8
        })
        .collect();
    fs::write(&source, &payload).unwrap();
    let mut builder = rars::Builder::new(rars::ArchiveVersion::Rar50).volume_size(Some(64 * 1024));
    builder
        .add_source(
            b"data.bin".to_vec(),
            rars::EntrySource::from_path(source),
            None,
            None,
        )
        .unwrap();
    let resources = rars::WriterResources::default().with_temp_dir(root.path());
    let paths = builder
        .write_volumes_to_path(&root.path().join("multi.rar"), true, &resources, None)
        .unwrap();
    assert!(paths.len() >= 2);
    // Member response is limited to the buffer passed by the caller.
    let (_files, fds) = descriptors(&paths);
    let mut output = vec![0; 256 * 1024];
    let hint = paths[0].file_name().unwrap().to_str().unwrap();
    let n = inspection::inspect_set(&fds, hint, b"", &mut output).unwrap();
    assert!(catalog(&output[..n]).iter().any(|e| e.0 == "data.bin"));
    let cap = output.len() as u64;
    let n = inspection::inspect_operation_set(
        &fds,
        hint,
        b"",
        inspection::OP_MEMBER,
        "data.bin",
        cap,
        &mut output,
    )
    .unwrap();
    assert_eq!(&output[..n], payload);
    let n = inspection::inspect_operation_set(
        &fds,
        hint,
        b"",
        inspection::OP_VERIFY,
        "",
        cap,
        &mut output,
    )
    .unwrap();
    let report: serde_json::Value = serde_json::from_slice(&output[..n]).unwrap();
    assert_eq!(report["ok"], true, "{report}");
    let out = root.path().join("rar-out");
    extract_and_publish(&paths, hint, &out, &["data.bin".into()]);
    assert_eq!(fs::read(out.join("data.bin")).unwrap(), payload);
    let (_incomplete_files, incomplete) = descriptors(&paths[..paths.len() - 1]);
    assert!(inspection::inspect_set(&incomplete, hint, b"", &mut output).is_err());
}

#[test]
fn publish_rejects_all_entries_before_writing_for_invalid_names_or_conflicts() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("source.zip");
    fs::write(&source, b"archive").unwrap();
    let mut scratch = tempfile::tempfile().unwrap();
    scratch.write_all(b"firstsecond").unwrap();
    let out = root.path().join("out");
    fs::create_dir(&out).unwrap();
    fs::write(out.join("victim"), b"existing").unwrap();
    for names in [vec!["good", "../escape"], vec!["good", "victim"]] {
        let names = names.into_iter().map(str::to_owned).collect();
        assert!(
            inspection::transaction::publish(
                scratch.as_raw_fd(),
                &out,
                std::slice::from_ref(&source),
                names,
                &[5, 0, 6, 0],
                &[],
                &[],
                false,
            )
            .is_err()
        );
        assert!(!out.join("good").exists());
        assert_eq!(fs::read(out.join("victim")).unwrap(), b"existing");
        assert!(!root.path().join("escape").exists());
    }
}

#[test]
fn isolated_tar_and_sevenz_rename_and_update_write_new_archives() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("note.txt");
    fs::write(&source, b"original").unwrap();
    for (format, hint) in [(Format::TarGz, "edit.tar.gz"), (Format::SevenZ, "edit.7z")] {
        let archive = root.path().join(hint);
        backend::compress(
            std::slice::from_ref(&source),
            &archive,
            format,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();
        let original = fs::read(&archive).unwrap();
        let (_files, fds) = descriptors(std::slice::from_ref(&archive));
        let mut output = vec![0; 4096];
        let mut scratch = tempfile::tempfile().unwrap();
        let request = json!({"op": "rename", "from": "note.txt", "to": "renamed.txt"}).to_string();
        inspection::transaction::run(
            Operation::Edit,
            &fds,
            hint,
            b"",
            &request,
            scratch.as_raw_fd(),
            &mut output,
        )
        .unwrap();
        let renamed = root.path().join(format!("renamed-{hint}"));
        scratch.seek(SeekFrom::Start(0)).unwrap();
        let mut bytes = Vec::new();
        scratch.read_to_end(&mut bytes).unwrap();
        fs::write(&renamed, bytes).unwrap();
        assert_read_and_verify(
            std::slice::from_ref(&renamed),
            hint,
            "renamed.txt",
            b"original",
        );

        let replacement = root.path().join("replacement.txt");
        fs::write(&replacement, b"changed").unwrap();
        let (_files, fds) = descriptors(&[renamed, replacement]);
        let mut scratch = tempfile::tempfile().unwrap();
        let request = json!({"op": "update", "name": "renamed.txt"}).to_string();
        inspection::transaction::run(
            Operation::Edit,
            &fds,
            hint,
            b"",
            &request,
            scratch.as_raw_fd(),
            &mut output,
        )
        .unwrap();
        let updated = root.path().join(format!("updated-{hint}"));
        scratch.seek(SeekFrom::Start(0)).unwrap();
        let mut bytes = Vec::new();
        scratch.read_to_end(&mut bytes).unwrap();
        fs::write(&updated, bytes).unwrap();
        assert_read_and_verify(
            std::slice::from_ref(&updated),
            hint,
            "renamed.txt",
            b"changed",
        );
        assert_eq!(fs::read(&archive).unwrap(), original);
    }
}

#[test]
fn publisher_preserves_private_modes_and_rejects_aliases_or_unselected_ranges() {
    use std::os::unix::fs::{PermissionsExt, symlink};
    let root = tempfile::tempdir().unwrap();
    let out = root.path().join("dest");
    let private = out.join("private");
    fs::create_dir_all(&private).unwrap();
    fs::set_permissions(&private, fs::Permissions::from_mode(0o700)).unwrap();
    let source = root.path().join("part.001");
    fs::write(&source, b"source").unwrap();
    fs::hard_link(&source, out.join("alias")).unwrap();
    symlink(root.path(), out.join("link")).unwrap();
    let mut scratch = tempfile::tempfile().unwrap();
    scratch.write_all(b"ok").unwrap();
    let publish = |name: &str, selection: &str, size: i64| {
        inspection::transaction::publish(
            scratch.as_raw_fd(),
            &out,
            std::slice::from_ref(&source),
            vec![name.into()],
            &[size, 0],
            &[selection.into()],
            &["alias".into(), "link".into()],
            false,
        )
    };
    assert!(publish("alias", "alias", 2).is_err());
    assert!(publish("link/escaped", "link", 2).is_err());
    assert!(publish("private/other", "private/only", 2).is_err());
    assert!(publish("private/only", "private", 1).is_err());
    assert!(!root.path().join("escaped").exists());
    assert_eq!(fs::read(&source).unwrap(), b"source");
    assert_eq!(fs::read_dir(&private).unwrap().count(), 0);
    publish("private/only", "private", 2).unwrap();
    assert_eq!(fs::read(private.join("only")).unwrap(), b"ok");
    assert_eq!(
        fs::metadata(&private).unwrap().permissions().mode() & 0o777,
        0o700
    );
}

#[test]
fn worker_rejects_named_output_and_mismatched_operations_without_writing() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("note.txt");
    fs::write(&source, b"keep").unwrap();
    let path = root.path().join("ordinary.zip");
    backend::compress(
        &[source],
        &path,
        Format::Zip,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    let (_files, fds) = descriptors(&[path]);
    let scratch = tempfile::tempfile().unwrap();
    let named = File::create(root.path().join("named")).unwrap();
    let mut response = [0x5a; 1024];
    let extract = r#"{"op":"extract","names":[],"relaxed":false}"#;
    let rename = r#"{"op":"rename","from":"note.txt","to":"other.txt"}"#;
    for (operation, request, fd) in [
        (Operation::Extract, extract, &named),
        (Operation::Edit, rename, &named),
        (Operation::Extract, rename, &scratch),
        (Operation::Edit, extract, &scratch),
    ] {
        assert!(
            inspection::transaction::run(
                operation,
                &fds,
                "ordinary.zip",
                b"",
                request,
                fd.as_raw_fd(),
                &mut response
            )
            .is_err()
        );
        assert_eq!(fd.metadata().unwrap().len(), 0);
        assert_eq!(response, [0x5a; 1024]);
    }
}

#[test]
fn search_across_split_streams_preserves_every_borrowed_offset() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("note.txt");
    fs::write(&source, b"search marker").unwrap();
    for (format, ext) in [(Format::Zip, "zip"), (Format::SevenZ, "7z")] {
        let archive = root.path().join(format!("test.{ext}"));
        backend::compress(
            std::slice::from_ref(&source),
            &archive,
            format,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();
        let bytes = fs::read(&archive).unwrap();
        let parts: Vec<_> = bytes
            .chunks(bytes.len().div_ceil(3))
            .enumerate()
            .map(|(i, data)| {
                let part = root.path().join(format!("test.{ext}.{:03}", i + 1));
                fs::write(&part, data).unwrap();
                part
            })
            .collect();
        let (mut inputs, fds) = descriptors(&parts);
        for input in &mut inputs {
            input.seek(SeekFrom::Start(3)).unwrap();
        }
        let mut output = vec![0; 65536];
        let used = karchiver_rs::sift::scan_isolated_set(
            &fds,
            &format!("test.{ext}.002"),
            r#"{"needles":["marker"],"includeIndex":true}"#,
            &std::sync::atomic::AtomicBool::new(false),
            &mut output,
        )
        .unwrap();
        let report: serde_json::Value = serde_json::from_slice(&output[..used]).unwrap();
        assert_eq!(report["matches"][0]["name"], "note.txt", "{report}");
        for input in &mut inputs {
            assert_eq!(input.stream_position().unwrap(), 3);
        }
    }
}

fn classic_parts(root: &Path, fixture: &str) -> Vec<PathBuf> {
    let path = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../app/src/test/resources/molt")
        .join(format!("classic-{fixture}-fixture.zip"));
    let mut bundle = zip::ZipArchive::new(File::open(path).unwrap()).unwrap();
    (0..bundle.len())
        .map(|i| {
            let mut input = bundle.by_index(i).unwrap();
            let path = root.join(input.enclosed_name().unwrap());
            std::io::copy(&mut input, &mut File::create(&path).unwrap()).unwrap();
            path
        })
        .collect()
}

#[test]
fn classic_volumes_use_the_same_catalog_verify_extract_and_sift_routes() {
    for fixture in [
        "split-infozip",
        "split-zip64",
        "spanned-infozip",
        "spanned-zip64",
        "spanned-no-fit",
    ] {
        let root = tempfile::tempdir().unwrap();
        let paths = classic_parts(root.path(), fixture);
        let before: Vec<_> = paths.iter().map(|p| fs::read(p).unwrap()).collect();
        let split = fixture.starts_with("split");
        let (name, data) = if split {
            (
                "entry-42.dat",
                (0..8193 + 42 * 3)
                    .map(|j| (42 * 31 + j * 17 + (j >> 7) * 19) as u8)
                    .collect::<Vec<_>>(),
            )
        } else {
            ("e0042", vec![42])
        };
        assert_read_and_verify(&paths, "stock.z01", name, &data);
        let out = root.path().join("out");
        fs::create_dir(&out).unwrap();
        extract_and_publish(&paths, "stock.zip", &out, &[name.into()]);
        assert_eq!(fs::read(out.join(name)).unwrap(), data);
        let (_files, fds) = descriptors(&paths);
        let mut buf = vec![0; 1024 * 1024];
        let used = karchiver_rs::sift::scan_isolated_set(
            &fds,
            "stock.z01",
            r#"{"needles":["0042","entry-42"],"includeIndex":true}"#,
            &std::sync::atomic::AtomicBool::new(false),
            &mut buf,
        )
        .unwrap();
        let report: serde_json::Value = serde_json::from_slice(&buf[..used]).unwrap();
        assert!(
            report["entries"]
                .as_array()
                .unwrap()
                .iter()
                .any(|e| e["name"] == name),
            "{fixture}"
        );
        for (path, original) in paths.iter().zip(before) {
            assert_eq!(fs::read(path).unwrap(), original);
        }
    }
}

#[test]
fn inconsistent_classic_geometry_is_rejected_before_staging_any_output() {
    let root = tempfile::tempdir().unwrap();
    let paths = classic_parts(root.path(), "split-zip64");
    let last = paths.last().unwrap();
    let original = fs::read(last).unwrap();
    let e = original
        .windows(4)
        .rposition(|w| w == b"PK\x05\x06")
        .unwrap();
    let c = original
        .windows(4)
        .position(|w| w == b"PK\x01\x02")
        .unwrap();
    let (_files, fds) = descriptors(&paths);
    let mut buf = vec![0; 65536];
    assert!(inspection::inspect_set(&fds[1..], "stock.zip", b"", &mut buf).is_err());
    for pos in [
        e - 16,
        e - 12,
        e - 4,
        e - 76 + 16,
        e - 76 + 20,
        e - 76 + 32,
        e - 76 + 48,
        e + 4,
        c + 34,
        c + 45,
        c + 31,
    ] {
        let mut changed = original.clone();
        changed[pos] ^= 0x80;
        fs::write(last, &changed).unwrap();
        let scratch = tempfile::tempfile().unwrap();
        assert!(
            inspection::transaction::run(
                Operation::Extract,
                &fds,
                "stock.zip",
                b"",
                r#"{"op":"extract","names":[],"relaxed":false}"#,
                scratch.as_raw_fd(),
                &mut buf
            )
            .is_err(),
            "position {pos}"
        );
        assert_eq!(scratch.metadata().unwrap().len(), 0);
        assert_eq!(fs::read(last).unwrap(), changed);
    }
}
