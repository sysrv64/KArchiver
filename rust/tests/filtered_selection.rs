//! Ordinary multi-selection for the same public entry point used by archive browsing.
use karchiver_rs::backend;
use karchiver_rs::format::Format;
use std::fs::{self, File};
use std::io::Write;
use std::time::Instant;
use tempfile::tempdir;
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipWriter};

#[test]
fn reverse_selection_with_duplicates_and_directory_boundary_extracts_exact_files() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("photos.zip");
    let out = dir.path().join("selection");
    let mut zip = ZipWriter::new(File::create(&archive).unwrap());
    let options = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
    for i in 0..2000 {
        let name = format!("photos/{i:04}.txt");
        zip.start_file(&name, options).unwrap();
        write!(&mut zip, "frame {i}").unwrap();
    }
    for entry in [
        "album/selected",
        "album-2/not-selected",
        "album2/also-not-selected",
    ] {
        zip.start_file(entry, options).unwrap();
        zip.write_all(b"photo").unwrap();
    }
    zip.finish().unwrap();

    let mut names: Vec<_> = (0..2000)
        .step_by(2)
        .rev()
        .map(|i| format!("photos/{i:04}.txt"))
        .collect();
    names.extend(["./album/".to_owned(), "photos/0000.txt".to_owned()]);
    let started = Instant::now();
    backend::extract_filtered(&archive, Format::Zip, &names, &out).unwrap();
    eprintln!("Selection elapsed: {:?}", started.elapsed());
    assert_eq!(fs::read_dir(out.join("photos")).unwrap().count(), 1000);
    for i in 0..2000 {
        let path = out.join(format!("photos/{i:04}.txt"));
        if i % 2 == 0 {
            assert_eq!(fs::read_to_string(path).unwrap(), format!("frame {i}"));
        } else {
            assert!(!path.exists());
        }
    }
    assert_eq!(fs::read(out.join("album/selected")).unwrap(), b"photo");
    assert!(!out.join("album-2").exists());
    assert!(!out.join("album2").exists());
}
