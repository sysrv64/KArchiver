//! Regression tests for Phase 1 Rust core hardening fixes.

use std::fs;
use std::io::Write;
use std::path::Path;

use crc32fast::Hasher as Crc32;
use karchiver_rs::backend;
use karchiver_rs::error::ArchiveError;
use karchiver_rs::format::Format;
use karchiver_rs::io_util::Limits;
use tempfile::tempdir;

fn crc32(data: &[u8]) -> u32 {
    let mut h = Crc32::new();
    h.update(data);
    h.finalize()
}

fn write_7z_container(path: &Path, body_after_start: &[u8], next_header: &[u8]) {
    let mut buf = Vec::with_capacity(32 + body_after_start.len() + next_header.len());
    // 7z signature + version 0.4
    buf.extend_from_slice(&[0x37, 0x7a, 0xbc, 0xaf, 0x27, 0x1c, 0x00, 0x04]);
    // Placeholder start header CRC
    buf.extend_from_slice(&[0u8; 4]);
    let next_offset = body_after_start.len() as u64;
    let next_size = next_header.len() as u64;
    let next_crc = crc32(next_header);
    let mut rest = Vec::with_capacity(20);
    rest.extend_from_slice(&next_offset.to_le_bytes());
    rest.extend_from_slice(&next_size.to_le_bytes());
    rest.extend_from_slice(&next_crc.to_le_bytes());
    let start_crc = crc32(&rest);
    buf[8..12].copy_from_slice(&start_crc.to_le_bytes());
    buf.extend_from_slice(&rest);
    buf.extend_from_slice(body_after_start);
    buf.extend_from_slice(next_header);
    fs::write(path, &buf).unwrap();
}

#[test]
fn sevenz_encoded_header_rejects_4gib_ppmd_on_list_and_extract() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("ppmd_bomb.7z");
    // ENCODED_HEADER (0x17) -> PACK_INFO (0x06) -> UNPACK_INFO (0x07) with PPMd 4 GiB
    let next_header: Vec<u8> = vec![
        0x17, // kEncodedHeader
        0x06, // kPackInfo
        0x00, // pack_pos = 0
        0x01, // num_pack_streams = 1
        0x09, // kSize
        0x04, // pack_size = 4 bytes
        0x00, // kEnd (PackInfo)
        0x07, // kUnpackInfo
        0x0b, // kFolder
        0x01, // num_folders = 1
        0x00, // external = 0
        0x01, // num_coders = 1
        0x23, // flags: id_size=3, has_attrs=0x20 (not complex)
        0x03, 0x04, 0x01, // PPMd method ID
        0x05, // props_size = 5
        0x06, 0xd8, 0xff, 0xff, 0xff, // order=6, mem_size ~= 4 GiB
        0x0c, // kCodersUnpackSize
        0x10, // unpack_size = 16
        0x00, // kEnd (UnpackInfo)
        0x00, // kEnd (EncodedHeader)
    ];
    write_7z_container(&archive, &[0u8; 4], &next_header);

    let list_res = backend::list(&archive, Format::SevenZ);
    assert!(
        matches!(list_res, Err(ArchiveError::LimitExceeded(_))),
        "expected LimitExceeded on 4 GiB PPMd header during list, got {list_res:?}"
    );
    let out = dir.path().join("out");
    let extract_res = backend::extract(&archive, &out, Format::SevenZ, &Limits::default());
    assert!(
        matches!(extract_res, Err(ArchiveError::LimitExceeded(_))),
        "expected LimitExceeded on 4 GiB PPMd header during extract, got {extract_res:?}"
    );
}

