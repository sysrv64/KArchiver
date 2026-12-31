#![cfg(not(target_os = "android"))]

//! Regression tests for Phase 2 Molt hardening fixes.

use std::fs;

use karchiver_rs::lowspace::{
    LowSpaceFailure, LowSpaceLimits, discover_split_volumes, extract_compressed_tar_punch_hole,
    extract_tar_backward_with_journal, sha256_hex,
};
use tempfile::tempdir;

#[test]
fn sha256_hex_streaming_matches_known_vectors_across_block_boundaries() {
    assert_eq!(
        sha256_hex(b""),
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    );
    assert_eq!(
        sha256_hex(b"abc"),
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    );
    // 55, 56, 63, 64, 65 bytes cover every padding boundary condition (1 vs 2 tail blocks).
    assert_eq!(
        sha256_hex(&[b'a'; 55]),
        "9f4390f8d30c2dd92ec9f095b65e2b9ae9b0a925a5258e241c9f1e910f734318"
    );
    assert_eq!(
        sha256_hex(&[b'a'; 56]),
        "b35439a4ac6f0948b6d6f9e3c6af0f5f590ce20f1bde7090ef7970686ec6738a"
    );
    assert_eq!(
        sha256_hex(&[b'a'; 64]),
        "ffe054fe7ae0cb6dc65c3af9b61d5209f439851db43d0ba5997337df154668eb"
    );
    assert_eq!(
        sha256_hex(&[b'a'; 65]),
        "635361c48bb9eab14198e76ea8ab7f1a41685d6ad62aa9146d301d4f17eb0ae0"
    );
}

#[test]
fn discover_split_volumes_rejects_missing_first_part() {
    let dir = tempdir().unwrap();
    let second = dir.path().join("archive.zip.002");
    fs::write(&second, b"second part only").unwrap();
    assert_eq!(
        discover_split_volumes(&second).unwrap_err(),
        LowSpaceFailure::MultiVolume
    );

    let z02 = dir.path().join("classic.z02");
    fs::write(&z02, b"z02 only").unwrap();
    assert_eq!(
        discover_split_volumes(&z02).unwrap_err(),
        LowSpaceFailure::MultiVolume
    );
}

#[test]
fn compressed_tar_rejects_empty_and_ratio_bomb_without_deleting_source() {
    let dir = tempdir().unwrap();
    let dest = dir.path().join("out");

    // Empty .tar.gz must fail with Empty and keep the source archive intact.
    let empty_tgz = dir.path().join("empty.tar.gz");
    {
        let enc = flate2::write::GzEncoder::new(
            fs::File::create(&empty_tgz).unwrap(),
            flate2::Compression::fast(),
        );
        let mut builder = tar::Builder::new(enc);
        builder.finish().unwrap();
    }
    let limits = LowSpaceLimits {
        require_punch_hole: false,
        ..Default::default()
    };
    assert_eq!(
        extract_compressed_tar_punch_hole(&empty_tgz, &dest, true, &limits).unwrap_err(),
        LowSpaceFailure::Empty
    );
    assert!(empty_tgz.exists(), "empty tar.gz must not be deleted");

    // Ratio bomb .tar.gz must fail with RatioLimitExceeded.
    let bomb_tgz = dir.path().join("bomb.tar.gz");
    {
        let enc = flate2::write::GzEncoder::new(
            fs::File::create(&bomb_tgz).unwrap(),
            flate2::Compression::best(),
        );
        let mut builder = tar::Builder::new(enc);
        let zeros = vec![0u8; 512 * 1024];
        let mut h = tar::Header::new_gnu();
        h.set_size(zeros.len() as u64);
        h.set_mode(0o644);
        h.set_cksum();
        builder.append_data(&mut h, "zeros.bin", &zeros[..]).unwrap();
        builder.finish().unwrap();
    }
    let strict = LowSpaceLimits {
        require_punch_hole: false,
        max_compression_ratio: 10.0,
        ratio_check_min_bytes: 64 * 1024,
        ..Default::default()
    };
    let dest2 = dir.path().join("out2");
    assert_eq!(
        extract_compressed_tar_punch_hole(&bomb_tgz, &dest2, true, &strict).unwrap_err(),
        LowSpaceFailure::RatioLimitExceeded
    );
    assert!(bomb_tgz.exists(), "ratio bomb tar.gz must not be deleted");
}

#[test]
fn tar_backward_clears_journal_on_pre_cut_failure() {
    let dir = tempdir().unwrap();
    let jdir = dir.path().join("journal");
    fs::create_dir_all(&jdir).unwrap();
    let archive = dir.path().join("sample.tar");
    {
        let mut builder = tar::Builder::new(fs::File::create(&archive).unwrap());
        let data = b"hello molt";
        let mut h = tar::Header::new_gnu();
        h.set_size(data.len() as u64);
        h.set_mode(0o644);
        h.set_cksum();
        builder.append_data(&mut h, "file.txt", &data[..]).unwrap();
        builder.finish().unwrap();
    }
    let dest = dir.path().join("dest");
    fs::create_dir_all(&dest).unwrap();
    // Create pre-existing conflicting file so batch 1 fails BEFORE any cut.
    fs::write(dest.join("file.txt"), b"keep me").unwrap();

    let limits = LowSpaceLimits::default();
    assert_eq!(
        extract_tar_backward_with_journal(&archive, &dest, Some(&jdir), false, &limits)
            .unwrap_err(),
        LowSpaceFailure::OverwriteConflict
    );
    assert_eq!(fs::read(dest.join("file.txt")).unwrap(), b"keep me");

    // Removing the conflict and retrying MUST succeed (no stranded JournalCorrupt!).
    fs::remove_file(dest.join("file.txt")).unwrap();
    let summary =
        extract_tar_backward_with_journal(&archive, &dest, Some(&jdir), false, &limits).unwrap();
    assert_eq!(summary.files_extracted, 1);
    assert_eq!(fs::read(dest.join("file.txt")).unwrap(), b"hello molt");
}

#[test]
fn compressed_tar_rejects_file_dir_collision() {
    let dir = tempdir().unwrap();
    let tgz = dir.path().join("collide.tar.gz");
    {
        let enc = flate2::write::GzEncoder::new(
            fs::File::create(&tgz).unwrap(),
            flate2::Compression::fast(),
        );
        let mut builder = tar::Builder::new(enc);
        let data = b"file named foo";
        let mut h1 = tar::Header::new_gnu();
        h1.set_size(data.len() as u64);
        h1.set_mode(0o644);
        h1.set_cksum();
        builder.append_data(&mut h1, "foo", &data[..]).unwrap();

        let data2 = b"child under foo";
        let mut h2 = tar::Header::new_gnu();
        h2.set_size(data2.len() as u64);
        h2.set_mode(0o644);
        h2.set_cksum();
        builder.append_data(&mut h2, "foo/bar.txt", &data2[..]).unwrap();
        builder.finish().unwrap();
    }
    let dest = dir.path().join("out");
    let limits = LowSpaceLimits {
        require_punch_hole: false,
        ..Default::default()
    };
    assert_eq!(
        extract_compressed_tar_punch_hole(&tgz, &dest, false, &limits)
            .unwrap_err(),
        LowSpaceFailure::DuplicatePath
    );
}
