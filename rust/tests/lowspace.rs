#![cfg(not(target_os = "android"))]

use std::fs::{self, File};
use std::io::Write;
use std::path::Path;

use karchiver_rs::lowspace::{
    LowSpaceFailure, LowSpaceFormat, LowSpaceJournalState, LowSpaceLimits, LowSpaceStrategy,
    SplitVolumeReader, StreamCheckpoint, StreamCheckpointIndex, clear_journal, crc32_digest,
    decompress_deflate_with_checkpoints, discover_split_volumes, extract_compressed_tar_punch_hole,
    extract_store_chunked_tail_truncate, extract_tar_backward_with_journal,
    extract_zip_lowspace_with_journal, inspect_lowspace, load_journal_state, plan_stream_chunks,
    punch_hole_aligned, restore_zip_from_tail, scan_tar_members, sha256_hex,
    verify_deflate_checkpoint_window, verify_file_crc32_nofollow, write_journal_state,
};
use tempfile::tempdir;
use zip::AesMode;
use zip::write::SimpleFileOptions;

fn write_tar_with_long_name(path: &Path, entries: &[(&str, &[u8])]) {
    let file = File::create(path).unwrap();
    let mut builder = tar::Builder::new(file);
    for (name, content) in entries {
        let mut header = tar::Header::new_gnu();
        header.set_size(content.len() as u64);
        header.set_mode(0o644);
        header.set_entry_type(tar::EntryType::Regular);
        header.set_cksum();
        builder.append_data(&mut header, *name, *content).unwrap();
    }
    builder.finish().unwrap();
}

fn write_zip_with_aes(path: &Path, password: &str, entries: &[(&str, &[u8])]) {
    let file = File::create(path).unwrap();
    let mut writer = zip::ZipWriter::new(file);
    let opts = SimpleFileOptions::default()
        .compression_method(zip::CompressionMethod::Deflated)
        .with_aes_encryption(AesMode::Aes256, password);
    for (name, content) in entries {
        writer.start_file(*name, opts).unwrap();
        writer.write_all(content).unwrap();
    }
    writer.finish().unwrap();
}

fn write_zip_plain(path: &Path, entries: &[(&str, &[u8])]) {
    let file = File::create(path).unwrap();
    let mut writer = zip::ZipWriter::new(file);
    let opts = SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);
    for (name, content) in entries {
        writer.start_file(*name, opts).unwrap();
        writer.write_all(content).unwrap();
    }
    writer.finish().unwrap();
}

#[test]
fn tar_backward_truncation_groups_gnu_longname_and_verifies_journal() {
    let dir = tempdir().unwrap();
    let tar_path = dir.path().join("test.tar");
    let out_dir = dir.path().join("out");
    let jdir = dir.path().join("journal");
    let long_name = format!("deep/nested/{}.txt", "segment_".repeat(16));
    let payload_a = b"alpha content ".repeat(100);
    let payload_b = b"beta content ".repeat(250);
    write_tar_with_long_name(
        &tar_path,
        &[("dir/a.txt", &payload_a), (&long_name, &payload_b)],
    );

    let plan = inspect_lowspace(&tar_path, &LowSpaceLimits::default());
    assert!(plan.eligible, "expected eligible tar plan: {plan:?}");
    assert_eq!(plan.format, LowSpaceFormat::Tar);
    assert_eq!(plan.strategy, LowSpaceStrategy::TailTruncate);
    assert_eq!(plan.file_count, 2);
    assert!(plan.fs_block_size >= 4096);

    let mut f = File::open(&tar_path).unwrap();
    let members = scan_tar_members(&mut f, &LowSpaceLimits::default()).unwrap();
    assert_eq!(members.len(), 2);
    assert!(members[1].data_offset - members[1].member_start_offset > 512);
    drop(f);

    let summary = extract_tar_backward_with_journal(
        &tar_path,
        &out_dir,
        Some(&jdir),
        true,
        &LowSpaceLimits::default(),
    )
    .expect("tar backward extraction failed");
    assert_eq!(summary.files_extracted, 2);
    assert_eq!(summary.verified_files, 2);
    assert!(summary.batches_committed >= 1);
    assert!(summary.deleted_empty_archive);
    assert!(!tar_path.exists());
    assert_eq!(fs::read(out_dir.join("dir/a.txt")).unwrap(), payload_a);
    assert_eq!(fs::read(out_dir.join(&long_name)).unwrap(), payload_b);
    assert!(load_journal_state(&jdir, &tar_path).unwrap().is_none());
}

