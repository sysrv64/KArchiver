use std::fs;
use std::io::Write;

use karchiver_rs::{Format, backend, io_util::Limits};
use lz4_flex::frame::{BlockMode, BlockSize, FrameEncoder, FrameInfo};
use tempfile::tempdir;

fn frame(data: &[u8], block_size: BlockSize, mode: BlockMode) -> Vec<u8> {
    let info = FrameInfo::new()
        .block_size(block_size)
        .block_mode(mode)
        .content_size(Some(data.len() as u64))
        .block_checksums(true)
        .content_checksum(true);
    let mut encoder = FrameEncoder::with_frame_info(info, Vec::new());
    encoder.write_all(data).unwrap();
    encoder.finish().unwrap()
}

fn checked(data: &[u8]) -> Vec<u8> {
    frame(data, BlockSize::Max64KB, BlockMode::Independent)
}

fn tar_bytes() -> Vec<u8> {
    let mut builder = tar::Builder::new(Vec::new());
    for (name, data) in [("one.txt", b"first".as_slice()), ("two.txt", b"second")] {
        let mut header = tar::Header::new_ustar();
        header.set_mode(0o644);
        header.set_size(data.len() as u64);
        builder.append_data(&mut header, name, data).unwrap();
    }
    builder.into_inner().unwrap()
}

#[test]
fn concatenated_lz4_is_one_complete_output() {
    let temp = tempdir().unwrap();
    let path = temp.path().join("data.lz4");
    let mut data = Vec::new();
    for (size, mode, plain) in [
        (BlockSize::Max1MB, BlockMode::Linked, b"alpha\n".as_slice()),
        (BlockSize::Max64KB, BlockMode::Independent, b""),
        (BlockSize::Max64KB, BlockMode::Independent, b"beta\n"),
    ] {
        data.extend_from_slice(&frame(plain, size, mode));
    }
    fs::write(&path, &data).unwrap();

    let expected = b"alpha\nbeta\n";
    let limits = Limits::default();
    let report = backend::test_archive(&path, Format::Lz4, &limits).unwrap();
    assert!(report.failures.is_empty());
    assert_eq!(report.total_size, expected.len() as u64);
    assert_eq!(
        backend::read_entry_bytes(&path, Format::Lz4, "data", b"", 128).unwrap(),
        expected
    );
    let out = temp.path().join("out");
    backend::extract(&path, &out, Format::Lz4, &limits).unwrap();
    assert_eq!(fs::read(out.join("data")).unwrap(), expected);
    let capped = Limits {
        max_entry_size: expected.len() as u64 - 1,
        ..limits
    };
    let out_capped = temp.path().join("out-capped");
    assert!(backend::extract(&path, &out_capped, Format::Lz4, &capped).is_err());
    assert!(!out_capped.join("data").exists());
    assert_eq!(fs::read(path).unwrap(), data);
}

#[test]
fn tar_lz4_frames_can_end_inside_tar_records() {
    let temp = tempdir().unwrap();
    let path = temp.path().join("files.tar.lz4");
    let raw = tar_bytes();
    let parts = [&raw[..700], &raw[700..1500], &raw[1500..]];
    let packed: Vec<_> = parts.into_iter().flat_map(checked).collect();
    fs::write(&path, &packed).unwrap();
    let limits = Limits::default();
    let report = backend::test_archive(&path, Format::TarLz4, &limits).unwrap();
    assert!(report.failures.is_empty(), "{:?}", report.failures);
    assert_eq!(report.entries, 2);
    assert_eq!(report.total_size, 11);
    let listing = backend::list(&path, Format::TarLz4).unwrap();
    assert_eq!(listing, ["one.txt", "two.txt"]);
    let out = temp.path().join("out");
    backend::extract(&path, &out, Format::TarLz4, &limits).unwrap();
    assert_eq!(fs::read(out.join("one.txt")).unwrap(), b"first");
    assert_eq!(fs::read(out.join("two.txt")).unwrap(), b"second");
    assert_eq!(fs::read(path).unwrap(), packed);
}