#[test]
fn sevenz_rejects_inflated_pack_size_without_abort() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("inflated_pack.7z");
    // Plain HEADER (0x01) -> MAIN_STREAMS_INFO (0x04) -> PACK_INFO with pack_size = 100 GiB
    let mut next_header: Vec<u8> = vec![
        0x01, // kHeader
        0x04, // kMainStreamsInfo
        0x06, // kPackInfo
        0x00, // pack_pos = 0
        0x01, // num_pack_streams = 1
        0x09, // kSize
    ];
    // 7z variable u64 encoding for 100_000_000_000 (0x17_4876_E800)
    let big: u64 = 100_000_000_000;
    next_header.push(0xfe); // 6 extra bytes
    next_header.extend_from_slice(&big.to_le_bytes()[..6]);
    next_header.extend_from_slice(&[
        0x00, // kEnd (PackInfo)
        0x07, // kUnpackInfo
        0x0b, // kFolder
        0x01, // num_folders = 1
        0x00, // external = 0
        0x01, // num_coders = 1
        0x01, // Copy coder (id_size = 1)
        0x00, // Copy method ID
        0x0c, // kCodersUnpackSize
        0x01, // unpack_size = 1
        0x00, // kEnd (UnpackInfo)
        0x00, // kEnd (MainStreamsInfo)
        0x05, // kFilesInfo
        0x01, // num_files = 1
        0x00, // kEnd (FilesInfo)
        0x00, // kEnd (Header)
    ]);
    write_7z_container(&archive, &[0u8; 4], &next_header);

    let res = backend::list(&archive, Format::SevenZ);
    assert!(
        res.is_err(),
        "expected rejection of inflated 7z pack_size, got {res:?}"
    );
}

#[test]
fn sevenz_corrupt_lzma2_test_terminates_without_hanging() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("corrupt_lzma2.7z");
    // Valid 7z container with 1 LZMA2 folder whose payload starts with 0xE0
    // (reset all) + sizes + invalid props byte 0xFF.
    let payload: Vec<u8> = vec![0xe0, 0x00, 0x04, 0x00, 0x02, 0xff, 0x00, 0x00];
    let name_utf16: Vec<u8> = "a.bin"
        .encode_utf16()
        .chain(std::iter::once(0u16))
        .flat_map(u16::to_le_bytes)
        .collect();
    let name_prop_len = 1 + name_utf16.len();
    let mut next_header: Vec<u8> = vec![
        0x01, // kHeader
        0x04, // kMainStreamsInfo
        0x06, // kPackInfo
        0x00, // pack_pos = 0
        0x01, // num_pack_streams = 1
        0x09, // kSize
        payload.len() as u8,
        0x00, // kEnd (PackInfo)
        0x07, // kUnpackInfo
        0x0b, // kFolder
        0x01, // num_folders = 1
        0x00, // external = 0
        0x01, // num_coders = 1
        0x21, // id_size=1, has_attrs=0x20
        0x21, // LZMA2
        0x01, // props_size = 1
        0x16, // 8 MiB dict
        0x0c, // kCodersUnpackSize
        0x05, // unpack_size = 5
        0x00, // kEnd (UnpackInfo)
        0x00, // kEnd (MainStreamsInfo)
        0x05, // kFilesInfo
        0x01, // num_files = 1
        0x11, // kName
        name_prop_len as u8,
        0x00, // external = 0
    ];
    next_header.extend_from_slice(&name_utf16);
    next_header.extend_from_slice(&[0x00, 0x00]); // kEnd (FilesInfo, Header)
    write_7z_container(&archive, &payload, &next_header);

    let report = backend::test_archive(&archive, Format::SevenZ, &Limits::default()).unwrap();
    assert!(!report.ok(), "corrupt LZMA2 7z must report test failure");
}

#[test]
fn sevenz_rejects_oversized_next_header() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("huge_header.7z");
    // Write a 7z start header claiming next_header_size = 8 MiB (> 4 MiB preflight cap).
    let mut buf = vec![0u8; 32];
    buf[0..8].copy_from_slice(&[0x37, 0x7a, 0xbc, 0xaf, 0x27, 0x1c, 0x00, 0x04]);
    let mut rest = Vec::with_capacity(20);
    rest.extend_from_slice(&0u64.to_le_bytes());
    rest.extend_from_slice(&(8u64 * 1024 * 1024).to_le_bytes());
    rest.extend_from_slice(&0u32.to_le_bytes());
    let start_crc = crc32(&rest);
    buf[8..12].copy_from_slice(&start_crc.to_le_bytes());
    buf[12..32].copy_from_slice(&rest);
    fs::write(&archive, &buf).unwrap();

    let res = backend::list(&archive, Format::SevenZ);
    assert!(
        matches!(res, Err(ArchiveError::LimitExceeded(_))),
        "expected LimitExceeded for oversized 7z next header, got {res:?}"
    );
}