#[test]
fn zip_aes256_extracts_truncates_in_place_and_rejects_wrong_password() {
    let dir = tempdir().unwrap();
    let zip_path = dir.path().join("secret.zip");
    let out_bad = dir.path().join("out_bad");
    let out_ok = dir.path().join("out_ok");
    let jdir = dir.path().join("journal");
    let payload_a = b"top secret KArchiver payload A ".repeat(120);
    let payload_b = b"top secret KArchiver payload B ".repeat(180);
    write_zip_with_aes(
        &zip_path,
        "correct-horse-42",
        &[("docs/a.txt", &payload_a), ("docs/b.txt", &payload_b)],
    );

    let plan = inspect_lowspace(&zip_path, &LowSpaceLimits::default());
    assert!(plan.eligible);
    assert_eq!(plan.format, LowSpaceFormat::Zip);
    assert!(plan.requires_password);

    let missing = extract_zip_lowspace_with_journal(
        &zip_path,
        &out_bad,
        Some(&jdir),
        None,
        false,
        &LowSpaceLimits::default(),
    );
    assert_eq!(missing.unwrap_err(), LowSpaceFailure::PasswordRequired);

    let wrong = extract_zip_lowspace_with_journal(
        &zip_path,
        &out_bad,
        Some(&jdir),
        Some(b"wrong-password"),
        false,
        &LowSpaceLimits::default(),
    );
    assert_eq!(wrong.unwrap_err(), LowSpaceFailure::WrongPassword);
    assert!(zip_path.exists());

    let ok = extract_zip_lowspace_with_journal(
        &zip_path,
        &out_ok,
        Some(&jdir),
        Some(b"correct-horse-42"),
        true,
        &LowSpaceLimits::default(),
    )
    .expect("expected AES-256 extraction to succeed");
    assert_eq!(ok.files_extracted, 2);
    assert_eq!(ok.verified_files, 2);
    assert!(ok.deleted_empty_archive);
    assert_eq!(fs::read(out_ok.join("docs/a.txt")).unwrap(), payload_a);
    assert_eq!(fs::read(out_ok.join("docs/b.txt")).unwrap(), payload_b);
}

#[test]
fn zip_nested_members_survive_multiple_reclamation_batches() {
    let dir = tempdir().unwrap();
    let zip_path = dir.path().join("many.zip");
    let out_dir = dir.path().join("out");
    let journal_dir = dir.path().join("journal");
    let entries: Vec<_> = (0..(2 * karchiver_rs::lowspace::MAX_BATCH_FILES + 1))
        .map(|i| {
            (
                format!("group-{}/nested/entry-{i}.txt", i % 3),
                format!("distinct payload for entry {i}\n").into_bytes(),
            )
        })
        .collect();
    let borrowed: Vec<_> = entries
        .iter()
        .map(|(name, bytes)| (name.as_str(), bytes.as_slice()))
        .collect();
    write_zip_plain(&zip_path, &borrowed);

    let summary = extract_zip_lowspace_with_journal(
        &zip_path,
        &out_dir,
        Some(&journal_dir),
        None,
        false,
        &LowSpaceLimits::default(),
    )
    .expect("nested ZIP should remain readable across reclamation batches");
    assert_eq!(summary.files_extracted, entries.len() as u64);
    assert_eq!(summary.verified_files, entries.len() as u64);
    assert!(summary.batches_committed >= 3);
    assert!(!summary.deleted_empty_archive);
    for (name, expected) in entries {
        assert_eq!(fs::read(out_dir.join(name)).unwrap(), expected);
    }

    let remainder = zip::ZipArchive::new(File::open(&zip_path).unwrap()).unwrap();
    assert!(
        remainder.is_empty(),
        "retained remainder must be a valid empty ZIP"
    );
}

