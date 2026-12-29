//! Clean-room low-space (zero-duplication) archive extraction engine.
//!
//! Strategies:
//! - **Tail truncation (`TAIL_TRUNCATE`)**: extracts entries from highest physical
//!   offset backwards in synced batches, verifies every written file via `O_NOFOLLOW`
//!   read-back CRC-32, commits a dual-slot crash-safe journal in private storage,
//!   and shrinks the archive via `File::set_len` (`ftruncate`) after every batch.
//!   For ZIP/ZIP64, the original Central Directory / EOCD tail is saved first so
//!   `restore_zip_from_tail` can rebuild a valid archive from an interrupted prefix.
//! - **Compressed TAR** is source-preserving only: decoder read-ahead is not a
//!   commit record and cannot authorize freeing source blocks. An explicit
//!   non-reclaiming request can still stream to verified output files.
//!
//! Passwords are borrowed; JNI owns and wipes its copy via its existing RAII guard.

use std::collections::HashSet;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use zip::ZipArchive;
use zip::result::ZipError;

use crate::format::{self, Format};

/// 256 KiB sequential I/O buffer tuned for modern Android UFS storage.
pub const IO_BUFFER_SIZE: usize = 256 * 1024;
/// Maximum entries extracted per batched `fsync` + read-back + `ftruncate` cycle.
pub const MAX_BATCH_FILES: usize = 64;
/// Maximum uncompressed bytes batched before committing and truncating the archive.
pub const MAX_BATCH_BYTES: u64 = 256 * 1024 * 1024;
/// Physical input bytes consumed between `fallocate(FALLOC_FL_PUNCH_HOLE)` calls.
pub const PUNCH_INTERVAL_BYTES: u64 = 16 * 1024 * 1024;
/// Default parallel writer threads on Android/multi-core storage.
pub const DEFAULT_WRITER_THREADS: usize = 4;

const TAR_BLOCK: u64 = 512;
const MIN_RESERVE_BYTES: u64 = 16 * 1024 * 1024;
const MAX_RESERVE_BYTES: u64 = 64 * 1024 * 1024;
const MIN_DISK_RESERVE_BYTES: u64 = 1024 * 1024;
const METADATA_OVERHEAD_PER_FILE: u64 = 1024;
const JOURNAL_VERSION: u32 = 3;
const MAX_ZIP_TAIL_BYTES: u64 = 128 * 1024 * 1024;

/// Supported archive formats recognized by the low-space engine.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum LowSpaceFormat {
    Zip,
    Tar,
    TarGz,
    TarBz2,
    TarXz,
    TarZst,
    TarLz4,
    SevenZ,
    Rar,
    Unknown,
}

impl From<Format> for LowSpaceFormat {
    fn from(f: Format) -> Self {
        match f {
            Format::Zip => Self::Zip,
            Format::Tar => Self::Tar,
            Format::TarGz => Self::TarGz,
            Format::TarBz2 => Self::TarBz2,
            Format::TarXz => Self::TarXz,
            Format::TarZst => Self::TarZst,
            Format::TarLz4 => Self::TarLz4,
            Format::SevenZ => Self::SevenZ,
            Format::Rar => Self::Rar,
            _ => Self::Unknown,
        }
    }
}

/// Low-space reclamation strategy selected for a given archive.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum LowSpaceStrategy {
    TailTruncate,
    FrontPunchHole,
    Unsupported,
}

/// Unified, UX-ready error taxonomy shared with the Kotlin frontend.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, thiserror::Error)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum LowSpaceFailure {
    #[error("unsupported archive format")]
    NotZip,
    #[error("malformed archive format")]
    BadFormat,
    #[error("multi-volume archive is not supported")]
    MultiVolume,
    #[error("archive is encrypted")]
    Encrypted,
    #[error("password required")]
    PasswordRequired,
    #[error("wrong password or failed authentication")]
    WrongPassword,
    #[error("unsupported encryption scheme")]
    UnsupportedEncryption,
    #[error("unsupported compression method")]
    UnsupportedMethod,
    #[error("archive layout is non-contiguous")]
    NonContiguous,
    #[error("symbolic or hard link is not supported")]
    Symlink,
    #[error("unsafe entry path")]
    UnsafePath,
    #[error("duplicate or case-colliding entry path")]
    DuplicatePath,
    #[error("archive is empty")]
    Empty,
    #[error("destination file conflict")]
    OverwriteConflict,
    #[error("insufficient free space")]
    InsufficientSpace,
    #[error("archive changed during extraction")]
    SourceChanged,
    #[error("extracted data verification failed")]
    VerifyFailed,
    #[error("archive exceeds safety limits")]
    RatioLimitExceeded,
    #[error("filesystem does not support hole punching")]
    PunchHoleUnsupported,
    #[error("solid archive cannot be tail-truncated in place")]
    SolidArchiveUnsupported,
    #[error("recovery journal corrupt")]
    JournalCorrupt,
    #[error("operation cancelled")]
    Cancelled,
    #[error("storage i/o error")]
    IoError,
}

/// Safety caps enforced independently of untrusted header declarations.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LowSpaceLimits {
    pub max_entries: u64,
    pub max_entry_bytes: u64,
    pub max_total_bytes: u64,
    pub max_compression_ratio: f64,
    pub ratio_check_min_bytes: u64,
    /// Compatibility setting; reclaim now uses one reader and one write buffer.
    #[serde(default = "default_writer_threads")]
    pub writer_threads: usize,
    /// When true, compressed TAR extraction fails before reading if hole-punching is unsupported.
    #[serde(default = "default_require_punch_hole")]
    pub require_punch_hole: bool,
}

fn default_writer_threads() -> usize {
    DEFAULT_WRITER_THREADS
}

fn default_require_punch_hole() -> bool {
    true
}

impl Default for LowSpaceLimits {
    fn default() -> Self {
        Self {
            max_entries: 250_000,
            max_entry_bytes: 64 * 1024 * 1024 * 1024,
            max_total_bytes: 256 * 1024 * 1024 * 1024,
            max_compression_ratio: 200.0,
            ratio_check_min_bytes: 1024 * 1024,
            writer_threads: DEFAULT_WRITER_THREADS,
            require_punch_hole: true,
        }
    }
}

/// Preflight plan describing eligibility, strategy, and cluster-rounded peak free space.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LowSpacePlan {
    pub format: LowSpaceFormat,
    pub strategy: LowSpaceStrategy,
    pub eligible: bool,
    pub failure: Option<LowSpaceFailure>,
    pub failure_detail: Option<String>,
    pub entry_count: u64,
    pub file_count: u64,
    pub dir_count: u64,
    pub archive_size_bytes: u64,
    pub total_uncompressed_bytes: u64,
    pub largest_file_bytes: u64,
    pub normal_required_bytes: u64,
    pub low_space_required_bytes: u64,
    pub fs_block_size: u64,
    pub requires_password: bool,
}

/// Summary returned after a successful low-space extraction run.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LowSpaceSummary {
    pub files_extracted: u64,
    pub bytes_extracted: u64,
    pub bytes_reclaimed: u64,
    pub verified_files: u64,
    pub batches_committed: u64,
    pub deleted_empty_archive: bool,
    pub tail_backup_path: Option<String>,
}

/// Result returned when restoring an interrupted ZIP archive from its saved tail.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RestoreSummary {
    pub entries_restored: u64,
    pub restored_size_bytes: u64,
    pub output_path: String,
}

/// Dual-slot crash-safe journal persisted in app-private storage.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LowSpaceJournalState {
    pub version: u32,
    pub seq: u64,
    pub format: LowSpaceFormat,
    pub archive_path: String,
    pub dest_dir: String,
    pub source_dev: u64,
    pub source_ino: u64,
    pub original_size_bytes: u64,
    pub current_size_bytes: u64,
    pub remaining_entries: u64,
    pub files_extracted: u64,
    pub bytes_extracted: u64,
    pub bytes_reclaimed: u64,
    pub tail_sha256: Option<String>,
    pub tail_file: Option<String>,
    pub payload_sha256: String,
}

/// Logical member inside an uncompressed POSIX/GNU TAR stream.
#[derive(Debug, Clone)]
pub struct TarMember {
    pub relative_path: String,
    pub is_dir: bool,
    /// Offset of earliest attached prefix header (GNU 'L'/'K' or POSIX 'x').
    pub member_start_offset: u64,
    pub data_offset: u64,
    pub size: u64,
    pub member_end_offset: u64,
}

/// Physical layout unit for an entry inside a ZIP/ZIP64 archive.
#[derive(Debug, Clone)]
struct ZipUnit {
    index: usize,
    relative_path: String,
    is_dir: bool,
    encrypted: bool,
    header_start: u64,
    uncompressed_size: u64,
    declared_crc32: u32,
    compressed_size: u64,
}

// ---------------------------------------------------------------------------
// Built-in IEEE CRC-32 (0xEDB88320) & FIPS 180-4 SHA-256 (zero extra crates)
// ---------------------------------------------------------------------------

const fn make_crc32_table() -> [u32; 256] {
    let mut table = [0u32; 256];
    let mut i = 0usize;
    while i < 256 {
        let mut crc = i as u32;
        let mut j = 0;
        while j < 8 {
            if crc & 1 != 0 {
                crc = (crc >> 1) ^ 0xEDB8_8320;
            } else {
                crc >>= 1;
            }
            j += 1;
        }
        table[i] = crc;
        i += 1;
    }
    table
}

const CRC32_TABLE: [u32; 256] = make_crc32_table();

/// Incrementally updates an IEEE CRC-32 accumulator.
pub fn crc32_update(crc: u32, bytes: &[u8]) -> u32 {
    let mut c = !crc;
    for &b in bytes {
        let idx = ((c ^ b as u32) & 0xFF) as usize;
        c = (c >> 8) ^ CRC32_TABLE[idx];
    }
    !c
}

/// Computes the IEEE CRC-32 checksum of a slice.
pub fn crc32_digest(bytes: &[u8]) -> u32 {
    crc32_update(0, bytes)
}

const SHA256_K: [u32; 64] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

fn map_write_io_err(e: io::Error) -> LowSpaceFailure {
    if e.kind() == io::ErrorKind::StorageFull {
        LowSpaceFailure::InsufficientSpace
    } else {
        LowSpaceFailure::IoError
    }
}

fn register_path_collision(
    files: &mut HashSet<String>,
    dirs: &mut HashSet<String>,
    norm: &str,
    is_dir: bool,
) -> Result<(), LowSpaceFailure> {
    if norm.is_empty() {
        return Ok(());
    }
    let key = collision_key(norm);
    // Walk parent directory prefixes so file "foo" vs child "foo/bar" collides.
    let mut prefix = String::new();
    let parts: Vec<&str> = norm.split('/').filter(|p| !p.is_empty()).collect();
    for part in parts.iter().take(parts.len().saturating_sub(1)) {
        if !prefix.is_empty() {
            prefix.push('/');
        }
        prefix.push_str(part);
        let pkey = collision_key(&prefix);
        if files.contains(&pkey) {
            return Err(LowSpaceFailure::DuplicatePath);
        }
        dirs.insert(pkey);
    }
    if is_dir {
        if files.contains(&key) {
            return Err(LowSpaceFailure::DuplicatePath);
        }
        dirs.insert(key);
    } else if dirs.contains(&key) || !files.insert(key) {
        return Err(LowSpaceFailure::DuplicatePath);
    }
    Ok(())
}

/// Computes a lowercase hexadecimal SHA-256 digest without external crate overhead
/// or heap-allocating a copy of the input slice.
pub fn sha256_hex(data: &[u8]) -> String {
    let mut h: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab,
        0x5be0cd19,
    ];
    let mut w = [0u32; 64];
    let compress = |state: &mut [u32; 8], w: &mut [u32; 64], chunk: &[u8; 64]| {
        for (i, word) in w.iter_mut().take(16).enumerate() {
            let b = &chunk[i * 4..i * 4 + 4];
            *word = u32::from_be_bytes([b[0], b[1], b[2], b[3]]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16]
                .wrapping_add(s0)
                .wrapping_add(w[i - 7])
                .wrapping_add(s1);
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh] = *state;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let t1 = hh
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(SHA256_K[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let t2 = s0.wrapping_add(maj);
            hh = g;
            g = f;
            f = e;
            e = d.wrapping_add(t1);
            d = c;
            c = b;
            b = a;
            a = t1.wrapping_add(t2);
        }
        state[0] = state[0].wrapping_add(a);
        state[1] = state[1].wrapping_add(b);
        state[2] = state[2].wrapping_add(c);
        state[3] = state[3].wrapping_add(d);
        state[4] = state[4].wrapping_add(e);
        state[5] = state[5].wrapping_add(f);
        state[6] = state[6].wrapping_add(g);
        state[7] = state[7].wrapping_add(hh);
    };

    let (blocks, remainder) = data.as_chunks::<64>();
    for chunk in blocks {
        compress(&mut h, &mut w, chunk);
    }
    let bit_len = (data.len() as u64).wrapping_mul(8);
    let mut tail = [0u8; 128];
    let rem_len = remainder.len();
    tail[..rem_len].copy_from_slice(remainder);
    tail[rem_len] = 0x80;
    let total_tail = if rem_len + 1 + 8 <= 64 { 64 } else { 128 };
    tail[total_tail - 8..total_tail].copy_from_slice(&bit_len.to_be_bytes());
    let (tail_blocks, _) = tail[..total_tail].as_chunks::<64>();
    for chunk in tail_blocks {
        compress(&mut h, &mut w, chunk);
    }

    let mut out = String::with_capacity(64);
    for word in h {
        use std::fmt::Write as _;
        let _ = write!(out, "{word:08x}");
    }
    out
}

// ---------------------------------------------------------------------------
// Path safety, filesystem metadata, and exact cluster-rounded space planning
// ---------------------------------------------------------------------------

/// Validates and normalizes an archive entry path under a fail-closed policy.
/// Rejects traversal (`..`), absolute paths, Windows drive prefixes, NUL/control
/// chars, FAT32/exFAT forbidden characters, trailing dots/spaces, and Windows
/// reserved device names.
pub fn sanitize_relative_path(raw: &str, is_dir: bool) -> Option<String> {
    if raw.is_empty() {
        return None;
    }
    let unified = raw.replace('\\', "/");
    if unified.starts_with('/') {
        return None;
    }
    let bytes = unified.as_bytes();
    if bytes.len() >= 2 && bytes[1] == b':' && bytes[0].is_ascii_alphabetic() {
        return None;
    }
    let trimmed = unified.trim_end_matches('/');
    if trimmed.is_empty() {
        return if is_dir { Some(String::new()) } else { None };
    }
    let mut clean = Vec::new();
    for seg in trimmed.split('/') {
        if seg.is_empty() || seg == "." || seg == ".." {
            return None;
        }
        if seg.len() > 255 {
            return None;
        }
        if seg.ends_with(' ') || seg.ends_with('.') {
            return None;
        }
        for ch in seg.chars() {
            if ch.is_control()
                || ch == '\0'
                || matches!(ch, '<' | '>' | ':' | '"' | '|' | '?' | '*')
            {
                return None;
            }
        }
        let stem = seg
            .split('.')
            .next()
            .unwrap_or("")
            .trim()
            .to_ascii_uppercase();
        if is_windows_reserved(&stem) {
            return None;
        }
        clean.push(seg);
    }
    Some(clean.join("/"))
}

/// Case-folded key for detecting duplicate collisions on case-insensitive storage.
pub fn collision_key(path: &str) -> String {
    path.to_lowercase()
}

fn is_windows_reserved(upper_stem: &str) -> bool {
    matches!(
        upper_stem,
        "CON"
            | "PRN"
            | "AUX"
            | "NUL"
            | "COM1"
            | "COM2"
            | "COM3"
            | "COM4"
            | "COM5"
            | "COM6"
            | "COM7"
            | "COM8"
            | "COM9"
            | "LPT1"
            | "LPT2"
            | "LPT3"
            | "LPT4"
            | "LPT5"
            | "LPT6"
            | "LPT7"
            | "LPT8"
            | "LPT9"
    )
}

fn check_ratio(
    packed: u64,
    uncompressed: u64,
    limits: &LowSpaceLimits,
) -> Result<(), LowSpaceFailure> {
    if uncompressed < limits.ratio_check_min_bytes {
        return Ok(());
    }
    if packed == 0 {
        return Err(LowSpaceFailure::RatioLimitExceeded);
    }
    let ratio = uncompressed as f64 / packed as f64;
    if ratio > limits.max_compression_ratio {
        return Err(LowSpaceFailure::RatioLimitExceeded);
    }
    Ok(())
}

fn align_up(value: u64, align: u64) -> u64 {
    if align <= 1 {
        return value;
    }
    let rem = value % align;
    if rem == 0 {
        value
    } else {
        value.saturating_add(align - rem)
    }
}

fn align_down(value: u64, align: u64) -> u64 {
    if align <= 1 {
        return value;
    }
    value - (value % align)
}

fn file_identity(file: &File) -> (u64, u64) {
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        file.metadata()
            .map(|m| (m.dev(), m.ino()))
            .unwrap_or((0, 0))
    }
    #[cfg(not(unix))]
    {
        let _ = file;
        (0, 0)
    }
}