#[test]
fn zip_edit_rejects_overlapping_entries() {
    let dir = tempdir().unwrap();
    let archive = dir.path().join("overlap.zip");
    // Build a minimal valid ZIP with 2 CD entries pointing at the same local header offset 0.
    let mut buf = Vec::new();
    let name1 = b"a.txt";
    let data = b"hello";
    let crc = crc32(data);
    // Local file header at offset 0
    buf.extend_from_slice(&0x04034b50u32.to_le_bytes());
    buf.extend_from_slice(&20u16.to_le_bytes()); // version needed
    buf.extend_from_slice(&0u16.to_le_bytes()); // flags
    buf.extend_from_slice(&0u16.to_le_bytes()); // method: stored
    buf.extend_from_slice(&0u16.to_le_bytes()); // time
    buf.extend_from_slice(&0u16.to_le_bytes()); // date
    buf.extend_from_slice(&crc.to_le_bytes());
    buf.extend_from_slice(&(data.len() as u32).to_le_bytes());
    buf.extend_from_slice(&(data.len() as u32).to_le_bytes());
    buf.extend_from_slice(&(name1.len() as u16).to_le_bytes());
    buf.extend_from_slice(&0u16.to_le_bytes()); // extra len
    buf.extend_from_slice(name1);
    buf.extend_from_slice(data);

    let cd_start = buf.len() as u32;
    for entry_name in [b"a.txt", b"b.txt"] {
        buf.extend_from_slice(&0x02014b50u32.to_le_bytes());
        buf.extend_from_slice(&20u16.to_le_bytes()); // made by
        buf.extend_from_slice(&20u16.to_le_bytes()); // needed
        buf.extend_from_slice(&0u16.to_le_bytes()); // flags
        buf.extend_from_slice(&0u16.to_le_bytes()); // method
        buf.extend_from_slice(&0u16.to_le_bytes()); // time
        buf.extend_from_slice(&0u16.to_le_bytes()); // date
        buf.extend_from_slice(&crc.to_le_bytes());
        buf.extend_from_slice(&(data.len() as u32).to_le_bytes());
        buf.extend_from_slice(&(data.len() as u32).to_le_bytes());
        buf.extend_from_slice(&(entry_name.len() as u16).to_le_bytes());
        buf.extend_from_slice(&0u16.to_le_bytes()); // extra
        buf.extend_from_slice(&0u16.to_le_bytes()); // comment
        buf.extend_from_slice(&0u16.to_le_bytes()); // disk
        buf.extend_from_slice(&0u16.to_le_bytes()); // internal attrs
        buf.extend_from_slice(&0u32.to_le_bytes()); // external attrs
        buf.extend_from_slice(&0u32.to_le_bytes()); // local header offset = 0 (overlapping!)
        buf.extend_from_slice(entry_name);
    }
    let cd_size = (buf.len() as u32) - cd_start;
    buf.extend_from_slice(&0x06054b50u32.to_le_bytes());
    buf.extend_from_slice(&0u16.to_le_bytes());
    buf.extend_from_slice(&0u16.to_le_bytes());
    buf.extend_from_slice(&2u16.to_le_bytes());
    buf.extend_from_slice(&2u16.to_le_bytes());
    buf.extend_from_slice(&cd_size.to_le_bytes());
    buf.extend_from_slice(&cd_start.to_le_bytes());
    buf.extend_from_slice(&0u16.to_le_bytes());
    fs::write(&archive, &buf).unwrap();

    let res = backend::zip::delete_entries(&archive, &["a.txt".to_string()], None);
    assert!(
        matches!(res, Err(ArchiveError::Security(_))),
        "expected Security error for overlapping ZIP CD entries, got {res:?}"
    );
}

