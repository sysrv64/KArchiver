//! RAR backend built on the `rars` crate.
//!
//! Listing, verification, extraction and packing are implemented. Packing
//! targets RAR 5 with configurable compression level and optional header encryption.

use std::cell::RefCell;
use std::collections::{HashMap, VecDeque};
use std::fs::File;
use std::io::{self, BufWriter, Write};
use std::path::{Path, PathBuf};
use std::rc::Rc;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

use rars::{
    ArchiveReadOptions, ArchiveReader, ArchiveVersion, AttrSource, Builder, ExtractedEntryMeta,
    Rar50Scratch, ReadCancellation, WriteProgress, WriteProgressEvent, WriterResources,
};

use crate::backend::{
    CompressionOptions, ContentMatch, LevelScale, PreviewEntry, PreviewListing, TestFailure,
    TestReport, collect_sources,
};
use crate::content_search::{MAX_SEARCH_MATCHES, Scanner};
use crate::error::{ArchiveError, CANCEL_MARKER, LIMIT_MARKER, Result, classify_io};
use crate::io_util::{
    AtomicFile, IO_BUF_CAP, LimitState, Limits, PendingOutput, apply_dir_mtimes_bottom_up,
    check_cancelled, create_dir_all_checked, is_cancelled, log_warn, reject_symlink_ancestors,
    safe_join, sanitize_entry_name, set_file_mode, set_file_mtime,
};

type RarsError = rars::Error;
type RarsResult<T> = rars::Result<T>;

const CANCEL_CHECK_INTERVAL: u64 = 65536;

const RAR5_DICT_LIMIT_DEFAULT: u64 = 64 * 1024 * 1024;
const RAR5_DICT_LIMIT_RELAXED: u64 = 256 * 1024 * 1024;
const RAR_WORKSPACE_LIMIT_DEFAULT: u64 = 128 * 1024 * 1024;
const RAR_WORKSPACE_LIMIT_RELAXED: u64 = 384 * 1024 * 1024;
const RAR5_SCRATCH_MIN_BYTES: u64 = 64 * 1024 * 1024;
const RAR5_SCRATCH_MAX_BYTES: u64 = 64 * 1024 * 1024 * 1024;

fn is_relaxed_limits(limits: &Limits) -> bool {
    limits.max_total_size > Limits::default().max_total_size
}

fn read_options<'a>(password: Option<&'a [u8]>, limits: &Limits) -> ArchiveReadOptions<'a> {
    let relaxed = is_relaxed_limits(limits);
    let dict_limit = if relaxed {
        RAR5_DICT_LIMIT_RELAXED
    } else {
        RAR5_DICT_LIMIT_DEFAULT
    };
    let workspace_limit = if relaxed {
        RAR_WORKSPACE_LIMIT_RELAXED
    } else {
        RAR_WORKSPACE_LIMIT_DEFAULT
    };
    ArchiveReadOptions::with_optional_password(password)
        .with_max_rar50_dictionary_bytes(dict_limit)
        .with_max_reader_workspace_bytes(workspace_limit)
}

/// Decode one independent RAR 2.9 payload from Molt's pinned source. Frame it
/// as a single file so rars enforces its reader workspace budget and CRC even
/// when the source is a SAF descriptor. Never reopen a path or trust an on-disk
/// size field for allocations here.
pub(crate) fn decode_molt_member(packed: &[u8], size: usize, crc: u32) -> Option<Vec<u8>> {
    const MAX_BYTES: usize = 8 * 1024 * 1024;
    if packed.is_empty() || packed.len() > MAX_BYTES || !(1..=MAX_BYTES).contains(&size) {
        return None;
    }
    let mut frame = Vec::with_capacity(60 + packed.len());
    frame
        .extend_from_slice(b"Rar!\x1a\x07\x00\xcf\x90\x73\x00\x00\x0d\x00\x00\x00\x00\x00\x00\x00");
    // LONG_BLOCK, 4 MiB dictionary, DOS regular file, one-byte name.
    let mut header = [0u8; 33];
    header[2..7].copy_from_slice(&[0x74, 0xc0, 0x80, 33, 0]);
    header[7..11].copy_from_slice(&(packed.len() as u32).to_le_bytes());
    header[11..15].copy_from_slice(&(size as u32).to_le_bytes());
    header[15] = 2;
    header[16..20].copy_from_slice(&crc.to_le_bytes());
    header[24..].copy_from_slice(&[29, 0x33, 1, 0, 32, 0, 0, 0, b'x']);
    let checksum = crate::lowspace::crc32_digest(&header[2..]) as u16;
    header[..2].copy_from_slice(&checksum.to_le_bytes());
    frame.extend_from_slice(&header);
    frame.extend_from_slice(packed);
    frame.extend_from_slice(&[0xc4, 0x3d, 0x7b, 0, 0x40, 7, 0]);
    let options = || {
        read_options(None, &Limits::default())
            .with_max_reader_workspace_bytes(64 * 1024 * 1024)
            .with_max_member_output_bytes(size as u64)
            .with_strict_member_sizes(true)
    };
    let archive = ArchiveReader::read_owned_with_options(frame, options()).ok()?;
    let output = archive.read_member_at_with_options(0, options()).ok()??;
    (output.len() == size).then_some(output)
}

#[test]
fn molt_member_checks_size_and_crc() {
    let data = b"hello";
    let packed = rars::codec::rar29::unpack29_encode_literals(data).unwrap();
    let crc = crate::lowspace::crc32_digest(data);
    assert_eq!(decode_molt_member(&packed, data.len(), crc).unwrap(), data);
    assert!(decode_molt_member(&packed, data.len(), crc ^ 1).is_none());
    assert!(decode_molt_member(&packed, usize::MAX, crc).is_none());
    assert!(decode_molt_member(&packed[..2], data.len(), crc).is_none());
}

const MOLT_RR_PREFIX_LIMIT: usize = 8 * 1024 * 1024;
const MOLT_RR_PAYLOAD_LIMIT: usize = 2 * 1024 * 1024 - 64 * 1024;

/// Limit this independent recovery profile before calling the existing
/// codec's public recovery APIs. No password or decoded file is involved.
fn molt_rr_plan(
    prefix_len: usize,
    percent: u64,
) -> Option<rars::recovery::rar5::InlineRecoveryPlan> {
    if !(16..=MOLT_RR_PREFIX_LIMIT).contains(&prefix_len) || !(1..=20).contains(&percent) {
        return None;
    }
    let plan = rars::recovery::rar5::plan_inline_recovery(prefix_len as u64, percent).ok()?;
    let payload = plan.payload_size().ok()?;
    (payload > 0 && payload <= MOLT_RR_PAYLOAD_LIMIT as u64).then_some(plan)
}

pub(crate) fn molt_rar5_recovery_size(prefix_len: usize, percent: u64) -> Option<usize> {
    molt_rr_plan(prefix_len, percent)?
        .payload_size()
        .ok()?
        .try_into()
        .ok()
}

pub(crate) fn build_molt_rar5_recovery(prefix: &[u8], percent: u64) -> Option<Vec<u8>> {
    let plan = molt_rr_plan(prefix.len(), percent)?;
    let payload =
        rars::recovery::rar5::build_structural_inline_recovery_data(prefix, percent).ok()?;
    (payload.len() as u64 == plan.payload_size().ok()?).then_some(payload)
}

/// Admit only the writer's canonical geometry and parity. A healthy prefix
/// alone is not enough: a malformed recovery record may still appear valid
/// until the day its parity is actually needed. Recovery chunks contain a
/// variable CRC64 and a writer-selected final eight-byte state; all other
/// fields and parity must reproduce exactly for the same protected bytes.
pub(crate) fn verify_molt_rar5_recovery(prefix: &[u8], payload: &[u8], percent: u64) -> bool {
    use rars::recovery::rar5::{crc64_xz, repair_inline_recovery_prefix};
    let Some(plan) = molt_rr_plan(prefix.len(), percent) else {
        return false;
    };
    if plan.payload_size().ok() != Some(payload.len() as u64) {
        return false;
    }
    let Some(expected) = build_molt_rar5_recovery(prefix, percent) else {
        return false;
    };
    let shard_size = plan.shard_size as usize;
    let header_size = plan.header_size as usize;
    if shard_size < header_size || header_size < 20 {
        return false;
    }
    let equivalent = payload
        .chunks_exact(shard_size)
        .zip(expected.chunks_exact(shard_size))
        .all(|(actual, canonical)| {
            actual[..4] == canonical[..4]
                && actual[12..header_size - 8] == canonical[12..header_size - 8]
                && actual[header_size..] == canonical[header_size..]
                && crc64_xz(&actual[12..])
                    == u64::from_le_bytes(actual[4..12].try_into().expect("CRC64"))
        });
    // The recovery reader now sees only the already-bounded canonical
    // dimensions, and independently checks the protected prefix states.
    equivalent
        && repair_inline_recovery_prefix(prefix, payload).is_ok_and(|restored| restored == prefix)
}

#[cfg(test)]
#[test]
fn molt_rr_rejects_rechecksummed_wrong_parity_or_changed_source() {
    use rars::recovery::rar5::crc64_xz;
    let prefix: Vec<u8> = (0..32769).map(|n| (n % 251) as u8).collect();
    let parity = build_molt_rar5_recovery(&prefix, 10).unwrap();
    assert!(verify_molt_rar5_recovery(&prefix, &parity, 10));
    let plan = molt_rr_plan(prefix.len(), 10).unwrap();
    let mut corrupt = parity.clone();
    let shard = &mut corrupt[..plan.shard_size as usize];
    shard[plan.header_size as usize] ^= 1;
    let repaired_crc = crc64_xz(&shard[12..]).to_le_bytes();
    shard[4..12].copy_from_slice(&repaired_crc);
    assert!(!verify_molt_rar5_recovery(&prefix, &corrupt, 10));
    let mut changed = prefix.clone();
    changed[1024] ^= 1;
    assert!(!verify_molt_rar5_recovery(&changed, &parity, 10));
    assert!(!verify_molt_rar5_recovery(
        &prefix,
        &parity[..parity.len() - 1],
        10
    ));
    assert!(!verify_molt_rar5_recovery(&prefix, &parity, 0));
    assert!(build_molt_rar5_recovery(&prefix, 21).is_none());
}