fn fs_block_size(path: &Path) -> u64 {
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        let probe = if path.exists() {
            path
        } else {
            path.parent().unwrap_or(path)
        };
        fs::metadata(probe)
            .map(|m| m.blksize().clamp(4096, 1024 * 1024))
            .unwrap_or(4096)
    }
    #[cfg(not(unix))]
    {
        let _ = path;
        4096
    }
}

fn compute_reserve(tail_size: u64, archive_size: u64) -> u64 {
    let dynamic = (archive_size / 16).clamp(MIN_DISK_RESERVE_BYTES, MAX_RESERVE_BYTES);
    MIN_RESERVE_BYTES.max(tail_size.saturating_mul(2).saturating_add(dynamic))
}

/// Simulates peak additional free space required when extracting units from
/// highest physical offset backwards, rounding each output file up to `fs_blk`
/// plus per-file metadata, journal, and tail backup overhead.
pub fn simulate_peak_space_bytes(
    units: &[(u64, u64)], // (uncompressed_bytes, reclaimed_bytes) in extraction order
    tail_size: u64,
    archive_size: u64,
    fs_blk: u64,
) -> u64 {
    let eff_blk = fs_blk.max(4096);
    let mut net_used = tail_size.saturating_mul(2).saturating_add(64 * 1024);
    let mut peak = net_used;
    let mut i = 0;
    while i < units.len() {
        let count = batch_count(units[i..].iter().map(|u| u.0), eff_blk);
        let mut reclaim = 0u64;
        for &(out_bytes, reclaimed_bytes) in &units[i..i + count] {
            net_used = net_used.saturating_add(allocation_cost(out_bytes, eff_blk));
            // Do not credit a partial source block or a future, uncommitted cut.
            reclaim = reclaim.saturating_add(align_down(reclaimed_bytes, eff_blk));
        }
        peak = peak.max(net_used);
        net_used = net_used.saturating_sub(reclaim);
        i += count;
    }
    peak.saturating_add(compute_reserve(tail_size, archive_size))
}

fn allocation_cost(size: u64, blk: u64) -> u64 {
    align_up(size, blk.max(4096)).saturating_add(METADATA_OVERHEAD_PER_FILE)
}

/// Coalesce small writes, but do not make a large member wait for another
/// large member to be fully allocated before returning space to Android.
/// The same boundaries drive preflight and execution.
fn batch_count(sizes: impl Iterator<Item = u64>, blk: u64) -> usize {
    const COALESCE_ALLOWANCE: u64 = 1024 * 1024;
    let (mut cost, mut largest, mut count) = (0u64, 0u64, 0usize);
    for size in sizes.take(MAX_BATCH_FILES) {
        let next = allocation_cost(size, blk);
        largest = largest.max(next);
        let sum = cost.saturating_add(next);
        if count > 0 && (sum > MAX_BATCH_BYTES || sum.saturating_sub(largest) > COALESCE_ALLOWANCE)
        {
            break;
        }
        count += 1;
        cost = sum;
    }
    count
}

/// Move one already synced staged file without replacing an existing destination.
/// JNI ABI: 0 moved, 1 conflict, 2 unavailable, 3 other I/O/validation error.
pub(crate) fn rename_no_replace(source: &Path, target: &Path) -> i32 {
    if !source.is_absolute()
        || !target.is_absolute()
        || source.parent() != target.parent()
        || source == target
        || source.file_name().is_none()
        || target.file_name().is_none()
    {
        return 3;
    }
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::ffi::CString;
        use std::os::unix::ffi::OsStrExt;
        let (Ok(src), Ok(dst)) = (
            CString::new(source.as_os_str().as_bytes()),
            CString::new(target.as_os_str().as_bytes()),
        ) else {
            return 3;
        };
        // SAFETY: both CString buffers are valid for the duration of syscall;
        // renameat2 never overwrites an existing destination with this flag.
        let result = unsafe {
            libc::syscall(
                libc::SYS_renameat2,
                libc::AT_FDCWD,
                src.as_ptr(),
                libc::AT_FDCWD,
                dst.as_ptr(),
                libc::RENAME_NOREPLACE,
            )
        };
        if result == 0 {
            return 0;
        }
        match io::Error::last_os_error().raw_os_error() {
            Some(libc::EEXIST) => 1,
            Some(libc::ENOSYS | libc::EINVAL | libc::EOPNOTSUPP) => 2,
            _ => 3,
        }
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        2
    }
}

/// Best-effort timestamp on a newly created regular output. Apply it to the
/// reopened and identity-checked descriptor, never to an unchecked pathname.
#[cfg(unix)]
pub(crate) fn set_new_file_mtime(
    path: &Path,
    device: u64,
    inode: u64,
    size: u64,
    modified_millis: i64,
) -> bool {
    use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
    use std::time::{Duration, UNIX_EPOCH};

    if !path.is_absolute() {
        return false;
    }
    let duration = Duration::from_millis(modified_millis.unsigned_abs());
    let target = if modified_millis < 0 {
        UNIX_EPOCH.checked_sub(duration)
    } else {
        UNIX_EPOCH.checked_add(duration)
    };
    let Some(target) = target else {
        return false;
    };
    let matches = |metadata: &fs::Metadata| {
        metadata.is_file()
            && metadata.dev() == device
            && metadata.ino() == inode
            && metadata.nlink() == 1
            && metadata.len() == size
    };
    if !fs::symlink_metadata(path).is_ok_and(|metadata| matches(&metadata)) {
        return false;
    }
    let Ok(file) = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK | libc::O_CLOEXEC)
        .open(path)
    else {
        return false;
    };
    let Ok(metadata) = file.metadata() else {
        return false;
    };
    matches(&metadata) && file.set_modified(target).is_ok()
}

#[cfg(not(unix))]
pub(crate) fn set_new_file_mtime(_: &Path, _: u64, _: u64, _: u64, _: i64) -> bool {
    false
}

fn open_nofollow_read(path: &Path) -> Result<File, LowSpaceFailure> {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::os::unix::fs::OpenOptionsExt;
        OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(path)
            .map_err(|_| LowSpaceFailure::VerifyFailed)
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        File::open(path).map_err(|_| LowSpaceFailure::VerifyFailed)
    }
}

/// Re-reads an extracted file from disk using `O_NOFOLLOW` and verifies both
/// exact length and IEEE CRC-32 checksum before allowing destructive archive cut.
pub fn verify_file_crc32_nofollow(
    path: &Path,
    expected_len: u64,
    expected_crc32: u32,
) -> Result<(), LowSpaceFailure> {
    let mut f = open_nofollow_read(path)?;
    let meta = f.metadata().map_err(|_| LowSpaceFailure::VerifyFailed)?;
    if !meta.is_file() || meta.len() != expected_len {
        return Err(LowSpaceFailure::VerifyFailed);
    }
    let mut buf = vec![0u8; IO_BUFFER_SIZE];
    let mut crc = 0u32;
    let mut read_total = 0u64;
    loop {
        let n = f
            .read(&mut buf)
            .map_err(|_| LowSpaceFailure::VerifyFailed)?;
        if n == 0 {
            break;
        }
        crc = crc32_update(crc, &buf[..n]);
        read_total = read_total.saturating_add(n as u64);
    }
    if read_total != expected_len || crc != expected_crc32 {
        return Err(LowSpaceFailure::VerifyFailed);
    }
    Ok(())
}

fn sync_dirty_dirs(dirs: &HashSet<PathBuf>) -> Result<(), LowSpaceFailure> {
    for dir in dirs {
        sync_directory(dir)?;
    }
    Ok(())
}

fn lock_source(path: &Path) -> Result<File, LowSpaceFailure> {
    let mut opts = OpenOptions::new();
    opts.read(true).write(true);
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let source = opts.open(path).map_err(|_| LowSpaceFailure::IoError)?;
    source
        .try_lock()
        .map_err(|_| LowSpaceFailure::SourceChanged)?;
    if !source
        .metadata()
        .map_err(|_| LowSpaceFailure::IoError)?
        .is_file()
    {
        return Err(LowSpaceFailure::BadFormat);
    }
    Ok(source)
}

fn still_source(file: &File, path: &Path, len: u64) -> Result<(), LowSpaceFailure> {
    let by_path = fs::symlink_metadata(path).map_err(|_| LowSpaceFailure::SourceChanged)?;
    let by_fd = file
        .metadata()
        .map_err(|_| LowSpaceFailure::SourceChanged)?;
    if !by_path.file_type().is_file() || by_path.len() != len || by_fd.len() != len {
        return Err(LowSpaceFailure::SourceChanged);
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if by_fd.dev() != by_path.dev() || by_fd.ino() != by_path.ino() || by_fd.nlink() != 1 {
            return Err(LowSpaceFailure::SourceChanged);
        }
    }
    Ok(())
}

fn sync_directory(path: &Path) -> Result<(), LowSpaceFailure> {
    File::open(path)
        .and_then(|f| f.sync_all())
        .map_err(|_| LowSpaceFailure::IoError)
}

// A child directory fsync does not persist the link from its parent.
// Sync each distinct ancestor no farther than the user-selected root.
fn sync_output_tree(dirs: &HashSet<PathBuf>, root: &Path) -> Result<(), LowSpaceFailure> {
    let root = fs::canonicalize(root).map_err(|_| LowSpaceFailure::IoError)?;
    let mut all = HashSet::new();
    for dir in dirs {
        if !dir.starts_with(&root) {
            return Err(LowSpaceFailure::UnsafePath);
        }
        for parent in dir.ancestors().take_while(|p| p.starts_with(&root)) {
            all.insert(parent.to_path_buf());
        }
    }
    sync_dirty_dirs(&all)
}

fn safe_join(dest_dir: &Path, relative_path: &str) -> Result<PathBuf, LowSpaceFailure> {
    let root = fs::canonicalize(dest_dir).map_err(|_| LowSpaceFailure::IoError)?;
    let candidate = root.join(relative_path);
    if !candidate.starts_with(&root) {
        return Err(LowSpaceFailure::UnsafePath);
    }
    crate::io_util::reject_symlink_ancestors(&root, &candidate)
        .map_err(|_| LowSpaceFailure::UnsafePath)?;
    Ok(candidate)
}

// ---------------------------------------------------------------------------
// Dual-slot crash-safe journal & saved tail backup
// ---------------------------------------------------------------------------

fn preflight_outputs<'a>(
    root: &Path,
    entries: impl Iterator<Item = (&'a str, bool)>,
) -> Result<(), LowSpaceFailure> {
    let root = fs::canonicalize(root).map_err(|_| LowSpaceFailure::IoError)?;
    let mut files = HashSet::new();
    let mut dirs = HashSet::new();
    for (rel, directory) in entries {
        if rel.is_empty() && directory {
            continue;
        }
        let target = root.join(rel);
        crate::io_util::reject_symlink_ancestors(&root, &target)
            .map_err(|_| LowSpaceFailure::UnsafePath)?;
        let key = collision_key(rel);
        if directory {
            if files.contains(&key) {
                return Err(LowSpaceFailure::DuplicatePath);
            }
            dirs.insert(key.clone());
        } else if dirs.contains(&key) || !files.insert(key.clone()) {
            return Err(LowSpaceFailure::DuplicatePath);
        }
        for parent in Path::new(&key).ancestors().skip(1) {
            let parent = parent.to_str().ok_or(LowSpaceFailure::UnsafePath)?;
            if parent.is_empty() {
                break;
            }
            if files.contains(parent) {
                return Err(LowSpaceFailure::DuplicatePath);
            }
            dirs.insert(parent.to_owned());
        }
        match fs::symlink_metadata(&target) {
            Ok(md) if directory && md.is_dir() => {}
            Ok(_) => return Err(LowSpaceFailure::OverwriteConflict),
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(_) => return Err(LowSpaceFailure::IoError),
        }
    }
    Ok(())
}

fn journal_prefix(journal_dir: &Path, archive_path: &Path) -> PathBuf {
    let key = sha256_hex(archive_path.to_string_lossy().as_bytes());
    journal_dir.join(format!("lowspace-{}", &key[..16]))
}

fn journal_payload_digest(state: &LowSpaceJournalState) -> String {
    let material = format!(
        "{}|{}|{:?}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}",
        state.version,
        state.seq,
        state.format,
        state.archive_path,
        state.dest_dir,
        state.source_dev,
        state.source_ino,
        state.original_size_bytes,
        state.current_size_bytes,
        state.remaining_entries,
        state.files_extracted,
        state.bytes_extracted,
        state.bytes_reclaimed,
        state.tail_sha256.as_deref().unwrap_or("")
    );
    sha256_hex(material.as_bytes())
}

/// Persists a journal state atomically into alternating `.state-a` / `.state-b` slots.
pub fn write_journal_state(
    journal_dir: &Path,
    archive_path: &Path,
    mut state: LowSpaceJournalState,
) -> Result<(), LowSpaceFailure> {
    fs::create_dir_all(journal_dir).map_err(|_| LowSpaceFailure::IoError)?;
    state.version = JOURNAL_VERSION;
    state.payload_sha256 = journal_payload_digest(&state);
    let prefix = journal_prefix(journal_dir, archive_path);
    let slot = if state.seq.is_multiple_of(2) {
        "state-a"
    } else {
        "state-b"
    };
    let target = PathBuf::from(format!("{}.{slot}", prefix.display()));
    let tmp = PathBuf::from(format!("{}.{slot}.tmp", prefix.display()));
    let json = serde_json::to_vec(&state).map_err(|_| LowSpaceFailure::IoError)?;
    {
        let mut f = File::create(&tmp).map_err(|_| LowSpaceFailure::IoError)?;
        f.write_all(&json).map_err(|_| LowSpaceFailure::IoError)?;
        f.sync_all().map_err(|_| LowSpaceFailure::IoError)?;
    }
    fs::rename(&tmp, &target).map_err(|_| LowSpaceFailure::IoError)?;
    sync_directory(journal_dir)?;
    Ok(())
}

/// Loads the newest valid dual-slot journal state matching `archive_path`.
pub fn load_journal_state(
    journal_dir: &Path,
    archive_path: &Path,
) -> Result<Option<LowSpaceJournalState>, LowSpaceFailure> {
    let prefix = journal_prefix(journal_dir, archive_path);
    let mut best: Option<LowSpaceJournalState> = None;
    let mut saw_any = false;
    for slot in ["state-a", "state-b"] {
        let p = PathBuf::from(format!("{}.{slot}", prefix.display()));
        if !p.exists() {
            continue;
        }
        saw_any = true;
        let Ok(raw) = fs::read(&p) else {
            continue;
        };
        let Ok(parsed) = serde_json::from_slice::<LowSpaceJournalState>(&raw) else {
            continue;
        };
        if parsed.version != JOURNAL_VERSION {
            continue;
        }
        if parsed.payload_sha256 != journal_payload_digest(&parsed) {
            continue;
        }
        if best.as_ref().is_none_or(|cur| parsed.seq > cur.seq) {
            best = Some(parsed);
        }
    }
    if saw_any && best.is_none() {
        return Err(LowSpaceFailure::JournalCorrupt);
    }
    Ok(best)
}

/// Removes dual-slot journal files and optional tail backup after clean completion.
pub fn clear_journal(journal_dir: &Path, archive_path: &Path) {
    let prefix = journal_prefix(journal_dir, archive_path);
    for suffix in ["state-a", "state-b", "state-a.tmp", "state-b.tmp", "tail"] {
        let p = PathBuf::from(format!("{}.{suffix}", prefix.display()));
        let _ = fs::remove_file(p);
    }
}

fn save_tail_bytes(
    journal_dir: &Path,
    archive_path: &Path,
    tail: &[u8],
) -> Result<(PathBuf, String), LowSpaceFailure> {
    fs::create_dir_all(journal_dir).map_err(|_| LowSpaceFailure::IoError)?;
    let prefix = journal_prefix(journal_dir, archive_path);
    let tail_path = PathBuf::from(format!("{}.tail", prefix.display()));
    let tmp = PathBuf::from(format!("{}.tail.tmp", prefix.display()));
    let digest = sha256_hex(tail);
    {
        let mut f = File::create(&tmp).map_err(|_| LowSpaceFailure::IoError)?;
        f.write_all(tail).map_err(|_| LowSpaceFailure::IoError)?;
        f.sync_all().map_err(|_| LowSpaceFailure::IoError)?;
    }
    fs::rename(&tmp, &tail_path).map_err(|_| LowSpaceFailure::IoError)?;
    sync_directory(journal_dir)?;
    Ok((tail_path, digest))
}

// ---------------------------------------------------------------------------
// Hole punching (`fallocate(FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE)`)
// ---------------------------------------------------------------------------

