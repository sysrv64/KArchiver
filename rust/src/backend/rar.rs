//! RAR backend built on the `rars` crate.
//!
//! Listing, verification, extraction and packing are implemented. Packing
//! targets RAR 5 with configurable compression level and optional header encryption.

use std::cell::RefCell;
use std::collections::{HashMap, HashSet, VecDeque};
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
    ArchiveSourceGuard, AtomicFile, IO_BUF_CAP, LimitState, Limits, OutputStamp, PendingOutput,
    check_cancelled, is_cancelled, log_warn, reject_symlink_ancestors, safe_join,
    sanitize_entry_name,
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
    let header_count_limit = limits.max_entries.saturating_add(64) as u64;
    let header_bytes_limit = if relaxed {
        256 * 1024 * 1024
    } else {
        64 * 1024 * 1024
    };
    ArchiveReadOptions::with_optional_password(password)
        .with_max_rar50_dictionary_bytes(dict_limit)
        .with_max_reader_workspace_bytes(workspace_limit)
        .with_max_header_count(header_count_limit)
        .with_max_header_bytes(header_bytes_limit)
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
    let checksum = crc32fast::hash(&header[2..]) as u16;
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
    let crc = crc32fast::hash(data);
    assert_eq!(decode_molt_member(&packed, data.len(), crc).unwrap(), data);
    assert!(decode_molt_member(&packed, data.len(), crc ^ 1).is_none());
    assert!(decode_molt_member(&packed, usize::MAX, crc).is_none());
    assert!(decode_molt_member(&packed[..2], data.len(), crc).is_none());
}

const MOLT_RR_PREFIX_LIMIT: usize = 32 * 1024 * 1024;
const MOLT_RR_PAYLOAD_LIMIT: usize = 2 * 1024 * 1024 - 64 * 1024;
// The prior 8 MiB / 20% profile produced up to forty recovery shards.
const MOLT_RR_WORK_LIMIT: u64 = 8 * 1024 * 1024 * 40;
// WinRAR 7 uses a bounded column span per recovery chunk. A single parity
// row can therefore contain several RB headers, each with its own states.
const MOLT_RR_COLUMN_BYTES: usize = 64 * 1024;

#[derive(Clone, Copy)]
struct MoltRrGeometry {
    data_shards: usize,
    rows: usize,
    columns: usize,
    header: usize,
    canonical_row: usize,
    framed_row: usize,
}

impl MoltRrGeometry {
    fn from_plan(plan: rars::recovery::rar5::InlineRecoveryPlan) -> Option<Self> {
        let data_shards: usize = plan.data_shards.try_into().ok()?;
        let rows: usize = plan.recovery_shards.try_into().ok()?;
        let columns: usize = plan.group_count.try_into().ok()?;
        let header: usize = plan.header_size.try_into().ok()?;
        if data_shards == 0
            || rows == 0
            || columns == 0
            || !columns.is_multiple_of(2)
            || header != 72usize.checked_add(data_shards.checked_mul(8)?)?
        {
            return None;
        }
        let canonical_row = header.checked_add(columns)?;
        if plan.shard_size != canonical_row as u64 {
            return None;
        }
        let chunks = columns.div_ceil(MOLT_RR_COLUMN_BYTES);
        let framed_row = columns.checked_add(header.checked_mul(chunks)?)?;
        Some(Self {
            data_shards,
            rows,
            columns,
            header,
            canonical_row,
            framed_row,
        })
    }

    fn canonical_size(self) -> Option<usize> {
        self.canonical_row.checked_mul(self.rows)
    }

    fn framed_size(self) -> Option<usize> {
        self.framed_row.checked_mul(self.rows)
    }
}

/// Limit this independent recovery profile before calling the existing
/// codec's public recovery APIs. No password or decoded file is involved.
fn molt_rr_plan(
    prefix_len: usize,
    percent: u64,
) -> Option<rars::recovery::rar5::InlineRecoveryPlan> {
    if !(16..=MOLT_RR_PREFIX_LIMIT).contains(&prefix_len) || !(1..=100).contains(&percent) {
        return None;
    }
    let plan = rars::recovery::rar5::plan_inline_recovery(prefix_len as u64, percent).ok()?;
    let payload = MoltRrGeometry::from_plan(plan)?.framed_size()?;
    let work = (prefix_len as u64).checked_mul(plan.recovery_shards)?;
    (payload > 0 && payload <= MOLT_RR_PAYLOAD_LIMIT && work <= MOLT_RR_WORK_LIMIT).then_some(plan)
}

pub(crate) fn molt_rar5_recovery_size(prefix_len: usize, percent: u64) -> Option<usize> {
    MoltRrGeometry::from_plan(molt_rr_plan(prefix_len, percent)?)?.framed_size()
}

pub(crate) fn molt_rar5_recovery_accepts_size(
    prefix_len: usize,
    percent: u64,
    payload_len: usize,
) -> bool {
    let Some(geo) = molt_rr_plan(prefix_len, percent).and_then(MoltRrGeometry::from_plan) else {
        return false;
    };
    geo.canonical_size() == Some(payload_len) || geo.framed_size() == Some(payload_len)
}

fn canonical_molt_rr(prefix: &[u8], percent: u64, geo: MoltRrGeometry) -> Option<Vec<u8>> {
    let payload =
        rars::recovery::rar5::build_structural_inline_recovery_data(prefix, percent).ok()?;
    (geo.canonical_size()? == payload.len()).then_some(payload)
}

/// Frame the already-computed parity in the 64 KiB column spans used by
/// recent WinRAR writers. Every state commits just that shard's actual
/// slice, so a damaged range cannot be hidden in a later recovery chunk.
/// The public rars parity encoder still supplies every GF(2^16) parity byte.
fn frame_molt_rr_columns(prefix: &[u8], canonical: &[u8], geo: MoltRrGeometry) -> Option<Vec<u8>> {
    use rars::recovery::rar5::{crc64_rar_state, crc64_xz};
    if canonical.len() != geo.canonical_size()? {
        return None;
    }
    let mut out = Vec::with_capacity(geo.framed_size()?);
    // The state table depends on the protected data and column span, not
    // on the parity row. Compute it once and reuse for every row.
    let mut column_states = Vec::with_capacity(geo.columns.div_ceil(MOLT_RR_COLUMN_BYTES));
    for column in (0..geo.columns).step_by(MOLT_RR_COLUMN_BYTES) {
        let width = (geo.columns - column).min(MOLT_RR_COLUMN_BYTES);
        let mut states = Vec::with_capacity(geo.data_shards);
        let mut last_len = 0usize;
        for shard in 0..geo.data_shards {
            let start = (shard * geo.columns + column).min(prefix.len());
            let end = (start + width).min(prefix.len());
            states.push(crc64_rar_state(&prefix[start..end]));
            last_len = end - start;
        }
        column_states.push((column, width, last_len, states));
    }
    for canonical_row in canonical.chunks_exact(geo.canonical_row) {
        for (column, width, last_len, states) in &column_states {
            let start = out.len();
            out.extend_from_slice(&canonical_row[..geo.header]);
            let chunk_size: u32 = (geo.header + *width).try_into().ok()?;
            out[start + 12..start + 16].copy_from_slice(&chunk_size.to_le_bytes());
            out[start + 22..start + 30].copy_from_slice(&(*column as u64).to_le_bytes());
            out[start + 30..start + 34].copy_from_slice(&(*last_len as u32).to_le_bytes());
            out[start + 50..start + 58].copy_from_slice(&(geo.framed_row as u64).to_le_bytes());
            for (index, state) in states.iter().enumerate() {
                let at = start + 64 + index * 8;
                out[at..at + 8].copy_from_slice(&state.to_le_bytes());
            }
            out.extend_from_slice(
                &canonical_row[geo.header + *column..geo.header + *column + *width],
            );
            let crc = crc64_xz(&out[start + 12..]);
            out[start + 4..start + 12].copy_from_slice(&crc.to_le_bytes());
        }
    }
    (out.len() == geo.framed_size()?).then_some(out)
}

