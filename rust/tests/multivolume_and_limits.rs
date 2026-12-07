use std::fs;
use std::io::Write;
use std::path::Path;
use std::time::UNIX_EPOCH;

use karchiver_rs::backend::{self, CompressionOptions};
use karchiver_rs::error::ArchiveError;
use karchiver_rs::format::{self, Format};
use karchiver_rs::io_util::Limits;
use tempfile::tempdir;

fn pseudo_random_bytes(len: usize) -> Vec<u8> {
    let mut state: u64 = 0x1234_5678_9ABC_DEF0;
    let mut out = Vec::with_capacity(len);
    for _ in 0..len {
        state = state.wrapping_mul(6364136223846793005).wrapping_add(1);
        out.push((state >> 56) as u8);
    }
    out
}

#[test]
fn sevenz_multivolume_001_list_test_extract_roundtrip() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("src");
    fs::create_dir_all(src.join("sub")).unwrap();
    fs::write(src.join("hello.txt"), b"hello multivolume 7z").unwrap();
    let blob = pseudo_random_bytes(32 * 1024);
    fs::write(src.join("sub/data.bin"), &blob).unwrap();

    let single = dir.path().join("orig.7z");
    backend::compress(
        &[src],
        &single,
        Format::SevenZ,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    let bytes = fs::read(&single).unwrap();
    let a = bytes.len() / 3;
    let b = 2 * bytes.len() / 3;

    let p1 = dir.path().join("vol.7z.001");
    let p2 = dir.path().join("vol.7z.002");
    let p3 = dir.path().join("vol.7z.003");
    fs::write(&p1, &bytes[..a]).unwrap();
    fs::write(&p2, &bytes[a..b]).unwrap();
    fs::write(&p3, &bytes[b..]).unwrap();

    assert_eq!(format::detect(&p1).unwrap(), Format::SevenZ);
    assert_eq!(format::detect(&p2).unwrap(), Format::SevenZ);

    let names = backend::list(&p1, Format::SevenZ).unwrap();
    assert!(names.iter().any(|n| n.ends_with("hello.txt")));
    assert!(names.iter().any(|n| n.ends_with("data.bin")));

    let detailed = backend::list_detailed(&p2, Format::SevenZ).unwrap();
    assert_eq!(detailed.entries.len(), names.len());

    let report = backend::test_archive(&p1, Format::SevenZ, &Limits::default()).unwrap();
    assert!(report.ok(), "failures: {:?}", report.failures);

    let out = dir.path().join("out");
    backend::extract(&p1, &out, Format::SevenZ, &Limits::default()).unwrap();
    assert_eq!(
        fs::read_to_string(out.join("src/hello.txt")).unwrap(),
        "hello multivolume 7z"
    );
    assert_eq!(fs::read(out.join("src/sub/data.bin")).unwrap(), blob);

    // Editing split 7z must be cleanly rejected as Unsupported.
    let edit_err = backend::delete_entries(&p1, Format::SevenZ, &["src/hello.txt".to_string()])
        .unwrap_err();
    assert!(matches!(edit_err, ArchiveError::Unsupported(_)));

    // Missing middle segment must report missing .002 cleanly.
    fs::remove_file(&p2).unwrap();
    let miss_err = backend::list(&p1, Format::SevenZ).unwrap_err();
    assert!(
        miss_err.to_string().contains(".002"),
        "unexpected error: {miss_err}"
    );
}

#[test]
fn rar_multivolume_part1_list_test_extract_roundtrip() {
    let dir = tempdir().unwrap();
    let blob1 = pseudo_random_bytes(80 * 1024);
    let blob2 = pseudo_random_bytes(80 * 1024);
    let f1 = dir.path().join("alpha.bin");
    let f2 = dir.path().join("beta.bin");
    fs::write(&f1, &blob1).unwrap();
    fs::write(&f2, &blob2).unwrap();

    let mut builder = rars::Builder::new(rars::ArchiveVersion::Rar50).volume_size(Some(64 * 1024));
    builder
        .add_source(b"dir/alpha.bin".to_vec(), rars::EntrySource::from_path(f1), None, None)
        .unwrap();
    builder
        .add_source(b"dir/beta.bin".to_vec(), rars::EntrySource::from_path(f2), None, None)
        .unwrap();

    let resources = rars::WriterResources::default().with_temp_dir(dir.path());
    let first_target = dir.path().join("multi.rar");
    let created = builder
        .write_volumes_to_path(&first_target, true, &resources, None)
        .unwrap();
    assert!(
        created.len() >= 2,
        "expected >= 2 RAR volumes, got {:?}",
        created
    );

    let part1 = &created[0];
    let part2 = &created[1];
    assert_eq!(format::detect(part1).unwrap(), Format::Rar);

    let names = backend::list(part1, Format::Rar).unwrap();
    assert!(names.iter().any(|n| n.ends_with("alpha.bin")));
    assert!(names.iter().any(|n| n.ends_with("beta.bin")));

    // Opening via part2 should also discover the full set starting at part1.
    let detailed = backend::list_detailed(part2, Format::Rar).unwrap();
    assert_eq!(detailed.entries.len(), names.len());

    let report = backend::test_archive(part1, Format::Rar, &Limits::default()).unwrap();
    assert!(report.ok(), "failures: {:?}", report.failures);

    let out = dir.path().join("extracted");
    backend::extract(part1, &out, Format::Rar, &Limits::default()).unwrap();
    assert_eq!(fs::read(out.join("dir/alpha.bin")).unwrap(), blob1);
    assert_eq!(fs::read(out.join("dir/beta.bin")).unwrap(), blob2);
}