/// Reclaims whole filesystem blocks inside `[start, end)` from a seekable archive
/// file using `fallocate(FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE)` on Linux/Android.
/// Returns the number of logical bytes punched (0 if range is smaller than one block).
pub fn punch_hole_aligned(
    file: &File,
    start: u64,
    end: u64,
    blksize: u64,
) -> Result<u64, LowSpaceFailure> {
    let eff_blk = blksize.max(4096);
    let punch_start = align_up(start, eff_blk);
    let punch_end = align_down(end, eff_blk);
    if punch_end <= punch_start {
        return Ok(0);
    }
    let len = punch_end - punch_start;

    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::os::unix::io::AsRawFd;
        let mode = libc::FALLOC_FL_PUNCH_HOLE | libc::FALLOC_FL_KEEP_SIZE;
        #[cfg(target_os = "android")]
        let rc = {
            let offset =
                libc::off64_t::try_from(punch_start).map_err(|_| LowSpaceFailure::BadFormat)?;
            let length = libc::off64_t::try_from(len).map_err(|_| LowSpaceFailure::BadFormat)?;
            // SAFETY: file owns a valid FD; offsets are nonnegative and checked.
            unsafe { libc::fallocate64(file.as_raw_fd(), mode, offset, length) }
        };
        #[cfg(target_os = "linux")]
        let rc = {
            let offset =
                libc::off_t::try_from(punch_start).map_err(|_| LowSpaceFailure::BadFormat)?;
            let length = libc::off_t::try_from(len).map_err(|_| LowSpaceFailure::BadFormat)?;
            // SAFETY: file owns a valid FD; offsets match the target's off_t ABI.
            unsafe { libc::fallocate(file.as_raw_fd(), mode, offset, length) }
        };
        if rc != 0 {
            let err = io::Error::last_os_error();
            return match err.raw_os_error() {
                Some(libc::EOPNOTSUPP | libc::ENOSYS | libc::EINVAL | libc::EPERM) => {
                    Err(LowSpaceFailure::PunchHoleUnsupported)
                }
                _ => Err(LowSpaceFailure::IoError),
            };
        }
        Ok(len)
    }

    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = (file, len);
        Err(LowSpaceFailure::PunchHoleUnsupported)
    }
}