/// Decode a single original RAR 4 or 5 file block, including its encryption, hash
/// and compression metadata. Molt retains the original archive descriptor.
pub(crate) fn decode_molt_rar(
    block: &[u8],
    size: usize,
    password: &[u8],
    legacy: bool,
) -> Option<Vec<u8>> {
    if size > 8 * 1024 * 1024 {
        return None;
    }
    let archive = molt_rar_frame(block, size as u64, password, legacy)?;
    if let rars::ArchiveMemberRef::Rar50Plus(file) = archive.member_refs().next()?
        && file.is_directory()
    {
        // Directory records have no payload for open_member/read_member_at to verify.
        // Authenticate the writer's password record and its checksum of the empty file.
        let enc = file.encryption.as_ref()?;
        if password.is_empty()
            || size != 0
            || file.packed_size() != 0
            || !file.is_stored()
            || enc.version != 0
            || !matches!(enc.flags, 1 | 3)
            || enc.kdf_count > 20
            || file.hash.is_some()
        {
            return None;
        }
        let check = enc.check_value.as_ref()?;
        if check[..8] == [0; 8] {
            return None;
        } // Format sentinel for an absent verifier.
        let keys =
            rars::crypto::rar50::Rar50Keys::derive(password, enc.salt, enc.kdf_count).ok()?;
        keys.check_password(check).ok()?;
        let empty_crc = if enc.flags & 2 != 0 {
            keys.mac_crc32(0)
        } else {
            0
        };
        return (file.data_crc32 == Some(empty_crc)).then(Vec::new);
    }
    let output = archive
        .read_member_at_with_options(0, molt_options(password, size as u64))
        .ok()??;
    (output.len() == size).then_some(output)
}

fn molt_options(password: &[u8], size: u64) -> ArchiveReadOptions<'_> {
    read_options(
        (!password.is_empty()).then_some(password),
        &Limits::default(),
    )
    .with_max_reader_workspace_bytes(64 * 1024 * 1024)
    .with_max_member_output_bytes(size)
    .with_strict_member_sizes(true)
    .with_threads(1)
}

fn molt_rar_frame(block: &[u8], size: u64, password: &[u8], legacy: bool) -> Option<rars::Archive> {
    if block.len() > 8 * 1024 * 1024 + 64 * 1024 {
        return None;
    }
    // Each frame has a plain single-volume main header and a relocatable ENDARC.
    let (prefix, end): (&[u8], &[u8]) = if legacy {
        (
            b"Rar!\x1a\x07\x00\xcf\x90\x73\x00\x00\x0d\x00\x00\x00\x00\x00\x00\x00",
            b"\xc4\x3d\x7b\x00\x40\x07\x00",
        )
    } else {
        (
            b"Rar!\x1a\x07\x01\x00\xc5\x1a\x33\x32\x03\x01\x00\x00",
            b"\x19\xb2\x3a\x35\x03\x05\x00\x00",
        )
    };
    let frame = [prefix, block, end].concat();
    let archive =
        ArchiveReader::read_owned_with_options(frame, molt_options(password, size)).ok()?;
    validate_molt_member(
        &archive,
        legacy,
        size,
        prefix.len() as u64,
        (prefix.len() + block.len()) as u64,
        password,
    )?;
    Some(archive)
}

fn validate_molt_member(
    archive: &rars::Archive,
    legacy: bool,
    size: u64,
    start: u64,
    end: u64,
    password: &[u8],
) -> Option<()> {
    let mut members = archive.member_refs();
    let record = members.next()?;
    // Require an exact, complete original record (no extra headers or payload).
    if record.header_offset()? != start
        || record.packed_range().end != end
        || members.next().is_some()
    {
        return None;
    }
    let member = record.to_owned();
    let verified_hash = matches!(
        member.detail,
        rars::ArchiveMemberDetail::Rar50Plus {
            hash: Some(rars::ArchiveMemberHash::Blake2sp(_)),
            ..
        }
    );
    if member.is_solid()
        || (member.meta.is_directory
            && (legacy || password.is_empty() || !member.meta.is_encrypted))
        || member.meta.is_redirection
        || member.meta.is_split_before
        || member.meta.is_split_after
        || member.meta.unpacked_size != size
        || (member.crc32().is_none() && !verified_hash)
    {
        return None;
    }
    Some(())
}

/// RAR4/5/7 can stream both packed input and decoded output. The virtual
/// source contains a single independent record or one independently started
/// solid chain on the pinned descriptor. EOF is mandatory for verification.
pub(crate) struct MoltRarRecord {
    pub legacy: bool,
    pub span: (u64, u64),
    pub index: usize,
    pub replay_bytes: u64,
    pub size: u64,
}

pub(crate) fn stream_molt_rar_source(
    reader: impl std::io::Read + std::io::Seek + Send + 'static,
    record: MoltRarRecord,
    password: &[u8],
    consume: impl FnMut(&[u8]) -> Option<()>,
) -> Option<()> {
    let MoltRarRecord {
        legacy,
        span,
        index,
        replay_bytes,
        size,
    } = record;
    let options = || {
        molt_options(password, replay_bytes)
            .with_max_total_output_bytes(replay_bytes)
            .with_max_rar50_buffered_member_bytes(0)
            .with_rar50_decode_workers(0)
    };
    let archive = ArchiveReader::read_reader_with_options(reader, options()).ok()?;
    if index == 0 {
        validate_molt_member(&archive, legacy, size, span.0, span.1, password)?;
    } else {
        // Match independently parsed physical boundaries and ordinal, and bound
        // the cost of replaying predecessors at every reverse cut.
        const BUDGET: u64 = 256 * 1024 * 1024;
        if index >= 64 || replay_bytes > BUDGET || span.1 > BUDGET {
            return None;
        }
        let mut total = 0u64;
        let mut selected = false;
        for (i, reference) in archive.member_refs().enumerate() {
            if !matches!(
                (legacy, reference),
                (true, rars::ArchiveMemberRef::Rar15To40(_))
                    | (false, rars::ArchiveMemberRef::Rar50Plus(_))
            ) {
                return None;
            }
            let member = reference.to_owned();
            if (i == 0 && (member.is_solid() || member.meta.is_directory))
                || (i > 0 && !member.meta.is_directory && !member.is_solid())
            {
                return None;
            }
            if i > index
                || member.meta.is_redirection
                || member.meta.is_split_before
                || member.meta.is_split_after
            {
                return None;
            }
            total = total.checked_add(member.meta.unpacked_size)?;
            if total > replay_bytes {
                return None;
            }
            if !member.meta.is_directory {
                let hash = matches!(
                    member.detail,
                    rars::ArchiveMemberDetail::Rar50Plus {
                        hash: Some(rars::ArchiveMemberHash::Blake2sp(_)),
                        ..
                    }
                );
                if member.crc32().is_none() && !hash {
                    return None;
                }
            }
            if i == index {
                if !member.is_solid()
                    || member.meta.is_directory
                    || member.meta.unpacked_size != size
                    || reference.header_offset()? != span.0
                    || reference.packed_range().end != span.1
                {
                    return None;
                }
                selected = true;
            }
        }
        if !selected || total != replay_bytes {
            return None;
        }
    }
    let member = archive.open_member(index, options()).ok()?;
    pump_molt_rar(member, size, consume)
}

fn pump_molt_rar(
    mut reader: impl std::io::Read,
    size: u64,
    mut consume: impl FnMut(&[u8]) -> Option<()>,
) -> Option<()> {
    let mut buf = vec![0; 64 * 1024];
    let mut left = size;
    loop {
        let n = reader.read(&mut buf).ok()?;
        if n == 0 {
            return (left == 0).then_some(());
        }
        left = left.checked_sub(n as u64)?;
        consume(&buf[..n])?;
    }
}

/// Independently verified, bounded output. Sink bytes are provisional until reading
/// through EOF succeeds: a CRC/hash error may be reported after the last payload byte.
pub(crate) fn stream_molt_rar(
    block: &[u8],
    size: u64,
    legacy: bool,
    consume: impl FnMut(&[u8]) -> Option<()>,
) -> Option<()> {
    if size > 256 * 1024 * 1024 {
        return None;
    }
    let archive = molt_rar_frame(block, size, &[], legacy)?;
    if archive.members().next()?.meta.is_encrypted {
        return None;
    }
    let reader = archive.open_member(0, molt_options(&[], size)).ok()?;
    pump_molt_rar(reader, size, consume)
}

#[test]
fn molt_accepts_only_verifiable_rar5_hashes() {
    for version in [ArchiveVersion::Rar50, ArchiveVersion::Rar70] {
        let mut writer = Builder::new(version)
            .compression_level(Some(0))
            .blake2sp(true);
        let payload = b"independent member with a RAR5 file hash".repeat(10);
        writer
            .add_bytes(b"file".to_vec(), payload.clone(), None, None)
            .unwrap();
        let mut data = Vec::new();
        writer
            .write_to(&mut data, &WriterResources::default(), None)
            .unwrap();
        let archive =
            ArchiveReader::read_with_options(&data, ArchiveReadOptions::default()).unwrap();
        let member = archive.member_refs().next().unwrap();
        assert!(matches!(
            member.to_owned().detail,
            rars::ArchiveMemberDetail::Rar50Plus {
                hash: Some(rars::ArchiveMemberHash::Blake2sp(_)),
                ..
            }
        ));
        let start = member.header_offset().unwrap() as usize;
        let end = member.packed_range().end as usize;
        let member_block = &data[start..end];
        assert_eq!(
            decode_molt_rar(member_block, payload.len(), &[], false),
            Some(payload.clone())
        );
        let mut corrupt = member_block.to_vec();
        *corrupt.last_mut().unwrap() ^= 0x80;
        assert!(decode_molt_rar(&corrupt, payload.len(), &[], false).is_none());
    }
}