#[test]
fn relax_limits_allows_high_ratio_but_still_blocks_zip_slip() {
    let dir = tempdir().unwrap();

    // 1. High-ratio ZIP (4 MiB of zeroes compresses to ~4 KiB -> ratio > 1000x)
    let bomb_path = dir.path().join("zeroes.zip");
    {
        let file = fs::File::create(&bomb_path).unwrap();
        let mut zw = zip::ZipWriter::new(file);
        let opts = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Deflated)
            .compression_level(Some(9));
        zw.start_file("zeroes.bin", opts).unwrap();
        let chunk = vec![0u8; 64 * 1024];
        for _ in 0..64 {
            zw.write_all(&chunk).unwrap();
        }
        zw.finish().unwrap();
    }

    let out_strict = dir.path().join("strict");
    let err = backend::extract(&bomb_path, &out_strict, Format::Zip, &Limits::default())
        .unwrap_err();
    assert!(
        matches!(err, ArchiveError::LimitExceeded(_)),
        "expected LimitExceeded under default limits, got {err:?}"
    );

    let out_relaxed = dir.path().join("relaxed");
    backend::extract(&bomb_path, &out_relaxed, Format::Zip, &Limits::relaxed()).unwrap();
    assert_eq!(
        fs::metadata(out_relaxed.join("zeroes.bin")).unwrap().len(),
        4 * 1024 * 1024
    );

    // 2. Zip Slip must STILL be rejected even under Limits::relaxed()!
    let slip_path = dir.path().join("slip.zip");
    {
        let file = fs::File::create(&slip_path).unwrap();
        let mut zw = zip::ZipWriter::new(file);
        let opts = zip::write::SimpleFileOptions::default();
        zw.start_file("../escape.txt", opts).unwrap();
        zw.write_all(b"evil").unwrap();
        zw.finish().unwrap();
    }
    let out_slip = dir.path().join("slip_out");
    let err = backend::extract(&slip_path, &out_slip, Format::Zip, &Limits::relaxed())
        .unwrap_err();
    assert!(
        matches!(err, ArchiveError::Security(_)),
        "Zip Slip must remain strictly blocked under Limits::relaxed(), got {err:?}"
    );
}

fn mtime_secs(path: &Path) -> u64 {
    fs::metadata(path)
        .unwrap()
        .modified()
        .unwrap()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs()
}

#[test]
fn bottom_up_dir_and_file_mtime_restored_on_tar_and_zip_extract() {
    let dir = tempdir().unwrap();

    // Build a TAR with explicit historical mtime on parent dir, child dir, and nested file.
    let tar_path = dir.path().join("mtimes.tar");
    let t_parent = 1_600_000_000u64;
    let t_child = 1_620_000_000u64;
    let t_file = 1_640_000_000u64;
    {
        let file = fs::File::create(&tar_path).unwrap();
        let mut builder = tar::Builder::new(file);

        let mut h_parent = tar::Header::new_gnu();
        h_parent.set_entry_type(tar::EntryType::Directory);
        h_parent.set_size(0);
        h_parent.set_mode(0o755);
        h_parent.set_mtime(t_parent);
        h_parent.set_cksum();
        builder.append_data(&mut h_parent, "parent/", &[][..]).unwrap();

        let mut h_child = tar::Header::new_gnu();
        h_child.set_entry_type(tar::EntryType::Directory);
        h_child.set_size(0);
        h_child.set_mode(0o755);
        h_child.set_mtime(t_child);
        h_child.set_cksum();
        builder
            .append_data(&mut h_child, "parent/child/", &[][..])
            .unwrap();

        let data = b"hello mtime";
        let mut h_file = tar::Header::new_gnu();
        h_file.set_entry_type(tar::EntryType::Regular);
        h_file.set_size(data.len() as u64);
        h_file.set_mode(0o644);
        h_file.set_mtime(t_file);
        h_file.set_cksum();
        builder
            .append_data(&mut h_file, "parent/child/note.txt", &data[..])
            .unwrap();

        builder.finish().unwrap();
    }

    let tar_out = dir.path().join("tar_out");
    backend::extract(&tar_path, &tar_out, Format::Tar, &Limits::default()).unwrap();
    assert_eq!(mtime_secs(&tar_out.join("parent")), t_parent);
    assert_eq!(mtime_secs(&tar_out.join("parent/child")), t_child);
    assert_eq!(mtime_secs(&tar_out.join("parent/child/note.txt")), t_file);

    // Build a ZIP with explicit historical DOS mtimes (even seconds).
    let zip_path = dir.path().join("mtimes.zip");
    {
        let file = fs::File::create(&zip_path).unwrap();
        let mut zw = zip::ZipWriter::new(file);
        let dt_dir = zip::DateTime::from_date_and_time(2021, 5, 10, 12, 0, 0).unwrap();
        let dt_file = zip::DateTime::from_date_and_time(2022, 6, 15, 14, 30, 0).unwrap();
        zw.add_directory(
            "top/",
            zip::write::SimpleFileOptions::default().last_modified_time(dt_dir),
        )
        .unwrap();
        zw.start_file(
            "top/file.txt",
            zip::write::SimpleFileOptions::default().last_modified_time(dt_file),
        )
        .unwrap();
        zw.write_all(b"zip mtime").unwrap();
        zw.finish().unwrap();
    }
    let zip_out = dir.path().join("zip_out");
    backend::extract(&zip_path, &zip_out, Format::Zip, &Limits::default()).unwrap();
    // 2021-05-10 12:00:00 UTC = 1620648000, 2022-06-15 14:30:00 UTC = 1655303400
    assert_eq!(mtime_secs(&zip_out.join("top")), 1_620_648_000);
    assert_eq!(mtime_secs(&zip_out.join("top/file.txt")), 1_655_303_400);
}