/// Prove that this filesystem really drops allocated blocks, rather than
/// accepting a no-op punch on an already sparse file. The probe owns an
/// unlinked temporary inode and checks both unaffected guard regions.
pub fn supports_punch_hole(dir: &Path) -> bool {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        let Ok(file) = tempfile::tempfile_in(dir) else {
            return false;
        };
        probe_allocated_punch(&file, fs_block_size(dir), punch_hole_aligned).unwrap_or(false)
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = dir;
        false
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn probe_allocated_punch(
    mut file: &File,
    block_size: u64,
    punch: impl FnOnce(&File, u64, u64, u64) -> Result<u64, LowSpaceFailure>,
) -> io::Result<bool> {
    use std::os::unix::fs::MetadataExt;
    // st_blksize is the preferred I/O size, not necessarily the allocation
    // unit. Using at least 64 KiB aligns with common larger allocation units;
    // the actual st_blocks/readback checks still fail closed otherwise.
    let block = block_size.max(64 * 1024);
    if block > 1024 * 1024 || !block.is_power_of_two() {
        return Ok(false);
    }
    let size = block * 4;
    let count = size as usize;
    let mut original = vec![0u8; count];
    // Deterministic nonzero, incompressible-ish bytes; avoid transparent
    // compression/dedup treating a uniform test pattern as a sparse file.
    let mut state = 0xfec3_8125_2df3_5ae1u64;
    for part in original.chunks_mut(8) {
        state ^= state << 13;
        state ^= state >> 7;
        state ^= state << 17;
        part.copy_from_slice(&state.to_le_bytes()[..part.len()]);
    }
    file.set_len(0)?;
    file.seek(SeekFrom::Start(0))?;
    file.write_all(&original)?;
    file.sync_all()?;
    let before = file.metadata()?;
    let before_bytes = before.blocks().saturating_mul(512);
    if before.len() != size || before_bytes < size {
        return Ok(false);
    }
    if punch(file, block, block * 3, block_size).ok() != Some(block * 2) {
        return Ok(false);
    }
    file.sync_all()?;
    let after = file.metadata()?;
    if before.dev() != after.dev()
        || before.ino() != after.ino()
        || after.len() != size
        || before_bytes.saturating_sub(after.blocks().saturating_mul(512)) < block
    {
        return Ok(false);
    }
    file.seek(SeekFrom::Start(0))?;
    let mut actual = vec![0u8; count];
    file.read_exact(&mut actual)?;
    let guard = block as usize;
    Ok(actual[..guard] == original[..guard]
        && actual[guard..guard * 3].iter().all(|&byte| byte == 0)
        && actual[guard * 3..] == original[guard * 3..])
}

#[cfg(all(test, any(target_os = "linux", target_os = "android")))]
mod allocated_punch_probe_tests {
    use super::*;

    #[test]
    fn rejects_lied_about_logical_punch_and_zero_length_noop() {
        let file = tempfile::tempfile().unwrap();
        assert!(!probe_allocated_punch(&file, 4096, |_, a, b, _| Ok(b - a)).unwrap());
        assert!(!probe_allocated_punch(&file, 4096, |_, _, _, _| Ok(0)).unwrap());
    }

    #[test]
    fn rejects_overwriting_zeroes_without_deallocating() {
        let file = tempfile::tempfile().unwrap();
        let result = probe_allocated_punch(&file, 4096, |mut file, a, b, _| {
            file.seek(SeekFrom::Start(a))
                .map_err(|_| LowSpaceFailure::IoError)?;
            file.write_all(&vec![0; (b - a) as usize])
                .map_err(|_| LowSpaceFailure::IoError)?;
            Ok(b - a)
        })
        .unwrap();
        // On filesystems with transparent zero-block elimination this is a
        // real deallocation, so the assertion is valid only if the bytes
        // remained allocated. Most Linux and Android filesystems do.
        use std::os::unix::fs::MetadataExt;
        if file.metadata().unwrap().blocks().saturating_mul(512) >= 4 * 64 * 1024 {
            assert!(!result);
        }
    }

    #[test]
    fn real_directory_probe_never_reports_success_on_an_error() {
        let dir = tempfile::tempdir().unwrap();
        assert!(!supports_punch_hole(&dir.path().join("missing")));
        let supported = supports_punch_hole(dir.path());
        let file = tempfile::tempfile_in(dir.path()).unwrap();
        assert_eq!(
            supported,
            probe_allocated_punch(&file, fs_block_size(dir.path()), punch_hole_aligned).unwrap()
        );
    }
}

/// Scans an uncompressed POSIX/GNU TAR file and groups GNU `L`/`K` and POSIX `x`
/// prefix headers with their target member. Rejects symlinks, hardlinks, FIFOs,
/// device nodes, traversal paths, and case-insensitive duplicates.
pub fn scan_tar_members(
    file: &mut File,
    limits: &LowSpaceLimits,
) -> Result<Vec<TarMember>, LowSpaceFailure> {
    let file_size = file.metadata().map_err(|_| LowSpaceFailure::IoError)?.len();
    if file_size < TAR_BLOCK * 2 {
        return Err(LowSpaceFailure::BadFormat);
    }
    file.seek(SeekFrom::Start(0))
        .map_err(|_| LowSpaceFailure::IoError)?;

    let mut header = [0u8; 512];
    let mut members = Vec::new();
    let mut seen = HashSet::new();
    let mut seen_dirs = HashSet::new();
    let mut offset = 0u64;
    let mut total_bytes = 0u64;
    let mut pending_start: Option<u64> = None;
    let mut pending_long_name: Option<String> = None;
    let mut pending_pax_path: Option<String> = None;
    let mut pending_pax_size: Option<u64> = None;

    while offset.saturating_add(TAR_BLOCK) <= file_size {
        file.seek(SeekFrom::Start(offset))
            .map_err(|_| LowSpaceFailure::IoError)?;
        file.read_exact(&mut header)
            .map_err(|_| LowSpaceFailure::IoError)?;
        if header.iter().all(|&b| b == 0) {
            if pending_start.is_some() {
                return Err(LowSpaceFailure::BadFormat);
            }
            let mut pad = [0u8; 8192];
            loop {
                let n = file.read(&mut pad).map_err(|_| LowSpaceFailure::IoError)?;
                if n == 0 {
                    break;
                }
                if pad[..n].iter().any(|&b| b != 0) {
                    return Err(LowSpaceFailure::BadFormat);
                }
            }
            offset = file_size;
            break;
        }
        verify_tar_checksum(&header)?;
        let typeflag = header[156];
        let header_size = parse_tar_size(&header[124..136]).ok_or(LowSpaceFailure::BadFormat)?;
        let padded_size = align_up(header_size, TAR_BLOCK);
        let data_offset = offset
            .checked_add(TAR_BLOCK)
            .ok_or(LowSpaceFailure::BadFormat)?;
        let next_offset = data_offset
            .checked_add(padded_size)
            .ok_or(LowSpaceFailure::BadFormat)?;
        if next_offset > file_size {
            return Err(LowSpaceFailure::BadFormat);
        }

        match typeflag {
            b'L' => {
                if pending_start.is_none() {
                    pending_start = Some(offset);
                }
                if header_size > 64 * 1024 {
                    return Err(LowSpaceFailure::UnsafePath);
                }
                let mut buf = vec![0u8; header_size as usize];
                file.read_exact(&mut buf)
                    .map_err(|_| LowSpaceFailure::IoError)?;
                while buf.last() == Some(&0) {
                    buf.pop();
                }
                pending_long_name =
                    Some(String::from_utf8(buf).map_err(|_| LowSpaceFailure::BadFormat)?);
                offset = next_offset;
                continue;
            }
            b'K' => {
                if pending_start.is_none() {
                    pending_start = Some(offset);
                }
                offset = next_offset;
                continue;
            }
            b'x' => {
                if pending_start.is_none() {
                    pending_start = Some(offset);
                }
                if header_size > 1024 * 1024 {
                    return Err(LowSpaceFailure::UnsafePath);
                }
                let mut buf = vec![0u8; header_size as usize];
                file.read_exact(&mut buf)
                    .map_err(|_| LowSpaceFailure::IoError)?;
                parse_pax_subset(&buf, &mut pending_pax_path, &mut pending_pax_size)?;
                offset = next_offset;
                continue;
            }
            b'g' => return Err(LowSpaceFailure::UnsupportedMethod),
            b'1' | b'2' => return Err(LowSpaceFailure::Symlink),
            b'3' | b'4' | b'6' => return Err(LowSpaceFailure::UnsafePath),
            0 | b'0' | b'5' => {}
            _ => return Err(LowSpaceFailure::UnsupportedMethod),
        }

        let eff_size = pending_pax_size.take().unwrap_or(header_size);
        let eff_padded = align_up(eff_size, TAR_BLOCK);
        let member_end = data_offset
            .checked_add(eff_padded)
            .ok_or(LowSpaceFailure::BadFormat)?;
        if member_end > file_size {
            return Err(LowSpaceFailure::BadFormat);
        }

        let long_name = pending_long_name.take();
        let raw_name = pending_pax_path
            .take()
            .or(long_name)
            .unwrap_or_else(|| extract_ustar_name(&header));
        let is_dir = typeflag == b'5' || raw_name.ends_with('/');
        if is_dir && eff_size != 0 {
            return Err(LowSpaceFailure::BadFormat);
        }
        let normalized =
            sanitize_relative_path(&raw_name, is_dir).ok_or(LowSpaceFailure::UnsafePath)?;
        register_path_collision(&mut seen, &mut seen_dirs, &normalized, is_dir)?;
        if !is_dir && !normalized.is_empty() {
            if eff_size > limits.max_entry_bytes {
                return Err(LowSpaceFailure::RatioLimitExceeded);
            }
            total_bytes = total_bytes
                .checked_add(eff_size)
                .ok_or(LowSpaceFailure::RatioLimitExceeded)?;
            if total_bytes > limits.max_total_bytes {
                return Err(LowSpaceFailure::RatioLimitExceeded);
            }
        }
        if (members.len() as u64) >= limits.max_entries {
            return Err(LowSpaceFailure::RatioLimitExceeded);
        }

        members.push(TarMember {
            relative_path: normalized,
            is_dir,
            member_start_offset: pending_start.take().unwrap_or(offset),
            data_offset,
            size: eff_size,
            member_end_offset: member_end,
        });
        offset = member_end;
    }

    if offset != file_size || pending_start.is_some() {
        return Err(LowSpaceFailure::BadFormat);
    }
    if members.is_empty() {
        return Err(LowSpaceFailure::Empty);
    }
    Ok(members)
}

fn verify_tar_checksum(header: &[u8; 512]) -> Result<(), LowSpaceFailure> {
    let stored = parse_tar_size(&header[148..156]).ok_or(LowSpaceFailure::BadFormat)?;
    let mut unsigned_sum = 0u64;
    let mut signed_sum = 0i64;
    for (i, &byte) in header.iter().enumerate() {
        let b = if (148..156).contains(&i) { b' ' } else { byte };
        unsigned_sum += b as u64;
        signed_sum += (b as i8) as i64;
    }
    if stored != unsigned_sum && stored as i64 != signed_sum {
        return Err(LowSpaceFailure::BadFormat);
    }
    Ok(())
}

fn parse_tar_size(field: &[u8]) -> Option<u64> {
    let first = *field.first()?;
    if first & 0x80 != 0 {
        if first & 0x40 != 0 {
            return None;
        }
        let mut val = (first & 0x7F) as u64;
        for &b in &field[1..] {
            val = val.checked_mul(256)?.checked_add(u64::from(b))?;
        }
        return Some(val);
    }
    let mut val = 0u64;
    let mut seen = false;
    for &b in field {
        if b == 0 || b == b' ' {
            if seen {
                break;
            }
            continue;
        }
        if !(b'0'..=b'7').contains(&b) {
            return None;
        }
        seen = true;
        val = val.checked_mul(8)?.checked_add(u64::from(b - b'0'))?;
    }
    Some(val)
}

fn extract_ustar_name(header: &[u8; 512]) -> String {
    let name = c_str(&header[0..100]);
    if &header[257..263] == b"ustar\0" {
        let prefix = c_str(&header[345..500]);
        if !prefix.is_empty() {
            return format!("{prefix}/{name}");
        }
    }
    name
}

fn c_str(slice: &[u8]) -> String {
    let end = slice.iter().position(|&b| b == 0).unwrap_or(slice.len());
    String::from_utf8_lossy(&slice[..end]).into_owned()
}

fn parse_pax_subset(
    data: &[u8],
    out_path: &mut Option<String>,
    out_size: &mut Option<u64>,
) -> Result<(), LowSpaceFailure> {
    let mut remaining = data;
    while !remaining.is_empty() {
        let space = remaining
            .iter()
            .take(20)
            .position(|&b| b == b' ')
            .ok_or(LowSpaceFailure::BadFormat)?;
        let digits = &remaining[..space];
        if digits.is_empty() || !digits.iter().all(u8::is_ascii_digit) {
            return Err(LowSpaceFailure::BadFormat);
        }
        let len = std::str::from_utf8(digits)
            .ok()
            .and_then(|n| n.parse::<usize>().ok())
            .filter(|&len| len > space + 2 && len <= remaining.len())
            .ok_or(LowSpaceFailure::BadFormat)?;
        let (record, rest) = remaining.split_at(len);
        if record.last() != Some(&b'\n') {
            return Err(LowSpaceFailure::BadFormat);
        }
        let line = std::str::from_utf8(&record[space + 1..len - 1])
            .map_err(|_| LowSpaceFailure::BadFormat)?;
        let (key, value) = line.split_once('=').ok_or(LowSpaceFailure::BadFormat)?;
        match key {
            "" => return Err(LowSpaceFailure::BadFormat),
            "path" => {
                if value.is_empty() {
                    return Err(LowSpaceFailure::BadFormat);
                }
                *out_path = Some(value.to_owned());
            }
            "size" => {
                if value.is_empty() || !value.bytes().all(|b| b.is_ascii_digit()) {
                    return Err(LowSpaceFailure::BadFormat);
                }
                *out_size = Some(value.parse().map_err(|_| LowSpaceFailure::BadFormat)?);
            }
            key if key.starts_with("GNU.sparse")
                || key == "SCHILY.realsize"
                || key == "SCHILY.filetype"
                || key == "linkpath" =>
            {
                return Err(LowSpaceFailure::UnsupportedMethod);
            }
            _ => {}
        }
        remaining = rest;
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// Central Directory / EOCD locator for ZIP tail backup & restore
// ---------------------------------------------------------------------------

struct ZipCdLayout {
    cd_offset: u64,
    tail_bytes: Vec<u8>,
}

fn read_zip_cd_layout(file: &mut File, file_size: u64) -> Result<ZipCdLayout, LowSpaceFailure> {
    if file_size < 22 {
        return Err(LowSpaceFailure::BadFormat);
    }
    let search_len = file_size.min(65_535 + 22);
    let search_start = file_size - search_len;
    let mut tail_buf = vec![0u8; search_len as usize];
    file.seek(SeekFrom::Start(search_start))
        .map_err(|_| LowSpaceFailure::IoError)?;
    file.read_exact(&mut tail_buf)
        .map_err(|_| LowSpaceFailure::IoError)?;

    let eocd_rel = (0..=tail_buf.len().saturating_sub(22))
        .rev()
        .find(|&i| {
            tail_buf[i..i + 4] == [0x50, 0x4B, 0x05, 0x06]
                && i + 22 + usize::from(u16::from_le_bytes([tail_buf[i + 20], tail_buf[i + 21]]))
                    == tail_buf.len()
        })
        .ok_or(LowSpaceFailure::BadFormat)?;
    let eocd_abs = search_start + eocd_rel as u64;
    let end = &tail_buf[eocd_rel..];
    if end[4..8] != [0, 0, 0, 0] || end[8..10] != end[10..12] {
        return Err(LowSpaceFailure::MultiVolume);
    }
    let cd_offset_32 = u32::from_le_bytes(
        tail_buf[eocd_rel + 16..eocd_rel + 20]
            .try_into()
            .map_err(|_| LowSpaceFailure::BadFormat)?,
    ) as u64;

    let cd_offset = if cd_offset_32 == 0xFFFF_FFFF && eocd_abs >= 20 {
        // ZIP64 End of Central Directory Locator sits right before EOCD.
        let mut loc = [0u8; 20];
        file.seek(SeekFrom::Start(eocd_abs - 20))
            .map_err(|_| LowSpaceFailure::IoError)?;
        file.read_exact(&mut loc)
            .map_err(|_| LowSpaceFailure::IoError)?;
        if loc[0..4] != [0x50, 0x4B, 0x06, 0x07] {
            return Err(LowSpaceFailure::BadFormat);
        }
        let total_disks = u32::from_le_bytes(
            loc[16..20]
                .try_into()
                .map_err(|_| LowSpaceFailure::BadFormat)?,
        );
        if loc[4..8] != [0; 4] || total_disks != 1 {
            return Err(LowSpaceFailure::MultiVolume);
        }
        let z64_eocd_off = u64::from_le_bytes(
            loc[8..16]
                .try_into()
                .map_err(|_| LowSpaceFailure::BadFormat)?,
        );
        let mut z64 = [0u8; 56];
        file.seek(SeekFrom::Start(z64_eocd_off))
            .map_err(|_| LowSpaceFailure::IoError)?;
        file.read_exact(&mut z64)
            .map_err(|_| LowSpaceFailure::IoError)?;
        if z64[0..4] != [0x50, 0x4B, 0x06, 0x06] {
            return Err(LowSpaceFailure::BadFormat);
        }
        if z64[16..24] != [0; 8] || z64[24..32] != z64[32..40] {
            return Err(LowSpaceFailure::MultiVolume);
        }
        u64::from_le_bytes(
            z64[48..56]
                .try_into()
                .map_err(|_| LowSpaceFailure::BadFormat)?,
        )
    } else {
        cd_offset_32
    };

    if cd_offset > file_size || file_size - cd_offset > MAX_ZIP_TAIL_BYTES {
        return Err(LowSpaceFailure::BadFormat);
    }
    let tail_len = (file_size - cd_offset) as usize;
    let mut tail_bytes = vec![0u8; tail_len];
    file.seek(SeekFrom::Start(cd_offset))
        .map_err(|_| LowSpaceFailure::IoError)?;
    file.read_exact(&mut tail_bytes)
        .map_err(|_| LowSpaceFailure::IoError)?;
    Ok(ZipCdLayout {
        cd_offset,
        tail_bytes,
    })
}

/// Reads the complete backup through one no-follow descriptor. Read at most its
/// admitted size plus one byte so growth cannot allocate beyond the cap.
fn read_restore_tail(path: &Path, limit: u64) -> Result<Vec<u8>, LowSpaceFailure> {
    let mut file = open_nofollow_read(path).map_err(|_| LowSpaceFailure::JournalCorrupt)?;
    let meta = file
        .metadata()
        .map_err(|_| LowSpaceFailure::JournalCorrupt)?;
    if !meta.is_file() || meta.len() < 22 || meta.len() > limit {
        return Err(LowSpaceFailure::JournalCorrupt);
    }
    let len = usize::try_from(meta.len()).map_err(|_| LowSpaceFailure::JournalCorrupt)?;
    let mut tail = vec![0; len];
    file.read_exact(&mut tail)
        .map_err(|_| LowSpaceFailure::JournalCorrupt)?;
    match file.read(&mut [0u8; 1]) {
        Ok(0) => Ok(tail),
        _ => Err(LowSpaceFailure::JournalCorrupt),
    }
}

/// Rebuilds a valid ZIP archive from a partially truncated archive prefix plus its
/// saved `.tail` Central Directory backup. Only entries whose entire local record
/// lies strictly inside the prefix are retained.
pub fn restore_zip_from_tail(
    truncated_archive: &Path,
    tail_path: &Path,
    output_zip: &Path,
    expected_tail_sha256: Option<&str>,
) -> Result<RestoreSummary, LowSpaceFailure> {
    let tail = read_restore_tail(tail_path, MAX_ZIP_TAIL_BYTES)?;
    if let Some(expected) = expected_tail_sha256
        && sha256_hex(&tail) != expected
    {
        return Err(LowSpaceFailure::JournalCorrupt);
    }
    let mut input = open_nofollow_read(truncated_archive)?;
    let source_meta = input.metadata().map_err(|_| LowSpaceFailure::IoError)?;
    if !source_meta.is_file() {
        return Err(LowSpaceFailure::BadFormat);
    }
    let prefix_len = source_meta.len();

    // Parse central directory file headers (signature 0x02014B50).
    let mut pos = 0usize;
    let mut kept_cd = Vec::new();
    let mut kept_count = 0u64;
    let mut known_cut = false;
    let mut total_count = 0u64;
    while pos + 46 <= tail.len() && tail[pos..pos + 4] == [0x50, 0x4B, 0x01, 0x02] {
        let name_len = u16::from_le_bytes([tail[pos + 28], tail[pos + 29]]) as usize;
        let extra_len = u16::from_le_bytes([tail[pos + 30], tail[pos + 31]]) as usize;
        let comment_len = u16::from_le_bytes([tail[pos + 32], tail[pos + 33]]) as usize;
        let rec_len = 46 + name_len + extra_len + comment_len;
        if pos + rec_len > tail.len() {
            return Err(LowSpaceFailure::BadFormat);
        }
        let rec = &tail[pos..pos + rec_len];
        let mut local_off = u32::from_le_bytes([rec[42], rec[43], rec[44], rec[45]]) as u64;
        let comp_sz_32 = u32::from_le_bytes([rec[20], rec[21], rec[22], rec[23]]) as u64;
        let mut comp_sz = comp_sz_32;
        if local_off == 0xFFFF_FFFF || comp_sz_32 == 0xFFFF_FFFF {
            let mut ep = 46 + name_len;
            let extra_end = ep + extra_len;
            let uncomp_sz_32 = u32::from_le_bytes([rec[24], rec[25], rec[26], rec[27]]) as u64;
            while ep + 4 <= extra_end {
                let tag = u16::from_le_bytes([rec[ep], rec[ep + 1]]);
                let sz = u16::from_le_bytes([rec[ep + 2], rec[ep + 3]]) as usize;
                ep += 4;
                if ep + sz > extra_end {
                    break;
                }
                if tag == 0x0001 {
                    let mut z = ep;
                    if uncomp_sz_32 == 0xFFFF_FFFF && z + 8 <= ep + sz {
                        z += 8;
                    }
                    if comp_sz_32 == 0xFFFF_FFFF && z + 8 <= ep + sz {
                        comp_sz = u64::from_le_bytes(
                            rec[z..z + 8]
                                .try_into()
                                .map_err(|_| LowSpaceFailure::BadFormat)?,
                        );
                        z += 8;
                    }
                    if local_off == 0xFFFF_FFFF && z + 8 <= ep + sz {
                        local_off = u64::from_le_bytes(
                            rec[z..z + 8]
                                .try_into()
                                .map_err(|_| LowSpaceFailure::BadFormat)?,
                        );
                    }
                }
                ep += sz;
            }
        }
        known_cut |= local_off == prefix_len;
        if local_off < prefix_len {
            let mut local = [0u8; 30];
            input
                .seek(SeekFrom::Start(local_off))
                .and_then(|_| input.read_exact(&mut local))
                .map_err(|_| LowSpaceFailure::BadFormat)?;
            let nl = u16::from_le_bytes([local[26], local[27]]) as u64;
            let xl = u16::from_le_bytes([local[28], local[29]]) as u64;
            if local[..4] != *b"PK\x03\x04"
                || local[6..10] != rec[8..12]
                || local_off
                    .checked_add(30)
                    .and_then(|x| x.checked_add(nl))
                    .and_then(|x| x.checked_add(xl))
                    .and_then(|x| x.checked_add(comp_sz))
                    .is_none_or(|end| end > prefix_len)
            {
                return Err(LowSpaceFailure::BadFormat);
            }
            kept_cd.extend_from_slice(rec);
            kept_count += 1;
        }
        total_count += 1;
        pos += rec_len;
    }

    let original_cd_offset = tail_directory_offset(&tail, pos, total_count)?;
    known_cut |= prefix_len == original_cd_offset;
    if prefix_len > original_cd_offset || !known_cut {
        return Err(LowSpaceFailure::BadFormat);
    }
    if kept_count == 0 {
        return Err(LowSpaceFailure::Empty);
    }

    let parent = output_zip
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    let mut tmp = tempfile::NamedTempFile::new_in(parent).map_err(|_| LowSpaceFailure::IoError)?;
    let copy_res = (|| -> Result<u64, LowSpaceFailure> {
        let mut src = input;
        src.seek(SeekFrom::Start(0))
            .map_err(|_| LowSpaceFailure::IoError)?;
        let dst = tmp.as_file_mut();
        let mut buf = vec![0u8; IO_BUFFER_SIZE];
        let mut remaining = prefix_len;
        while remaining > 0 {
            let to_read = (buf.len() as u64).min(remaining) as usize;
            let n = src
                .read(&mut buf[..to_read])
                .map_err(|_| LowSpaceFailure::IoError)?;
            if n == 0 {
                return Err(LowSpaceFailure::BadFormat);
            }
            dst.write_all(&buf[..n])
                .map_err(|_| LowSpaceFailure::IoError)?;
            remaining -= n as u64;
        }
        let cd_offset = prefix_len;
        let cd_size = kept_cd.len() as u64;
        dst.write_all(&kept_cd)
            .map_err(|_| LowSpaceFailure::IoError)?;

        let need_zip64 = kept_count >= 0xFFFF || cd_size >= 0xFFFF_FFFF || cd_offset >= 0xFFFF_FFFF;
        let mut total_size = cd_offset.saturating_add(cd_size);
        if need_zip64 {
            let z64_off = total_size;
            let mut z64 = [0u8; 56];
            z64[0..4].copy_from_slice(&[0x50, 0x4B, 0x06, 0x06]);
            z64[4..12].copy_from_slice(&44u64.to_le_bytes());
            z64[12..14].copy_from_slice(&45u16.to_le_bytes());
            z64[14..16].copy_from_slice(&45u16.to_le_bytes());
            z64[24..32].copy_from_slice(&kept_count.to_le_bytes());
            z64[32..40].copy_from_slice(&kept_count.to_le_bytes());
            z64[40..48].copy_from_slice(&cd_size.to_le_bytes());
            z64[48..56].copy_from_slice(&cd_offset.to_le_bytes());
            dst.write_all(&z64).map_err(|_| LowSpaceFailure::IoError)?;

            let mut loc = [0u8; 20];
            loc[0..4].copy_from_slice(&[0x50, 0x4B, 0x06, 0x07]);
            loc[8..16].copy_from_slice(&z64_off.to_le_bytes());
            loc[16..20].copy_from_slice(&1u32.to_le_bytes());
            dst.write_all(&loc).map_err(|_| LowSpaceFailure::IoError)?;
            total_size = total_size.saturating_add(76);
        }

        let mut eocd = [0u8; 22];
        eocd[0..4].copy_from_slice(&[0x50, 0x4B, 0x05, 0x06]);
        let cnt16 = kept_count.min(0xFFFF) as u16;
        let sz32 = cd_size.min(0xFFFF_FFFF) as u32;
        let off32 = cd_offset.min(0xFFFF_FFFF) as u32;
        eocd[8..10].copy_from_slice(&cnt16.to_le_bytes());
        eocd[10..12].copy_from_slice(&cnt16.to_le_bytes());
        eocd[12..16].copy_from_slice(&sz32.to_le_bytes());
        eocd[16..20].copy_from_slice(&off32.to_le_bytes());
        dst.write_all(&eocd).map_err(|_| LowSpaceFailure::IoError)?;
        dst.sync_all().map_err(|_| LowSpaceFailure::IoError)?;
        Ok(total_size.saturating_add(22))
    })();

    let restored_size_bytes = copy_res?;
    let verify_file = tmp.reopen().map_err(|_| LowSpaceFailure::VerifyFailed)?;
    let check = ZipArchive::new(verify_file).map_err(|_| LowSpaceFailure::VerifyFailed)?;
    if check.len() as u64 != kept_count {
        return Err(LowSpaceFailure::VerifyFailed);
    }
    drop(check);
    tmp.persist_noclobber(output_zip).map_err(|e| {
        if e.error.kind() == io::ErrorKind::AlreadyExists {
            LowSpaceFailure::OverwriteConflict
        } else {
            LowSpaceFailure::IoError
        }
    })?;
    sync_directory(parent)?;
    Ok(RestoreSummary {
        entries_restored: kept_count,
        restored_size_bytes,
        output_path: output_zip.to_string_lossy().into_owned(),
    })
}

// The saved tail starts at the original directory. Once its records have
// been walked, read the end structures at that exact boundary, not by scanning
// signatures inside arbitrary names or comments.
fn tail_directory_offset(
    tail: &[u8],
    cd_len: usize,
    entry_count: u64,
) -> Result<u64, LowSpaceFailure> {
    let mut end = tail.get(cd_len..).ok_or(LowSpaceFailure::BadFormat)?;
    let mut zip64_offset = None;
    if end.starts_with(b"PK\x06\x06") {
        if end.len() < 76
            || end[4..12] != 44u64.to_le_bytes()
            || end[16..24] != [0; 8]
            || end[24..32] != entry_count.to_le_bytes()
            || end[32..40] != entry_count.to_le_bytes()
            || end[40..48] != (cd_len as u64).to_le_bytes()
            || end[56..60] != *b"PK\x06\x07"
            || end[60..64] != [0; 4]
            || end[72..76] != 1u32.to_le_bytes()
        {
            return Err(LowSpaceFailure::BadFormat);
        }
        let offset = u64::from_le_bytes(
            end[48..56]
                .try_into()
                .map_err(|_| LowSpaceFailure::BadFormat)?,
        );
        let locator_offset = u64::from_le_bytes(
            end[64..72]
                .try_into()
                .map_err(|_| LowSpaceFailure::BadFormat)?,
        );
        if offset.checked_add(cd_len as u64) != Some(locator_offset) {
            return Err(LowSpaceFailure::BadFormat);
        }
        zip64_offset = Some(offset);
        end = &end[76..];
    }
    if end.len() < 22
        || !end.starts_with(b"PK\x05\x06")
        || end[4..8] != [0; 4]
        || end[8..10] != end[10..12]
        || end.len() != 22 + u16::from_le_bytes([end[20], end[21]]) as usize
    {
        return Err(LowSpaceFailure::BadFormat);
    }
    let count = u16::from_le_bytes(
        end[10..12]
            .try_into()
            .map_err(|_| LowSpaceFailure::BadFormat)?,
    ) as u64;
    let size = u32::from_le_bytes(
        end[12..16]
            .try_into()
            .map_err(|_| LowSpaceFailure::BadFormat)?,
    ) as u64;
    let offset = u32::from_le_bytes(
        end[16..20]
            .try_into()
            .map_err(|_| LowSpaceFailure::BadFormat)?,
    ) as u64;
    let offset64 = zip64_offset.unwrap_or(offset);
    if !(count == entry_count || zip64_offset.is_some() && count == u16::MAX as u64)
        || !(size == cd_len as u64 || zip64_offset.is_some() && size == u32::MAX as u64)
        || !(offset == offset64 || zip64_offset.is_some() && offset == u32::MAX as u64)
    {
        return Err(LowSpaceFailure::BadFormat);
    }
    Ok(offset64)
}

// ---------------------------------------------------------------------------
// Inspection / Preflight planning
// ---------------------------------------------------------------------------

/// Inspects an archive for low-space extraction eligibility and cluster-rounded space savings.
pub fn inspect_lowspace(path: &Path, limits: &LowSpaceLimits) -> LowSpacePlan {
    let archive_size = fs::metadata(path).map(|m| m.len()).unwrap_or(0);
    let blk = fs_block_size(path);
    let fmt = match format::detect(path) {
        Ok(f) => LowSpaceFormat::from(f),
        Err(_) => {
            return failed_plan(
                LowSpaceFormat::Unknown,
                LowSpaceFailure::NotZip,
                "Unrecognized archive format".into(),
                archive_size,
                blk,
            );
        }
    };

    match fmt {
        LowSpaceFormat::Zip => inspect_zip(path, archive_size, blk, limits),
        LowSpaceFormat::Tar => inspect_tar(path, archive_size, blk, limits),
        LowSpaceFormat::TarGz
        | LowSpaceFormat::TarBz2
        | LowSpaceFormat::TarXz
        | LowSpaceFormat::TarZst
        | LowSpaceFormat::TarLz4 => failed_plan(
            fmt,
            LowSpaceFailure::UnsupportedMethod,
            "A compressed TAR cannot reclaim a decode prefix safely; use normal extraction".into(),
            archive_size,
            blk,
        ),
        LowSpaceFormat::SevenZ | LowSpaceFormat::Rar => LowSpacePlan {
            format: fmt,
            strategy: LowSpaceStrategy::Unsupported,
            eligible: false,
            failure: Some(LowSpaceFailure::SolidArchiveUnsupported),
            failure_detail: Some("Solid archive cannot be tail-truncated in place".into()),
            entry_count: 0,
            file_count: 0,
            dir_count: 0,
            archive_size_bytes: archive_size,
            total_uncompressed_bytes: 0,
            largest_file_bytes: 0,
            normal_required_bytes: archive_size,
            low_space_required_bytes: archive_size,
            fs_block_size: blk,
            requires_password: false,
        },
        LowSpaceFormat::Unknown => failed_plan(
            fmt,
            LowSpaceFailure::NotZip,
            "Unsupported format".into(),
            archive_size,
            blk,
        ),
    }
}

fn inspect_tar(path: &Path, archive_size: u64, blk: u64, limits: &LowSpaceLimits) -> LowSpacePlan {
    let mut file = match File::open(path) {
        Ok(f) => f,
        Err(e) => {
            return failed_plan(
                LowSpaceFormat::Tar,
                LowSpaceFailure::IoError,
                e.to_string(),
                archive_size,
                blk,
            );
        }
    };
    let members = match scan_tar_members(&mut file, limits) {
        Ok(m) => m,
        Err(fail) => {
            return failed_plan(
                LowSpaceFormat::Tar,
                fail,
                fail.to_string(),
                archive_size,
                blk,
            );
        }
    };
    let mut files = 0u64;
    let mut dirs = 0u64;
    let mut total_out = 0u64;
    let mut largest = 0u64;
    let mut sim_units = Vec::with_capacity(members.len());
    for m in members.iter().rev() {
        let reclaimed = m.member_end_offset.saturating_sub(m.member_start_offset);
        if m.is_dir {
            dirs += 1;
            sim_units.push((0, reclaimed));
        } else {
            files += 1;
            total_out = total_out.saturating_add(m.size);
            largest = largest.max(m.size);
            sim_units.push((m.size, reclaimed));
        }
    }
    let reserve = compute_reserve(0, archive_size);
    let peak = simulate_peak_space_bytes(&sim_units, 0, archive_size, blk);
    LowSpacePlan {
        format: LowSpaceFormat::Tar,
        strategy: LowSpaceStrategy::TailTruncate,
        eligible: true,
        failure: None,
        failure_detail: None,
        entry_count: members.len() as u64,
        file_count: files,
        dir_count: dirs,
        archive_size_bytes: archive_size,
        total_uncompressed_bytes: total_out,
        largest_file_bytes: largest,
        normal_required_bytes: total_out.saturating_add(reserve),
        low_space_required_bytes: peak,
        fs_block_size: blk,
        requires_password: false,
    }
}

struct ZipInspection {
    units: Vec<ZipUnit>,
    cd: ZipCdLayout,
    requires_password: bool,
    files: u64,
    dirs: u64,
    total_out: u64,
    largest: u64,
}

fn inspect_zip_units(
    mut file: File,
    limits: &LowSpaceLimits,
) -> Result<ZipInspection, (LowSpaceFailure, String)> {
    let file_size = file
        .metadata()
        .map_err(|e| (LowSpaceFailure::IoError, e.to_string()))?
        .len();
    let cd = read_zip_cd_layout(&mut file, file_size).map_err(|f| (f, f.to_string()))?;
    let mut archive =
        ZipArchive::new(file).map_err(|e| (LowSpaceFailure::NotZip, e.to_string()))?;
    let count = archive.len();
    if count == 0 {
        return Err((LowSpaceFailure::Empty, "ZIP archive is empty".into()));
    }
    if (count as u64) > limits.max_entries {
        return Err((
            LowSpaceFailure::RatioLimitExceeded,
            "Entry count exceeds limit".into(),
        ));
    }

    let mut units = Vec::with_capacity(count);
    let mut files = 0u64;
    let mut dirs = 0u64;
    let mut total_out = 0u64;
    let mut largest = 0u64;
    let mut requires_password = false;
    let mut seen = HashSet::new();
    let mut seen_dirs = HashSet::new();

    for i in 0..count {
        let entry = archive
            .by_index_raw(i)
            .map_err(|e| (LowSpaceFailure::BadFormat, e.to_string()))?;
        if entry.encrypted() {
            requires_password = true;
        }
        if entry.is_symlink() {
            return Err((LowSpaceFailure::Symlink, "Symbolic link inside ZIP".into()));
        }
        let is_dir = entry.is_dir();
        let raw_name = entry
            .name()
            .map_err(|e| (LowSpaceFailure::BadFormat, e.to_string()))?
            .into_owned();
        let norm = sanitize_relative_path(&raw_name, is_dir).ok_or_else(|| {
            (
                LowSpaceFailure::UnsafePath,
                format!("Unsafe path: {raw_name}"),
            )
        })?;
        let raw = entry.size();
        let packed = entry.compressed_size();
        register_path_collision(&mut seen, &mut seen_dirs, &norm, is_dir)
            .map_err(|f| (f, format!("Duplicate or conflicting path: {norm}")))?;
        if !is_dir && !norm.is_empty() {
            if raw > limits.max_entry_bytes {
                return Err((
                    LowSpaceFailure::RatioLimitExceeded,
                    "Entry exceeds size limit".into(),
                ));
            }
            check_ratio(packed, raw, limits).map_err(|f| (f, f.to_string()))?;
            files += 1;
            total_out = total_out.saturating_add(raw);
            largest = largest.max(raw);
            if total_out > limits.max_total_bytes {
                return Err((
                    LowSpaceFailure::RatioLimitExceeded,
                    "Total size exceeds limit".into(),
                ));
            }
        } else {
            dirs += 1;
        }
        units.push(ZipUnit {
            index: i,
            relative_path: norm,
            is_dir,
            encrypted: entry.encrypted(),
            header_start: entry.header_start(),
            uncompressed_size: raw,
            declared_crc32: entry.crc32(),
            compressed_size: packed,
        });
    }
    // Sort by physical offset ascending so reversing extracts strictly tail-to-head.
    units.sort_by_key(|u| u.header_start);
    // A successful central-directory parse alone does not prove that physical cuts
    // align to complete independent members. Reject unexplained bytes/overlaps.
    let mut source = archive.into_inner();
    for (i, u) in units.iter().enumerate() {
        let end = units.get(i + 1).map_or(cd.cd_offset, |n| n.header_start);
        if i == 0 && u.header_start != 0 || (u.is_dir && u.uncompressed_size != 0) {
            return Err((
                LowSpaceFailure::NonContiguous,
                "Unexpected ZIP prefix/directory payload".into(),
            ));
        }
        let mut h = [0u8; 30];
        source
            .seek(SeekFrom::Start(u.header_start))
            .and_then(|_| source.read_exact(&mut h))
            .map_err(|e| (LowSpaceFailure::BadFormat, e.to_string()))?;
        if &h[..4] != b"PK\x03\x04" {
            return Err((
                LowSpaceFailure::BadFormat,
                "Invalid local file header".into(),
            ));
        }
        let data_end = u
            .header_start
            .checked_add(30)
            .and_then(|v| v.checked_add(u16::from_le_bytes([h[26], h[27]]) as u64))
            .and_then(|v| v.checked_add(u16::from_le_bytes([h[28], h[29]]) as u64))
            .and_then(|v| v.checked_add(u.compressed_size));
        let gap = data_end.and_then(|v| end.checked_sub(v));
        let descriptor = u16::from_le_bytes([h[6], h[7]]) & 8 != 0;
        if !matches!(
            (descriptor, gap),
            (false, Some(0)) | (true, Some(12 | 16 | 20 | 24))
        ) {
            return Err((
                LowSpaceFailure::NonContiguous,
                "Unaccounted space between ZIP entries".into(),
            ));
        }
    }
    Ok(ZipInspection {
        units,
        cd,
        requires_password,
        files,
        dirs,
        total_out,
        largest,
    })
}

fn inspect_zip(path: &Path, archive_size: u64, blk: u64, limits: &LowSpaceLimits) -> LowSpacePlan {
    let ZipInspection {
        units,
        cd,
        requires_password,
        files,
        dirs,
        total_out,
        largest,
    } = match open_nofollow_read(path)
        .map_err(|e| (e, e.to_string()))
        .and_then(|file| inspect_zip_units(file, limits))
    {
        Ok(v) => v,
        Err((fail, detail)) => {
            return failed_plan(LowSpaceFormat::Zip, fail, detail, archive_size, blk);
        }
    };
    let mut sim = Vec::with_capacity(units.len());
    for (idx, u) in units.iter().enumerate().rev() {
        let end = units
            .get(idx + 1)
            .map(|n| n.header_start)
            .unwrap_or(cd.cd_offset);
        let reclaimed = end.saturating_sub(u.header_start);
        sim.push((if u.is_dir { 0 } else { u.uncompressed_size }, reclaimed));
    }
    let tail_sz = cd.tail_bytes.len() as u64;
    let peak = simulate_peak_space_bytes(&sim, tail_sz, archive_size, blk);
    let reserve = compute_reserve(tail_sz, archive_size);
    LowSpacePlan {
        format: LowSpaceFormat::Zip,
        strategy: LowSpaceStrategy::TailTruncate,
        eligible: true,
        failure: None,
        failure_detail: None,
        entry_count: units.len() as u64,
        file_count: files,
        dir_count: dirs,
        archive_size_bytes: archive_size,
        total_uncompressed_bytes: total_out,
        largest_file_bytes: largest,
        normal_required_bytes: total_out.saturating_add(reserve),
        low_space_required_bytes: peak,
        fs_block_size: blk,
        requires_password,
    }
}

fn failed_plan(
    fmt: LowSpaceFormat,
    failure: LowSpaceFailure,
    detail: String,
    archive_size: u64,
    blk: u64,
) -> LowSpacePlan {
    LowSpacePlan {
        format: fmt,
        strategy: LowSpaceStrategy::Unsupported,
        eligible: false,
        failure: Some(failure),
        failure_detail: Some(detail),
        entry_count: 0,
        file_count: 0,
        dir_count: 0,
        archive_size_bytes: archive_size,
        total_uncompressed_bytes: 0,
        largest_file_bytes: 0,
        normal_required_bytes: 0,
        low_space_required_bytes: 0,
        fs_block_size: blk,
        requires_password: false,
    }
}

// ---------------------------------------------------------------------------
// Extraction engines: TAR (tail truncate), ZIP (tail truncate + restore),
// and compressed TAR (front hole punching)
// ---------------------------------------------------------------------------

/// Verifies uncompressed TAR output. Without a durable journal, the source
/// remains unchanged even when the caller requests cleanup.
pub fn extract_tar_backward(
    archive_path: &Path,
    dest_dir: &Path,
    delete_empty: bool,
    limits: &LowSpaceLimits,
) -> Result<LowSpaceSummary, LowSpaceFailure> {
    extract_tar_backward_with_journal(archive_path, dest_dir, None, delete_empty, limits)
}

pub fn extract_tar_backward_with_journal(
    archive_path: &Path,
    dest_dir: &Path,
    journal_dir: Option<&Path>,
    delete_empty: bool,
    limits: &LowSpaceLimits,
) -> Result<LowSpaceSummary, LowSpaceFailure> {
    fs::create_dir_all(dest_dir).map_err(|_| LowSpaceFailure::IoError)?;
    let mut file = if journal_dir.is_some() {
        lock_source(archive_path)?
    } else {
        open_nofollow_read(archive_path)?
    };
    let (src_dev, src_ino) = file_identity(&file);
    let original_size = file.metadata().map_err(|_| LowSpaceFailure::IoError)?.len();
    if journal_dir.is_some() {
        still_source(&file, archive_path, original_size)?;
    }
    let members = scan_tar_members(&mut file, limits)?;
    preflight_outputs(
        dest_dir,
        members.iter().map(|m| (m.relative_path.as_str(), m.is_dir)),
    )?;
    let block = fs_block_size(dest_dir);
    let mut retained = members.len();
    let mut files_extracted = 0u64;
    let mut bytes_extracted = 0u64;
    let mut verified_files = 0u64;
    let mut batches_committed = 0u64;
    let mut current_size = original_size;
    let mut seq = 0u64;
    if let Some(jdir) = journal_dir {
        if load_journal_state(jdir, archive_path)?.is_some() {
            return Err(LowSpaceFailure::JournalCorrupt);
        }
        seq = 1;
        write_journal_state(
            jdir,
            archive_path,
            LowSpaceJournalState {
                version: JOURNAL_VERSION,
                seq,
                format: LowSpaceFormat::Tar,
                archive_path: archive_path.to_string_lossy().into_owned(),
                dest_dir: dest_dir.to_string_lossy().into_owned(),
                source_dev: src_dev,
                source_ino: src_ino,
                original_size_bytes: original_size,
                current_size_bytes: original_size,
                remaining_entries: retained as u64,
                files_extracted: 0,
                bytes_extracted: 0,
                bytes_reclaimed: 0,
                tail_sha256: None,
                tail_file: None,
                payload_sha256: String::new(),
            },
        )?;
    }
    let mut buf = vec![0u8; IO_BUFFER_SIZE];
    let mut cut_started = false;

    while retained > 0 {
        let batch_start =
            retained - batch_count(members[..retained].iter().rev().map(|u| u.size), block);
        let boundary = members[batch_start].member_start_offset;
        let batch = &members[batch_start..retained];
        let mut dirty_dirs = HashSet::new();
        let mut verified_results = Vec::with_capacity(batch.len());
        for member in batch.iter().rev() {
            let (count, bytes, dir) =
                match extract_one_tar_member(&mut file, member, dest_dir, &mut buf) {
                    Ok(v) => v,
                    Err(e) => {
                        if let Some(jdir) = journal_dir
                            && !cut_started
                            && still_source(&file, archive_path, original_size).is_ok()
                        {
                            clear_journal(jdir, archive_path);
                        }
                        return Err(e);
                    }
                };
            if let Some(dir) = dir {
                dirty_dirs.insert(dir);
            }
            verified_results.push((count, bytes));
        }
        if let Err(e) = sync_output_tree(&dirty_dirs, dest_dir) {
            if let Some(jdir) = journal_dir
                && !cut_started
                && still_source(&file, archive_path, original_size).is_ok()
            {
                clear_journal(jdir, archive_path);
            }
            return Err(e);
        }
        if journal_dir.is_some() {
            still_source(&file, archive_path, current_size)?;
            // Put the terminator where the first removed member started. The
            // remaining prefix is readable even if interrupted before truncate.
            file.seek(SeekFrom::Start(boundary))
                .map_err(|_| LowSpaceFailure::IoError)?;
            cut_started = true;
            file.write_all(&[0; 2 * TAR_BLOCK as usize])
                .map_err(map_write_io_err)?;
            file.sync_all().map_err(map_write_io_err)?;
            let remainder = boundary
                .checked_add(2 * TAR_BLOCK)
                .ok_or(LowSpaceFailure::BadFormat)?;
            file.set_len(remainder).map_err(map_write_io_err)?;
            file.sync_all().map_err(map_write_io_err)?;
            current_size = remainder;
        }
        retained = batch_start;
        batches_committed += 1;
        for (cnt, bytes) in verified_results {
            files_extracted += cnt;
            verified_files += cnt;
            bytes_extracted = bytes_extracted.saturating_add(bytes);
        }

        if let Some(jdir) = journal_dir {
            seq += 1;
            write_journal_state(
                jdir,
                archive_path,
                LowSpaceJournalState {
                    version: JOURNAL_VERSION,
                    seq,
                    format: LowSpaceFormat::Tar,
                    archive_path: archive_path.to_string_lossy().into_owned(),
                    dest_dir: dest_dir.to_string_lossy().into_owned(),
                    source_dev: src_dev,
                    source_ino: src_ino,
                    original_size_bytes: original_size,
                    current_size_bytes: current_size,
                    remaining_entries: retained as u64,
                    files_extracted,
                    bytes_extracted,
                    bytes_reclaimed: original_size.saturating_sub(current_size),
                    tail_sha256: None,
                    tail_file: None,
                    payload_sha256: String::new(),
                },
            )?;
        }
    }

    let deleted = if journal_dir.is_some() && delete_empty && current_size == 2 * TAR_BLOCK {
        still_source(&file, archive_path, current_size)?;
        fs::remove_file(archive_path).is_ok()
    } else {
        false
    };
    drop(file);
    if let Some(jdir) = journal_dir {
        clear_journal(jdir, archive_path);
    }
    Ok(LowSpaceSummary {
        files_extracted,
        bytes_extracted,
        bytes_reclaimed: original_size.saturating_sub(if deleted { 0 } else { current_size }),
        verified_files,
        batches_committed,
        deleted_empty_archive: deleted,
        tail_backup_path: None,
    })
}

fn extract_one_tar_member(
    src: &mut File,
    m: &TarMember,
    dest_dir: &Path,
    buf: &mut [u8],
) -> Result<(u64, u64, Option<PathBuf>), LowSpaceFailure> {
    if m.is_dir {
        if !m.relative_path.is_empty() {
            let target = safe_join(dest_dir, &m.relative_path)?;
            fs::create_dir_all(&target).map_err(|_| LowSpaceFailure::IoError)?;
            return Ok((0, 0, Some(target)));
        }
        return Ok((0, 0, None));
    }
    let target = safe_join(dest_dir, &m.relative_path)?;
    if target.exists() {
        return Err(LowSpaceFailure::OverwriteConflict);
    }
    let parent = target
        .parent()
        .ok_or(LowSpaceFailure::UnsafePath)?
        .to_path_buf();
    fs::create_dir_all(&parent).map_err(|_| LowSpaceFailure::IoError)?;
    let mut stage =
        tempfile::NamedTempFile::new_in(&parent).map_err(|_| LowSpaceFailure::IoError)?;
    let mut crc = 0u32;
    let res = (|| -> Result<(), LowSpaceFailure> {
        src.seek(SeekFrom::Start(m.data_offset))
            .map_err(|_| LowSpaceFailure::IoError)?;
        let out = stage.as_file_mut();
        let mut remaining = m.size;
        while remaining > 0 {
            let to_read = (buf.len() as u64).min(remaining) as usize;
            src.read_exact(&mut buf[..to_read])
                .map_err(|_| LowSpaceFailure::IoError)?;
            crc = crc32_update(crc, &buf[..to_read]);
            out.write_all(&buf[..to_read]).map_err(map_write_io_err)?;
            remaining -= to_read as u64;
        }
        out.sync_all().map_err(map_write_io_err)?;
        Ok(())
    })();
    res?;
    stage.persist_noclobber(&target).map_err(|e| {
        if e.error.kind() == io::ErrorKind::AlreadyExists {
            LowSpaceFailure::OverwriteConflict
        } else {
            LowSpaceFailure::IoError
        }
    })?;
    verify_file_crc32_nofollow(&target, m.size, crc)?;
    Ok((1, m.size, Some(parent)))
}

/// Extracts a ZIP/ZIP64 archive (STORE, DEFLATE via `zlib-rs`, BZIP2, LZMA, ZSTD,
/// ZipCrypto, WinZip AE-1/AE-2) with **true in-place tail truncation**, saved tail
/// backup for `restore_zip_from_tail`, dual-slot journaling, a single streaming reader,
/// and `O_NOFOLLOW` CRC-32 read-back verification before every `ftruncate`.
pub fn extract_zip_lowspace(
    archive_path: &Path,
    dest_dir: &Path,
    password: Option<&[u8]>,
    delete_after: bool,
    limits: &LowSpaceLimits,
) -> Result<LowSpaceSummary, LowSpaceFailure> {
    extract_zip_lowspace_with_journal(archive_path, dest_dir, None, password, delete_after, limits)
}

pub fn extract_zip_lowspace_with_journal(
    archive_path: &Path,
    dest_dir: &Path,
    journal_dir: Option<&Path>,
    password: Option<&[u8]>,
    delete_after: bool,
    limits: &LowSpaceLimits,
) -> Result<LowSpaceSummary, LowSpaceFailure> {
    fs::create_dir_all(dest_dir).map_err(|_| LowSpaceFailure::IoError)?;
    let trunc_file = if journal_dir.is_some() {
        lock_source(archive_path)?
    } else {
        open_nofollow_read(archive_path)?
    };
    let original_size = trunc_file
        .metadata()
        .map_err(|_| LowSpaceFailure::IoError)?
        .len();
    if journal_dir.is_some() {
        still_source(&trunc_file, archive_path, original_size)?;
    }
    let ZipInspection {
        units,
        cd,
        requires_password,
        ..
    } = inspect_zip_units(
        trunc_file
            .try_clone()
            .map_err(|_| LowSpaceFailure::IoError)?,
        limits,
    )
    .map_err(|(f, _)| f)?;
    if requires_password && password.is_none_or(|p| p.is_empty()) {
        return Err(LowSpaceFailure::PasswordRequired);
    }

    preflight_outputs(
        dest_dir,
        units.iter().map(|u| (u.relative_path.as_str(), u.is_dir)),
    )?;

    // Save the original Central Directory / EOCD tail before any destructive truncation.
    let saved_tail = if let Some(jdir) = journal_dir {
        if load_journal_state(jdir, archive_path)?.is_some() {
            return Err(LowSpaceFailure::JournalCorrupt);
        }
        Some(save_tail_bytes(jdir, archive_path, &cd.tail_bytes)?)
    } else {
        None
    };

    let mut cut_started = false;
    let result = (|| -> Result<LowSpaceSummary, LowSpaceFailure> {
        let (src_dev, src_ino) = file_identity(&trunc_file);

        let block = fs_block_size(dest_dir);
        let mut archive = ZipArchive::new(
            trunc_file
                .try_clone()
                .map_err(|_| LowSpaceFailure::IoError)?,
        )
        .map_err(|_| LowSpaceFailure::BadFormat)?;
        let mut buf = vec![0u8; IO_BUFFER_SIZE];
        let mut retained = units.len();
        let mut files_extracted = 0u64;
        let mut bytes_extracted = 0u64;
        let mut verified_files = 0u64;
        let mut batches_committed = 0u64;
        let mut current_size = original_size;
        let mut seq = 0u64;

        // Track tail backup metadata for journal recovery.
        let tail_sha = saved_tail.as_ref().map(|(_, s)| s.clone());
        let tail_path_str = saved_tail
            .as_ref()
            .map(|(p, _)| p.to_string_lossy().into_owned());

        // Write initial journal snapshot before first truncation.
        if let Some(jdir) = journal_dir {
            seq += 1;
            write_journal_state(
                jdir,
                archive_path,
                LowSpaceJournalState {
                    version: JOURNAL_VERSION,
                    seq,
                    format: LowSpaceFormat::Zip,
                    archive_path: archive_path.to_string_lossy().into_owned(),
                    dest_dir: dest_dir.to_string_lossy().into_owned(),
                    source_dev: src_dev,
                    source_ino: src_ino,
                    original_size_bytes: original_size,
                    current_size_bytes: current_size,
                    remaining_entries: retained as u64,
                    files_extracted,
                    bytes_extracted,
                    bytes_reclaimed: 0,
                    tail_sha256: tail_sha.clone(),
                    tail_file: tail_path_str.clone(),
                    payload_sha256: String::new(),
                },
            )?;
        }

        while retained > 0 {
            let batch_start = retained
                - batch_count(
                    units[..retained].iter().rev().map(|u| u.uncompressed_size),
                    block,
                );
            let boundary = units[batch_start].header_start;
            let batch = &units[batch_start..retained];
            let mut dirty_dirs = HashSet::new();
            // Single streaming reader: keep the original central directory index in
            // memory across cuts. Reopening the file fails after the first batch.
            let mut verified_results = Vec::with_capacity(batch.len());
            for u in batch.iter().rev() {
                let (count, bytes, dir) =
                    extract_one_zip_unit(&mut archive, u, dest_dir, password, limits, &mut buf)?;
                if let Some(dir) = dir {
                    dirty_dirs.insert(dir);
                }
                verified_results.push((count, bytes));
            }
            sync_output_tree(&dirty_dirs, dest_dir)?;

            // An absent journal means ordinary extraction, not a destructive
            // session; never strand a truncated ZIP without its directory backup.
            if saved_tail.is_some() {
                still_source(&trunc_file, archive_path, current_size)?;
                cut_started = true;
                trunc_file
                    .set_len(boundary)
                    .map_err(|_| LowSpaceFailure::IoError)?;
                trunc_file
                    .sync_all()
                    .map_err(|_| LowSpaceFailure::IoError)?;
                current_size = boundary;
            }

            retained = batch_start;
            batches_committed += 1;
            for (cnt, bytes) in verified_results {
                files_extracted += cnt;
                verified_files += cnt;
                bytes_extracted = bytes_extracted.saturating_add(bytes);
            }

            if let Some(jdir) = journal_dir {
                seq += 1;
                write_journal_state(
                    jdir,
                    archive_path,
                    LowSpaceJournalState {
                        version: JOURNAL_VERSION,
                        seq,
                        format: LowSpaceFormat::Zip,
                        archive_path: archive_path.to_string_lossy().into_owned(),
                        dest_dir: dest_dir.to_string_lossy().into_owned(),
                        source_dev: src_dev,
                        source_ino: src_ino,
                        original_size_bytes: original_size,
                        current_size_bytes: current_size,
                        remaining_entries: retained as u64,
                        files_extracted,
                        bytes_extracted,
                        bytes_reclaimed: original_size.saturating_sub(current_size),
                        tail_sha256: tail_sha.clone(),
                        tail_file: tail_path_str.clone(),
                        payload_sha256: String::new(),
                    },
                )?;
            }
        }

        drop(archive);
        let mut deleted = false;
        if current_size == 0 && delete_after && saved_tail.is_some() {
            still_source(&trunc_file, archive_path, current_size)?;
            deleted = fs::remove_file(archive_path).is_ok();
        }
        if !deleted && retained == 0 && saved_tail.is_some() {
            still_source(&trunc_file, archive_path, current_size)?;
            let mut writer = &trunc_file;
            writer
                .seek(SeekFrom::Start(0))
                .map_err(|_| LowSpaceFailure::IoError)?;
            let mut empty = [0u8; 22];
            empty[..4].copy_from_slice(b"PK\x05\x06");
            writer
                .write_all(&empty)
                .map_err(|_| LowSpaceFailure::IoError)?;
            trunc_file
                .set_len(22)
                .map_err(|_| LowSpaceFailure::IoError)?;
            trunc_file
                .sync_all()
                .map_err(|_| LowSpaceFailure::IoError)?;
            current_size = 22;
        }
        if let Some(jdir) = journal_dir {
            clear_journal(jdir, archive_path);
        }
        Ok(LowSpaceSummary {
            files_extracted,
            bytes_extracted,
            bytes_reclaimed: original_size.saturating_sub(if deleted { 0 } else { current_size }),
            verified_files,
            batches_committed,
            deleted_empty_archive: deleted,
            tail_backup_path: None,
        })
    })();
    // A rejected password or failed write can be retried if the source was
    // never cut; after any cut, retain the only recovery records.
    if result.is_err()
        && !cut_started
        && still_source(&trunc_file, archive_path, original_size).is_ok()
        && let Some(jdir) = journal_dir
    {
        clear_journal(jdir, archive_path);
    }
    result
}

fn extract_one_zip_unit(
    archive: &mut ZipArchive<File>,
    u: &ZipUnit,
    dest_dir: &Path,
    pw_slice: Option<&[u8]>,
    limits: &LowSpaceLimits,
    buf: &mut [u8],
) -> Result<(u64, u64, Option<PathBuf>), LowSpaceFailure> {
    if u.is_dir {
        if !u.relative_path.is_empty() {
            let target = safe_join(dest_dir, &u.relative_path)?;
            fs::create_dir_all(&target).map_err(|_| LowSpaceFailure::IoError)?;
            return Ok((0, 0, Some(target)));
        }
        return Ok((0, 0, None));
    }

    let mut entry = match pw_slice {
        Some(pw) if !pw.is_empty() => archive.by_index_decrypt(u.index, pw),
        _ => archive.by_index(u.index),
    }
    .map_err(|e| match e {
        ZipError::InvalidPassword => LowSpaceFailure::WrongPassword,
        ZipError::UnsupportedArchive(_) => LowSpaceFailure::UnsupportedMethod,
        _ => LowSpaceFailure::VerifyFailed,
    })?;

    let target = safe_join(dest_dir, &u.relative_path)?;
    if target.exists() {
        return Err(LowSpaceFailure::OverwriteConflict);
    }
    let parent = target
        .parent()
        .ok_or(LowSpaceFailure::UnsafePath)?
        .to_path_buf();
    fs::create_dir_all(&parent).map_err(|_| LowSpaceFailure::IoError)?;
    let mut stage =
        tempfile::NamedTempFile::new_in(&parent).map_err(|_| LowSpaceFailure::IoError)?;
    let mut written_crc = 0u32;
    let copy_res = (|| -> Result<u64, LowSpaceFailure> {
        let out = stage.as_file_mut();
        let mut written = 0u64;
        loop {
            let n = entry.read(buf).map_err(|e| {
                if u.encrypted {
                    LowSpaceFailure::WrongPassword
                } else if e.kind() == io::ErrorKind::StorageFull {
                    LowSpaceFailure::InsufficientSpace
                } else {
                    LowSpaceFailure::VerifyFailed
                }
            })?;
            if n == 0 {
                break;
            }
            written = written.saturating_add(n as u64);
            if written > u.uncompressed_size || written > limits.max_entry_bytes {
                return Err(LowSpaceFailure::RatioLimitExceeded);
            }
            written_crc = crc32_update(written_crc, &buf[..n]);
            out.write_all(&buf[..n]).map_err(map_write_io_err)?;
        }
        if written != u.uncompressed_size {
            return Err(if u.encrypted {
                LowSpaceFailure::WrongPassword
            } else {
                LowSpaceFailure::VerifyFailed
            });
        }
        out.sync_all().map_err(map_write_io_err)?;
        Ok(written)
    })();

    let written = match copy_res {
        Ok(w) => w,
        Err(fail) => {
            // The owned temporary is removed by RAII.
            return Err(fail);
        }
    };
    stage.persist_noclobber(&target).map_err(|e| {
        if e.error.kind() == io::ErrorKind::AlreadyExists {
            LowSpaceFailure::OverwriteConflict
        } else {
            LowSpaceFailure::IoError
        }
    })?;

    // AE-2 sets declared header CRC to 0; in that case verify against the CRC captured during decrypt.
    let expected_crc = if u.encrypted && u.declared_crc32 == 0 {
        written_crc
    } else {
        u.declared_crc32
    };
    verify_file_crc32_nofollow(&target, written, expected_crc)?;
    Ok((1, written, Some(parent)))
}

/// Source-preserving compressed TAR extraction for explicit ordinary-mode callers.
/// Never punches blocks from a stateful compressed stream. The legacy API name
/// is retained for callers; requests that require incremental reclaim fail closed.
pub fn extract_compressed_tar_punch_hole(
    archive_path: &Path,
    dest_dir: &Path,
    delete_after: bool,
    limits: &LowSpaceLimits,
) -> Result<LowSpaceSummary, LowSpaceFailure> {
    if limits.require_punch_hole {
        return Err(LowSpaceFailure::UnsupportedMethod);
    }
    fs::create_dir_all(dest_dir).map_err(|_| LowSpaceFailure::IoError)?;
    let fmt = format::detect(archive_path)
        .map(LowSpaceFormat::from)
        .map_err(|_| LowSpaceFailure::NotZip)?;
    let mut source = open_nofollow_read(archive_path)?;
    let reader = source.try_clone().map_err(|_| LowSpaceFailure::IoError)?;
    let original_size = reader
        .metadata()
        .map_err(|_| LowSpaceFailure::IoError)?
        .len();
    let decoder: Box<dyn Read> = match fmt {
        LowSpaceFormat::TarGz => Box::new(crate::io_util::FuseErrorReader::new(
            flate2::read::MultiGzDecoder::new(reader),
        )),
        LowSpaceFormat::TarBz2 => Box::new(crate::io_util::FuseErrorReader::new(
            bzip2::read::MultiBzDecoder::new(reader),
        )),
        LowSpaceFormat::TarXz => Box::new(crate::io_util::FuseErrorReader::new(
            lzma_rust2::XzReader::new_mem_limit(reader, true, 128 * 1024),
        )),
        LowSpaceFormat::TarZst => {
            let mut z =
                zstd::stream::read::Decoder::new(reader).map_err(|_| LowSpaceFailure::BadFormat)?;
            z.window_log_max(25)
                .map_err(|_| LowSpaceFailure::BadFormat)?;
            Box::new(crate::io_util::FuseErrorReader::new(z))
        }
        LowSpaceFormat::TarLz4 => Box::new(crate::io_util::FuseErrorReader::new(
            lz4_flex::frame::FrameDecoder::new(reader),
        )),
        _ => return Err(LowSpaceFailure::NotZip),
    };

    let mut archive = tar::Archive::new(decoder);
    let mut seen = HashSet::new();
    let mut seen_dirs = HashSet::new();
    let mut dirty_dirs = HashSet::new();
    let mut files_extracted = 0u64;
    let mut bytes_extracted = 0u64;
    let mut verified_files = 0u64;
    let mut buf = vec![0u8; IO_BUFFER_SIZE];

    let entries = archive.entries().map_err(|_| LowSpaceFailure::BadFormat)?;
    for (i, entry_res) in entries.enumerate() {
        if i as u64 >= limits.max_entries {
            return Err(LowSpaceFailure::RatioLimitExceeded);
        }
        let mut entry = entry_res.map_err(|_| LowSpaceFailure::BadFormat)?;
        let etype = entry.header().entry_type();
        if etype.is_symlink() || etype.is_hard_link() {
            return Err(LowSpaceFailure::Symlink);
        }
        if etype.is_block_special() || etype.is_character_special() || etype.is_fifo() {
            return Err(LowSpaceFailure::UnsafePath);
        }
        let is_dir = etype.is_dir();
        let raw_path = entry
            .path()
            .map_err(|_| LowSpaceFailure::BadFormat)?
            .to_string_lossy()
            .into_owned();
        let norm = sanitize_relative_path(&raw_path, is_dir).ok_or(LowSpaceFailure::UnsafePath)?;
        register_path_collision(&mut seen, &mut seen_dirs, &norm, is_dir)?;
        if is_dir {
            if !norm.is_empty() {
                let target = safe_join(dest_dir, &norm)?;
                fs::create_dir_all(&target).map_err(|_| LowSpaceFailure::IoError)?;
                dirty_dirs.insert(target);
            }
            continue;
        }
        let size = entry
            .header()
            .size()
            .map_err(|_| LowSpaceFailure::BadFormat)?;
        if size > limits.max_entry_bytes {
            return Err(LowSpaceFailure::RatioLimitExceeded);
        }

        let target = safe_join(dest_dir, &norm)?;
        if target.exists() {
            return Err(LowSpaceFailure::OverwriteConflict);
        }
        let dir = target
            .parent()
            .ok_or(LowSpaceFailure::UnsafePath)?
            .to_path_buf();
        fs::create_dir_all(&dir).map_err(|_| LowSpaceFailure::IoError)?;
        let mut stage =
            tempfile::NamedTempFile::new_in(&dir).map_err(|_| LowSpaceFailure::IoError)?;
        let mut crc = 0u32;
        let mut written = 0u64;
        let copy_res = (|| -> Result<(), LowSpaceFailure> {
            let out = stage.as_file_mut();
            loop {
                let n = entry
                    .read(&mut buf)
                    .map_err(|_| LowSpaceFailure::VerifyFailed)?;
                if n == 0 {
                    break;
                }
                written = written.saturating_add(n as u64);
                if written > limits.max_entry_bytes
                    || bytes_extracted.saturating_add(written) > limits.max_total_bytes
                {
                    return Err(LowSpaceFailure::RatioLimitExceeded);
                }
                check_ratio(original_size, bytes_extracted.saturating_add(written), limits)?;
                crc = crc32_update(crc, &buf[..n]);
                out.write_all(&buf[..n]).map_err(map_write_io_err)?;
            }
            if written != size {
                return Err(LowSpaceFailure::VerifyFailed);
            }
            out.sync_all().map_err(map_write_io_err)?;
            Ok(())
        })();
        copy_res?;
        stage.persist_noclobber(&target).map_err(|e| {
            if e.error.kind() == io::ErrorKind::AlreadyExists {
                LowSpaceFailure::OverwriteConflict
            } else {
                LowSpaceFailure::IoError
            }
        })?;
        verify_file_crc32_nofollow(&target, written, crc)?;
        dirty_dirs.insert(dir);
        files_extracted += 1;
        verified_files += 1;
        bytes_extracted = bytes_extracted.saturating_add(written);
    }

    sync_output_tree(&dirty_dirs, dest_dir)?;
    if files_extracted == 0 && dirty_dirs.is_empty() {
        return Err(LowSpaceFailure::Empty);
    }
    // Consume decoder trailers, including integrity checks, before optional deletion.
    // A nonzero tail may be another TAR: it has not been extracted.
    let mut decoder = archive.into_inner();
    let mut trailer_bytes = 0u64;
    loop {
        let n = decoder
            .read(&mut buf)
            .map_err(|_| LowSpaceFailure::VerifyFailed)?;
        if n == 0 {
            break;
        }
        trailer_bytes = trailer_bytes.saturating_add(n as u64);
        if trailer_bytes > 1024 * 1024 || buf[..n].iter().any(|&b| b != 0) {
            return Err(LowSpaceFailure::BadFormat);
        }
    }
    drop(decoder);
    let deleted = if delete_after {
        still_source(&source, archive_path, original_size)?;
        if source
            .stream_position()
            .map_err(|_| LowSpaceFailure::IoError)?
            != original_size
        {
            return Err(LowSpaceFailure::BadFormat);
        }
        fs::remove_file(archive_path).is_ok()
    } else {
        false
    };
    Ok(LowSpaceSummary {
        files_extracted,
        bytes_extracted,
        bytes_reclaimed: if deleted { original_size } else { 0 },
        verified_files,
        batches_committed: 1,
        deleted_empty_archive: deleted,
        tail_backup_path: None,
    })
}

/// Dispatches low-space extraction by detected archive format.
pub fn extract_lowspace_auto(
    archive_path: &Path,
    dest_dir: &Path,
    journal_dir: Option<&Path>,
    password: Option<&[u8]>,
    delete_after: bool,
    limits: &LowSpaceLimits,
) -> Result<LowSpaceSummary, LowSpaceFailure> {
    let fmt = format::detect(archive_path)
        .map(LowSpaceFormat::from)
        .map_err(|_| LowSpaceFailure::NotZip)?;
    match fmt {
        LowSpaceFormat::Zip => extract_zip_lowspace_with_journal(
            archive_path,
            dest_dir,
            journal_dir,
            password,
            delete_after,
            limits,
        ),
        LowSpaceFormat::Tar => extract_tar_backward_with_journal(
            archive_path,
            dest_dir,
            journal_dir,
            delete_after,
            limits,
        ),
        LowSpaceFormat::TarGz
        | LowSpaceFormat::TarBz2
        | LowSpaceFormat::TarXz
        | LowSpaceFormat::TarZst
        | LowSpaceFormat::TarLz4 => {
            extract_compressed_tar_punch_hole(archive_path, dest_dir, delete_after, limits)
        }
        LowSpaceFormat::SevenZ | LowSpaceFormat::Rar => {
            if limits.require_punch_hole {
                Err(LowSpaceFailure::SolidArchiveUnsupported)
            } else {
                extract_solid_with_cleanup(
                    fmt,
                    archive_path,
                    dest_dir,
                    password,
                    delete_after,
                    limits,
                )
            }
        }
        LowSpaceFormat::Unknown => Err(LowSpaceFailure::NotZip),
    }
}

// ---------------------------------------------------------------------------
// Stream checkpoint index (for multi-hundred-MiB compressed streams)
// ---------------------------------------------------------------------------

/// A single resumable/verifiable checkpoint inside a large compressed stream.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct StreamCheckpoint {
    pub input_offset: u64,
    pub output_offset: u64,
    pub crc32_so_far: u32,
    pub window_sha256: String,
}

/// Persisted checkpoint table for large `DEFLATE` / `LZMA2` / `zstd` streams.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StreamCheckpointIndex {
    pub version: u32,
    pub format: LowSpaceFormat,
    pub archive_path: String,
    pub total_input_bytes: u64,
    pub checkpoints: Vec<StreamCheckpoint>,
}

impl StreamCheckpointIndex {
    pub fn new(format: LowSpaceFormat, archive_path: &Path, total_input_bytes: u64) -> Self {
        Self {
            version: 1,
            format,
            archive_path: archive_path.to_string_lossy().into_owned(),
            total_input_bytes,
            checkpoints: Vec::new(),
        }
    }

    /// Appends a checkpoint after validating strict monotonic progression.
    pub fn push_checked(&mut self, cp: StreamCheckpoint) -> Result<(), LowSpaceFailure> {
        if cp.input_offset > self.total_input_bytes {
            return Err(LowSpaceFailure::BadFormat);
        }
        if let Some(last) = self.checkpoints.last()
            && (cp.input_offset < last.input_offset || cp.output_offset <= last.output_offset)
        {
            return Err(LowSpaceFailure::BadFormat);
        }
        self.checkpoints.push(cp);
        Ok(())
    }

    /// Finds the latest checkpoint whose output offset is `<= target_output`.
    pub fn latest_at_or_before(&self, target_output: u64) -> Option<&StreamCheckpoint> {
        self.checkpoints
            .iter()
            .rev()
            .find(|cp| cp.output_offset <= target_output)
    }

    pub fn save_atomic(&self, path: &Path) -> Result<(), LowSpaceFailure> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).map_err(|_| LowSpaceFailure::IoError)?;
        }
        let tmp = path.with_extension("kckpt.tmp");
        let bytes = serde_json::to_vec(self).map_err(|_| LowSpaceFailure::IoError)?;
        {
            let mut f = File::create(&tmp).map_err(|_| LowSpaceFailure::IoError)?;
            f.write_all(&bytes).map_err(|_| LowSpaceFailure::IoError)?;
            f.sync_all().map_err(|_| LowSpaceFailure::IoError)?;
        }
        fs::rename(&tmp, path).map_err(|_| LowSpaceFailure::IoError)?;
        Ok(())
    }

    pub fn load_checked(path: &Path) -> Result<Self, LowSpaceFailure> {
        let raw = fs::read(path).map_err(|_| LowSpaceFailure::JournalCorrupt)?;
        let idx: Self =
            serde_json::from_slice(&raw).map_err(|_| LowSpaceFailure::JournalCorrupt)?;
        if idx.version != 1 {
            return Err(LowSpaceFailure::JournalCorrupt);
        }
        let mut prev: Option<&StreamCheckpoint> = None;
        for cp in &idx.checkpoints {
            if cp.input_offset > idx.total_input_bytes {
                return Err(LowSpaceFailure::JournalCorrupt);
            }
            if let Some(p) = prev
                && (cp.input_offset < p.input_offset || cp.output_offset <= p.output_offset)
            {
                return Err(LowSpaceFailure::JournalCorrupt);
            }
            prev = Some(cp);
        }
        Ok(idx)
    }
}