pub(crate) fn build_molt_rar5_recovery(prefix: &[u8], percent: u64) -> Option<Vec<u8>> {
    let geo = MoltRrGeometry::from_plan(molt_rr_plan(prefix.len(), percent)?)?;
    let canonical = canonical_molt_rr(prefix, percent, geo)?;
    if geo.columns <= MOLT_RR_COLUMN_BYTES {
        Some(canonical)
    } else {
        frame_molt_rr_columns(prefix, &canonical, geo)
    }
}

/// Compare exact row/column coverage, every deterministic header/state field,
/// every parity byte and each CRC64. The remaining eight-byte final state
/// is writer-selected; on multi-chunk rows it must be consistent throughout
/// the record. No unparsed gaps, repeated columns or foreign rows are allowed.
fn exact_molt_rr_chunks(actual: &[u8], expected: &[u8], geo: MoltRrGeometry, split: bool) -> bool {
    use rars::recovery::rar5::crc64_xz;
    if actual.len() != expected.len() {
        return false;
    }
    let mut at = 0usize;
    let mut final_state = None;
    while at < expected.len() {
        // Even a future encoder discrepancy must fail closed.
        let Some(size_bytes) = expected.get(at + 12..at + 16) else {
            return false;
        };
        let size = u32::from_le_bytes(size_bytes.try_into().expect("chunk size")) as usize;
        if size < geo.header || size > expected.len() - at {
            return false;
        }
        let end = at + size;
        let got = &actual[at..end];
        let want = &expected[at..end];
        if got[..4] != want[..4]
            || got[12..geo.header - 8] != want[12..geo.header - 8]
            || got[geo.header..] != want[geo.header..]
            || crc64_xz(&got[12..]) != u64::from_le_bytes(got[4..12].try_into().expect("CRC64"))
        {
            return false;
        }
        if split {
            let state: [u8; 8] = got[geo.header - 8..geo.header]
                .try_into()
                .expect("final state");
            if final_state.is_some_and(|prior| prior != state) {
                return false;
            }
            final_state = Some(state);
        }
        at = end;
    }
    true
}

/// Some older RAR5 writers include a single nonzero high byte of the last
/// GF(2^16) word when an odd-length protected prefix has exactly one data
/// shard and one recovery row. That byte lies outside the archive. Admit
/// this narrow legacy shape only when the literal parity covers every
/// actual archive byte and the shard state covers precisely that pad too.
/// New records always use the modern zero-padded framing.
fn verify_molt_rr_single_legacy_pad(
    prefix: &[u8],
    payload: &[u8],
    canonical: &[u8],
    geo: MoltRrGeometry,
) -> bool {
    use rars::recovery::rar5::crc64_rar_state;
    if geo.data_shards != 1
        || geo.rows != 1
        || prefix.len().is_multiple_of(2)
        || geo.columns != prefix.len() + 1
        || payload.len() != canonical.len()
        || canonical.get(geo.header..geo.header + prefix.len()) != Some(prefix)
    {
        return false;
    }
    let mut padded = prefix.to_vec();
    padded.push(payload[payload.len() - 1]);
    let mut expected = canonical.to_vec();
    // The historical field describes the padded last shard, not only its
    // actually protected bytes.
    expected[30..34].copy_from_slice(&(geo.columns as u32).to_le_bytes());
    expected[64..72].copy_from_slice(&crc64_rar_state(&padded).to_le_bytes());
    expected[geo.header..].copy_from_slice(&padded);
    exact_molt_rr_chunks(payload, &expected, geo, false)
}

/// Admit only completely verified original geometry and parity. The public
/// recovery reader also independently validates canonical single-chunk rows.
/// Multi-chunk rows have each column state's CRC and exact full-row parity
/// checked above; a generic bounded reader that only supports one row chunk
/// must not be allowed to mistake one column span for the complete row.
pub(crate) fn verify_molt_rar5_recovery(prefix: &[u8], payload: &[u8], percent: u64) -> bool {
    use rars::recovery::rar5::repair_inline_recovery_prefix;
    if !molt_rar5_recovery_accepts_size(prefix.len(), percent, payload.len()) {
        return false;
    }
    let Some(geo) = molt_rr_plan(prefix.len(), percent).and_then(MoltRrGeometry::from_plan) else {
        return false;
    };
    let Some(canonical) = canonical_molt_rr(prefix, percent, geo) else {
        return false;
    };
    if payload.len() == canonical.len() {
        (exact_molt_rr_chunks(payload, &canonical, geo, false)
            && repair_inline_recovery_prefix(prefix, payload)
                .is_ok_and(|restored| restored == prefix))
            || verify_molt_rr_single_legacy_pad(prefix, payload, &canonical, geo)
    } else {
        frame_molt_rr_columns(prefix, &canonical, geo)
            .is_some_and(|expected| exact_molt_rr_chunks(payload, &expected, geo, true))
    }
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
    assert!(build_molt_rar5_recovery(&prefix, 101).is_none());
}

#[test]
fn molt_rr_profile_admits_larger_low_percent_and_bounded_high_percent() {
    assert!(molt_rr_plan(32 * 1024 * 1024, 1).is_some());
    assert!(molt_rr_plan(32 * 1024 * 1024, 5).is_some());
    assert!(molt_rr_plan(32 * 1024 * 1024, 6).is_none());
    assert!(molt_rr_plan(32 * 1024 * 1024 + 1, 1).is_none());
    assert!(molt_rr_plan(128 * 1024, 100).is_some());
    assert!(molt_rr_plan(2 * 1024 * 1024, 100).is_none());
    assert!(molt_rr_plan(128 * 1024, 101).is_none());
    assert!(molt_rr_plan(usize::MAX, u64::MAX).is_none());
}

#[test]
fn molt_rr_split_columns_verify_all_states_and_parity() {
    use rars::recovery::rar5::crc64_xz;
    // Just above 200 * 64 KiB: real large recovery rows have a second
    // independently checked RB column span, including a short final shard.
    let prefix: Vec<u8> = (0..13_107_235).map(|n| (n % 251) as u8).collect();
    let plan = molt_rr_plan(prefix.len(), 1).unwrap();
    let geo = MoltRrGeometry::from_plan(plan).unwrap();
    assert!(geo.columns > MOLT_RR_COLUMN_BYTES);
    let split = build_molt_rar5_recovery(&prefix, 1).unwrap();
    let canonical = canonical_molt_rr(&prefix, 1, geo).unwrap();
    assert!(split.len() > canonical.len());
    assert_eq!(molt_rar5_recovery_size(prefix.len(), 1), Some(split.len()));
    assert!(verify_molt_rar5_recovery(&prefix, &split, 1));
    assert!(verify_molt_rar5_recovery(&prefix, &canonical, 1));

    let first = geo.header + MOLT_RR_COLUMN_BYTES;
    for corrupt_at in [
        22,
        64,
        geo.header,
        first + 22,
        first + 64,
        first + geo.header,
    ] {
        let mut damaged = split.clone();
        damaged[corrupt_at] ^= 1;
        let at = if corrupt_at < first { 0 } else { first };
        let len = u32::from_le_bytes(damaged[at + 12..at + 16].try_into().unwrap()) as usize;
        let crc = crc64_xz(&damaged[at + 12..at + len]).to_le_bytes();
        damaged[at + 4..at + 12].copy_from_slice(&crc);
        assert!(
            !verify_molt_rar5_recovery(&prefix, &damaged, 1),
            "rechecksummed field {corrupt_at}"
        );
    }
    // A writer-selected final state may differ from ours, but all chunks
    // in one split record must carry the same state. Exercise these cheap
    // structural checks without repeating the parity encoder.
    let mut mixed = split.clone();
    mixed[first + geo.header - 1] ^= 1;
    let second_size =
        u32::from_le_bytes(mixed[first + 12..first + 16].try_into().unwrap()) as usize;
    let crc = crc64_xz(&mixed[first + 12..first + second_size]).to_le_bytes();
    mixed[first + 4..first + 12].copy_from_slice(&crc);
    assert!(!exact_molt_rr_chunks(&mixed, &split, geo, true));
    assert!(!verify_molt_rar5_recovery(
        &prefix,
        &split[..split.len() - 1],
        1
    ));
}