#[test]
fn zip_existing_output_is_not_overwritten_or_reclaimed() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("source.zip");
    let output = dir.path().join("out");
    let journal = dir.path().join("journal");
    fs::create_dir_all(output.join("nested")).unwrap();
    fs::write(output.join("nested/file.txt"), b"preexisting").unwrap();
    write_zip_plain(&archive, &[("nested/file.txt", b"archive contents")]);
    let original = fs::read(&archive).unwrap();

    let error = extract_zip_lowspace_with_journal(
        &archive,
        &output,
        Some(&journal),
        None,
        false,
        &LowSpaceLimits::default(),
    )
    .unwrap_err();
    assert_eq!(error, LowSpaceFailure::OverwriteConflict);
    assert_eq!(fs::read(&archive).unwrap(), original);
    assert_eq!(
        fs::read(output.join("nested/file.txt")).unwrap(),
        b"preexisting"
    );
}

#[test]
fn restore_zip_from_tail_rebuilds_valid_archive_from_truncated_prefix() {
    let dir = tempdir().unwrap();
    let zip_path = dir.path().join("multi.zip");
    let tail_path = dir.path().join("multi.tail");
    let restored_path = dir.path().join("restored.zip");
    let payload_a = b"keep me intact in restored zip ".repeat(80);
    let payload_b = b"this tail entry will be truncated away ".repeat(80);
    write_zip_plain(
        &zip_path,
        &[("first.txt", &payload_a), ("second.txt", &payload_b)],
    );

    let orig_bytes = fs::read(&zip_path).unwrap();
    let mut zf = File::open(&zip_path).unwrap();
    let mut archive = zip::ZipArchive::new(&mut zf).unwrap();
    let second_start = archive.by_index_raw(1).unwrap().header_start();
    // Locate EOCD to capture original Central Directory tail.
    let eocd_pos = orig_bytes
        .windows(4)
        .rposition(|w| w == [0x50, 0x4B, 0x05, 0x06])
        .unwrap();
    let cd_offset =
        u32::from_le_bytes(orig_bytes[eocd_pos + 16..eocd_pos + 20].try_into().unwrap()) as usize;
    let tail = &orig_bytes[cd_offset..];
    fs::write(&tail_path, tail).unwrap();
    let tail_sha = sha256_hex(tail);
    drop(archive);
    drop(zf);

    // Simulate interruption right after second entry was extracted & truncated away.
    let trunc = fs::OpenOptions::new().write(true).open(&zip_path).unwrap();
    trunc.set_len(second_start).unwrap();
    drop(trunc);

    let summary = restore_zip_from_tail(&zip_path, &tail_path, &restored_path, Some(&tail_sha))
        .expect("restore_zip_from_tail failed");
    assert_eq!(summary.entries_restored, 1);

    let rf = File::open(&restored_path).unwrap();
    let mut restored_zip = zip::ZipArchive::new(rf).unwrap();
    assert_eq!(restored_zip.len(), 1);
    let mut first = restored_zip.by_name("first.txt").unwrap();
    let mut content = Vec::new();
    std::io::Read::read_to_end(&mut first, &mut content).unwrap();
    assert_eq!(content, payload_a);
}