#[cfg(unix)]
#[test]
fn zip_test_flags_escaping_symlink_and_reextract_replaces_existing_symlink() {
    let dir = tempdir().unwrap();

    // 1. Escaping symlink flagged by test_archive
    let evil = dir.path().join("evil_sym.zip");
    {
        let mut z = zip::ZipWriter::new(fs::File::create(&evil).unwrap());
        let opts = zip::write::SimpleFileOptions::default();
        z.add_symlink("escape", "../outside", opts).unwrap();
        z.finish().unwrap();
    }
    let report = backend::test_archive(&evil, Format::Zip, &Limits::default()).unwrap();
    assert!(!report.ok(), "escaping ZIP symlink must fail test_archive");

    // 2. Valid symlink extracted twice succeeds cleanly
    let good = dir.path().join("good_sym.zip");
    {
        let mut z = zip::ZipWriter::new(fs::File::create(&good).unwrap());
        z.start_file("real.txt", zip::write::SimpleFileOptions::default())
            .unwrap();
        z.write_all(b"target").unwrap();
        z.add_symlink("link.txt", "real.txt", zip::write::SimpleFileOptions::default())
            .unwrap();
        z.finish().unwrap();
    }
    let out = dir.path().join("out");
    backend::extract(&good, &out, Format::Zip, &Limits::default()).unwrap();
    backend::extract(&good, &out, Format::Zip, &Limits::default()).unwrap();
    assert_eq!(fs::read_link(out.join("link.txt")).unwrap(), Path::new("real.txt"));
}

#[cfg(unix)]
#[test]
fn tar_reextract_replaces_existing_symlink_and_rejects_oversized_ext_header() {
    let dir = tempdir().unwrap();

    // 1. Re-extract valid symlink TAR twice
    let good = dir.path().join("sym.tar");
    {
        let mut builder = tar::Builder::new(fs::File::create(&good).unwrap());
        let mut h = tar::Header::new_gnu();
        h.set_entry_type(tar::EntryType::Symlink);
        h.set_mode(0o777);
        h.set_size(0);
        builder.append_link(&mut h, "link.txt", "target.txt").unwrap();
        builder.finish().unwrap();
    }
    let out = dir.path().join("out");
    backend::extract(&good, &out, Format::Tar, &Limits::default()).unwrap();
    backend::extract(&good, &out, Format::Tar, &Limits::default()).unwrap();
    assert_eq!(fs::read_link(out.join("link.txt")).unwrap(), Path::new("target.txt"));

    // 2. Oversized GNU LongName ('L') header rejected with LimitExceeded before allocation
    let evil = dir.path().join("huge_l.tar");
    {
        let mut hdr = tar::Header::new_gnu();
        hdr.set_entry_type(tar::EntryType::GNULongName);
        hdr.set_size(50 * 1024 * 1024); // 50 MiB > 1 MiB cap
        hdr.set_path("././@LongLink").unwrap();
        hdr.set_cksum();
        let mut f = fs::File::create(&evil).unwrap();
        f.write_all(hdr.as_bytes()).unwrap();
        f.write_all(&vec![0u8; 1024]).unwrap();
    }
    let res = backend::list(&evil, Format::Tar);
    assert!(
        matches!(res, Err(ArchiveError::LimitExceeded(_))),
        "expected LimitExceeded for oversized TAR 'L' header, got {res:?}"
    );
}