/// Sliding history window size defined by RFC 1951 (32 KiB).
pub const DEFLATE_WINDOW_BYTES: usize = 32 * 1024;

/// Output summary from a checkpointed DEFLATE decompression pass.
#[derive(Debug, Clone)]
pub struct DeflateCheckpointOutput {
    pub total_in: u64,
    pub total_out: u64,
    pub crc32: u32,
    pub checkpoints_written: usize,
}

/// Decodes a zlib/DEFLATE stream while capturing verified 32 KiB sliding-window
/// checkpoints (`StreamCheckpointIndex` + `<checkpoint_dir>/win-<output_offset>.bin`)
/// every `checkpoint_interval_bytes`.
pub fn decompress_deflate_with_checkpoints<R: Read, W: Write>(
    mut input: R,
    mut output: W,
    zlib_header: bool,
    archive_path: &Path,
    checkpoint_dir: &Path,
    checkpoint_interval_bytes: u64,
    total_input_bytes: u64,
) -> Result<(DeflateCheckpointOutput, StreamCheckpointIndex), LowSpaceFailure> {
    fs::create_dir_all(checkpoint_dir).map_err(|_| LowSpaceFailure::IoError)?;
    let interval = checkpoint_interval_bytes.max(DEFLATE_WINDOW_BYTES as u64);
    let mut decomp = flate2::Decompress::new(zlib_header);
    let mut in_buf = vec![0u8; IO_BUFFER_SIZE];
    let mut out_buf = vec![0u8; IO_BUFFER_SIZE];
    let mut window = Vec::with_capacity(DEFLATE_WINDOW_BYTES);
    let mut index = StreamCheckpointIndex::new(
        if zlib_header {
            LowSpaceFormat::Zip
        } else {
            LowSpaceFormat::TarGz
        },
        archive_path,
        total_input_bytes,
    );
    let mut in_pos = 0usize;
    let mut in_len = 0usize;
    let mut eof = false;
    let mut crc = 0u32;
    let mut last_ckpt_out = 0u64;

    loop {
        if in_pos >= in_len && !eof {
            in_len = input
                .read(&mut in_buf)
                .map_err(|_| LowSpaceFailure::IoError)?;
            in_pos = 0;
            if in_len == 0 {
                eof = true;
            }
        }
        let before_in = decomp.total_in();
        let before_out = decomp.total_out();
        let status = decomp
            .decompress(
                &in_buf[in_pos..in_len],
                &mut out_buf,
                flate2::FlushDecompress::None,
            )
            .map_err(|_| LowSpaceFailure::VerifyFailed)?;
        let consumed = (decomp.total_in() - before_in) as usize;
        let produced = (decomp.total_out() - before_out) as usize;
        in_pos += consumed;

        if produced > 0 {
            let chunk = &out_buf[..produced];
            output
                .write_all(chunk)
                .map_err(|_| LowSpaceFailure::IoError)?;
            crc = crc32_update(crc, chunk);

            // Maintain trailing 32 KiB RFC 1951 sliding window.
            if chunk.len() >= DEFLATE_WINDOW_BYTES {
                window.clear();
                window.extend_from_slice(&chunk[chunk.len() - DEFLATE_WINDOW_BYTES..]);
            } else {
                let overflow = (window.len() + chunk.len()).saturating_sub(DEFLATE_WINDOW_BYTES);
                if overflow > 0 {
                    window.drain(0..overflow);
                }
                window.extend_from_slice(chunk);
            }

            let cur_out = decomp.total_out();
            if cur_out.saturating_sub(last_ckpt_out) >= interval {
                let win_sha = sha256_hex(&window);
                let win_file = checkpoint_dir.join(format!("win-{cur_out}.bin"));
                let win_tmp = checkpoint_dir.join(format!("win-{cur_out}.bin.tmp"));
                {
                    let mut wf = File::create(&win_tmp).map_err(|_| LowSpaceFailure::IoError)?;
                    wf.write_all(&window)
                        .map_err(|_| LowSpaceFailure::IoError)?;
                    wf.sync_all().map_err(|_| LowSpaceFailure::IoError)?;
                }
                fs::rename(&win_tmp, &win_file).map_err(|_| LowSpaceFailure::IoError)?;
                index.push_checked(StreamCheckpoint {
                    input_offset: decomp.total_in().min(total_input_bytes),
                    output_offset: cur_out,
                    crc32_so_far: crc,
                    window_sha256: win_sha,
                })?;
                last_ckpt_out = cur_out;
            }
        }

        if status == flate2::Status::StreamEnd {
            break;
        }
        if consumed == 0 && produced == 0 && eof {
            return Err(LowSpaceFailure::VerifyFailed);
        }
    }

    let idx_path = checkpoint_dir.join("stream.ckpt.json");
    index.save_atomic(&idx_path)?;
    let summary = DeflateCheckpointOutput {
        total_in: decomp.total_in(),
        total_out: decomp.total_out(),
        crc32: crc,
        checkpoints_written: index.checkpoints.len(),
    };
    Ok((summary, index))
}