#[test]
fn compressed_tar_gz_and_tar_zst_stream_extract_with_verification() {
    let dir = tempdir().unwrap();
    let payload_a = b"gzip tar member content ".repeat(150);
    let payload_b = b"zstd tar member content ".repeat(200);

    // .tar.gz
    let gz_path = dir.path().join("bundle.tar.gz");
    let gz_out = dir.path().join("gz_out");
    {
        let file = File::create(&gz_path).unwrap();
        let enc = flate2::write::GzEncoder::new(file, flate2::Compression::fast());
        let mut builder = tar::Builder::new(enc);
        let mut hdr = tar::Header::new_gnu();
        hdr.set_size(payload_a.len() as u64);
        hdr.set_mode(0o644);
        hdr.set_entry_type(tar::EntryType::Regular);
        hdr.set_cksum();
        builder
            .append_data(&mut hdr, "sub/alpha.txt", payload_a.as_slice())
            .unwrap();
        builder.into_inner().unwrap().finish().unwrap();
    }
    let original_gz = fs::read(&gz_path).unwrap();
    let rejected_out = dir.path().join("rejected");
    let error = extract_compressed_tar_punch_hole(
        &gz_path,
        &rejected_out,
        false,
        &LowSpaceLimits::default(),
    )
    .expect_err("destructive compressed-stream reclamation is not enabled");
    assert_eq!(error, LowSpaceFailure::UnsupportedMethod);
    assert_eq!(fs::read(&gz_path).unwrap(), original_gz);
    assert!(!rejected_out.exists());

    let limits = LowSpaceLimits {
        require_punch_hole: false,
        ..Default::default()
    };
    let gz_summary = extract_compressed_tar_punch_hole(&gz_path, &gz_out, false, &limits)
        .expect("tar.gz extraction failed");
    assert_eq!(gz_summary.files_extracted, 1);
    assert_eq!(gz_summary.verified_files, 1);
    assert_eq!(gz_summary.bytes_reclaimed, 0);
    assert_eq!(fs::read(&gz_path).unwrap(), original_gz);
    assert_eq!(fs::read(gz_out.join("sub/alpha.txt")).unwrap(), payload_a);

    // .tar.zst
    let zst_path = dir.path().join("bundle.tar.zst");
    let zst_out = dir.path().join("zst_out");
    {
        let file = File::create(&zst_path).unwrap();
        let enc = zstd::stream::write::Encoder::new(file, 3).unwrap();
        let mut builder = tar::Builder::new(enc);
        let mut hdr = tar::Header::new_gnu();
        hdr.set_size(payload_b.len() as u64);
        hdr.set_mode(0o644);
        hdr.set_entry_type(tar::EntryType::Regular);
        hdr.set_cksum();
        builder
            .append_data(&mut hdr, "beta.txt", payload_b.as_slice())
            .unwrap();
        builder.into_inner().unwrap().finish().unwrap();
    }
    let zst_summary = extract_compressed_tar_punch_hole(&zst_path, &zst_out, true, &limits)
        .expect("tar.zst extraction failed");
    assert_eq!(zst_summary.files_extracted, 1);
    assert_eq!(zst_summary.verified_files, 1);
    assert!(zst_summary.deleted_empty_archive);
    assert_eq!(fs::read(zst_out.join("beta.txt")).unwrap(), payload_b);
}

#[test]
fn dual_slot_journal_survives_single_slot_corruption() {
    let dir = tempdir().unwrap();
    let jdir = dir.path().join("journal");
    let archive = dir.path().join("sample.zip");
    let base = |seq: u64| LowSpaceJournalState {
        version: 3,
        seq,
        format: LowSpaceFormat::Zip,
        archive_path: archive.to_string_lossy().into_owned(),
        dest_dir: dir.path().join("out").to_string_lossy().into_owned(),
        source_dev: 1,
        source_ino: 42,
        original_size_bytes: 1000,
        current_size_bytes: 500,
        remaining_entries: 1,
        files_extracted: seq,
        bytes_extracted: 500,
        bytes_reclaimed: 500,
        tail_sha256: None,
        tail_file: None,
        payload_sha256: String::new(),
    };
    write_journal_state(&jdir, &archive, base(1)).unwrap();
    write_journal_state(&jdir, &archive, base(2)).unwrap();
    // Corrupt slot A (seq=2); loader must cleanly fall back to valid slot B (seq=1).
    let slot_a = jdir.join(format!(
        "lowspace-{}.state-a",
        &sha256_hex(archive.to_string_lossy().as_bytes())[..16]
    ));
    fs::write(&slot_a, b"{corrupted json").unwrap();
    let loaded = load_journal_state(&jdir, &archive)
        .unwrap()
        .expect("expected fallback to valid slot-b");
    assert_eq!(loaded.seq, 1);
    clear_journal(&jdir, &archive);
    assert!(load_journal_state(&jdir, &archive).unwrap().is_none());
}