#[test]
fn extract_into_own_dir_refuses_to_overwrite_source_archive() {
    let dir = tempdir().unwrap();

    // ZIP containing an entry with the archive's own filename
    let zip_path = dir.path().join("self.zip");
    {
        let mut z = zip::ZipWriter::new(fs::File::create(&zip_path).unwrap());
        z.start_file("self.zip", zip::write::SimpleFileOptions::default())
            .unwrap();
        z.write_all(b"evil overwrite").unwrap();
        z.finish().unwrap();
    }
    let orig_zip = fs::read(&zip_path).unwrap();
    let res = backend::extract(&zip_path, dir.path(), Format::Zip, &Limits::default());
    assert!(
        matches!(res, Err(ArchiveError::Security(_))),
        "expected Security refusal for ZIP self-overwrite, got {res:?}"
    );
    assert_eq!(fs::read(&zip_path).unwrap(), orig_zip);

    // TAR containing an entry with the archive's own filename
    let tar_path = dir.path().join("self.tar");
    {
        let mut builder = tar::Builder::new(fs::File::create(&tar_path).unwrap());
        let data = b"evil tar overwrite";
        let mut h = tar::Header::new_gnu();
        h.set_size(data.len() as u64);
        h.set_mode(0o644);
        h.set_cksum();
        builder.append_data(&mut h, "self.tar", &data[..]).unwrap();
        builder.finish().unwrap();
    }
    let orig_tar = fs::read(&tar_path).unwrap();
    let res = backend::extract(&tar_path, dir.path(), Format::Tar, &Limits::default());
    assert!(
        matches!(res, Err(ArchiveError::Security(_))),
        "expected Security refusal for TAR self-overwrite, got {res:?}"
    );
    assert_eq!(fs::read(&tar_path).unwrap(), orig_tar);
}

#[test]
fn rar_duplicate_entry_extract_succeeds() {
    // Build a valid RAR5 archive with two distinct names, then rewrite the
    // second header name to match the first and recompute its RAR5 header CRC32.
    let dir = tempdir().unwrap();
    let archive = dir.path().join("dup.rar");
    let mut b = rars::Builder::new(rars::ArchiveVersion::Rar50).compression_level(Some(0));
    b.add_bytes(b"same.txt".to_vec(), b"version one".to_vec(), None, None)
        .unwrap();
    b.add_bytes(b"tame.txt".to_vec(), b"version two".to_vec(), None, None)
        .unwrap();
    let mut bytes = Vec::new();
    b.write_to(&mut bytes, &rars::WriterResources::default(), None)
        .unwrap();

    // Parse RAR5 headers starting after the 8-byte signature to find "tame.txt".
    fn read_vint(data: &[u8], pos: &mut usize) -> u64 {
        let mut val = 0u64;
        let mut shift = 0u32;
        loop {
            let byte = data[*pos];
            *pos += 1;
            val |= u64::from(byte & 0x7f) << shift;
            if byte & 0x80 == 0 {
                return val;
            }
            shift += 7;
        }
    }
    let mut pos = 8usize;
    let mut patched = false;
    while pos + 4 < bytes.len() {
        let crc_pos = pos;
        pos += 4;
        let body_start = pos;
        let hdr_size = read_vint(&bytes, &mut pos) as usize;
        let body_end = pos + hdr_size;
        let hdr_type = read_vint(&bytes, &mut pos);
        let hdr_flags = read_vint(&bytes, &mut pos);
        let _extra = if hdr_flags & 0x01 != 0 {
            read_vint(&bytes, &mut pos)
        } else {
            0
        };
        let data_size = if hdr_flags & 0x02 != 0 {
            read_vint(&bytes, &mut pos) as usize
        } else {
            0
        };
        if hdr_type == 2 {
            if let Some(rel) = bytes[body_start..body_end]
                .windows(8)
                .position(|w| w == b"tame.txt")
            {
                let name_pos = body_start + rel;
                bytes[name_pos] = b's';
                let new_crc = crc32(&bytes[body_start..body_end]);
                bytes[crc_pos..crc_pos + 4].copy_from_slice(&new_crc.to_le_bytes());
                patched = true;
                break;
            }
        }
        pos = body_end + data_size;
        if hdr_type == 5 {
            break;
        }
    }
    assert!(patched, "failed to patch second RAR5 file header name");
    fs::write(&archive, &bytes).unwrap();

    let out = dir.path().join("out");
    backend::extract(&archive, &out, Format::Rar, &Limits::default()).unwrap();
    assert_eq!(fs::read(out.join("same.txt")).unwrap(), b"version two");
}