#[test]
fn molt_rr_accepts_only_proven_single_legacy_padding_byte() {
    use rars::recovery::rar5::{crc64_rar_state, crc64_xz};
    let prefix: Vec<u8> = (0..129).map(|n| n as u8).collect();
    let geo = MoltRrGeometry::from_plan(molt_rr_plan(prefix.len(), 10).unwrap()).unwrap();
    let canonical = canonical_molt_rr(&prefix, 10, geo).unwrap();
    let mut legacy = canonical.clone();
    let mut padded = prefix.clone();
    padded.push(0xe3);
    legacy[30..34].copy_from_slice(&(geo.columns as u32).to_le_bytes());
    legacy[64..72].copy_from_slice(&crc64_rar_state(&padded).to_le_bytes());
    legacy[geo.header..].copy_from_slice(&padded);
    let crc = crc64_xz(&legacy[12..]).to_le_bytes();
    legacy[4..12].copy_from_slice(&crc);
    assert!(verify_molt_rar5_recovery(&prefix, &legacy, 10));

    for at in [30, 64, geo.header, legacy.len() - 1] {
        let mut bad = legacy.clone();
        bad[at] ^= 1;
        let crc = crc64_xz(&bad[12..]).to_le_bytes();
        bad[4..12].copy_from_slice(&crc);
        assert!(!verify_molt_rar5_recovery(&prefix, &bad, 10));
    }
    let mut altered = prefix.clone();
    altered[123] ^= 1;
    assert!(!verify_molt_rar5_recovery(&altered, &legacy, 10));
    // Regeneration does not carry arbitrary padding into the new record.
    assert_eq!(
        build_molt_rar5_recovery(&prefix, 10).unwrap().last(),
        Some(&0)
    );
}

/// Decode a single original RAR 4 or 5 file block, including its encryption, hash
/// and compression metadata. Molt retains the original archive descriptor.
/// Verify a bounded RAR5 archive-header password record before exposing
/// the AES key to the Android header reader. Use the same pinned rars KDF
/// and verifier as ordinary archive extraction; no cached password or key.
pub(crate) fn molt_rar5_header_key(
    salt: &[u8],
    check: &[u8],
    cycles: u8,
    password: &[u8],
) -> Option<[u8; 32]> {
    // Match Molt's existing 20-bit RAR file KDF ceiling. A zero/absent
    // verifier is intentionally not admitted to this destructive profile.
    if cycles > 20 || password.is_empty() || password.len() > 1024 {
        return None;
    }
    let salt: [u8; 16] = salt.try_into().ok()?;
    let check: [u8; 12] = check.try_into().ok()?;
    if check[..8] == [0; 8] {
        return None;
    }
    let keys = rars::crypto::rar50::Rar50Keys::derive(password, salt, cycles).ok()?;
    keys.check_password(&check).ok()?;
    Some(keys.key)
}

/// Unwrap one legacy salted encrypted header. The bounded input may
/// contain a payload prefix; only the exact padded header bytes are read.
/// The initial CBC block supplies the length, so never derive twice.
pub(crate) fn molt_rar4_plain_header(window: &[u8], password: &[u8]) -> Option<Vec<u8>> {
    if !(24..=65_544).contains(&window.len()) || password.is_empty() || password.len() > 1024 {
        return None;
    }
    let salt = window[..8].try_into().ok()?;
    let mut cipher = rars::crypto::rar30::Rar30Cipher::new(password, Some(salt)).ok()?;
    struct Scrub(Vec<u8>);
    impl Drop for Scrub {
        fn drop(&mut self) {
            crate::io_util::wipe_bytes(&mut self.0);
        }
    }
    let mut first = Scrub(window[8..24].to_vec());
    cipher.decrypt_in_place(&mut first.0).ok()?;
    let length = u16::from_le_bytes(first.0[5..7].try_into().ok()?) as usize;
    if length < 7 {
        return None;
    }
    let padded = (length + 15) & !15;
    if window.len() < 8 + padded {
        return None;
    }
    let mut data = Scrub(vec![0; padded]);
    data.0[..16].copy_from_slice(&first.0);
    data.0[16..].copy_from_slice(&window[24..8 + padded]);
    cipher.decrypt_in_place(&mut data.0[16..]).ok()?;
    let crc = u16::from_le_bytes(data.0[..2].try_into().ok()?);
    if crc32fast::hash(&data.0[2..length]) as u16 != crc {
        return None;
    }
    Some(data.0[..length].to_vec())
}