#[test]
fn read_back_crc32_verification_catches_bitflip() {
    let dir = tempdir().unwrap();
    let p = dir.path().join("check.bin");
    let data = b"integrity verified payload 123456";
    let expected = crc32_digest(data);
    fs::write(&p, data).unwrap();
    assert!(verify_file_crc32_nofollow(&p, data.len() as u64, expected).is_ok());
    let mut corrupted = data.to_vec();
    corrupted[5] ^= 0x01;
    fs::write(&p, &corrupted).unwrap();
    assert_eq!(
        verify_file_crc32_nofollow(&p, data.len() as u64, expected).unwrap_err(),
        LowSpaceFailure::VerifyFailed
    );
}

#[test]
fn punch_hole_aligned_is_safe_on_small_or_tmpfs_file() {
    let dir = tempdir().unwrap();
    let p = dir.path().join("hole.bin");
    let f = fs::OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(true)
        .open(&p)
        .unwrap();
    f.set_len(64 * 1024).unwrap();
    match punch_hole_aligned(&f, 0, 32 * 1024, 4096) {
        Ok(n) => assert_eq!(n, 32 * 1024),
        Err(LowSpaceFailure::PunchHoleUnsupported) => {}
        Err(other) => panic!("unexpected error: {other:?}"),
    }
}

#[test]
fn split_volume_reader_seeks_across_numbered_volumes_and_reads_exact_span() {
    use std::io::{Read, Seek, SeekFrom};

    let dir = tempdir().unwrap();
    let p1 = dir.path().join("data.zip.001");
    let p2 = dir.path().join("data.zip.002");
    let p3 = dir.path().join("data.zip.003");
    fs::write(&p1, b"AAAAABBBBB").unwrap();
    fs::write(&p2, b"CCCCCDDDDD").unwrap();
    fs::write(&p3, b"EEEEE").unwrap();

    let parts = discover_split_volumes(&p2).expect("numbered split discovery failed");
    assert_eq!(parts.len(), 3);
    let mut reader = SplitVolumeReader::open(parts).unwrap();
    assert_eq!(reader.total_len(), 25);
    assert_eq!(reader.part_count(), 3);

    // Read across all 3 volume boundaries.
    reader.seek(SeekFrom::Start(5)).unwrap();
    let mut buf = vec![0u8; 18];
    reader.read_exact(&mut buf).unwrap();
    assert_eq!(&buf, b"BBBBBCCCCCDDDDDEEE");

    // Seek from end and confirm tail bytes.
    reader.seek(SeekFrom::End(-5)).unwrap();
    let mut tail = vec![0u8; 5];
    reader.read_exact(&mut tail).unwrap();
    assert_eq!(&tail, b"EEEEE");
}

#[test]
fn native_split_zip_discovery_orders_z01_before_zip() {
    let dir = tempdir().unwrap();
    let z01 = dir.path().join("backup.z01");
    let z02 = dir.path().join("backup.z02");
    let ztail = dir.path().join("backup.zip");
    fs::write(&z01, b"part1").unwrap();
    fs::write(&z02, b"part2").unwrap();
    fs::write(&ztail, b"end").unwrap();

    let parts = discover_split_volumes(&ztail).expect("native split zip discovery failed");
    assert_eq!(parts.len(), 3);
    assert!(parts[0].path.ends_with("backup.z01"));
    assert!(parts[1].path.ends_with("backup.z02"));
    assert!(parts[2].path.ends_with("backup.zip"));
    assert_eq!(parts[2].logical_start, 10);
}

