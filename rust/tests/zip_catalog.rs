//! Ordinary ZIP browser operations should not read all member bodies just to
//! locate one member. The Linux counter is bytes returned by read syscalls,
//! not physical disk traffic or timing; content checks run on any platform.
use karchiver_rs::{backend, format::Format};
use std::fs::{self, File};
use std::io::Write;
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipWriter};

fn thread_read_bytes() -> Option<u64> {
    #[cfg(target_os = "linux")]
    {
        fs::read_to_string("/proc/thread-self/io")
            .ok()?
            .lines()
            .find_map(|line| line.strip_prefix("rchar: ")?.parse().ok())
    }
    #[cfg(not(target_os = "linux"))]
    None
}

fn measure<T>(run: impl FnOnce() -> T) -> (T, Option<u64>) {
    let before = thread_read_bytes();
    let value = run();
    (value, before.zip(thread_read_bytes()).map(|(a, b)| b - a))
}

#[test]
fn browsing_and_selecting_a_late_member_uses_the_catalog() {
    let temp = tempfile::tempdir().unwrap();
    let archive = temp.path().join("samples.zip");
    let mut writer = ZipWriter::new(File::create(&archive).unwrap());
    let options = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
    writer.add_directory("данные", options).unwrap();
    const N: u8 = 96;
    const SIZE: usize = 16 * 1024;
    for i in 0..N {
        writer
            .start_file(
                format!("данные/{i:02}.bin"),
                options.unix_permissions(0o640),
            )
            .unwrap();
        writer.write_all(&[i; SIZE]).unwrap();
    }
    drop(writer.finish().unwrap());
    let archive_bytes = fs::metadata(&archive).unwrap().len();
    let name = format!("данные/{:02}.bin", N - 1);
    let (names, names_io) = measure(|| backend::list(&archive, Format::Zip).unwrap());
    assert_eq!(names.len(), usize::from(N) + 1);
    assert_eq!(names.last(), Some(&name));
    let (preview, preview_io) = measure(|| backend::list_detailed(&archive, Format::Zip).unwrap());
    let last = preview.entries.last().unwrap();
    assert_eq!(
        (&last.name, last.size, last.mode),
        (&name, SIZE as u64, 0o640),
    );
    assert!(preview.entries.first().unwrap().is_dir);
    let (bytes, read_io) = measure(|| {
        backend::read_entry_bytes(&archive, Format::Zip, &name, &[], SIZE as u64).unwrap()
    });
    assert_eq!(bytes, [N - 1; SIZE]);
    let out = temp.path().join("out");
    let ((), extract_io) = measure(|| {
        backend::extract_filtered(&archive, Format::Zip, std::slice::from_ref(&name), &out)
            .unwrap();
    });
    assert_eq!(fs::read(out.join(&name)).unwrap(), bytes);
    assert_eq!(fs::read_dir(out.join("данные")).unwrap().count(), 1);
    let results = [
        ("list", names_io),
        ("preview", preview_io),
        ("read", read_io),
        ("extract", extract_io),
    ];
    eprintln!("ZIP {archive_bytes} bytes; per-operation bytes returned by read(): {results:?}");
    for (op, measured) in results {
        if let Some(bytes) = measured {
            // Generous allowance for buffering and central-directory discovery.
            assert!(
                bytes < archive_bytes,
                "{op} read {bytes} for {archive_bytes}-byte ZIP"
            );
        }
    }
}

#[test]
fn browsing_a_damaged_member_does_not_mark_it_as_verified() {
    use karchiver_rs::io_util::Limits;
    use std::io::Seek;

    let temp = tempfile::tempdir().unwrap();
    let archive = temp.path().join("notes.zip");
    let mut writer = ZipWriter::new(File::create(&archive).unwrap());
    let options = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
    for (name, data) in [("lost.txt", b"first"), ("./last.txt", b"later")] {
        writer.start_file(name, options).unwrap();
        writer.write_all(data).unwrap();
    }
    // Simulate an unreadable first local header. Both central entries and
    // the second member are intact, so browsing them shouldn't depend on it.
    let mut file = writer.finish().unwrap();
    file.rewind().unwrap();
    file.write_all(&[0; 4]).unwrap();
    drop(file);

    assert_eq!(
        backend::list(&archive, Format::Zip).unwrap(),
        ["lost.txt", "./last.txt"],
    );
    assert_eq!(
        backend::read_entry_bytes(&archive, Format::Zip, "last.txt", &[], 5).unwrap(),
        b"later",
    );
    assert!(backend::read_entry_bytes(&archive, Format::Zip, "lost.txt", &[], 5).is_err());
    let out = temp.path().join("out");
    backend::extract_filtered(&archive, Format::Zip, &["last.txt".to_owned()], &out).unwrap();
    assert_eq!(fs::read(out.join("last.txt")).unwrap(), b"later");
    assert!(!out.join("lost.txt").exists());
    let report = backend::test_archive(&archive, Format::Zip, &Limits::default()).unwrap();
    assert_eq!(report.failures.len(), 1);
}