/// A single bounded metadata pass over a legacy hidden archive. RAR4 often
/// reuses its header salt throughout one stock archive; cloning the untouched
/// initial cipher avoids deriving its key for every header while each CBC
/// message still begins at its original IV. The cache never leaves this call.
///
/// Success wire format: status 0, u32 record count, u32 cache-miss count,
/// then (u64 physical offset, u32 ciphertext length, u32 plain length,
/// exact salted ciphertext, CRC-checked plaintext header) records.
/// Failure status 1 = wrong password/corrupt framing, 2 = admission budget or
/// unsupported record, 3 = unavailable/truncated source. No payload is copied.
pub(crate) fn molt_rar4_scan_headers(
    mut reader: impl std::io::Read + std::io::Seek,
    length: u64,
    password: &[u8],
    metadata_budget: usize,
) -> std::result::Result<Vec<u8>, u8> {
    use rars::crypto::rar30::Rar30Cipher;
    use std::io::SeekFrom;
    const CACHE: usize = 32;
    const KDF_CALLS: u64 = 8192;
    const MAX_HEADERS: u32 = 2048;
    const END: &[u8] = &[0xc4, 0x3d, 0x7b, 0, 0x40, 7, 0];
    const PREFIX: u64 = 20;
    struct Scrub(Vec<u8>);
    impl Drop for Scrub {
        fn drop(&mut self) {
            crate::io_util::wipe_bytes(&mut self.0);
        }
    }
    if !(1024 * 1024..=4 * 1024 * 1024).contains(&metadata_budget)
        || password.is_empty()
        || password.len() > 1024
        || length < PREFIX + 24
    {
        return Err(2);
    }
    let mut out = Scrub(vec![0; 9]);
    let mut keys = VecDeque::<([u8; 8], Rar30Cipher)>::new();
    let mut at = PREFIX;
    let mut records = 0u32;
    let mut misses = 0u32;
    let mut metadata = PREFIX as usize;
    loop {
        if records >= MAX_HEADERS {
            return Err(2);
        }
        if at > length - 24 {
            return Err(1);
        }
        reader.seek(SeekFrom::Start(at)).map_err(|_| 3)?;
        let mut first_raw = [0u8; 24];
        reader.read_exact(&mut first_raw).map_err(|_| 3)?;
        let salt: [u8; 8] = first_raw[..8].try_into().map_err(|_| 1)?;
        let found = keys.iter().position(|(old, _)| *old == salt);
        if found.is_none() {
            misses += 1;
        }
        // Reject expensive salt-heavy indexes *before* the next derivation.
        // Model the worst one-member cuts; Kotlin additionally counts exact
        // solid replay chains and leading encrypted comments after validation.
        let n = u64::from(records) + 1;
        if 2 * (n + 2) * (u64::from(misses) + 2) + 8 * n > KDF_CALLS {
            return Err(2);
        }
        let mut cipher = if let Some(index) = found {
            let entry = keys.remove(index).ok_or(1)?;
            let cipher = entry.1.clone();
            keys.push_back(entry);
            cipher
        } else {
            let initial = Rar30Cipher::new(password, Some(salt)).map_err(|_| 1)?;
            let cipher = initial.clone();
            if keys.len() == CACHE {
                keys.pop_front();
            }
            keys.push_back((salt, initial));
            cipher
        };
        let mut first = Scrub(first_raw[8..].to_vec());
        cipher.decrypt_in_place(&mut first.0).map_err(|_| 1)?;
        let plain_len = u16::from_le_bytes(first.0[5..7].try_into().map_err(|_| 1)?) as usize;
        if plain_len < 7 {
            return Err(1);
        }
        let padded = plain_len.next_multiple_of(16);
        let disk = 8 + padded;
        if disk as u64 > length - at {
            return Err(1);
        }
        metadata = metadata.checked_add(disk).ok_or(2)?;
        if metadata > metadata_budget {
            return Err(2);
        }
        let mut raw = vec![0u8; disk];
        raw[..24].copy_from_slice(&first_raw);
        reader.read_exact(&mut raw[24..]).map_err(|_| 3)?;
        let mut plain = Scrub(vec![0; padded]);
        plain.0[..16].copy_from_slice(&first.0);
        plain.0[16..].copy_from_slice(&raw[24..]);
        cipher.decrypt_in_place(&mut plain.0[16..]).map_err(|_| 1)?;
        let header = &plain.0[..plain_len];
        let crc = u16::from_le_bytes(header[..2].try_into().map_err(|_| 1)?);
        if crc32fast::hash(&header[2..]) as u16 != crc {
            return Err(1);
        }
        let end = header == END;
        let packed = if end {
            0
        } else {
            if !matches!(header[2], 0x74 | 0x7a) || header.len() < 33 {
                return Err(2);
            }
            let flags = u16::from_le_bytes(header[3..5].try_into().map_err(|_| 1)?);
            if flags & 0x8000 == 0 {
                return Err(2);
            }
            let low = u32::from_le_bytes(header[7..11].try_into().map_err(|_| 1)?) as u64;
            let high = if flags & 0x100 != 0 {
                if header.len() < 40 {
                    return Err(1);
                }
                u64::from(u32::from_le_bytes(
                    header[32..36].try_into().map_err(|_| 1)?,
                ))
            } else {
                0
            };
            (high << 32) | low
        };
        let next = at
            .checked_add(disk as u64)
            .and_then(|p| p.checked_add(packed))
            .ok_or(1)?;
        if next > length || (end && next != length) {
            return Err(1);
        }
        out.0.try_reserve(16 + disk + plain_len).map_err(|_| 2)?;
        out.0.extend_from_slice(&at.to_le_bytes());
        out.0.extend_from_slice(&(disk as u32).to_le_bytes());
        out.0.extend_from_slice(&(plain_len as u32).to_le_bytes());
        out.0.extend_from_slice(&raw);
        out.0.extend_from_slice(header);
        records += 1;
        at = next;
        if end {
            out.0[1..5].copy_from_slice(&records.to_le_bytes());
            out.0[5..9].copy_from_slice(&misses.to_le_bytes());
            return Ok(std::mem::take(&mut out.0));
        }
    }
}

#[test]
fn molt_rar4_hidden_scanner_restarts_cbc_and_reuses_only_salted_initial_ciphers() {
    let bytes = include_bytes!("../../../app/src/test/resources/molt/hidden-rar4.rar");
    let pw = b"Molt-RAR4-hidden-test";
    let scan = molt_rar4_scan_headers(
        std::io::Cursor::new(bytes),
        bytes.len() as u64,
        pw,
        1024 * 1024,
    )
    .unwrap();
    assert_eq!(scan[0], 0);
    assert_eq!(u32::from_le_bytes(scan[1..5].try_into().unwrap()), 66);
    assert_eq!(
        u32::from_le_bytes(scan[5..9].try_into().unwrap()),
        1,
        "stock legacy fixture reuses header salt"
    );
    let mut pos = 9;
    for i in 0..66 {
        let at = u64::from_le_bytes(scan[pos..pos + 8].try_into().unwrap()) as usize;
        let disk = u32::from_le_bytes(scan[pos + 8..pos + 12].try_into().unwrap()) as usize;
        let plain = u32::from_le_bytes(scan[pos + 12..pos + 16].try_into().unwrap()) as usize;
        pos += 16;
        assert_eq!(&scan[pos..pos + disk], &bytes[at..at + disk]);
        if i == 0 || i == 65 {
            assert_eq!(
                molt_rar4_plain_header(&scan[pos..pos + disk], pw).unwrap(),
                scan[pos + disk..pos + disk + plain]
            );
        }
        pos += disk + plain;
    }
    assert_eq!(pos, scan.len());
    // A replacement ENDARC with a different salt must not decrypt using
    // the previously cached initial key/IV. Both exact salts are observed.
    let first = molt_rar4_plain_header(&bytes[20..], pw).unwrap();
    let packed = u32::from_le_bytes(first[7..11].try_into().unwrap()) as usize;
    let first_end = 20 + 8 + first.len().next_multiple_of(16) + packed;
    let mut two = bytes[..first_end].to_vec();
    two.extend_from_slice(&molt_rar4_encrypted_end(&[0x7f; 8], pw).unwrap());
    let mixed = molt_rar4_scan_headers(
        std::io::Cursor::new(&two),
        two.len() as u64,
        pw,
        1024 * 1024,
    )
    .unwrap();
    assert_eq!(u32::from_le_bytes(mixed[1..5].try_into().unwrap()), 2);
    assert_eq!(u32::from_le_bytes(mixed[5..9].try_into().unwrap()), 2);
    assert_eq!(
        &mixed[mixed.len() - 7..],
        &[0xc4, 0x3d, 0x7b, 0, 0x40, 7, 0]
    );
    assert_eq!(
        molt_rar4_scan_headers(
            std::io::Cursor::new(bytes),
            bytes.len() as u64,
            b"wrong",
            1024 * 1024
        ),
        Err(1)
    );
    assert!(
        molt_rar4_scan_headers(
            std::io::Cursor::new(bytes),
            bytes.len() as u64 - 1,
            pw,
            1024 * 1024
        )
        .is_err()
    );
}