#[test]
fn stream_chunked_store_truncates_only_after_complete_verification() {
    let dir = tempdir().unwrap();
    let archive_path = dir.path().join("large_store.bin");
    let out_path = dir.path().join("extracted.bin");

    let prefix = b"PREFIX_HEADER_32_BYTES_012345678";
    let payload: Vec<u8> = (0..(256 * 1024 + 137)).map(|i| (i % 251) as u8).collect();
    let expected_crc = crc32_digest(&payload);

    let mut blob = Vec::with_capacity(prefix.len() + payload.len());
    blob.extend_from_slice(prefix);
    blob.extend_from_slice(&payload);
    fs::write(&archive_path, &blob).unwrap();

    assert_eq!(plan_stream_chunks(1024, 512, 256), 4);
    assert_eq!(plan_stream_chunks(100, 512, 256), 1);

    let (chunks, reclaimed) = extract_store_chunked_tail_truncate(
        &archive_path,
        prefix.len() as u64,
        payload.len() as u64,
        &out_path,
        64 * 1024,
        Some(expected_crc),
    )
    .expect("chunked store extraction failed");

    assert_eq!(chunks, 5);
    assert_eq!(reclaimed, payload.len() as u64);
    assert_eq!(
        fs::metadata(&archive_path).unwrap().len(),
        prefix.len() as u64
    );
    assert_eq!(fs::read(&out_path).unwrap(), payload);
}

#[test]
fn stream_checkpoint_index_persists_and_verifies_monotonic_offsets() {
    let dir = tempdir().unwrap();
    let archive_path = dir.path().join("huge.tar.zst");
    let ckpt_path = dir.path().join("huge.ckpt.json");

    let mut idx = StreamCheckpointIndex::new(LowSpaceFormat::TarZst, &archive_path, 1_000_000);
    idx.push_checked(StreamCheckpoint {
        input_offset: 100_000,
        output_offset: 256 * 1024 * 1024,
        crc32_so_far: 0x1122_3344,
        window_sha256: sha256_hex(b"window-1"),
    })
    .unwrap();
    idx.push_checked(StreamCheckpoint {
        input_offset: 220_000,
        output_offset: 512 * 1024 * 1024,
        crc32_so_far: 0x5566_7788,
        window_sha256: sha256_hex(b"window-2"),
    })
    .unwrap();
    // Non-monotonic output offset must be rejected.
    assert_eq!(
        idx.push_checked(StreamCheckpoint {
            input_offset: 300_000,
            output_offset: 400 * 1024 * 1024,
            crc32_so_far: 0,
            window_sha256: String::new(),
        })
        .unwrap_err(),
        LowSpaceFailure::BadFormat
    );

    idx.save_atomic(&ckpt_path).unwrap();
    let loaded = StreamCheckpointIndex::load_checked(&ckpt_path).unwrap();
    assert_eq!(loaded.checkpoints.len(), 2);
    assert_eq!(
        loaded
            .latest_at_or_before(300 * 1024 * 1024)
            .unwrap()
            .crc32_so_far,
        0x1122_3344
    );
}

