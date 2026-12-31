//! Independent public entry point tests, using small ordinary fixtures.
use karchiver_rs::sift::scan_json;
use serde_json::{Value, json};
use std::{fs::File, io::Write, path::Path, sync::atomic::AtomicBool};
use tempfile::tempdir;
use zip::{CompressionMethod, ZipWriter, write::SimpleFileOptions};

fn archive(path: &Path, entries: &[(&str, &[u8])]) {
    let mut w = ZipWriter::new(File::create(path).unwrap());
    for (name, data) in entries {
        w.start_file(
            *name,
            SimpleFileOptions::default().compression_method(CompressionMethod::Deflated),
        )
        .unwrap();
        w.write_all(data).unwrap();
    }
    w.finish().unwrap();
}
fn scan(path: &Path, req: Value) -> Value {
    serde_json::from_str(
        &scan_json(
            File::open(path).unwrap(),
            path.to_str().unwrap(),
            &req.to_string(),
            &AtomicBool::new(false),
        )
        .unwrap(),
    )
    .unwrap()
}

#[test]
fn aggregate_terms_across_members_line_context_case_and_complete_index() {
    let dir = tempdir().unwrap();
    let path = dir.path().join("test.zip");
    archive(
        &path,
        &[
            ("docs/A.TXT", "first\nПРИВЕТ, мир\n".as_bytes()),
            ("docs/B.txt", b"one\ntwo\nSECOND"),
            ("other.txt", b"other"),
        ],
    );
    let out = scan(
        &path,
        json!({"needles":["привет","second"],"names":["docs/"],"globs":["?.txt"],"extensions":["txt"],"includeIndex":true,"minSize":3,"maxSize":64,"afterMs":-1}),
    );
    assert_eq!(out["entries"].as_array().unwrap().len(), 3);
    assert_eq!(out["matches"][0]["name"], "docs/A.TXT");
    assert_eq!(out["matches"][0]["line"], 2);
    assert_eq!(out["matches"][0]["snippet"], "ПРИВЕТ, мир");
    assert_eq!(out["matches"][1]["line"], 3);
    let exact = scan(
        &path,
        json!({"caseSensitive":true,"extensions":["txt"],"needles":["ПРИВЕТ","second"]}),
    );
    assert_eq!(exact["matches"].as_array().unwrap().len(), 1);
    assert_eq!(exact["matches"][0]["term"], 0);
    for req in [
        json!({"needles":["ПРИВЕТ"],"minSize":200}),
        json!({"needles":["ПРИВЕТ"],"beforeMs":-1}),
        json!({"needles":["ПРИВЕТ"],"candidates":["absent.txt"]}),
        json!({"needles":["ПРИВЕТ"],"globs":["other/*.txt"]}),
    ] {
        let r = scan(&path, req);
        assert_eq!(r["scannedBytes"], 0);
        assert!(r["matches"].as_array().unwrap().is_empty());
    }
}

#[test]
fn binary_by_type_or_invalid_utf8_and_limits_discard_provisional_hits() {
    let dir = tempdir().unwrap();
    let path = dir.path().join("binary.zip");
    archive(
        &path,
        &[
            ("photo.PNG", b"match"),
            ("odd.txt", b"match\n\xff"),
            ("other.dat", b"match\n\0"),
            ("big.txt", b"match and more than limit here"),
        ],
    );
    let r = scan(&path, json!({"needles":["match"],"memberBytes":12}));
    assert_eq!(r["skippedBinary"], 3);
    assert_eq!(r["skippedLimit"], 1);
    assert!(r["matches"].as_array().unwrap().is_empty());
}

#[test]
fn zip_content_can_cross_utf8_and_long_line_fragment_boundaries() {
    let dir = tempdir().unwrap();
    let path = dir.path().join("wide.zip");
    let mut bytes = vec![b'x'; 16_383];
    bytes.extend_from_slice("Язык\n".as_bytes());
    bytes.extend(std::iter::repeat_n(b'q', 49_146));
    bytes.extend_from_slice(b"substring");
    archive(&path, &[("a", &bytes)]);
    let r = scan(&path, json!({"needles":["язык","qqsubstring"]}));
    assert_eq!(r["matches"][0]["line"], 1);
    assert_eq!(r["matches"][1]["line"], 2);
}

#[test]
fn zip_bounded_warm_index_invalidates_on_replacement() {
    let dir = tempdir().unwrap();
    let path = dir.path().join("changes.zip");
    archive(&path, &[("a", b"first")]);
    for _ in 0..2 {
        assert_eq!(
            scan(&path, json!({"includeIndex":true}))["entries"][0]["name"],
            "a"
        );
    }
    let next = dir.path().join("next.zip");
    archive(&next, &[("b", b"later")]);
    std::fs::rename(next, &path).unwrap();
    let r = scan(&path, json!({"includeIndex":true,"needles":["later"]}));
    assert_eq!(r["entries"][0]["name"], "b");
    assert_eq!(r["matches"][0]["name"], "b");
}