#[test]
fn molt_rar4_hidden_scanner_evicts_initial_ciphers_and_rejects_salt_heavy_work() {
    // Scanner-only synthetic geometry. Duplicate placeholder names are not
    // a valid extraction index (the Kotlin parser still enforces that).
    let stock = include_bytes!("../../../app/src/test/resources/molt/hidden-rar4.rar");
    let pw = b"fixture";
    let mut header = [0u8; 48];
    header[2] = 0x74;
    header[3..5].copy_from_slice(&0x8000u16.to_le_bytes());
    header[5..7].copy_from_slice(&33u16.to_le_bytes());
    header[15] = 2;
    header[24] = 29;
    header[25] = 0x30;
    header[26..28].copy_from_slice(&1u16.to_le_bytes());
    header[28] = 0x20;
    header[32] = b'x';
    let crc = crc32fast::hash(&header[2..33]) as u16;
    header[..2].copy_from_slice(&crc.to_le_bytes());
    let mut records = Vec::new();
    for i in 1..=65u8 {
        let salt = [i; 8];
        let mut cipher = rars::crypto::rar30::Rar30Cipher::new(pw, Some(salt)).unwrap();
        let mut encrypted = header;
        cipher.encrypt_in_place(&mut encrypted).unwrap();
        records.push([salt.as_slice(), encrypted.as_slice()].concat());
    }
    let end = molt_rar4_encrypted_end(&[0xfe; 8], pw).unwrap();
    let mut eviction = stock[..20].to_vec();
    for record in &records[..34] {
        eviction.extend_from_slice(record);
    }
    eviction.extend_from_slice(&records[0]); // first salt was evicted
    eviction.extend_from_slice(&end);
    let scan = molt_rar4_scan_headers(
        std::io::Cursor::new(&eviction),
        eviction.len() as u64,
        pw,
        1024 * 1024,
    )
    .unwrap();
    assert_eq!(u32::from_le_bytes(scan[1..5].try_into().unwrap()), 36);
    assert_eq!(u32::from_le_bytes(scan[5..9].try_into().unwrap()), 36);
    let mut costly = stock[..20].to_vec();
    for record in &records {
        costly.extend_from_slice(record);
    }
    costly.extend_from_slice(&end);
    assert_eq!(
        molt_rar4_scan_headers(
            std::io::Cursor::new(&costly),
            costly.len() as u64,
            pw,
            1024 * 1024
        ),
        Err(2)
    );
}

/// Legacy headers each derive a fresh key and IV from an independent salt.
/// The caller supplies a secure random salt and retains the original main
/// hidden-header flag. Never publish a plaintext end marker.
pub(crate) fn molt_rar4_encrypted_end(salt: &[u8], password: &[u8]) -> Option<[u8; 24]> {
    if password.is_empty() || password.len() > 1024 {
        return None;
    }
    let salt: [u8; 8] = salt.try_into().ok()?;
    let mut cipher = rars::crypto::rar30::Rar30Cipher::new(password, Some(salt)).ok()?;
    let mut out = [0; 24];
    out[..8].copy_from_slice(&salt);
    out[8..15].copy_from_slice(&[0xc4, 0x3d, 0x7b, 0, 0x40, 7, 0]);
    cipher.encrypt_in_place(&mut out[8..]).ok()?;
    Some(out)
}

#[test]
fn molt_rar4_legacy_hidden_header_round_trip_and_seekable_member() {
    let bytes = include_bytes!("../../../app/src/test/resources/molt/hidden-rar4.rar");
    let pw = b"Molt-RAR4-hidden-test";
    let first = molt_rar4_plain_header(&bytes[20..], pw).expect("stock legacy encrypted member");
    assert_eq!(first[2], 0x74);
    assert!(molt_rar4_plain_header(&bytes[20..], b"wrong").is_none());
    let end = molt_rar4_plain_header(&bytes[bytes.len() - 24..], pw)
        .expect("stock legacy encrypted ENDARC");
    assert_eq!(end, [0xc4, 0x3d, 0x7b, 0, 0x40, 7, 0]);
    let replacement = molt_rar4_encrypted_end(&[0x7f; 8], pw).unwrap();
    assert_eq!(molt_rar4_plain_header(&replacement, pw).unwrap(), end);
    let data = 20 + 8 + first.len().next_multiple_of(16);
    let packed = u32::from_le_bytes(first[7..11].try_into().unwrap()) as usize;
    let size = u32::from_le_bytes(first[11..15].try_into().unwrap()) as u64;
    let frame_end = data + packed;
    let mut frame = bytes[..frame_end].to_vec();
    frame.extend_from_slice(&replacement);
    let mut decoded = Vec::new();
    assert_eq!(
        stream_molt_rar_source(
            std::io::Cursor::new(frame),
            MoltRarRecord {
                legacy: true,
                span: (20, frame_end as u64),
                index: 0,
                replay_bytes: size,
                size
            },
            pw,
            |chunk| {
                decoded.extend_from_slice(chunk);
                Some(())
            }
        ),
        Some(())
    );
    assert_eq!(decoded, b"Molt encrypted RAR4 member 00\n".repeat(37));
}

#[test]
fn molt_rar5_header_key_requires_ordinary_nonzero_verifier() {
    let archive = include_bytes!("../../../app/src/test/resources/molt/hidden-rar5.rar");
    // The fixture's real official HEAD_CRYPT record has version 0, flag
    // 1 and a 16-byte salt plus 12-byte verifier. No private password.
    assert_eq!(&archive[13..18], &[4, 0, 0, 1, 15]);
    let salt = &archive[18..34];
    let check = &archive[34..46];
    assert!(molt_rar5_header_key(salt, check, 15, b"Molt-RAR-hidden-test").is_some());
    assert!(molt_rar5_header_key(salt, check, 15, b"wrong").is_none());
    assert!(molt_rar5_header_key(salt, &[0; 12], 15, b"Molt-RAR-hidden-test").is_none());
    assert!(molt_rar5_header_key(salt, check, 21, b"Molt-RAR-hidden-test").is_none());
}