#[test]
fn molt_streams_large_salted_legacy_records_from_seekable_sources() {
    let mut payload = vec![0; 9 * 1024 * 1024];
    // Deterministic non-musical binary fixture, relatively incompressible.
    let mut state = 0x6534_ad17u32;
    for b in &mut payload {
        state ^= state << 13;
        state ^= state >> 17;
        state ^= state << 5;
        *b = state as u8;
    }
    let key = b"fixture password";
    let mut writer = Builder::new(ArchiveVersion::Rar40)
        .compression_level(Some(0))
        .password(Some(key.to_vec()));
    writer
        .add_bytes(b"large.bin".to_vec(), payload.clone(), None, None)
        .unwrap();
    let mut bytes = Vec::new();
    writer
        .write_to(&mut bytes, &WriterResources::default(), None)
        .unwrap();
    let archive = ArchiveReader::read(&bytes).unwrap();
    let reference = archive.member_refs().next().unwrap();
    let span = (
        reference.header_offset().unwrap(),
        reference.packed_range().end,
    );
    assert!(reference.to_owned().meta.is_encrypted);
    assert!(reference.packed_range().end - reference.packed_range().start > 8 * 1024 * 1024);
    let mut frame =
        b"Rar!\x1a\x07\x00\xcf\x90\x73\x00\x00\x0d\x00\x00\x00\x00\x00\x00\x00".to_vec();
    frame.extend_from_slice(&bytes[span.0 as usize..span.1 as usize]);
    let end = frame.len() as u64;
    frame.extend_from_slice(&[0xc4, 0x3d, 0x7b, 0, 0x40, 7, 0]);
    let record = || MoltRarRecord {
        legacy: true,
        span: (20, end),
        index: 0,
        replay_bytes: payload.len() as u64,
        size: payload.len() as u64,
    };
    let mut offset = 0usize;
    stream_molt_rar_source(
        std::io::Cursor::new(frame.clone()),
        record(),
        key,
        |chunk| {
            assert!(chunk.len() <= 64 * 1024);
            assert_eq!(chunk, &payload[offset..offset + chunk.len()]);
            offset += chunk.len();
            Some(())
        },
    )
    .unwrap();
    assert_eq!(offset, payload.len());
    assert!(
        stream_molt_rar_source(
            std::io::Cursor::new(frame.clone()),
            record(),
            b"wrong",
            |_| Some(())
        )
        .is_none()
    );
    assert!(stream_molt_rar_source(std::io::Cursor::new(frame), record(), key, |_| None).is_none());
}

#[test]
fn molt_authenticates_empty_encrypted_rar5_directory_records() {
    let mut writer = Builder::new(ArchiveVersion::Rar50).password(Some(b"known fixture".to_vec()));
    writer.add_directory(b"empty".to_vec(), None, None).unwrap();
    let mut bytes = Vec::new();
    writer
        .write_to(&mut bytes, &WriterResources::default(), None)
        .unwrap();
    let archive = ArchiveReader::read(&bytes).unwrap();
    let directory = archive.member_refs().next().unwrap();
    assert!(directory.to_owned().meta.is_directory);
    let block =
        &bytes[directory.header_offset().unwrap() as usize..directory.packed_range().end as usize];
    assert_eq!(
        decode_molt_rar(block, 0, b"known fixture", false),
        Some(Vec::new())
    );
    assert!(decode_molt_rar(block, 0, b"wrong", false).is_none());
    assert!(decode_molt_rar(block, 0, b"", false).is_none());
}

#[test]
fn molt_streams_verified_output_in_bounded_chunks_and_stops_on_sink_failure() {
    let payload = b"0123456789abcdef".repeat(1 << 14);
    for version in [
        ArchiveVersion::Rar40,
        ArchiveVersion::Rar50,
        ArchiveVersion::Rar70,
    ] {
        let mut writer = Builder::new(version).compression_level(Some(3));
        writer
            .add_bytes(b"x".to_vec(), payload.clone(), None, None)
            .unwrap();
        let mut bytes = Vec::new();
        writer
            .write_to(&mut bytes, &WriterResources::default(), None)
            .unwrap();
        let archive = ArchiveReader::read(&bytes).unwrap();
        let member = archive.member_refs().next().unwrap();
        let block =
            &bytes[member.header_offset().unwrap() as usize..member.packed_range().end as usize];
        let legacy = version == ArchiveVersion::Rar40;
        let mut offset = 0;
        stream_molt_rar(block, payload.len() as u64, legacy, |chunk| {
            assert!(chunk.len() <= 64 * 1024);
            assert_eq!(chunk, &payload[offset..offset + chunk.len()]);
            offset += chunk.len();
            Some(())
        })
        .unwrap();
        assert_eq!(offset, payload.len());
        assert!(stream_molt_rar(block, payload.len() as u64, legacy, |_| None).is_none());
        assert!(stream_molt_rar(block, u64::MAX, legacy, |_| Some(())).is_none());
    }
}

fn rar50_scratch_cap(limits: &Limits) -> u64 {
    // `rars::Rar50Scratch` admission reserves room for twice the declared
    // member size, so scale with `limits.max_entry_size` up to 64 GiB.
    limits
        .max_entry_size
        .saturating_mul(2)
        .clamp(RAR5_SCRATCH_MIN_BYTES, RAR5_SCRATCH_MAX_BYTES)
}

fn rar50_scratch(limits: &Limits) -> Rar50Scratch {
    Rar50Scratch::new(crate::io_util::temp_dir(), rar50_scratch_cap(limits))
}

fn scoped_read_cancellation() -> (ReadCancellation, crate::io_util::CancelHookGuard) {
    let cancel = ReadCancellation::new();
    let cancel_for_hook = cancel.clone();
    let guard = crate::io_util::register_cancel_hook(move || {
        cancel_for_hook.cancel();
    });
    (cancel, guard)
}

fn root_cause(e: &RarsError) -> &RarsError {
    match e {
        RarsError::AtEntry { source, .. }
        | RarsError::AtArchiveOffset { source, .. }
        | RarsError::InVolume { source, .. } => root_cause(source),
        other => other,
    }
}

fn map_err(e: RarsError, have_password: bool) -> ArchiveError {
    let msg = e.to_string();
    match root_cause(&e) {
        RarsError::NeedPassword => ArchiveError::password_required("archive requires a password"),
        RarsError::WrongPasswordOrCorruptData if have_password => {
            ArchiveError::wrong_password("incorrect password for archive entry")
        }
        RarsError::WrongPasswordOrCorruptData => {
            ArchiveError::password_required("archive requires a password")
        }
        RarsError::Cancelled => ArchiveError::Cancelled,
        RarsError::MemoryLimitExceeded { .. }
        | RarsError::MemberOutputLimitExceeded { .. }
        | RarsError::TotalOutputLimitExceeded { .. }
        | RarsError::Rar50BufferedDecodeLimitExceeded { .. }
        | RarsError::Rar50ScratchLimitExceeded { .. } => ArchiveError::limit(msg),
        RarsError::CrcMismatch { .. }
        | RarsError::Crc32Mismatch { .. }
        | RarsError::HashMismatch { .. } => ArchiveError::backend(msg),
        RarsError::UnsupportedVersion(_)
        | RarsError::UnsupportedFeature { .. }
        | RarsError::UnsupportedWriterOption { .. }
        | RarsError::UnsupportedFamilyFeature { .. }
        | RarsError::UnsupportedCompression { .. }
        | RarsError::UnsupportedEncryption { .. } => ArchiveError::Unsupported(msg),
        RarsError::TooShort | RarsError::InvalidHeader(_) | RarsError::UnsupportedSignature => {
            ArchiveError::invalid(msg)
        }
        RarsError::Codec(_)
        | RarsError::Rar3Recovery(_)
        | RarsError::Rar5Recovery(_)
        | RarsError::Rar20Crypto(_)
        | RarsError::Rar30Crypto(_)
        | RarsError::Rar50Crypto(_) => ArchiveError::backend(msg),
        RarsError::Io(inner)
            if inner.message.contains(CANCEL_MARKER) || msg.contains(CANCEL_MARKER) =>
        {
            ArchiveError::Cancelled
        }
        RarsError::Io(inner)
            if inner.message.contains(LIMIT_MARKER) || msg.contains(LIMIT_MARKER) =>
        {
            classify_io(io::Error::other(msg))
        }
        RarsError::Io(inner) => ArchiveError::Io(io::Error::new(inner.kind, inner.message.clone())),
        _ => ArchiveError::backend(msg),
    }
}

/// Parse a `.part<N>.rar` filename (case-insensitive), returning `(base_lower, digit_width)`.
fn parse_rar_part_name(lower: &str) -> Option<(String, usize)> {
    let stem = lower.strip_suffix(".rar")?;
    let dot_part = stem.rfind(".part")?;
    let base = &stem[..dot_part];
    let digits = &stem[dot_part + 5..];
    if base.is_empty()
        || digits.is_empty()
        || !digits.bytes().all(|b| b.is_ascii_digit())
        || digits.parse::<u32>().is_err()
    {
        return None;
    }
    Some((base.to_string(), digits.len()))
}