#[test]
fn encrypted_member_never_decoded_or_matched() {
    let dir = tempdir().unwrap();
    let path = dir.path().join("locked.zip");
    let mut w = ZipWriter::new(File::create(&path).unwrap());
    w.start_file(
        "locked.txt",
        SimpleFileOptions::default().with_aes_encryption_bytes(zip::AesMode::Aes256, b"fixture"),
    )
    .unwrap();
    w.write_all(b"locked text").unwrap();
    w.start_file("plain.txt", SimpleFileOptions::default())
        .unwrap();
    w.write_all(b"plain text").unwrap();
    w.finish().unwrap();
    let r = scan(&path, json!({"needles":["text","locked"]}));
    assert_eq!(r["skippedEncrypted"], 1);
    let index = scan(&path, json!({"includeIndex":true}));
    assert_eq!(index["entries"].as_array().unwrap().len(), 1);
    assert_eq!(index["entries"][0]["name"], "plain.txt");
    assert_eq!(r["matches"].as_array().unwrap().len(), 1);
    assert_eq!(r["matches"][0]["name"], "plain.txt");
}

#[test]
fn cancelled_is_not_reported_as_an_empty_success_and_invalid_zip_is_an_error() {
    let dir = tempdir().unwrap();
    let path = dir.path().join("broken.zip");
    std::fs::write(&path, b"not a zip").unwrap();
    assert!(
        scan_json(
            File::open(&path).unwrap(),
            "broken.zip",
            "{}",
            &AtomicBool::new(false)
        )
        .is_err()
    );
    archive(&path, &[("x", b"hi")]);
    assert!(matches!(
        scan_json(
            File::open(&path).unwrap(),
            "broken.zip",
            "{}",
            &AtomicBool::new(true)
        ),
        Err(karchiver_rs::ArchiveError::Cancelled)
    ));
}

#[test]
fn damaged_member_does_not_publish_its_provisional_match() {
    let dir = tempdir().unwrap();
    let path = dir.path().join("damaged.zip");
    let mut w = ZipWriter::new(File::create(&path).unwrap());
    w.start_file(
        "text.txt",
        SimpleFileOptions::default().compression_method(CompressionMethod::Stored),
    )
    .unwrap();
    w.write_all(b"needle on first line\nintact-fixture")
        .unwrap();
    w.finish().unwrap();
    let mut bytes = std::fs::read(&path).unwrap();
    let pos = bytes
        .windows(14)
        .position(|x| x == b"intact-fixture")
        .unwrap();
    bytes[pos] = b'b';
    std::fs::write(&path, &bytes).unwrap();
    let r = scan(&path, json!({"needles":["needle"]}));
    assert!(r["matches"].as_array().unwrap().is_empty());
    assert_eq!(r["skippedCorrupt"], 1);
}

#[test]
fn visibility_prunes_names_and_payloads_on_cold_and_warm_index() {
    let dir = tempdir().unwrap();
    let path = dir.path().join("hidden.zip");
    let data: &[(&str, &[u8])] = &[
        ("./docs/visible.txt", b"public a"),
        ("Trash/visible.txt", b"public b"),
        (".hidden/inside.txt", b"secret"),
        ("docs/.dot", b"secret"),
        (r"docs\.hidden\inside.txt", b"secret"),
        (".karchiver-trash-notes/old.txt", b"secret"),
        ("backup/.karchiver-trash/files/old.txt", b"deleted"),
    ];
    archive(&path, data);
    for hide in [false, true, false] {
        let r = scan(
            &path,
            json!({"includeIndex":true,"hideHidden":hide,"needles":["secret","deleted","nomatch"]}),
        );
        let visible = if hide { &data[..2] } else { &data[..6] };
        let entries: Vec<_> = r["entries"]
            .as_array()
            .unwrap()
            .iter()
            .map(|entry| entry["name"].as_str().unwrap())
            .collect();
        assert_eq!(entries, visible.iter().map(|e| e.0).collect::<Vec<_>>());
        assert_eq!(
            r["scannedBytes"],
            visible.iter().map(|e| e.1.len()).sum::<usize>()
        );
        assert_eq!(
            r["matches"].as_array().unwrap().len(),
            if hide { 0 } else { 1 }
        );
    }
}

#[test]
fn solid_7z_search_retains_selected_members_and_charges_the_full_folder() {
    use karchiver_rs::backend::CompressionOptions;
    use karchiver_rs::{Format, backend, io_util::Limits};
    let dir = tempdir().unwrap();
    let root = dir.path().join("tree");
    std::fs::create_dir(&root).unwrap();
    let mut skipped = b"needle in an unselected member\n".to_vec();
    skipped.resize(128 * 1024, b'x');
    let wanted = b"first line\nneedle in selected member\n";
    std::fs::write(root.join("a-skip.txt"), &skipped).unwrap();
    std::fs::write(root.join("b-target.txt"), wanted).unwrap();
    std::fs::write(root.join("c-skip.txt"), &skipped).unwrap();
    let path = dir.path().join("solid.7z");
    backend::compress(
        &[root],
        &path,
        Format::SevenZ,
        &Limits::default(),
        &CompressionOptions {
            level: Some(1),
            ..CompressionOptions::default()
        },
    )
    .unwrap();
    let result = scan(
        &path,
        json!({
            "includeIndex": true,
            "needles": ["needle"],
            "candidates": ["tree/b-target.txt"],
        }),
    );
    assert_eq!(result["matches"].as_array().unwrap().len(), 1, "{result}");
    assert_eq!(result["matches"][0]["name"], "tree/b-target.txt");
    assert_eq!(result["matches"][0]["line"], 2);
    assert_eq!(result["skippedCorrupt"], 0);
    assert_eq!(result["scannedBytes"], 2 * skipped.len() + wanted.len());
}