#[test]
fn molt_rar5_streams_an_independent_encrypted_header_record() {
    let bytes = include_bytes!("../../../app/src/test/resources/molt/hidden-rar5.rar");
    let password = b"Molt-RAR-hidden-test";
    let archive =
        ArchiveReader::read_owned_with_options(bytes.to_vec(), molt_options(password, 4096))
            .unwrap();
    assert!(archive.has_encrypted_headers());
    let reference = archive.member_refs().next().unwrap();
    let member = reference.to_owned();
    let start = reference.header_offset().unwrap() as usize;
    let end = reference.packed_range().end as usize;
    let frame = [&bytes[..end], &bytes[bytes.len() - 32..]].concat();
    let size = member.meta.unpacked_size;
    let record = |frame_end| MoltRarRecord {
        legacy: false,
        span: (start as u64, frame_end),
        index: 0,
        replay_bytes: size,
        size,
    };
    let mut decoded = Vec::new();
    assert!(
        stream_molt_rar_source(
            std::io::Cursor::new(frame.clone()),
            record(end as u64),
            password,
            |data| {
                decoded.extend_from_slice(data);
                Some(())
            }
        )
        .is_some()
    );
    let text = String::from_utf8(decoded).unwrap();
    assert!(text.starts_with("Molt encrypted RAR member "));
    assert_eq!(text.len(), size as usize);
    assert!(
        stream_molt_rar_source(
            std::io::Cursor::new(frame),
            record(end as u64),
            b"wrong",
            |_| Some(())
        )
        .is_none()
    );
}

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
    if let rars::ArchiveMemberRef::Rar15To40(file) = archive.member_refs().next()?
        && size == 0
        && file.is_encrypted()
    {
        // An empty legacy member has no password-check record or meaningful
        // plaintext CRC. Only accept the narrow independently compressed
        // profile whose entire AES block can be verified. Stock RAR 4 emits
        // the same canonical empty RAR29 stream and eight zero pad bytes at
        // every supported compression level. Stored zero-data ciphertext-
        // free records cannot authenticate a key and remain unsupported.
        if !legacy
            || password.is_empty()
            || password.len() > 1024
            || file.unp_ver != 29
            || file.is_solid()
            || !(0x31..=0x35).contains(&file.method)
            || file.file_crc != 0
            || file.pack_size != 16
        {
            return None;
        }
        const CANONICAL_EMPTY: [u8; 16] = [
            0x00, 0xbf, 0x88, 0x67, 0xf6, 0xa9, 0xff, 0xd4, 0, 0, 0, 0, 0, 0, 0, 0,
        ];
        let mut cipher = rars::crypto::rar30::Rar30Cipher::new(password, Some(file.salt?)).ok()?;
        let mut plain: [u8; 16] = block.get(block.len().checked_sub(16)?..)?.try_into().ok()?;
        let decrypted = cipher.decrypt_in_place(&mut plain).is_ok();
        let difference = plain
            .iter()
            .zip(CANONICAL_EMPTY.iter())
            .fold(0u8, |diff, (actual, expected)| diff | (*actual ^ *expected));
        crate::io_util::wipe_bytes(&mut plain);
        return (decrypted && difference == 0).then(Vec::new);
    }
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
    struct ZeroBuf(Vec<u8>);
    impl Drop for ZeroBuf {
        fn drop(&mut self) {
            crate::io_util::wipe_bytes(&mut self.0);
        }
    }
    let mut buf = ZeroBuf(vec![0; 64 * 1024]);
    let mut left = size;
    loop {
        let n = reader.read(&mut buf.0).ok()?;
        if n == 0 {
            return (left == 0).then_some(());
        }
        left = left.checked_sub(n as u64)?;
        consume(&buf.0[..n])?;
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
fn molt_authenticates_the_entire_legacy_empty_compressed_block() {
    // Official RAR 6.24 -ma4 -m2 -pfixture-key, one empty file.
    let archive = include_bytes!("../../../app/src/test/resources/molt/rar4-encrypted-empty.rar");
    let block = &archive[20..archive.len() - 7];
    let password = b"fixture-key";
    assert_eq!(decode_molt_rar(block, 0, password, true), Some(Vec::new()));
    assert!(decode_molt_rar(block, 0, b"wrong", true).is_none());
    assert!(decode_molt_rar(block, 0, b"", true).is_none());
    let mut corrupt = block.to_vec();
    let last = corrupt.len() - 1;
    corrupt[last] ^= 0x01;
    assert!(decode_molt_rar(&corrupt, 0, password, true).is_none());

    let unauthenticated =
        include_bytes!("../../../app/src/test/resources/molt/rar4-encrypted-empty-store.rar");
    let store = &unauthenticated[20..unauthenticated.len() - 7];
    assert!(decode_molt_rar(store, 0, password, true).is_none());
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
        | RarsError::Rar50ScratchLimitExceeded { .. }
        | RarsError::HeaderCountLimitExceeded { .. }
        | RarsError::HeaderBytesLimitExceeded { .. } => ArchiveError::limit(msg),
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

/// Discover a contiguous `.partN.rar` set starting from any numbered volume.
fn resolve_rar_part_volumes(archive: &Path) -> Result<Option<Vec<PathBuf>>> {
    let Some(name) = archive.file_name().map(|n| n.as_encoded_bytes()) else {
        return Ok(None);
    };
    let mut fields = name.rsplitn(3, |&b| b == b'.');
    let ext = fields.next().unwrap_or_default();
    let part = fields.next().unwrap_or_default();
    let base = fields.next().unwrap_or_default();
    if base.is_empty()
        || !ext.eq_ignore_ascii_case(b"rar")
        || !part
            .get(..4)
            .is_some_and(|tag| tag.eq_ignore_ascii_case(b"part"))
        || super::numbered_parts::index(&part[4..]).is_none()
    {
        return Ok(None);
    }
    let width = part.len() - 4;
    let suffix_start = name.len() - 4; // .rar
    super::numbered_parts::discover(
        archive,
        &name[..suffix_start - width],
        &name[suffix_start..],
        width,
        "RAR volume",
    )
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
}

struct BudgetWriter {
    inner: BufWriter<File>,
    mtime_ms: u64,
    allowance: u64,
    count: u64,
    since_cancel_check: u64,
    shared: Rc<RefCell<Shared>>,
    index: usize,
    cancel: ReadCancellation,
}

impl BudgetWriter {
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

impl Write for BudgetWriter {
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

impl Drop for BudgetWriter {
    fn drop(&mut self) {
        if let Err(e) = self.inner.flush() {
            let mut s = self.shared.borrow_mut();
            if s.abort.is_none() {
                s.abort = Some(classify_io(e));
            }
        } else {
            // Keep staged contents private while decoding. Normalize metadata
            // and seal the stamp while this exact writer descriptor is live.
            let result = {
                let shared = self.shared.borrow();
                shared
                    .records
                    .get(self.index)
                    .ok_or_else(|| ArchiveError::invalid("missing RAR output stage"))
                    .and_then(|record| {
                        record
                            .output
                            .set_metadata(self.inner.get_ref(), self.mtime_ms)
                    })
            };
            if let Err(e) = result {
                let mut shared = self.shared.borrow_mut();
                if shared.abort.is_none() {
                    shared.abort = Some(e);
                }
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
    let dest_root = crate::io_util::prepare_extraction_root(dest)?;
    let mut source_guard = ArchiveSourceGuard::from_path(archive);
    if let Ok(Some(vols)) = resolve_rar_part_volumes(archive) {
        for v in vols {
            source_guard.add(&v);
        }
    }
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
            &source_guard,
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
    // Chain stamps for duplicate paths and case-folded aliases on Android FUSE/FAT
    // so legitimate multi-version/case-colliding archives do not abort mid-commit.
    let mut committed_paths: HashMap<PathBuf, Option<OutputStamp>> = HashMap::new();
    #[cfg(unix)]
    let mut committed_inodes: HashSet<(u64, u64)> = HashSet::new();
    for mut record in records {
        let dest = record.output.dest().to_path_buf();
        source_guard.reject_overwrite(&dest)?;
        if let Some(prev_stamp) = committed_paths.get(&dest) {
            record.output.set_initial(prev_stamp.clone());
        } else {
            #[cfg(unix)]
            if let Ok(md) = std::fs::symlink_metadata(&dest) {
                use std::os::unix::fs::MetadataExt;
                if committed_inodes.contains(&(md.dev(), md.ino())) {
                    record.output.set_initial(OutputStamp::read(&dest)?);
                }
            }
        }
        let new_stamp = record.output.commit_stamped()?;
        #[cfg(unix)]
        if let Ok(md) = std::fs::symlink_metadata(&dest) {
            use std::os::unix::fs::MetadataExt;
            committed_inodes.insert((md.dev(), md.ino()));
        }
        committed_paths.insert(dest, new_stamp);
    }
    dest_root.restore_dir_mtimes(dir_mtimes)?;
    for w in &warnings {
        log_warn(format!("rar entry skipped: {w}"));
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn open_entry(
    meta: &ExtractedEntryMeta,
    dest_root: &crate::io_util::ExtractionRoot,
    state: &mut LimitState,
    shared: &Rc<RefCell<Shared>>,
    sizes: &mut HashMap<Vec<u8>, VecDeque<u64>>,
    mtimes: &mut HashMap<Vec<u8>, VecDeque<u64>>,
    warnings: &mut Vec<String>,
    counter: &mut usize,
    cancel: &ReadCancellation,
    source_guard: &ArchiveSourceGuard,
) -> RarsResult<Box<dyn Write>> {
    if shared.borrow().abort.is_some() {
        return Err(rars::Error::Cancelled);
    }
    if is_cancelled() {
        cancel.cancel();
        shared.borrow_mut().abort = Some(ArchiveError::Cancelled);
        return Err(rars::Error::Cancelled);
    }
    let declared = if meta.is_directory {
        None
    } else {
        sizes.get_mut(&meta.name).and_then(VecDeque::pop_front)
    };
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
            dest_root.create_dirs(&out)?;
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
    if let Err(e) = source_guard.reject_overwrite(&out) {
        shared.borrow_mut().abort = Some(e);
        return Err(rars::Error::Cancelled);
    }
    if let Some(parent) = out.parent()
        && let Err(e) = dest_root.create_dirs(parent)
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
    let (output, file) = match PendingOutput::new_under(dest_root, &out) {
        Ok(f) => f,
        Err(e) => {
            shared.borrow_mut().abort = Some(e);
            return Err(rars::Error::Cancelled);
        }
    };
    let index = *counter;
    *counter += 1;
    {
        let mut s = shared.borrow_mut();
        s.records.push(EntryRecord {
            name,
            output,
            declared,
        });
    }
    Ok(Box::new(BudgetWriter {
        inner: BufWriter::with_capacity(IO_BUF_CAP, file),
        mtime_ms,
        allowance,
        count: 0,
        since_cancel_check: 0,
        shared: Rc::clone(shared),
        index,
        cancel: cancel.clone(),
    }))
}

pub fn list(archive: &Path) -> Result<Vec<String>> {
    let limits = Limits::default();
    let volumes = open_volumes(archive, None, &limits)?;
    let members = collect_members(&volumes, false)?;
    if members.len() > limits.max_entries {
        return Err(ArchiveError::limit(format!(
            "entry count {} exceeds limit {}",
            members.len(),
            limits.max_entries
        )));
    }
    let mut out = Vec::with_capacity(members.len().min(4096));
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
    let limits = Limits::default();
    let volumes = open_volumes(archive, password, &limits)?;
    let members = collect_members(&volumes, have_password)?;
    if members.len() > limits.max_entries {
        return Err(ArchiveError::limit(format!(
            "entry count {} exceeds limit {}",
            members.len(),
            limits.max_entries
        )));
    }
    let mut out = Vec::with_capacity(members.len().min(4096));
    for member in &members {
        check_cancelled()?;
        out.push(preview_member(member));
    }
    Ok(PreviewListing::new(out))
}

fn preview_member(member: &rars::ArchiveMember) -> PreviewEntry {
    let meta = &member.meta;
    PreviewEntry {
        name: meta.name_lossy(),
        size: if meta.is_directory {
            0
        } else {
            meta.unpacked_size
        },
        is_dir: meta.is_directory,
        encrypted: meta.is_encrypted,
        modified: member_mtime_millis(member),
        mode: 0,
    }
}

#[cfg(feature = "isolated-zip-inspection")]
fn inspection_options<'a>(
    password: Option<&'a [u8]>,
    limits: &Limits,
    cancel: &'a ReadCancellation,
    total_cap: u64,
) -> ArchiveReadOptions<'a> {
    use super::inspection::MAX_METADATA_BYTES;
    read_options(password, limits)
        .with_max_header_bytes(MAX_METADATA_BYTES)
        .with_max_reader_workspace_bytes(32 * 1024 * 1024)
        .with_max_rar50_dictionary_bytes(32 * 1024 * 1024)
        .with_threads(1)
        .with_rar50_decode_workers(0)
        .with_max_rar50_buffered_member_bytes(16 * 1024 * 1024)
        .with_max_member_output_bytes(limits.max_entry_size)
        .with_max_total_output_bytes(total_cap)
        .with_solid_skip_budget(total_cap)
        .with_strict_member_sizes(true)
        .with_cancellation(cancel)
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn open_inspection_archive(
    file: super::inspection::InspectionReader,
    options: ArchiveReadOptions<'_>,
    have_password: bool,
) -> Result<Vec<rars::Archive>> {
    let mut volumes = Vec::new();
    let count = file.volumes().len();
    for (index, part) in file.volumes().enumerate() {
        check_cancelled()?;
        let archive = ArchiveReader::read_reader_with_options(part, options)
            .map_err(|e| map_err(e, have_password))?;
        if count == 1 && archive.is_volume() {
            return Err(ArchiveError::Unsupported("multipart RAR inspection".into()));
        }
        if count > 1
            && (!archive.is_volume()
                || archive
                    .is_first_volume()
                    .is_some_and(|first| first != (index == 0))
                || archive
                    .has_next_volume()
                    .is_some_and(|more| more != (index + 1 < count)))
        {
            return Err(ArchiveError::invalid("incomplete RAR volume set"));
        }
        volumes.push(archive);
    }
    Ok(volumes)
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn inspect_from_file(
    file: super::inspection::InspectionReader,
    password: Option<&[u8]>,
    budget: &mut super::inspection::CatalogBudget,
) -> Result<PreviewListing> {
    let have_password = password.is_some_and(|p| !p.is_empty());
    let limits = Limits {
        max_entries: super::inspection::MAX_ENTRIES,
        ..Limits::default()
    };
    let (cancel, _guard) = scoped_read_cancellation();
    let volumes = open_inspection_archive(
        file,
        inspection_options(password, &limits, &cancel, limits.max_total_size),
        have_password,
    )?;
    let mut out = Vec::new();
    for member in collect_members(&volumes, have_password)? {
        check_cancelled()?;
        let entry = preview_member(&member);
        budget.check(&entry)?;
        out.push(entry);
    }
    Ok(PreviewListing::new(out))
}

#[cfg(any(test, feature = "isolated-zip-inspection"))]
fn trim_rar_name(value: &str) -> String {
    let normalized = value.replace('\\', "/");
    let mut s = normalized.as_str();
    while let Some(rest) = s.strip_prefix("./") {
        s = rest;
    }
    s.trim_end_matches('/').to_string()
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn extract_isolated(
    file: super::inspection::InspectionReader,
    password: Option<&[u8]>,
    limits: &Limits,
    spool: &mut super::inspection::transaction::Spool,
) -> Result<()> {
    let have_password = password.is_some();
    let (cancel, _guard) = scoped_read_cancellation();
    let mut state = LimitState::new(limits);
    let cap = state.ratio_allowance(file.len()).min(limits.max_total_size);
    let opts = inspection_options(password, limits, &cancel, cap);
    let volumes = open_inspection_archive(file, opts, have_password)?;
    let mut members = collect_members(&volumes, have_password)?.into_iter();
    let mut failure = None;
    let mut open = |meta: &ExtractedEntryMeta| -> RarsResult<Box<dyn Write>> {
        let entry = (|| -> Result<Box<dyn Write>> {
            let member = members
                .next()
                .ok_or_else(|| ArchiveError::invalid("unexpected RAR entry"))?;
            if meta.name != member.meta.name || meta.is_directory != member.meta.is_directory {
                return Err(ArchiveError::invalid("RAR member mismatch"));
            }
            let name = meta.name_lossy();
            let size = if meta.is_directory {
                0
            } else {
                member.meta.unpacked_size
            };
            state.begin_entry(&name, Some(size))?;
            state.check_ratio(&name, member.meta.packed_size, size)?;
            state.finish_entry(&name, Some(size), size)?;
            if !spool.selected(&name) {
                return Ok(Box::new(io::sink()));
            }
            if is_symlink(meta) || member.meta.is_redirection {
                return Err(ArchiveError::Unsupported("isolated RAR link".into()));
            }
            spool.record(&name, size, member_mtime_millis(&member), meta.is_directory)?;
            if meta.is_directory {
                Ok(Box::new(io::sink()))
            } else {
                Ok(Box::new(spool.file.try_clone()?))
            }
        })();
        entry.map_err(|e| {
            failure = Some(e);
            rars::Error::Cancelled
        })
    };
    let result = if volumes.len() == 1 {
        volumes[0].extract_to_with_options(opts, &mut open)
    } else {
        rars::extract_volumes_to_with_options(&volumes, opts, &mut open)
    };
    if let Some(e) = failure {
        return Err(e);
    }
    result.map_err(|e| map_err(e, have_password))?;
    if members.next().is_some() {
        return Err(ArchiveError::invalid("missing RAR entry"));
    }
    Ok(())
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn inspect_read_from_file(
    file: super::inspection::InspectionReader,
    entry_name: &str,
    password: Option<&[u8]>,
    max_bytes: u64,
    limits: &Limits,
) -> Result<Vec<u8>> {
    let compressed = file.len();
    let target = trim_rar_name(&sanitize_entry_name(entry_name)?);
    let have_password = password.is_some_and(|p| !p.is_empty());
    let (cancel, _guard) = scoped_read_cancellation();
    let mut state = LimitState::new(limits);
    let total_cap = state.ratio_allowance(compressed).min(limits.max_total_size);
    let volumes = open_inspection_archive(
        file,
        inspection_options(password, limits, &cancel, total_cap),
        have_password,
    )?;
    let mut found = None;
    for (index, member) in collect_members(&volumes, have_password)?
        .into_iter()
        .enumerate()
    {
        check_cancelled()?;
        let meta = &member.meta;
        let name = meta.name_lossy().replace('\\', "/");
        if volumes.iter().any(rars::Archive::is_solid) {
            // Solid history is decoded before selected data, even if discarded.
            state.begin_entry(&name, Some(meta.unpacked_size))?;
            state.check_ratio(&name, meta.packed_size, meta.unpacked_size)?;
            state.finish_entry(&name, Some(meta.unpacked_size), meta.unpacked_size)?;
        }
        if trim_rar_name(&name) == target {
            if found.is_some() {
                return Err(ArchiveError::invalid("ambiguous RAR entry"));
            }
            if meta.is_directory
                || meta.is_redirection
                || (meta.attr_source() == rars::AttrSource::Unix
                    && meta.file_attr & 0o170000 == 0o120000)
            {
                return Err(ArchiveError::invalid("entry is not a regular file"));
            }
            if meta.unpacked_size > max_bytes {
                return Err(ArchiveError::limit("isolated RAR member output"));
            }
            if meta.is_encrypted && !have_password {
                return Err(ArchiveError::password_required(
                    "archive entry requires a password",
                ));
            }
            state.check_ratio(&name, meta.packed_size, meta.unpacked_size)?;
            found = Some((index, meta.unpacked_size));
        }
    }
    if volumes.iter().any(rars::Archive::is_solid) && state.total_out() > total_cap {
        return Err(ArchiveError::limit("solid RAR decode budget"));
    }
    let (index, declared) = found.ok_or_else(|| ArchiveError::invalid("entry not found"))?;
    let options = inspection_options(password, limits, &cancel, total_cap);
    let data = if volumes.len() == 1 {
        volumes[0].read_member_at_with_options(index, options)
    } else {
        rars::read_volume_member_at_with_options(&volumes, index, options)
    }
    .map_err(|e| map_err(e, have_password))?
    .ok_or_else(|| ArchiveError::invalid("RAR entry has no readable payload"))?;
    if data.len() as u64 != declared {
        return Err(ArchiveError::invalid("isolated RAR member size mismatch"));
    }
    Ok(data)
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn inspect_test_from_file(
    file: super::inspection::InspectionReader,
    password: Option<&[u8]>,
    limits: &Limits,
) -> Result<TestReport> {
    let compressed = file.len();
    let have_password = password.is_some_and(|p| !p.is_empty());
    let (cancel, _guard) = scoped_read_cancellation();
    let mut state = LimitState::new(limits);
    let cap = state.ratio_allowance(compressed).min(limits.max_total_size);
    let volumes = open_inspection_archive(
        file,
        inspection_options(password, limits, &cancel, cap),
        have_password,
    )?;
    let mut entries = 0usize;
    let mut failures = Vec::new();
    for member in collect_members(&volumes, have_password)? {
        check_cancelled()?;
        entries += 1;
        let meta = &member.meta;
        let name = meta.name_lossy();
        if sanitize_entry_name(&name).is_err() && !crate::io_util::is_root_dir_entry(&name) {
            crate::backend::push_test_failure(
                &mut failures,
                name.clone(),
                "unsafe entry name".into(),
            );
        }
        if meta.is_encrypted && !have_password {
            return Err(ArchiveError::password_required(
                "archive requires a password",
            ));
        }
        let declared = if meta.is_directory {
            0
        } else {
            meta.unpacked_size
        };
        state.begin_entry(&name, Some(declared))?;
        state.check_ratio(&name, meta.packed_size, declared)?;
        state.finish_entry(&name, Some(declared), declared)?;
    }
    if state.total_out() > cap {
        return Err(ArchiveError::limit("isolated RAR decoded output"));
    }
    let options = inspection_options(password, limits, &cancel, cap);
    let result = if volumes.len() == 1 {
        volumes[0].test_with_options(options)
    } else {
        rars::test_volumes_with_options(&volumes, options)
    }
    .map_err(|e| map_err(e, have_password));
    let total_size = match result {
        Ok(()) => state.total_out(),
        Err(e) if e.is_fatal() || matches!(e, ArchiveError::Unsupported(_)) => return Err(e),
        Err(e) => {
            crate::backend::push_test_failure(&mut failures, String::new(), e.to_string());
            0
        }
    };
    Ok(TestReport {
        entries,
        total_size,
        failures,
        password_required: false,
    })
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
    let mut source_guard = ArchiveSourceGuard::from_path(archive);
    if let Ok(Some(vols)) = resolve_rar_part_volumes(archive) {
        for v in vols {
            source_guard.add(&v);
        }
    }
    let clean = password.filter(|p| !p.is_empty());
    let have_password = clean.is_some();
    let volumes = open_volumes(archive, clean, limits)?;
    let members = collect_members(&volumes, have_password)?;
    let archive_compressed = rar_archive_compressed_size(archive);
    let mut state = LimitState::new(limits);
    let mut entries = 0usize;
    let mut total_size = 0u64;
    let mut failures: Vec<TestFailure> = Vec::new();
    let mut member_sizes: HashMap<Vec<u8>, VecDeque<u64>> = HashMap::new();
    for member in &members {
        check_cancelled()?;
        entries += 1;
        let name = member.meta.name_lossy();
        if !crate::io_util::is_root_dir_entry(&name) && sanitize_entry_name(&name).is_err() {
            state.begin_entry(&name, Some(0))?;
            crate::backend::push_test_failure(&mut failures, name, "unsafe entry name".to_string());
            continue;
        }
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
            failures,
            password_required: false,
        }),
        Err(e) => {
            let mapped = map_err(e, have_password);
            match mapped {
                ArchiveError::PasswordRequired(_) | ArchiveError::WrongPassword(_) => Err(mapped),
                other if other.is_fatal() => Err(other),
                other => {
                    crate::backend::push_test_failure(
                        &mut failures,
                        archive
                            .file_name()
                            .map(|n| n.to_string_lossy().into_owned())
                            .unwrap_or_else(|| "archive".to_string()),
                        other.to_string(),
                    );
                    Ok(TestReport {
                        entries,
                        total_size: 0,
                        failures,
                        password_required: false,
                    })
                }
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

    #[test]
    fn trim_rar_name_preserves_leading_slash_and_normalizes_dot_slash() {
        assert_eq!(trim_rar_name("note.txt"), "note.txt");
        assert_eq!(trim_rar_name("./note.txt"), "note.txt");
        assert_eq!(trim_rar_name(".\\./dir\\note.txt/"), "dir/note.txt");
        assert_ne!(trim_rar_name("/note.txt"), "note.txt");
        assert_ne!(trim_rar_name("\\note.txt"), "note.txt");
    }
}