/// Discover all volume paths for a multi-volume `.partN.rar` set if `archive`
/// follows the `.part<N>.rar` naming convention.
fn resolve_rar_part_volumes(archive: &Path) -> Result<Option<Vec<PathBuf>>> {
    let dir: PathBuf = archive
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .map(|p| p.to_path_buf())
        .unwrap_or_else(|| PathBuf::from("."));
    let name = archive
        .file_name()
        .map(|n| n.to_string_lossy().to_ascii_lowercase())
        .unwrap_or_default();
    let Some((base, width)) = parse_rar_part_name(&name) else {
        return Ok(None);
    };

    let mut parts: HashMap<u32, PathBuf> = HashMap::new();
    if let Ok(entries) = std::fs::read_dir(&dir) {
        for entry in entries.flatten() {
            let lower = entry.file_name().to_string_lossy().to_ascii_lowercase();
            if let Some((b, _)) = parse_rar_part_name(&lower)
                && b == base
            {
                let stem = &lower[..lower.len() - 4];
                let digits = &stem[base.len() + 5..];
                if let Ok(idx) = digits.parse::<u32>() {
                    parts.insert(idx, entry.path());
                }
            }
        }
    }
    if parts.is_empty() {
        return Ok(None);
    }

    let mut indices: Vec<u32> = parts.keys().copied().collect();
    indices.sort_unstable();
    if indices[0] != 1 {
        return Err(ArchiveError::invalid(format!(
            "missing RAR volume: {}",
            dir.join(format!("{base}.part{:0width$}.rar", 1)).display()
        )));
    }
    for w in indices.windows(2) {
        if w[1] != w[0] + 1 {
            return Err(ArchiveError::invalid(format!(
                "missing RAR volume: {}",
                dir.join(format!("{base}.part{:0width$}.rar", w[0].saturating_add(1)))
                    .display()
            )));
        }
    }
    Ok(Some(indices.iter().map(|i| parts[i].clone()).collect()))
}

fn is_old_style_split_rar_ext(ext: &str) -> bool {
    let bytes = ext.as_bytes();
    bytes.len() >= 3
        && bytes[0].eq_ignore_ascii_case(&b'r')
        && bytes[1..].iter().all(|b| b.is_ascii_digit())
}

/// If `archive` is an old-style split RAR continuation volume (`.r00`, `.r01`, …),
/// resolve it to the sibling `.rar` first volume (case-insensitive on extension)
/// when that sibling exists.
fn resolve_old_style_first_volume(archive: &Path) -> Option<PathBuf> {
    let ext = archive.extension()?.to_str()?;
    if !is_old_style_split_rar_ext(ext) {
        return None;
    }
    for candidate_ext in ["rar", "RAR"] {
        let candidate = archive.with_extension(candidate_ext);
        if candidate.exists() {
            return Some(candidate);
        }
    }
    let dir = archive
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    let target_stem = archive.file_stem()?;
    let entries = std::fs::read_dir(dir).ok()?;
    for entry in entries.flatten() {
        let path = entry.path();
        if path.file_stem() == Some(target_stem)
            && path
                .extension()
                .and_then(|e| e.to_str())
                .is_some_and(|e| e.eq_ignore_ascii_case("rar"))
        {
            return Some(path);
        }
    }
    None
}

fn resolve_existing_volume_path(candidate: &Path) -> Option<PathBuf> {
    if candidate.exists() {
        return Some(candidate.to_path_buf());
    }
    let ext = candidate.extension()?.to_str()?;
    let lower = candidate.with_extension(ext.to_ascii_lowercase());
    if lower.exists() {
        return Some(lower);
    }
    let upper = candidate.with_extension(ext.to_ascii_uppercase());
    if upper.exists() {
        return Some(upper);
    }
    None
}

fn open_volumes(
    archive: &Path,
    password: Option<&[u8]>,
    limits: &Limits,
) -> Result<Vec<rars::Archive>> {
    let have_password = password.is_some_and(|p| !p.is_empty());
    let clean = if have_password { password } else { None };
    let (cancel, _cancel_guard) = scoped_read_cancellation();

    if let Some(paths) = resolve_rar_part_volumes(archive)? {
        let mut out = Vec::with_capacity(paths.len());
        for p in paths {
            check_cancelled()?;
            let vol = ArchiveReader::read_path_with_options(
                &p,
                read_options(clean, limits).with_cancellation(&cancel),
            )
            .map_err(|e| map_err(e, have_password))?;
            out.push(vol);
        }
        return Ok(out);
    }

    let first_path =
        resolve_old_style_first_volume(archive).unwrap_or_else(|| archive.to_path_buf());
    let first = ArchiveReader::read_path_with_options(
        &first_path,
        read_options(clean, limits).with_cancellation(&cancel),
    )
    .map_err(|e| map_err(e, have_password))?;
    if !first.is_volume() {
        return Ok(vec![first]);
    }

    // Old-style `.rar`, `.r00`, `.r01`... volume discovery via rars::Archive::volume_path.
    let mut volumes = vec![first];
    let mut index = 1usize;
    loop {
        check_cancelled()?;
        let Some(next_path) = volumes[0].volume_path(&first_path, index) else {
            break;
        };
        let Some(resolved_next) = resolve_existing_volume_path(&next_path) else {
            for probe in (index + 1)..=(index + 3) {
                if let Some(later) = volumes[0].volume_path(&first_path, probe)
                    && resolve_existing_volume_path(&later).is_some()
                {
                    return Err(ArchiveError::invalid(format!(
                        "missing RAR volume: {}",
                        next_path
                            .file_name()
                            .map(|n| n.to_string_lossy().into_owned())
                            .unwrap_or_else(|| next_path.display().to_string())
                    )));
                }
            }
            break;
        };
        let vol = ArchiveReader::read_path_with_options(
            &resolved_next,
            read_options(clean, limits).with_cancellation(&cancel),
        )
        .map_err(|e| map_err(e, have_password))?;
        volumes.push(vol);
        index += 1;
    }
    Ok(volumes)
}

fn collect_members(
    volumes: &[rars::Archive],
    have_password: bool,
) -> Result<Vec<rars::ArchiveMember>> {
    if volumes.len() == 1 {
        Ok(volumes[0].members().collect())
    } else {
        rars::volume_members(volumes).map_err(|e| map_err(e, have_password))
    }
}

fn member_mtime_millis(member: &rars::ArchiveMember) -> u64 {
    let ts = member
        .times()
        .ok()
        .and_then(|t| t.modified)
        .or_else(|| member.meta.modification_time());
    ts.map(|ts| {
        (ts.unix_seconds().max(0) as u64)
            .saturating_mul(1_000)
            .saturating_add(u64::from(ts.nanoseconds() / 1_000_000))
    })
    .unwrap_or(0)
}

fn is_symlink(meta: &ExtractedEntryMeta) -> bool {
    meta.attr_source == AttrSource::Unix && meta.file_attr & 0o170000 == 0o120000
}

#[derive(Default)]
struct Shared {
    abort: Option<ArchiveError>,
    records: Vec<EntryRecord>,
    written: HashMap<usize, u64>,
    dir_mtimes: Vec<(PathBuf, u64)>,
    total_written: u64,
    max_total: u64,
    max_read: u64,
    ratio_allowance: u64,
}

impl Shared {
    fn account_written(&mut self, n: u64) -> io::Result<()> {
        self.total_written = self.total_written.saturating_add(n);
        if self.total_written > self.max_total {
            let e = ArchiveError::limit(format!(
                "total output {} exceeds limit {}",
                self.total_written, self.max_total
            ));
            self.abort = Some(e);
            return Err(io::Error::other(format!(
                "{LIMIT_MARKER}: total output exceeds limit"
            )));
        }
        if self.total_written > self.max_read {
            let e = ArchiveError::limit(format!(
                "read output {} exceeds read budget {}",
                self.total_written, self.max_read
            ));
            self.abort = Some(e);
            return Err(io::Error::other(format!(
                "{LIMIT_MARKER}: read budget exhausted"
            )));
        }
        if self.total_written > self.ratio_allowance {
            let e = ArchiveError::limit(format!(
                "decompressed output {} exceeds compression ratio allowance {}",
                self.total_written, self.ratio_allowance
            ));
            self.abort = Some(e);
            return Err(io::Error::other(format!(
                "{LIMIT_MARKER}: compression ratio limit exceeded"
            )));
        }
        Ok(())
    }
}

struct EntryRecord {
    name: String,
    output: PendingOutput,
    declared: Option<u64>,
    mtime_ms: u64,
}

struct BudgetWriter<W: Write> {
    inner: W,
    allowance: u64,
    count: u64,
    since_cancel_check: u64,
    shared: Rc<RefCell<Shared>>,
    index: usize,
    cancel: ReadCancellation,
}

impl<W: Write> BudgetWriter<W> {
    fn check(&mut self) -> io::Result<()> {
        if let Some(e) = self.shared.borrow().abort.as_ref() {
            return Err(marker_error(e));
        }
        if self.since_cancel_check >= CANCEL_CHECK_INTERVAL {
            self.since_cancel_check = 0;
            if is_cancelled() {
                self.cancel.cancel();
                return Err(io::Error::other(CANCEL_MARKER));
            }
        }
        Ok(())
    }
}

impl<W: Write> Write for BudgetWriter<W> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.check()?;
        let remaining = self.allowance.saturating_sub(self.count);
        if remaining == 0 && !buf.is_empty() {
            return Err(io::Error::other(format!(
                "{LIMIT_MARKER}: entry exceeds output allowance"
            )));
        }
        let n = self
            .inner
            .write(&buf[..(buf.len() as u64).min(remaining) as usize])?;
        self.count += n as u64;
        crate::io_util::progress_add(n as u64);
        self.since_cancel_check += n as u64;
        let mut shared = self.shared.borrow_mut();
        shared
            .written
            .entry(self.index)
            .and_modify(|v| *v = v.saturating_add(n as u64))
            .or_insert(n as u64);
        shared.account_written(n as u64)?;
        Ok(n)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}