#[test]
fn deflate_stream_decoder_records_and_verifies_mid_stream_checkpoints() {
    let dir = tempdir().unwrap();
    let ckpt_dir = dir.path().join("ckpts");
    let archive_path = dir.path().join("stream.zlib");
    let raw_payload: Vec<u8> = (0..(256 * 1024))
        .map(|i| ((i * 31 + 17) % 256) as u8)
        .collect();
    let expected_crc = crc32_digest(&raw_payload);

    let mut enc = flate2::write::ZlibEncoder::new(Vec::new(), flate2::Compression::fast());
    enc.write_all(&raw_payload).unwrap();
    let compressed = enc.finish().unwrap();

    let mut decoded = Vec::with_capacity(raw_payload.len());
    let (out, idx) = decompress_deflate_with_checkpoints(
        compressed.as_slice(),
        &mut decoded,
        true,
        &archive_path,
        &ckpt_dir,
        64 * 1024,
        compressed.len() as u64,
    )
    .expect("checkpointed deflate decode failed");

    assert_eq!(out.total_out, raw_payload.len() as u64);
    assert_eq!(out.crc32, expected_crc);
    assert_eq!(decoded, raw_payload);
    assert!(out.checkpoints_written >= 1);
    for cp in &idx.checkpoints {
        verify_deflate_checkpoint_window(&ckpt_dir, cp)
            .expect("persisted 32 KiB window failed SHA-256 verification");
    }
    let reloaded = StreamCheckpointIndex::load_checked(&ckpt_dir.join("stream.ckpt.json")).unwrap();
    assert_eq!(reloaded.checkpoints.len(), out.checkpoints_written);
}

#[test]
fn zip_and_tar_without_a_journal_preserve_original_bytes() {
    let td = tempdir().unwrap();
    let zip = td.path().join("nested.zip");
    let tar = td.path().join("nested.tar");
    let entries: &[(&str, &[u8])] = &[("nested/member.txt", b"original content")];
    write_zip_plain(&zip, entries);
    write_tar_with_long_name(&tar, entries);
    for (name, input) in [("ZIP", zip), ("TAR", tar)] {
        let before = fs::read(&input).unwrap();
        let out = td.path().join(name);
        let result = karchiver_rs::lowspace::extract_lowspace_auto(
            &input,
            &out,
            None,
            None,
            true,
            &LowSpaceLimits::default(),
        )
        .unwrap();
        assert_eq!(result.verified_files, 1);
        assert_eq!(result.bytes_reclaimed, 0);
        assert_eq!(fs::read(&input).unwrap(), before);
        assert_eq!(fs::read(out.join(entries[0].0)).unwrap(), entries[0].1);
    }
}

#[test]
fn tar_kept_remainder_is_a_readable_empty_tar() {
    let td = tempdir().unwrap();
    let src = td.path().join("archive.tar");
    write_tar_with_long_name(&src, &[("data.txt", b"payload")]);
    let result = extract_tar_backward_with_journal(
        &src,
        &td.path().join("out"),
        Some(&td.path().join("journal")),
        false,
        &LowSpaceLimits::default(),
    )
    .unwrap();
    assert_eq!(result.files_extracted, 1);
    assert!(!result.deleted_empty_archive);
    assert_eq!(fs::read(&src).unwrap(), vec![0; 1024]);
    assert!(
        tar::Archive::new(File::open(src).unwrap())
            .entries()
            .unwrap()
            .next()
            .is_none()
    );
}

#[test]
fn zip_restore_accepts_a_prefix_ending_at_the_original_central_directory() {
    let td = tempdir().unwrap();
    let src = td.path().join("original.zip");
    let cut = td.path().join("prefix.zip");
    let saved = td.path().join("original.tail");
    let dst = td.path().join("restored.zip");
    write_zip_plain(&src, &[("one.txt", b"one"), ("nested/two.txt", b"two")]);
    let archive = fs::read(&src).unwrap();
    let eocd = archive.len() - 22;
    let cd = u32::from_le_bytes(archive[eocd + 16..eocd + 20].try_into().unwrap()) as usize;
    fs::write(&cut, &archive[..cd]).unwrap();
    fs::write(&saved, &archive[cd..]).unwrap();
    let restored =
        restore_zip_from_tail(&cut, &saved, &dst, Some(&sha256_hex(&archive[cd..]))).unwrap();
    assert_eq!(restored.entries_restored, 2);
    assert_eq!(fs::read(&dst).unwrap(), archive);
}