#[test]
fn standalone_lz4_needs_a_complete_final_frame() {
    let temp = tempdir().unwrap();
    let path = temp.path().join("data.lz4");
    let frame = checked(b"complete data");
    // Damage disposable archives: remove an end mark, truncate a later frame,
    // or damage a later checksum. Do not publish a successful prefix.
    let mut bad_checksum = frame.clone();
    *bad_checksum.last_mut().unwrap() ^= 1;
    let prefix = checked(b"keep checking after this frame");
    let no_end = &frame[..frame.len() - 8];
    let out = temp.path().join("out");
    let limits = Limits::default();
    for damaged in [
        no_end.to_vec(),
        [prefix.as_slice(), no_end].concat(),
        [prefix.as_slice(), bad_checksum.as_slice()].concat(),
    ] {
        fs::write(&path, &damaged).unwrap();
        let report = backend::test_archive(&path, Format::Lz4, &limits).unwrap();
        assert!(!report.failures.is_empty());
        assert!(backend::extract(&path, &out, Format::Lz4, &limits).is_err());
        assert_eq!(fs::read_dir(&out).unwrap().count(), 0);
        assert_eq!(fs::read(&path).unwrap(), damaged);
    }
}

#[test]
fn tar_edit_does_not_replace_an_archive_with_an_incomplete_wrapper() {
    let temp = tempdir().unwrap();
    let path = temp.path().join("files.tar.lz4");
    let raw = tar_bytes();
    let frame = checked(&raw);
    let damaged = &frame[..frame.len() - 8];
    fs::write(&path, damaged).unwrap();
    assert!(backend::rename_entry(&path, Format::TarLz4, "one.txt", "renamed.txt").is_err());
    assert_eq!(fs::read(path).unwrap(), damaged);
}

#[cfg(unix)]
#[test]
fn concatenated_lz4_is_complete_when_read_through_an_fd() {
    use std::os::fd::AsRawFd;
    let temp = tempdir().unwrap();
    let path = temp.path().join("data.lz4");
    fs::write(&path, [checked(b"one"), checked(b"two")].concat()).unwrap();
    let file = fs::File::open(path).unwrap();
    let out = temp.path().join("out");
    backend::extract_from_fd(
        file.as_raw_fd(),
        &out,
        &Limits::default(),
        None,
        Some("data.lz4"),
    )
    .unwrap();
    assert_eq!(fs::read(out.join("data")).unwrap(), b"onetwo");
}

#[test]
fn legacy_lz4_still_ends_at_file_eof() {
    let temp = tempdir().unwrap();
    let path = temp.path().join("legacy.lz4");
    let payload = b"legacy archive without a modern EndMark";
    let block = lz4_flex::block::compress(payload);
    let mut framed = vec![0x02, 0x21, 0x4c, 0x18];
    framed.extend_from_slice(&(block.len() as u32).to_le_bytes());
    framed.extend_from_slice(&block);
    fs::write(&path, framed).unwrap();
    let out = temp.path().join("out");
    backend::extract(&path, &out, Format::Lz4, &Limits::default()).unwrap();
    assert_eq!(fs::read(out.join("legacy")).unwrap(), payload);
}

#[test]
fn empty_uncompressed_lz4_block_is_not_a_frame_end() {
    let temp = tempdir().unwrap();
    let path = temp.path().join("empty-block.lz4");
    let bytes = b"payload after an empty block";
    let mut encoder = FrameEncoder::new(Vec::new());
    encoder.write_all(bytes).unwrap();
    let mut frame = encoder.finish().unwrap();
    // With no size/dictionary/checksum fields, the header is exactly 7 bytes.
    // A zero-size *uncompressed* block has its high bit set, unlike EndMark.
    frame.splice(7..7, 0x8000_0000u32.to_le_bytes());
    fs::write(&path, frame).unwrap();
    assert_eq!(
        backend::read_entry_bytes(&path, Format::Lz4, "empty-block", b"", 128).unwrap(),
        bytes
    );
}