impl<W: Write> Drop for BudgetWriter<W> {
    fn drop(&mut self) {
        if let Err(e) = self.inner.flush() {
            let mut s = self.shared.borrow_mut();
            if s.abort.is_none() {
                s.abort = Some(classify_io(e));
            }
        }
    }
}

struct Discard {
    shared: Rc<RefCell<Shared>>,
    cancel: ReadCancellation,
}

impl Write for Discard {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        {
            let shared = self.shared.borrow();
            if let Some(e) = shared.abort.as_ref() {
                return Err(marker_error(e));
            }
        }
        if is_cancelled() {
            self.cancel.cancel();
            return Err(io::Error::other(CANCEL_MARKER));
        }
        self.shared.borrow_mut().account_written(buf.len() as u64)?;
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn marker_error(e: &ArchiveError) -> io::Error {
    match e {
        ArchiveError::Cancelled => io::Error::other(CANCEL_MARKER),
        ArchiveError::LimitExceeded(_) => io::Error::other(format!("{LIMIT_MARKER}: {e}")),
        other => io::Error::other(other.to_string()),
    }
}

struct CancelProgress {
    task_id: crate::io_util::TaskId,
}

impl CancelProgress {
    fn new() -> Self {
        Self {
            task_id: crate::io_util::current_task(),
        }
    }
}

impl WriteProgress for CancelProgress {
    fn report(&self, event: WriteProgressEvent<'_>) {
        match event {
            WriteProgressEvent::OperationStarted {
                total_bytes: Some(total),
                ..
            } => {
                crate::io_util::task_reset(self.task_id, total);
            }
            WriteProgressEvent::Advanced {
                completed_bytes,
                total_bytes,
                ..
            } => {
                crate::io_util::task_set_progress(self.task_id, completed_bytes, total_bytes);
            }
            WriteProgressEvent::BytesWritten { completed_bytes } => {
                let (_, total) = crate::io_util::task_progress_get(self.task_id);
                crate::io_util::task_set_progress(self.task_id, completed_bytes, total);
            }
            WriteProgressEvent::OperationFinished {
                total_bytes: Some(total),
                ..
            } => {
                crate::io_util::task_set_progress(self.task_id, total, total);
            }
            _ => {}
        }
    }