/// Verifies that a persisted 32 KiB sliding-window file matches its recorded SHA-256.
pub fn verify_deflate_checkpoint_window(
    checkpoint_dir: &Path,
    cp: &StreamCheckpoint,
) -> Result<(), LowSpaceFailure> {
    let win_file = checkpoint_dir.join(format!("win-{}.bin", cp.output_offset));
    let bytes = fs::read(&win_file).map_err(|_| LowSpaceFailure::JournalCorrupt)?;
    if bytes.len() > DEFLATE_WINDOW_BYTES || sha256_hex(&bytes) != cp.window_sha256 {
        return Err(LowSpaceFailure::JournalCorrupt);
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// Native 7z / RAR extraction with password zeroization & optional cleanup
// ---------------------------------------------------------------------------

/// Extracts a 7z or RAR archive using KArchiver's native `zesven` / `rars` backends
/// with enforced safety limits, zeroized password memory, and optional archive
/// deletion after full extraction succeeds.
///
/// Solid 7z/RAR streams cannot be tail-truncated in place, so callers must explicitly
/// opt out of `require_punch_hole` when invoking via `extract_lowspace_auto`.
pub fn extract_solid_with_cleanup(
    fmt: LowSpaceFormat,
    archive_path: &Path,
    dest_dir: &Path,
    password: Option<&[u8]>,
    delete_after: bool,
    limits: &LowSpaceLimits,
) -> Result<LowSpaceSummary, LowSpaceFailure> {
    fs::create_dir_all(dest_dir).map_err(|_| LowSpaceFailure::IoError)?;
    if fs::read_dir(dest_dir)
        .map_err(|_| LowSpaceFailure::IoError)?
        .next()
        .is_some()
    {
        return Err(LowSpaceFailure::OverwriteConflict);
    }
    let source = open_nofollow_read(archive_path)?;
    let original_size = source
        .metadata()
        .map_err(|_| LowSpaceFailure::IoError)?
        .len();
    let backend_limits = crate::io_util::Limits {
        max_entries: limits.max_entries.min(usize::MAX as u64) as usize,
        max_entry_size: limits.max_entry_bytes,
        max_total_size: limits.max_total_bytes,
        max_compression_ratio: limits.max_compression_ratio.max(1.0) as u64,
        ..crate::io_util::Limits::default()
    };

    let pw_str = std::str::from_utf8(password.unwrap_or_default())
        .map_err(|_| LowSpaceFailure::WrongPassword)?;
    let res = match fmt {
        LowSpaceFormat::SevenZ => crate::backend::sevenz::extract_with_password(
            archive_path,
            dest_dir,
            &backend_limits,
            pw_str,
        ),
        LowSpaceFormat::Rar => crate::backend::rar::extract_with_password(
            archive_path,
            dest_dir,
            &backend_limits,
            pw_str,
        ),
        _ => return Err(LowSpaceFailure::NotZip),
    };

    res.map_err(|e| {
        let msg = e.to_string().to_ascii_lowercase();
        if msg.contains("password") || msg.contains("decrypt") || msg.contains("wrong key") {
            if password.is_none_or(|p| p.is_empty()) {
                LowSpaceFailure::PasswordRequired
            } else {
                LowSpaceFailure::WrongPassword
            }
        } else if msg.contains("cancel") {
            LowSpaceFailure::Cancelled
        } else if msg.contains("limit") || msg.contains("ratio") || msg.contains("bomb") {
            LowSpaceFailure::RatioLimitExceeded
        } else {
            LowSpaceFailure::VerifyFailed
        }
    })?;

    let mut files_extracted = 0u64;
    let mut bytes_extracted = 0u64;
    let mut dirty_dirs = HashSet::new();
    for entry in walkdir::WalkDir::new(dest_dir) {
        let entry = entry.map_err(|_| LowSpaceFailure::IoError)?;
        if entry.file_type().is_file() {
            let output = open_nofollow_read(entry.path())?;
            let len = output
                .metadata()
                .map_err(|_| LowSpaceFailure::IoError)?
                .len();
            output.sync_all().map_err(|_| LowSpaceFailure::IoError)?;
            files_extracted += 1;
            bytes_extracted = bytes_extracted.saturating_add(len);
        } else if entry.file_type().is_dir() {
            dirty_dirs.insert(entry.into_path());
        }
    }
    sync_output_tree(&dirty_dirs, dest_dir)?;
    let deleted = if delete_after {
        still_source(&source, archive_path, original_size)?;
        fs::remove_file(archive_path).is_ok()
    } else {
        false
    };
    Ok(LowSpaceSummary {
        files_extracted,
        bytes_extracted,
        bytes_reclaimed: if deleted { original_size } else { 0 },
        verified_files: files_extracted,
        batches_committed: 1,
        deleted_empty_archive: deleted,
        tail_backup_path: None,
    })
}

// ---------------------------------------------------------------------------
// Split / multi-volume logical reader (zero-merge Seek + Read across parts)
// ---------------------------------------------------------------------------

/// Threshold above which uncompressed entries are eligible for chunked tail extraction.
pub const STREAM_THRESHOLD_BYTES: u64 = 512 * 1024 * 1024;
/// Chunk size used when streaming oversized uncompressed entries from the tail backwards.
pub const STREAM_CHUNK_BYTES: u64 = 256 * 1024 * 1024;

/// A single contiguous volume belonging to a split archive set.
#[derive(Debug, Clone)]
pub struct SplitVolumePart {
    pub path: PathBuf,
    pub logical_start: u64,
    pub len: u64,
}

/// Discovers ordered multi-volume sets for either:
/// - numbered splits (`.001`, `.002`, ...), or
/// - native split ZIP sets (`.z01`, `.z02`, ..., `.zip`).
///
/// Returns `Ok(parts)` with cumulative logical offsets when at least 2 parts exist,
/// or `Ok(vec![single])` for a standalone file.
pub fn discover_split_volumes(path: &Path) -> Result<Vec<SplitVolumePart>, LowSpaceFailure> {
    let name = path
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or(LowSpaceFailure::BadFormat)?;
    let parent = path.parent().unwrap_or_else(|| Path::new("."));

    // Case 1: numbered splits like `archive.zip.001` or `archive.7z.002`.
    if let Some((stem, ext)) = name.rsplit_once('.')
        && ext.len() == 3
        && ext.bytes().all(|b| b.is_ascii_digit())
    {
        let mut parts = Vec::new();
        let mut offset = 0u64;
        for idx in 1u32..=999 {
            let candidate = parent.join(format!("{stem}.{idx:03}"));
            if !candidate.exists() {
                break;
            }
            let len = fs::metadata(&candidate)
                .map_err(|_| LowSpaceFailure::IoError)?
                .len();
            parts.push(SplitVolumePart {
                path: candidate,
                logical_start: offset,
                len,
            });
            offset = offset.saturating_add(len);
        }
        if !parts.is_empty() {
            return Ok(parts);
        }
        return Err(LowSpaceFailure::MultiVolume);
    }

    // Case 2: native split ZIP (`archive.z01`, `archive.z02`, ..., `archive.zip`).
    let lower = name.to_ascii_lowercase();
    let zip_stem = if lower.ends_with(".zip") {
        Some(&name[..name.len() - 4])
    } else if let Some((stem, ext)) = name.rsplit_once('.')
        && ext.len() >= 3
        && ext.to_ascii_lowercase().starts_with('z')
        && ext[1..].bytes().all(|b| b.is_ascii_digit())
    {
        Some(stem)
    } else {
        None
    };

    if let Some(stem) = zip_stem {
        let first_z = parent.join(format!("{stem}.z01"));
        if first_z.exists() {
            let mut parts = Vec::new();
            let mut offset = 0u64;
            for idx in 1u32..=999 {
                let candidate = parent.join(format!("{stem}.z{idx:02}"));
                if !candidate.exists() {
                    break;
                }
                let len = fs::metadata(&candidate)
                    .map_err(|_| LowSpaceFailure::IoError)?
                    .len();
                parts.push(SplitVolumePart {
                    path: candidate,
                    logical_start: offset,
                    len,
                });
                offset = offset.saturating_add(len);
            }
            let tail_zip = parent.join(format!("{stem}.zip"));
            if !tail_zip.exists() {
                return Err(LowSpaceFailure::MultiVolume);
            }
            let len = fs::metadata(&tail_zip)
                .map_err(|_| LowSpaceFailure::IoError)?
                .len();
            parts.push(SplitVolumePart {
                path: tail_zip,
                logical_start: offset,
                len,
            });
            return Ok(parts);
        }
        if !lower.ends_with(".zip") {
            return Err(LowSpaceFailure::MultiVolume);
        }
    }

    let len = fs::metadata(path)
        .map_err(|_| LowSpaceFailure::IoError)?
        .len();
    Ok(vec![SplitVolumePart {
        path: path.to_path_buf(),
        logical_start: 0,
        len,
    }])
}

/// Zero-merge `Read + Seek` view across an ordered multi-volume archive set.
pub struct SplitVolumeReader {
    parts: Vec<SplitVolumePart>,
    total_len: u64,
    pos: u64,
    active_idx: usize,
    active_file: Option<File>,
}

impl SplitVolumeReader {
    pub fn open(parts: Vec<SplitVolumePart>) -> Result<Self, LowSpaceFailure> {
        if parts.is_empty() {
            return Err(LowSpaceFailure::Empty);
        }
        let total_len = parts.iter().fold(0u64, |acc, p| acc.saturating_add(p.len));
        Ok(Self {
            parts,
            total_len,
            pos: 0,
            active_idx: usize::MAX,
            active_file: None,
        })
    }

    pub fn total_len(&self) -> u64 {
        self.total_len
    }

    pub fn part_count(&self) -> usize {
        self.parts.len()
    }

    fn locate_part(&self, offset: u64) -> Option<(usize, u64)> {
        let idx = self.parts.partition_point(|p| p.logical_start <= offset);
        let idx = idx.checked_sub(1)?;
        let part = &self.parts[idx];
        let local = offset.checked_sub(part.logical_start)?;
        if local < part.len {
            Some((idx, local))
        } else {
            None
        }
    }
}

impl Read for SplitVolumeReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() || self.pos >= self.total_len {
            return Ok(0);
        }
        let Some((idx, local_off)) = self.locate_part(self.pos) else {
            return Ok(0);
        };
        if self.active_idx != idx {
            let f = open_nofollow_read(&self.parts[idx].path)
                .map_err(|_| io::Error::other("failed to safely open split volume"))?;
            let actual_len = f.metadata()?.len();
            if actual_len != self.parts[idx].len {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "split volume size changed during read",
                ));
            }
            self.active_file = Some(f);
            self.active_idx = idx;
        }
        let part_len = self.parts[idx].len;
        let max_here = (part_len - local_off).min(buf.len() as u64) as usize;
        let f = self
            .active_file
            .as_mut()
            .ok_or_else(|| io::Error::other("active split volume not opened"))?;
        f.seek(SeekFrom::Start(local_off))?;
        let n = f.read(&mut buf[..max_here])?;
        self.pos = self.pos.saturating_add(n as u64);
        Ok(n)
    }
}

impl Seek for SplitVolumeReader {
    fn seek(&mut self, style: SeekFrom) -> io::Result<u64> {
        let next: i128 = match style {
            SeekFrom::Start(n) => n as i128,
            SeekFrom::End(d) => self.total_len as i128 + d as i128,
            SeekFrom::Current(d) => self.pos as i128 + d as i128,
        };
        if next < 0 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "negative seek position",
            ));
        }
        self.pos = (next as u64).min(self.total_len);
        Ok(self.pos)
    }
}

// ---------------------------------------------------------------------------
// Streamed chunked STORE extraction with progressive tail truncation
// ---------------------------------------------------------------------------

/// Computes the number of chunks required to stream an oversized entry.
pub fn plan_stream_chunks(size: u64, threshold: u64, chunk_size: u64) -> u64 {
    if size < threshold || chunk_size == 0 {
        return 1;
    }
    size.div_ceil(chunk_size)
}

/// Copies a terminal STORE extent in bounded reverse chunks. The raw, journal-less
/// API needs space for the complete output and cuts only after verified publication.
pub fn extract_store_chunked_tail_truncate(
    archive_path: &Path,
    data_offset: u64,
    size: u64,
    target_path: &Path,
    chunk_size: u64,
    expected_crc32: Option<u32>,
) -> Result<(u64, u64), LowSpaceFailure> {
    let eff_chunk = chunk_size.max(64 * 1024);
    let parent = target_path.parent().ok_or(LowSpaceFailure::UnsafePath)?;
    fs::create_dir_all(parent).map_err(|_| LowSpaceFailure::IoError)?;

    let mut archive = lock_source(archive_path)?;
    let orig_len = archive
        .metadata()
        .map_err(|_| LowSpaceFailure::IoError)?
        .len();
    let entry_end = data_offset
        .checked_add(size)
        .ok_or(LowSpaceFailure::BadFormat)?;
    if entry_end != orig_len || size == 0 {
        return Err(LowSpaceFailure::BadFormat);
    }

    still_source(&archive, archive_path, orig_len)?;
    let mut stage =
        tempfile::NamedTempFile::new_in(parent).map_err(|_| LowSpaceFailure::IoError)?;
    let out = stage.as_file_mut();
    out.set_len(size).map_err(|_| LowSpaceFailure::IoError)?;
    let mut buf = vec![0u8; IO_BUFFER_SIZE];
    let mut remaining = size;
    let mut chunks = 0u64;

    while remaining > 0 {
        let take = remaining.min(eff_chunk);
        let chunk_start = remaining - take;
        let src_start = data_offset.saturating_add(chunk_start);

        archive
            .seek(SeekFrom::Start(src_start))
            .map_err(|_| LowSpaceFailure::IoError)?;
        out.seek(SeekFrom::Start(chunk_start))
            .map_err(|_| LowSpaceFailure::IoError)?;

        let mut left = take;
        while left > 0 {
            let n_want = (buf.len() as u64).min(left) as usize;
            archive
                .read_exact(&mut buf[..n_want])
                .map_err(|_| LowSpaceFailure::IoError)?;
            out.write_all(&buf[..n_want])
                .map_err(|_| LowSpaceFailure::IoError)?;
            left -= n_want as u64;
        }
        out.sync_all().map_err(|_| LowSpaceFailure::IoError)?;

        remaining = chunk_start;
        chunks += 1;
    }

    // A raw caller has no transaction journal. Never reclaim a partial member:
    // publish and verify the complete output before the single final cut.
    out.sync_all().map_err(|_| LowSpaceFailure::IoError)?;
    let expected = match expected_crc32 {
        Some(crc) => crc,
        None => {
            archive
                .seek(SeekFrom::Start(data_offset))
                .map_err(|_| LowSpaceFailure::IoError)?;
            let mut left = size;
            let mut crc = 0;
            while left > 0 {
                let want = left.min(buf.len() as u64) as usize;
                archive
                    .read_exact(&mut buf[..want])
                    .map_err(|_| LowSpaceFailure::IoError)?;
                crc = crc32_update(crc, &buf[..want]);
                left -= want as u64;
            }
            crc
        }
    };
    verify_file_crc32_nofollow(stage.path(), size, expected)?;
    stage.persist_noclobber(target_path).map_err(|e| {
        if e.error.kind() == io::ErrorKind::AlreadyExists {
            LowSpaceFailure::OverwriteConflict
        } else {
            LowSpaceFailure::IoError
        }
    })?;
    sync_directory(parent)?;
    still_source(&archive, archive_path, orig_len)?;
    archive
        .set_len(data_offset)
        .map_err(|_| LowSpaceFailure::IoError)?;
    archive.sync_all().map_err(|_| LowSpaceFailure::IoError)?;
    let reclaimed = orig_len.saturating_sub(data_offset);
    Ok((chunks, reclaimed))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn restore_tail_requires_regular_bounded_backup() {
        let dir = tempfile::tempdir().unwrap();
        let backup = dir.path().join("tail");
        fs::write(&backup, [0; 22]).unwrap();
        assert_eq!(read_restore_tail(&backup, 22).unwrap(), vec![0; 22]);
        assert_eq!(
            read_restore_tail(&backup, 21),
            Err(LowSpaceFailure::JournalCorrupt)
        );
        assert_eq!(
            read_restore_tail(dir.path(), 22),
            Err(LowSpaceFailure::JournalCorrupt)
        );
    }

    #[test]
    fn malformed_pax_is_not_silently_ignored() {
        let mut path = None;
        let mut size = None;
        parse_pax_subset(b"11 path=ok\n", &mut path, &mut size).unwrap();
        assert_eq!(path.as_deref(), Some("ok"));
        assert_eq!(
            parse_pax_subset(b"13 size=oops\n", &mut path, &mut size),
            Err(LowSpaceFailure::BadFormat)
        );
        assert_eq!(
            parse_pax_subset(b"11 path=no!", &mut path, &mut size),
            Err(LowSpaceFailure::BadFormat)
        );
    }

    #[test]
    #[cfg(any(target_os = "linux", target_os = "android"))]
    fn rename_no_replace_preserves_both_files_when_target_exists() {
        let temp = tempfile::tempdir().unwrap();
        let source = temp.path().join("stage");
        let target = temp.path().join("output");
        fs::write(&source, b"staged").unwrap();
        fs::write(&target, b"existing").unwrap();
        assert_eq!(rename_no_replace(&source, &target), 1);
        assert_eq!(fs::read(&source).unwrap(), b"staged");
        assert_eq!(fs::read(&target).unwrap(), b"existing");
        fs::remove_file(&target).unwrap();
        assert_eq!(rename_no_replace(&source, &target), 0);
        assert!(!source.exists());
        assert_eq!(fs::read(target).unwrap(), b"staged");
    }

    #[test]
    #[cfg(unix)]
    fn new_output_timestamp_requires_exact_regular_single_link_identity() {
        use std::os::unix::fs::{MetadataExt, symlink};
        use std::time::{Duration, UNIX_EPOCH};

        let temp = tempfile::tempdir().unwrap();
        let staged = temp.path().join("staged");
        let other = temp.path().join("other");
        let link = temp.path().join("link");
        fs::write(&staged, b"data").unwrap();
        fs::write(&other, b"data").unwrap();
        let info = fs::metadata(&staged).unwrap();
        let original_other = fs::metadata(&other).unwrap().modified().unwrap();
        let millis = 1_234_567_890_123;
        let expected = UNIX_EPOCH + Duration::from_millis(millis as u64);
        assert!(set_new_file_mtime(
            &staged,
            info.dev(),
            info.ino(),
            4,
            millis
        ));
        assert_eq!(fs::metadata(&staged).unwrap().modified().unwrap(), expected);
        assert!(!set_new_file_mtime(
            &other,
            info.dev(),
            info.ino(),
            4,
            millis
        ));
        assert_eq!(
            fs::metadata(&other).unwrap().modified().unwrap(),
            original_other
        );
        assert!(!set_new_file_mtime(&staged, info.dev(), info.ino(), 3, 0));
        symlink(&staged, &link).unwrap();
        assert!(!set_new_file_mtime(&link, info.dev(), info.ino(), 4, 0));
        fs::remove_file(&link).unwrap();
        fs::hard_link(&staged, &link).unwrap();
        assert!(!set_new_file_mtime(&staged, info.dev(), info.ino(), 4, 0));
        assert_eq!(fs::metadata(&staged).unwrap().modified().unwrap(), expected);
        assert_eq!(fs::read(staged).unwrap(), b"data");
    }

    #[test]
    fn path_sanitization_blocks_traversal_and_reserved_names() {
        assert!(sanitize_relative_path("../escape.txt", false).is_none());
        assert!(sanitize_relative_path("a/../../b", false).is_none());
        assert!(sanitize_relative_path("/etc/passwd", false).is_none());
        assert!(sanitize_relative_path("C:\\Windows\\win.ini", false).is_none());
        assert!(sanitize_relative_path("dir/CON.txt", false).is_none());
        assert!(sanitize_relative_path("bad<name>.txt", false).is_none());
        assert!(sanitize_relative_path("trailing.", false).is_none());
        assert!(sanitize_relative_path("trailing ", false).is_none());
        assert_eq!(
            sanitize_relative_path("src\\main\\App.kt", false).as_deref(),
            Some("src/main/App.kt")
        );
        assert_eq!(
            sanitize_relative_path(".gitignore", false).as_deref(),
            Some(".gitignore")
        );
    }

    #[test]
    fn crc32_and_sha256_match_standard_vectors() {
        assert_eq!(crc32_digest(b"123456789"), 0xCBF4_3926);
        assert_eq!(
            sha256_hex(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
    }

    #[test]
    fn cluster_rounded_peak_space_simulation_tracks_reclamation() {
        // 3 entries of 10 MiB each; extracted backwards, each reclaims 10 MiB.
        let ten_mb = 10 * 1024 * 1024;
        let units = vec![(ten_mb, ten_mb), (ten_mb, ten_mb), (ten_mb, ten_mb)];
        let peak = simulate_peak_space_bytes(&units, 4096, 3 * ten_mb, 4096);
        assert!(peak > ten_mb);
        assert!(peak < 3 * ten_mb + MIN_RESERVE_BYTES);
    }
}