    fn is_cancelled(&self) -> bool {
        crate::io_util::task_state(self.task_id)
            .map(|s| s.is_cancelled())
            .unwrap_or_else(is_cancelled)
    }
}

pub fn compress(
    sources: &[PathBuf],
    dest: &Path,
    limits: &Limits,
    options: &CompressionOptions,
) -> Result<()> {
    compress_impl(sources, dest, limits, None, options)
}

pub fn compress_with_password(
    sources: &[PathBuf],
    dest: &Path,
    limits: &Limits,
    password: &[u8],
    options: &CompressionOptions,
) -> Result<()> {
    if password.is_empty() {
        return compress_impl(sources, dest, limits, None, options);
    }
    compress_impl(sources, dest, limits, Some(password), options)
}

fn compress_impl(
    sources: &[PathBuf],
    dest: &Path,
    limits: &Limits,
    password: Option<&[u8]>,
    options: &CompressionOptions,
) -> Result<()> {
    if options.split_size_bytes.is_some() {
        return Err(ArchiveError::Unsupported(
            "split volume creation is only supported for ZIP archives".to_string(),
        ));
    }
    let af = AtomicFile::new(dest)?;
    let entries = collect_sources(sources, &[dest, af.path()], limits)?;
    if entries.is_empty() {
        return Err(ArchiveError::invalid("no files to archive"));
    }
    let mut builder = Builder::new(ArchiveVersion::Rar50);
    if let Some(pw) = password {
        builder = builder
            .password(Some(pw.to_vec()))
            .header_encryption(options.encrypt_header);
    }
    if let Some(level) = options.level_for(LevelScale::Rar) {
        builder = builder.compression_level(Some(level as u8));
    }
    for e in &entries {
        check_cancelled()?;
        let mtime = std::fs::metadata(&e.path)
            .ok()
            .and_then(|m| m.modified().ok())
            .and_then(|t| rars::Timestamp::try_from(t).ok());
        if e.is_dir {
            builder
                .add_directory(e.name.as_bytes().to_vec(), mtime, None)
                .map_err(|e| map_err(e, password.is_some()))?;
            continue;
        }
        builder
            .add_source(
                e.name.as_bytes().to_vec(),
                rars::EntrySource::from_path(e.path.clone()),
                mtime,
                None,
            )
            .map_err(|e| map_err(e, password.is_some()))?;
    }
    let resources = WriterResources::default().with_temp_dir(crate::io_util::temp_dir());
    let progress = CancelProgress::new();
    let out = File::options()
        .write(true)
        .create_new(true)
        .open(af.path())?;
    let mut buffered = BufWriter::with_capacity(IO_BUF_CAP, out);
    let write_res = builder
        .write_to(&mut buffered, &resources, Some(&progress))
        .map_err(|e| map_err(e, password.is_some()));
    drop(builder);
    write_res?;
    buffered
        .into_inner()
        .map_err(|e| ArchiveError::Io(e.into_error()))?;
    if is_cancelled() {
        return Err(ArchiveError::Cancelled);
    }
    af.commit()
}

pub fn extract(archive: &Path, dest: &Path, limits: &Limits) -> Result<()> {
    extract_impl(archive, dest, limits, None, None)
}

pub fn extract_with_password(
    archive: &Path,
    dest: &Path,
    limits: &Limits,
    password: &str,
) -> Result<()> {
    if password.is_empty() {
        return extract_impl(archive, dest, limits, None, None);
    }
    extract_impl(archive, dest, limits, Some(password.as_bytes()), None)
}

pub fn extract_filtered(
    archive: &Path,
    dest: &Path,
    limits: &Limits,
    names: &[String],
) -> Result<()> {
    let filters = crate::backend::normalize_filter_names(names)?;
    if filters.is_empty() {
        return Ok(());
    }
    extract_impl(archive, dest, limits, None, Some(&filters))
}

pub fn extract_filtered_with_password(
    archive: &Path,
    dest: &Path,
    limits: &Limits,
    names: &[String],
    password: &str,
) -> Result<()> {
    let filters = crate::backend::normalize_filter_names(names)?;
    if filters.is_empty() {
        return Ok(());
    }
    if password.is_empty() {
        return extract_impl(archive, dest, limits, None, Some(&filters));
    }
    extract_impl(
        archive,
        dest,
        limits,
        Some(password.as_bytes()),
        Some(&filters),
    )
}

fn extract_impl(
    archive: &Path,
    dest: &Path,
    limits: &Limits,
    password: Option<&[u8]>,
    filter: Option<&[String]>,
) -> Result<()> {
    std::fs::create_dir_all(dest)?;
    let dest_root = std::fs::canonicalize(dest)?;
    let clean = password.filter(|p| !p.is_empty());
    let have_password = clean.is_some();
    let volumes = open_volumes(archive, clean, limits)?;
    let all_members = collect_members(&volumes, have_password)?;
    let mut sizes: HashMap<Vec<u8>, VecDeque<u64>> = HashMap::new();
    let mut mtimes: HashMap<Vec<u8>, VecDeque<u64>> = HashMap::new();
    let mut members: usize = 0;
    let mut total: u64 = 0;
    let ratio_state = LimitState::new(limits);
    for member in &all_members {
        check_cancelled()?;
        members += 1;
        if members > limits.max_entries {
            return Err(ArchiveError::limit(format!(
                "archive has more than {} entries",
                limits.max_entries
            )));
        }
        if filter.is_some_and(|f| !crate::backend::filter_matches(&member.meta.name_lossy(), f)) {
            continue;
        }
        let mtime_ms = member_mtime_millis(member);
        mtimes
            .entry(member.meta.name.clone())
            .or_default()
            .push_back(mtime_ms);
        if member.meta.is_directory {
            continue;
        }
        total = total.saturating_add(member.meta.unpacked_size);
        let Ok(name) = sanitize_entry_name(&member.meta.name_lossy()) else {
            continue;
        };
        if member.meta.packed_size > 0 {
            ratio_state.check_ratio(&name, member.meta.packed_size, member.meta.unpacked_size)?;
        }
        sizes
            .entry(member.meta.name.clone())
            .or_default()
            .push_back(member.meta.unpacked_size);
    }
    let archive_compressed = rar_archive_compressed_size(archive);
    if archive_compressed > 0 {
        ratio_state.check_ratio("archive", archive_compressed, total)?;
    }
    let ratio_allowance = if archive_compressed > 0 {
        ratio_state.ratio_allowance(archive_compressed)
    } else {
        u64::MAX
    };
    crate::io_util::progress_reset(total);
    let mut state = LimitState::new(limits);
    let shared = Rc::new(RefCell::new(Shared {
        max_total: limits.max_total_size,
        max_read: limits.read_budget,
        ratio_allowance,
        ..Shared::default()
    }));
    let mut warnings: Vec<String> = Vec::new();
    let mut counter: usize = 0;

    let scratch = rar50_scratch(limits);
    let (cancel, _cancel_guard) = scoped_read_cancellation();
    if is_cancelled() {
        cancel.cancel();
        return Err(ArchiveError::Cancelled);
    }
    let total_cap = limits.max_total_size.min(ratio_allowance);
    let extract_opts = read_options(clean, limits)
        .with_rar50_scratch(&scratch)
        .with_max_member_output_bytes(limits.max_entry_size)
        .with_max_total_output_bytes(total_cap)
        .with_cancellation(&cancel);
    let cancel_cb = cancel.clone();

    let mut open_cb = |meta: &ExtractedEntryMeta| {
        if is_cancelled() {
            cancel_cb.cancel();
            shared.borrow_mut().abort = Some(ArchiveError::Cancelled);
            return Err(rars::Error::Cancelled);
        }
        if filter.is_some_and(|f| !crate::backend::filter_matches(&meta.name_lossy(), f)) {
            return Ok(Box::new(Discard {
                shared: Rc::clone(&shared),
                cancel: cancel_cb.clone(),
            }) as Box<dyn Write>);
        }
        open_entry(
            meta,
            &dest_root,
            &mut state,
            &shared,
            &mut sizes,
            &mut mtimes,
            &mut warnings,
            &mut counter,
            &cancel_cb,
        )
    };

    let result = if volumes.len() == 1 {
        volumes[0].extract_to_with_options(extract_opts, open_cb)
    } else {
        rars::extract_volumes_to_with_options(&volumes, extract_opts, &mut open_cb)
    };

    if let Some(fatal) = shared.borrow_mut().abort.take() {
        return Err(fatal);
    }
    result.map_err(|e| map_err(e, have_password))?;
    let (records, dir_mtimes) = {
        let mut shared_mut = shared.borrow_mut();
        for (index, record) in shared_mut.records.iter().enumerate() {
            let written = shared_mut.written.get(&index).copied().unwrap_or(0);
            state.finish_entry(&record.name, record.declared, written)?;
        }
        (
            std::mem::take(&mut shared_mut.records),
            std::mem::take(&mut shared_mut.dir_mtimes),
        )
    };
    // The RAR API reports decoder errors after callbacks have returned. Publish
    // staged entries only after it has verified the archive and all sizes.
    for record in records {
        if record.mtime_ms > 0 {
            let _ = set_file_mtime(record.output.path(), record.mtime_ms);
        }
        record.output.commit()?;
    }
    apply_dir_mtimes_bottom_up(dir_mtimes);
    for w in &warnings {
        log_warn(format!("rar entry skipped: {w}"));
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn open_entry(
    meta: &ExtractedEntryMeta,
    dest_root: &Path,
    state: &mut LimitState,
    shared: &Rc<RefCell<Shared>>,
    sizes: &mut HashMap<Vec<u8>, VecDeque<u64>>,
    mtimes: &mut HashMap<Vec<u8>, VecDeque<u64>>,
    warnings: &mut Vec<String>,
    counter: &mut usize,
    cancel: &ReadCancellation,
) -> RarsResult<Box<dyn Write>> {
    if shared.borrow().abort.is_some() {
        return Err(rars::Error::Cancelled);
    }
    if is_cancelled() {
        cancel.cancel();
        shared.borrow_mut().abort = Some(ArchiveError::Cancelled);
        return Err(rars::Error::Cancelled);
    }
    let declared = sizes.get_mut(&meta.name).and_then(VecDeque::pop_front);
    let mtime_ms = mtimes
        .get_mut(&meta.name)
        .and_then(VecDeque::pop_front)
        .unwrap_or(0);
    let raw_name = meta.name_lossy();
    if meta.is_directory && crate::io_util::is_root_dir_entry(&raw_name) {
        if mtime_ms > 0 {
            shared
                .borrow_mut()
                .dir_mtimes
                .push((dest_root.to_path_buf(), mtime_ms));
        }
        return Ok(Box::new(Discard {
            shared: Rc::clone(shared),
            cancel: cancel.clone(),
        }));
    }
    let name = match sanitize_entry_name(&raw_name) {
        Ok(n) => n,
        Err(e) => {
            shared.borrow_mut().abort = Some(e);
            return Err(rars::Error::Cancelled);
        }
    };
    if meta.is_directory {
        match safe_join(dest_root, &name).and_then(|out| {
            create_dir_all_checked(dest_root, &out)?;
            Ok(out)
        }) {
            Ok(out) => {
                if mtime_ms > 0 {
                    shared.borrow_mut().dir_mtimes.push((out, mtime_ms));
                }
            }
            Err(e) => {
                shared.borrow_mut().abort = Some(e);
                return Err(rars::Error::Cancelled);
            }
        }
        return Ok(Box::new(Discard {
            shared: Rc::clone(shared),
            cancel: cancel.clone(),
        }));
    }
    if is_symlink(meta) {
        warnings.push(format!("{name}: symlinks are not extracted"));
        return Ok(Box::new(Discard {
            shared: Rc::clone(shared),
            cancel: cancel.clone(),
        }));
    }
    let out = match safe_join(dest_root, &name) {
        Ok(out) => out,
        Err(e) => {
            shared.borrow_mut().abort = Some(e);
            return Err(rars::Error::Cancelled);
        }
    };
    if let Some(parent) = out.parent()
        && let Err(e) = create_dir_all_checked(dest_root, parent)
    {
        shared.borrow_mut().abort = Some(e);
        return Err(rars::Error::Cancelled);
    }
    if let Err(e) = reject_symlink_ancestors(dest_root, &out) {
        shared.borrow_mut().abort = Some(e);
        return Err(rars::Error::Cancelled);
    }
    if let Err(e) = state.begin_entry(&name, declared) {
        shared.borrow_mut().abort = Some(e);
        return Err(rars::Error::Cancelled);
    }
    let used = shared.borrow().total_written;
    let allowance = state
        .allowance(declared)
        .min(shared.borrow().max_total.saturating_sub(used))
        .min(shared.borrow().max_read.saturating_sub(used));
    let (output, file) = match PendingOutput::new(&out) {
        Ok(f) => f,
        Err(e) => {
            shared.borrow_mut().abort = Some(e);
            return Err(rars::Error::Cancelled);
        }
    };
    if set_file_mode(output.path()).is_err() {
        // Non-fatal: permissions stay restrictive by default.
    }
    let index = *counter;
    *counter += 1;
    {
        let mut s = shared.borrow_mut();
        s.records.push(EntryRecord {
            name,
            output,
            declared,
            mtime_ms,
        });
    }
    Ok(Box::new(BudgetWriter {
        inner: BufWriter::with_capacity(IO_BUF_CAP, file),
        allowance,
        count: 0,
        since_cancel_check: 0,
        shared: Rc::clone(shared),
        index,
        cancel: cancel.clone(),
    }))
}

pub fn list(archive: &Path) -> Result<Vec<String>> {
    let volumes = open_volumes(archive, None, &Limits::default())?;
    let members = collect_members(&volumes, false)?;
    let mut out = Vec::with_capacity(members.len());
    for member in members {
        check_cancelled()?;
        out.push(member.meta.name_lossy());
    }
    Ok(out)
}

pub fn list_detailed(archive: &Path) -> Result<PreviewListing> {
    list_detailed_impl(archive, None)
}

pub fn list_detailed_with_password(archive: &Path, password: &str) -> Result<PreviewListing> {
    if password.is_empty() {
        return list_detailed_impl(archive, None);
    }
    list_detailed_impl(archive, Some(password.as_bytes()))
}

fn list_detailed_impl(archive: &Path, password: Option<&[u8]>) -> Result<PreviewListing> {
    let have_password = password.is_some_and(|p| !p.is_empty());
    let volumes = open_volumes(archive, password, &Limits::default())?;
    let members = collect_members(&volumes, have_password)?;
    let mut out = Vec::with_capacity(members.len());
    for member in &members {
        check_cancelled()?;
        let meta = &member.meta;
        let is_dir = meta.is_directory;
        let modified = member_mtime_millis(member);
        out.push(PreviewEntry {
            name: meta.name_lossy(),
            size: if is_dir { 0 } else { meta.unpacked_size },
            is_dir,
            encrypted: meta.is_encrypted,
            modified,
            mode: 0,
        });
    }
    Ok(PreviewListing::new(out))
}

pub fn read_entry_bytes(
    archive: &Path,
    entry_name: &str,
    password: Option<&str>,
    max_bytes: u64,
) -> Result<Vec<u8>> {
    let target = crate::io_util::sanitize_entry_name(entry_name)?
        .trim_matches('/')
        .to_string();
    if target.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    let limits = Limits::default();
    let clean = password.filter(|p| !p.is_empty()).map(|p| p.as_bytes());
    let have_password = clean.is_some();
    let volumes = open_volumes(archive, clean, &limits)?;
    let archive_compressed = rar_archive_compressed_size(archive);
    let mut state = LimitState::new(&limits);
    let ratio_allowance = if archive_compressed > 0 {
        state.ratio_allowance(archive_compressed)
    } else {
        u64::MAX
    };
    let shared = Rc::new(RefCell::new(Shared {
        max_total: limits.max_total_size,
        max_read: limits.read_budget,
        ratio_allowance,
        ..Shared::default()
    }));
    let collected: Rc<RefCell<Option<Vec<u8>>>> = Rc::new(RefCell::new(None));
    let target_started = Rc::new(RefCell::new(false));
    let early_stop = Arc::new(AtomicBool::new(false));

    let (cancel, _cancel_guard) = scoped_read_cancellation();
    let cancel_cb = cancel.clone();

    struct CollectWriter {
        buf: Vec<u8>,
        max_bytes: u64,
        out: Rc<RefCell<Option<Vec<u8>>>>,
        shared: Rc<RefCell<Shared>>,
        cancel: ReadCancellation,
    }
    impl Write for CollectWriter {
        fn write(&mut self, data: &[u8]) -> io::Result<usize> {
            if is_cancelled() {
                self.cancel.cancel();
                return Err(io::Error::other(CANCEL_MARKER));
            }
            self.shared
                .borrow_mut()
                .account_written(data.len() as u64)?;
            let next_len = (self.buf.len() as u64).saturating_add(data.len() as u64);
            if next_len > self.max_bytes {
                self.shared.borrow_mut().abort = Some(ArchiveError::limit(format!(
                    "entry exceeds max {} bytes",
                    self.max_bytes
                )));
                return Err(io::Error::other("karchiver_limit"));
            }
            self.buf.extend_from_slice(data);
            Ok(data.len())
        }
        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }
    impl Drop for CollectWriter {
        fn drop(&mut self) {
            if self.shared.borrow().abort.is_none() {
                *self.out.borrow_mut() = Some(std::mem::take(&mut self.buf));
            }
        }
    }

    let mut open_cb = |meta: &ExtractedEntryMeta| {
        if is_cancelled() {
            cancel_cb.cancel();
            return Err(rars::Error::Cancelled);
        }
        if *target_started.borrow() {
            early_stop.store(true, Ordering::Relaxed);
            return Err(rars::Error::Cancelled);
        }
        let name = meta.name_lossy();
        if let Err(e) = state.begin_entry(&name, Some(0)) {
            shared.borrow_mut().abort = Some(e);
            return Err(rars::Error::Cancelled);
        }
        let normalized = name.replace('\\', "/");
        let trimmed = normalized.trim_matches('/');
        if trimmed == target {
            if meta.is_directory || is_symlink(meta) {
                shared.borrow_mut().abort =
                    Some(ArchiveError::invalid("entry is not a regular file"));
                return Err(rars::Error::Cancelled);
            }
            *target_started.borrow_mut() = true;
            return Ok(Box::new(CollectWriter {
                buf: Vec::new(),
                max_bytes,
                out: Rc::clone(&collected),
                shared: Rc::clone(&shared),
                cancel: cancel_cb.clone(),
            }) as Box<dyn Write>);
        }
        Ok(Box::new(Discard {
            shared: Rc::clone(&shared),
            cancel: cancel_cb.clone(),
        }) as Box<dyn Write>)
    };

    let scratch = rar50_scratch(&limits);
    let total_cap = limits.max_total_size.min(ratio_allowance);
    let opts = read_options(clean, &limits)
        .with_rar50_scratch(&scratch)
        .with_max_member_output_bytes(limits.max_entry_size)
        .with_max_total_output_bytes(total_cap)
        .with_cancellation(&cancel);
    let result = if volumes.len() == 1 {
        volumes[0].extract_to_with_options(opts, open_cb)
    } else {
        rars::extract_volumes_to_with_options(&volumes, opts, &mut open_cb)
    };
    if is_cancelled() {
        return Err(ArchiveError::Cancelled);
    }
    if let Some(fatal) = shared.borrow_mut().abort.take() {
        return Err(fatal);
    }
    if !early_stop.load(Ordering::Relaxed)
        && let Err(e) = result
    {
        return Err(map_err(e, have_password));
    }
    collected
        .borrow_mut()
        .take()
        .ok_or_else(|| ArchiveError::invalid(format!("entry '{target}' not found")))
}

pub fn search_content(
    archive: &Path,
    needle: &str,
    case_sensitive: bool,
    password: Option<&str>,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    let limits = Limits::default();
    let clean = password.filter(|p| !p.is_empty()).map(|p| p.as_bytes());
    let have_password = clean.is_some();
    let volumes = open_volumes(archive, clean, &limits)?;
    let archive_compressed = rar_archive_compressed_size(archive);
    let mut state = LimitState::new(&limits);
    let ratio_allowance = if archive_compressed > 0 {
        state.ratio_allowance(archive_compressed)
    } else {
        u64::MAX
    };
    let shared = Rc::new(RefCell::new(Shared {
        max_total: limits.max_total_size,
        max_read: limits.read_budget,
        ratio_allowance,
        ..Shared::default()
    }));
    let out: Rc<RefCell<Vec<ContentMatch>>> = Rc::new(RefCell::new(Vec::new()));
    let early_stop = Arc::new(AtomicBool::new(false));
    let needle = needle.to_string();
    let (cancel, _cancel_guard) = scoped_read_cancellation();
    let cancel_cb = cancel.clone();
    let mut open_cb = |meta: &ExtractedEntryMeta| {
        if is_cancelled() {
            cancel_cb.cancel();
            return Err(rars::Error::Cancelled);
        }
        if out.borrow().len() >= MAX_SEARCH_MATCHES {
            early_stop.store(true, Ordering::Relaxed);
            return Err(rars::Error::Cancelled);
        }
        let name = meta.name_lossy();
        if let Err(e) = state.begin_entry(&name, Some(0)) {
            shared.borrow_mut().abort = Some(e);
            return Err(rars::Error::Cancelled);
        }
        if meta.is_directory || is_symlink(meta) {
            return Ok(Box::new(Discard {
                shared: Rc::clone(&shared),
                cancel: cancel_cb.clone(),
            }) as Box<dyn Write>);
        }
        match Scanner::new(&needle, case_sensitive, max_bytes) {
            Some(scanner) => Ok(Box::new(SearchWriter {
                scanner,
                name,
                out: Rc::clone(&out),
                shared: Rc::clone(&shared),
                early_stop: Arc::clone(&early_stop),
                max_matches: MAX_SEARCH_MATCHES,
                cancel: cancel_cb.clone(),
            }) as Box<dyn Write>),
            None => Ok(Box::new(Discard {
                shared: Rc::clone(&shared),
                cancel: cancel_cb.clone(),
            }) as Box<dyn Write>),
        }
    };
    let scratch = rar50_scratch(&limits);
    let total_cap = limits.max_total_size.min(ratio_allowance);
    let opts = read_options(clean, &limits)
        .with_rar50_scratch(&scratch)
        .with_max_member_output_bytes(limits.max_entry_size)
        .with_max_total_output_bytes(total_cap)
        .with_cancellation(&cancel);
    let result = if volumes.len() == 1 {
        volumes[0].extract_to_with_options(opts, open_cb)
    } else {
        rars::extract_volumes_to_with_options(&volumes, opts, &mut open_cb)
    };
    if is_cancelled() {
        return Err(ArchiveError::Cancelled);
    }
    if let Some(fatal) = shared.borrow_mut().abort.take() {
        return Err(fatal);
    }
    if early_stop.load(Ordering::Relaxed) {
        return Ok(out.borrow().clone());
    }
    match result {
        Ok(()) => Ok(out.borrow().clone()),
        Err(e) => Err(map_err(e, have_password)),
    }
}

struct SearchWriter {
    scanner: Scanner,
    name: String,
    out: Rc<RefCell<Vec<ContentMatch>>>,
    shared: Rc<RefCell<Shared>>,
    early_stop: Arc<AtomicBool>,
    max_matches: usize,
    cancel: ReadCancellation,
}

impl Write for SearchWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        if is_cancelled() {
            self.cancel.cancel();
            return Err(io::Error::other(CANCEL_MARKER));
        }
        self.shared.borrow_mut().account_written(buf.len() as u64)?;
        if self.scanner.is_done() {
            return Ok(buf.len());
        }
        self.scanner.feed(buf);
        if self.out.borrow().len() >= self.max_matches {
            self.early_stop.store(true, Ordering::Relaxed);
            return Err(io::Error::other("karchiver_search_done"));
        }
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl Drop for SearchWriter {
    fn drop(&mut self) {
        if let Some(m) = self.scanner.finish() {
            let mut out = self.out.borrow_mut();
            if out.len() < self.max_matches {
                out.push(ContentMatch {
                    name: self.name.clone(),
                    line: m.line,
                    snippet: m.snippet,
                });
            }
        }
    }
}

pub fn test(archive: &Path, limits: &Limits) -> Result<TestReport> {
    test_impl(archive, limits, None)
}

pub fn test_with_password(archive: &Path, limits: &Limits, password: &str) -> Result<TestReport> {
    if password.is_empty() {
        return test_impl(archive, limits, None);
    }
    test_impl(archive, limits, Some(password.as_bytes()))
}

fn rar_archive_compressed_size(archive: &Path) -> u64 {
    if let Ok(Some(vols)) = resolve_rar_part_volumes(archive) {
        return vols
            .iter()
            .filter_map(|p| std::fs::metadata(p).ok().map(|m| m.len()))
            .fold(0u64, u64::saturating_add);
    }
    let first_path =
        resolve_old_style_first_volume(archive).unwrap_or_else(|| archive.to_path_buf());
    let mut total = std::fs::metadata(&first_path).map(|m| m.len()).unwrap_or(0);
    // Also sum legacy multi-volume sets: `<base>.rar`, `<base>.r00`, `<base>.r01`, ...
    let is_rar = first_path
        .extension()
        .is_some_and(|ext| ext.to_string_lossy().eq_ignore_ascii_case("rar"));
    if is_rar {
        let mut index = 0usize;
        loop {
            let letter_offset = (index / 100) as u8;
            let letter = b'r'.saturating_add(letter_offset);
            if letter > b'z' {
                break;
            }
            let num = index % 100;
            let lower_ext = format!("{}{:02}", letter as char, num);
            let upper_ext = format!("{}{:02}", (letter as char).to_ascii_uppercase(), num);
            let next_lower = first_path.with_extension(&lower_ext);
            let next_upper = first_path.with_extension(&upper_ext);
            let next = if next_lower.exists() {
                next_lower
            } else if next_upper.exists() {
                next_upper
            } else {
                break;
            };
            if let Ok(md) = std::fs::metadata(&next) {
                total = total.saturating_add(md.len());
            }
            index += 1;
        }
    }
    total
}

fn test_impl(archive: &Path, limits: &Limits, password: Option<&[u8]>) -> Result<TestReport> {
    crate::io_util::progress_reset(0);
    let clean = password.filter(|p| !p.is_empty());
    let have_password = clean.is_some();
    let volumes = open_volumes(archive, clean, limits)?;
    let members = collect_members(&volumes, have_password)?;
    let archive_compressed = rar_archive_compressed_size(archive);
    let mut state = LimitState::new(limits);
    let mut entries = 0usize;
    let mut total_size = 0u64;
    let mut member_sizes: HashMap<Vec<u8>, VecDeque<u64>> = HashMap::new();
    for member in &members {
        check_cancelled()?;
        entries += 1;
        let name = member.meta.name_lossy();
        if member.meta.is_directory {
            state.begin_entry(&name, Some(0))?;
            continue;
        }
        let declared = member.meta.unpacked_size;
        state.begin_entry(&name, Some(declared))?;
        if member.meta.packed_size > 0 {
            state.check_ratio(&name, member.meta.packed_size, declared)?;
        }
        state.finish_entry(&name, Some(declared), declared)?;
        total_size = total_size.saturating_add(declared);
        member_sizes
            .entry(member.meta.name.clone())
            .or_default()
            .push_back(declared);
    }
    if archive_compressed > 0 {
        state.check_ratio("archive", archive_compressed, total_size)?;
    }
    crate::io_util::progress_reset(total_size);
    // `rars::Archive::test_with_options_and_callback` invokes `on_member` with
    // `ExtractedEntryMeta` only (no decoded payload bytes are passed to the
    // callback). To enforce `max_entry_size`, `max_total_size`, and compression
    // ratio limits against the *actual* decoded byte stream (not just declared
    // headers), pass `with_max_member_output_bytes` and `with_max_total_output_bytes`
    // in `ArchiveReadOptions`, which `rars` enforces even on discarded test output.
    let total_cap = if archive_compressed > 0 {
        limits
            .max_total_size
            .min(state.ratio_allowance(archive_compressed))
    } else {
        limits.max_total_size
    };
    let scratch = rar50_scratch(limits);
    let (cancel, _cancel_guard) = scoped_read_cancellation();
    let test_opts = read_options(clean, limits)
        .with_rar50_scratch(&scratch)
        .with_max_member_output_bytes(limits.max_entry_size)
        .with_max_total_output_bytes(total_cap)
        .with_cancellation(&cancel);
    let cancel_cb = cancel.clone();
    let mut on_member = |meta: &ExtractedEntryMeta| -> RarsResult<()> {
        if is_cancelled() {
            cancel_cb.cancel();
            return Err(rars::Error::Cancelled);
        }
        if !meta.is_directory
            && let Some(sz) = member_sizes
                .get_mut(&meta.name)
                .and_then(VecDeque::pop_front)
        {
            crate::io_util::progress_add(sz);
        }
        Ok(())
    };
    let test_res = if volumes.len() == 1 {
        volumes[0].test_with_options_and_callback(test_opts, &mut on_member)
    } else {
        rars::test_volumes_with_options_and_callback(&volumes, test_opts, &mut on_member)
    };
    match test_res {
        Ok(()) => Ok(TestReport {
            entries,
            total_size,
            failures: Vec::new(),
            password_required: false,
        }),
        Err(e) => {
            let mapped = map_err(e, have_password);
            match mapped {
                ArchiveError::PasswordRequired(_) | ArchiveError::WrongPassword(_) => Err(mapped),
                other if other.is_fatal() => Err(other),
                other => Ok(TestReport {
                    entries,
                    total_size: 0,
                    failures: vec![TestFailure {
                        name: archive
                            .file_name()
                            .map(|n| n.to_string_lossy().into_owned())
                            .unwrap_or_else(|| "archive".to_string()),
                        reason: other.to_string(),
                    }],
                    password_required: false,
                }),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[test]
    fn rar_compress_uses_temp_dir_and_test_enforces_decoded_limits() {
        let dir = tempdir().unwrap();
        let src = dir.path().join("sample.txt");
        let payload = vec![b'A'; 4096];
        std::fs::write(&src, &payload).unwrap();
        let archive = dir.path().join("sample.rar");

        compress(
            std::slice::from_ref(&src),
            &archive,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();

        let report = test(&archive, &Limits::default()).unwrap();
        assert!(report.ok());
        assert_eq!(report.entries, 1);
        assert_eq!(report.total_size, 4096);

        let tight = Limits {
            max_total_size: 1024,
            ..Limits::default()
        };
        let err = test(&archive, &tight).unwrap_err();
        assert!(matches!(err, ArchiveError::LimitExceeded(_)));
    }

    #[test]
    fn rar_workspace_limits_exceed_dictionary_limits_and_scratch_scales() {
        const { assert!(RAR_WORKSPACE_LIMIT_DEFAULT > RAR5_DICT_LIMIT_DEFAULT) };
        const { assert!(RAR_WORKSPACE_LIMIT_RELAXED > RAR5_DICT_LIMIT_RELAXED) };

        let default_cap = rar50_scratch_cap(&Limits::default());
        let relaxed_cap = rar50_scratch_cap(&Limits::relaxed());
        assert!(default_cap >= Limits::default().max_entry_size);
        assert_eq!(relaxed_cap, RAR5_SCRATCH_MAX_BYTES);
        assert!(relaxed_cap > default_cap);
    }

    #[test]
    fn rar_read_cancellation_fires_immediately_from_another_thread() {
        let task = crate::io_util::TaskGuard::ephemeral();
        let tid = task.id();

        let (cancel, guard) = scoped_read_cancellation();
        assert!(!cancel.is_cancelled());

        let handle = std::thread::spawn(move || {
            crate::io_util::task_request_cancel(tid);
        });
        handle.join().unwrap();
        assert!(
            cancel.is_cancelled(),
            "task_request_cancel from another thread must immediately cancel ReadCancellation"
        );
        drop(guard);

        // New cancellation token registered on an already-cancelled task is immediately cancelled.
        let (cancel2, _guard2) = scoped_read_cancellation();
        assert!(cancel2.is_cancelled());
    }

    #[test]
    fn rar_old_style_split_r00_and_r01_resolve_to_first_volume() {
        let dir = tempdir().unwrap();
        let mut state: u32 = 0x1234_5678;
        let payload: Vec<u8> = (0..10_000)
            .map(|_| {
                state ^= state << 13;
                state ^= state >> 17;
                state ^= state << 5;
                (state & 0xFF) as u8
            })
            .collect();
        let src_file = dir.path().join("data.bin");
        std::fs::write(&src_file, &payload).unwrap();
        let first = dir.path().join("bundle.rar");

        let mut builder = Builder::new(ArchiveVersion::Rar20)
            .compression_level(Some(0))
            .volume_size(Some(2048));
        builder
            .add_source(
                b"data.bin".to_vec(),
                rars::EntrySource::from_path(src_file),
                None,
                None,
            )
            .unwrap();
        let written = builder
            .write_volumes_to_path(&first, true, &WriterResources::default(), None)
            .unwrap();
        assert!(
            written.len() >= 3,
            "expected at least 3 old-style volumes (.rar, .r00, .r01), got {:?}",
            written
        );
        let vol_r00 = dir.path().join("bundle.r00");
        let vol_r01 = dir.path().join("bundle.r01");
        assert!(vol_r00.exists());
        assert!(vol_r01.exists());

        // Opening .r00 or .r01 must resolve to bundle.rar and read the entire chain.
        for clicked in [&vol_r00, &vol_r01] {
            assert_eq!(
                resolve_old_style_first_volume(clicked).as_deref(),
                Some(first.as_path())
            );
            let names = list(clicked).unwrap();
            assert_eq!(names, vec!["data.bin".to_string()]);
            let report = test(clicked, &Limits::default()).unwrap();
            assert!(report.ok());
            assert_eq!(report.total_size, payload.len() as u64);

            let out = tempdir().unwrap();
            extract(clicked, out.path(), &Limits::default()).unwrap();
            assert_eq!(std::fs::read(out.path().join("data.bin")).unwrap(), payload);
        }

        // Case-insensitive extension resolution: bundle.RAR + bundle.r00.
        let upper_first = dir.path().join("bundle.RAR");
        std::fs::rename(&first, &upper_first).unwrap();
        assert_eq!(
            resolve_old_style_first_volume(&vol_r00).as_deref(),
            Some(upper_first.as_path())
        );
        let out_upper = tempdir().unwrap();
        extract(&vol_r00, out_upper.path(), &Limits::default()).unwrap();
        assert_eq!(
            std::fs::read(out_upper.path().join("data.bin")).unwrap(),
            payload
        );
    }

    #[test]
    fn rar_compress_honors_encrypt_header_and_rejects_split_size() {
        let dir = tempdir().unwrap();
        let src = dir.path().join("secret.txt");
        std::fs::write(&src, b"top secret payload").unwrap();

        let split_dest = dir.path().join("split.rar");
        let split_opts = CompressionOptions {
            split_size_bytes: Some(1024 * 1024),
            ..CompressionOptions::default()
        };
        let split_err = compress(
            std::slice::from_ref(&src),
            &split_dest,
            &Limits::default(),
            &split_opts,
        )
        .unwrap_err();
        assert!(matches!(split_err, ArchiveError::Unsupported(_)));

        let enc_hdr = dir.path().join("enc_hdr.rar");
        let opts_hdr = CompressionOptions {
            encrypt_header: true,
            ..CompressionOptions::default()
        };
        compress_with_password(
            std::slice::from_ref(&src),
            &enc_hdr,
            &Limits::default(),
            b"rarpass123",
            &opts_hdr,
        )
        .unwrap();
        assert!(matches!(
            list(&enc_hdr).unwrap_err(),
            ArchiveError::PasswordRequired(_)
        ));
        let listed = list_detailed_with_password(&enc_hdr, "rarpass123").unwrap();
        assert_eq!(listed.entries.len(), 1);
        assert_eq!(listed.entries[0].name, "secret.txt");

        let plain_hdr = dir.path().join("plain_hdr.rar");
        let opts_plain = CompressionOptions {
            encrypt_header: false,
            ..CompressionOptions::default()
        };
        compress_with_password(
            std::slice::from_ref(&src),
            &plain_hdr,
            &Limits::default(),
            b"rarpass123",
            &opts_plain,
        )
        .unwrap();
        let unenc_names = list(&plain_hdr).unwrap();
        assert_eq!(unenc_names, vec!["secret.txt".to_string()]);
    }
}
