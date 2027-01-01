pub(crate) mod molt_codec;
mod molt_index;
use super::edit_target::EditTarget;
#[cfg(feature = "isolated-zip-inspection")]
use super::inspection::edit::Change;
use molt_index::{
    ProtectedIndex, molt_fallback_workspace, molt_parse_plain_header, molt_read_encoded_index,
};

use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{self, BufReader, BufWriter, Cursor, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock, Weak};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use zesven::codec::CodecMethod;
use zesven::crypto::{AesProperties, MAX_NUM_CYCLES_POWER, NoncePolicy};
use zesven::format::header::{StartHeader, find_signature};
use zesven::format::parser::ArchiveHeader;
use zesven::format::property_id;
use zesven::format::streams::{Folder, PackInfo, ResourceLimits, UnpackInfo};
use zesven::streaming::{Crc32Sink, EntryIterator, StreamingArchive, StreamingConfig, TeeSink};
use zesven::write::{EntryMeta, SolidOptions};
use zesven::{ArchivePath, Entry, MemoryLimit, Password, Threads, Timestamp, WriteOptions, Writer};

use crate::backend::collect_sources;
use crate::backend::{
    CompressionOptions, ContentMatch, LevelScale, PreviewEntry, PreviewListing, SourceEntry,
    TestFailure, TestReport, push_test_failure,
};
use crate::content_search::{MAX_SEARCH_MATCHES, Scanner};
use crate::error::{ArchiveError, CANCEL_MARKER, LIMIT_MARKER, Result, classify_io};
use crate::io_util::{
    ArchiveSourceGuard, AtomicFile, CancelReader, ConcatReader, IO_BUF_CAP, LimitState,
    LimitedReader, Limits, PendingOutput, TaskId, apply_dir_mtimes_bottom_up, check_cancelled,
    create_dir_all_checked, current_task, fast_copy, is_cancelled, log_warn, progress_add,
    progress_reset, reject_symlink_ancestors, safe_join, sanitize_entry_name, set_file_mode,
    set_file_mtime,
};

const SEVENZ_MEMORY_LIMIT_BYTES: usize = 256 * 1024 * 1024;
const SEVENZ_WRITE_MIN_MEMORY_BYTES: u64 = 32 * 1024 * 1024;
const SEVENZ_WRITE_MAX_MEMORY_BYTES: u64 = SEVENZ_MEMORY_LIMIT_BYTES as u64;
const SEVENZ_WRITE_FALLBACK_MEMORY_BYTES: u64 = 128 * 1024 * 1024;
const SOLID_MAX_FILES: usize = 128;
const SOLID_MAX_BYTES: u64 = 16 * 1024 * 1024;
const READ_BUF_CAP: usize = 65536;
const LZMA2_DEFAULT_LEVEL: i32 = 5;
const AES_KDF_CYCLES_POWER: u8 = 19;
const AES_KDF_NO_DERIVATION_SENTINEL: u8 = 0x3F;
const AES_SALT_BYTES: usize = 16;
const ENCODED_HEADER_INSPECT_MAX_BYTES: u64 = 4 * 1024 * 1024;
const MAX_PENDING_KDF_NOTICES: usize = 64;

type ArchiveEditLocks = Mutex<HashMap<PathBuf, Weak<Mutex<()>>>>;

static ARCHIVE_EDIT_LOCKS: OnceLock<ArchiveEditLocks> = OnceLock::new();

fn archive_edit_lock(archive: &Path) -> Result<Arc<Mutex<()>>> {
    let key = archive.canonicalize()?;
    let mut locks = ARCHIVE_EDIT_LOCKS
        .get_or_init(Default::default)
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if let Some(lock) = locks.get(&key).and_then(Weak::upgrade) {
        return Ok(lock);
    }
    locks.retain(|_, lock| lock.strong_count() != 0);
    let lock = Arc::new(Mutex::new(()));
    locks.insert(key, Arc::downgrade(&lock));
    Ok(lock)
}

static LAST_KDF_NOTICES: OnceLock<Mutex<HashMap<TaskId, String>>> = OnceLock::new();

fn kdf_notices() -> &'static Mutex<HashMap<TaskId, String>> {
    LAST_KDF_NOTICES.get_or_init(|| Mutex::new(HashMap::new()))
}

pub fn take_kdf_notice_for_task(task_id: TaskId) -> Option<String> {
    let mut guard = match kdf_notices().lock() {
        Ok(g) => g,
        Err(poisoned) => poisoned.into_inner(),
    };
    guard.remove(&task_id)
}

pub fn take_last_kdf_notice() -> Option<String> {
    let tid = current_task();
    let mut guard = match kdf_notices().lock() {
        Ok(g) => g,
        Err(poisoned) => poisoned.into_inner(),
    };
    if let Some(notice) = guard.remove(&tid) {
        return Some(notice);
    }
    if tid == 0
        && let Some(&key) = guard.keys().next()
    {
        return guard.remove(&key);
    }
    None
}

fn set_last_kdf_notice(notice: Option<String>) {
    let tid = current_task();
    let mut guard = match kdf_notices().lock() {
        Ok(g) => g,
        Err(poisoned) => poisoned.into_inner(),
    };
    match notice {
        Some(value) => {
            if guard.len() >= MAX_PENDING_KDF_NOTICES && !guard.contains_key(&tid) {
                guard.clear();
            }
            guard.insert(tid, value);
        }
        None => {
            guard.remove(&tid);
        }
    }
}

fn map_err(e: zesven::Error) -> ArchiveError {
    match e {
        zesven::Error::Cancelled => ArchiveError::Cancelled,
        zesven::Error::PasswordRequired => {
            ArchiveError::password_required("archive requires a password")
        }
        zesven::Error::WrongPassword { .. } => ArchiveError::wrong_password("incorrect password"),
        zesven::Error::ResourceLimitExceeded(msg) => {
            if msg.contains("cycles_power 63") {
                ArchiveError::security(
                    "rejected 7z archive with disabled key derivation (7zAES cycles_power=0x3F / raw password key)",
                )
            } else {
                ArchiveError::limit(msg)
            }
        }
        zesven::Error::PathTraversal { path, .. } => {
            ArchiveError::security(format!("path traversal rejected: {path}"))
        }
        zesven::Error::SymlinkRejected { path, .. } => {
            ArchiveError::security(format!("symlink rejected: {path}"))
        }
        zesven::Error::SymlinkTargetEscape { path, target, .. } => {
            ArchiveError::security(format!("symlink escape: {path} -> {target}"))
        }
        zesven::Error::Io(io_err) => {
            let msg = io_err.to_string();
            if msg.contains(CANCEL_MARKER) {
                ArchiveError::Cancelled
            } else if msg.contains(LIMIT_MARKER) {
                ArchiveError::limit(io_err)
            } else {
                ArchiveError::Io(io_err)
            }
        }
        other => ArchiveError::backend(other),
    }
}

fn map_open_err_pw(e: zesven::Error, have_password: bool) -> ArchiveError {
    match e {
        zesven::Error::PasswordRequired => {
            ArchiveError::password_required("archive header is encrypted")
        }
        zesven::Error::WrongPassword { .. } | zesven::Error::CryptoError(_) => {
            if have_password {
                ArchiveError::wrong_password("incorrect password")
            } else {
                ArchiveError::password_required("archive requires a password")
            }
        }
        zesven::Error::CorruptHeader { .. } if have_password => {
            ArchiveError::wrong_password("incorrect password")
        }
        other => map_err(other),
    }
}

fn password_of(password: &str) -> (Password, bool) {
    if password.is_empty() {
        (Password::new(""), false)
    } else {
        (Password::new(password), true)
    }
}

fn resolve_split_segments(path: &Path) -> Result<Option<Vec<PathBuf>>> {
    let Some(name) = path.file_name().map(|n| n.as_encoded_bytes()) else {
        return Ok(None);
    };
    let Some(dot) = name.iter().rposition(|&b| b == b'.') else {
        return Ok(None);
    };
    let digits = &name[dot + 1..];
    let Some(n) = super::numbered_parts::index(digits) else {
        return Ok(None);
    };
    // Explicit .7z.N can use short indexes; bare .NNN retains its existing
    // minimum width and must start with a positive part number.
    let explicit = dot >= 3 && name[dot - 3..dot].eq_ignore_ascii_case(b".7z");
    if dot == 0 || (!explicit && (digits.len() < 3 || n == 0)) {
        return Ok(None);
    }
    super::numbered_parts::discover(
        path,
        &name[..=dot],
        b"",
        digits.len().max(3),
        "split 7z segment",
    )
}

enum SevenZSource {
    Single(BufReader<File>),
    Split(BufReader<ConcatReader>),
    #[cfg(feature = "isolated-zip-inspection")]
    Inspection(BufReader<super::inspection::InspectionReader>),
}

impl Read for SevenZSource {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        match self {
            Self::Single(r) => r.read(buf),
            Self::Split(r) => r.read(buf),
            #[cfg(feature = "isolated-zip-inspection")]
            Self::Inspection(r) => r.read(buf),
        }
    }
}

impl Seek for SevenZSource {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        match self {
            Self::Single(r) => r.seek(pos),
            Self::Split(r) => r.seek(pos),
            #[cfg(feature = "isolated-zip-inspection")]
            Self::Inspection(r) => r.seek(pos),
        }
    }
}

struct EntryReader<'a, 'b, R: Read + Seek + Send>(&'a mut EntryIterator<'b, R>);

impl<R: Read + Seek + Send> Read for EntryReader<'_, '_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.0.read_entry_data(buf)
    }
}

fn streaming_config_for(limits: Option<&Limits>) -> StreamingConfig {
    let mut cfg = StreamingConfig::default()
        .max_memory_buffer(SEVENZ_MEMORY_LIMIT_BYTES)
        .read_buffer_size(READ_BUF_CAP);
    if let Some(l) = limits {
        if l.max_entries < usize::MAX {
            cfg.max_entries = l.max_entries.max(1);
        } else {
            cfg.max_entries = 10_000_000;
        }
        if l.max_compression_ratio > 0 && l.max_compression_ratio < u64::MAX {
            cfg.max_compression_ratio =
                (l.max_compression_ratio.min(u32::MAX as u64) as u32).max(1);
        } else {
            cfg.max_compression_ratio = u32::MAX;
        }
    } else {
        cfg.max_compression_ratio = u32::MAX;
    }
    cfg
}

fn resource_limits_for(limits: Option<&Limits>) -> zesven::ResourceLimits {
    let cfg = streaming_config_for(limits);
    zesven::ResourceLimits::default()
        .max_entries(cfg.max_entries)
        .ratio_limit(Some(zesven::RatioLimit::new(cfg.max_compression_ratio)))
}

fn probe_encrypted_header<R: Read + Seek>(
    mut reader: R,
    limits: Option<&Limits>,
    isolated: bool,
) -> bool {
    if reader.seek(SeekFrom::Start(0)).is_err() {
        return false;
    }
    let mut res_limits = resource_limits_for(limits);
    if isolated {
        res_limits = res_limits.max_header_bytes(8 * 1024 * 1024);
    }
    matches!(
        zesven::Archive::open_with_limits(reader, res_limits),
        Err(zesven::Error::PasswordRequired)
    )
}

const SEVENZ_PPMD_MAX_MEM_DEFAULT: u64 = 64 * 1024 * 1024;
const SEVENZ_PPMD_MAX_MEM_RELAXED: u64 = 128 * 1024 * 1024;
const SEVENZ_LZMA_MAX_MEM_DEFAULT: u64 = 128 * 1024 * 1024;
const SEVENZ_LZMA_MAX_MEM_RELAXED: u64 = 256 * 1024 * 1024;
const SEVENZ_ZSTD_MAX_MEM: u64 = 128 * 1024 * 1024;

fn is_relaxed_limits(limits: Option<&Limits>) -> bool {
    limits.is_some_and(|l| l.max_total_size > Limits::default().max_total_size)
}

fn lzma2_dict_bytes(prop: u8) -> Result<u64> {
    let bits = prop & 0x3f;
    if bits > 40 {
        return Err(ArchiveError::invalid(format!(
            "invalid LZMA2 dictionary property {prop}"
        )));
    }
    if bits == 40 {
        Ok(u32::MAX as u64)
    } else {
        Ok(((2u64 | (u64::from(bits) & 1)) << (bits / 2 + 11)).max(4096))
    }
}

fn validate_sevenz_folders(folders: &[Folder], limits: Option<&Limits>) -> Result<()> {
    let relaxed = is_relaxed_limits(limits);
    let ppmd_cap = if relaxed {
        SEVENZ_PPMD_MAX_MEM_RELAXED
    } else {
        SEVENZ_PPMD_MAX_MEM_DEFAULT
    };
    let lzma_cap = if relaxed {
        SEVENZ_LZMA_MAX_MEM_RELAXED
    } else {
        SEVENZ_LZMA_MAX_MEM_DEFAULT
    };
    for folder in folders {
        let mut folder_mem: u64 = 0;
        for coder in &folder.coders {
            let method = coder.method_id.as_slice();
            let coder_mem: u64 = if method == zesven::codec::method::PPMD {
                let props = coder
                    .properties
                    .as_deref()
                    .ok_or_else(|| ArchiveError::invalid("7z PPMd coder missing properties"))?;
                if props.len() < 5 {
                    return Err(ArchiveError::invalid("7z PPMd coder properties truncated"));
                }
                let mem_size =
                    u64::from(u32::from_le_bytes([props[1], props[2], props[3], props[4]]));
                if mem_size > ppmd_cap {
                    return Err(ArchiveError::limit(format!(
                        "7z PPMd memory {mem_size} exceeds limit {ppmd_cap}"
                    )));
                }
                mem_size
            } else if method == zesven::codec::method::LZMA {
                let props = coder
                    .properties
                    .as_deref()
                    .ok_or_else(|| ArchiveError::invalid("7z LZMA coder missing properties"))?;
                if props.len() < 5 {
                    return Err(ArchiveError::invalid("7z LZMA coder properties truncated"));
                }
                let dict_size = u32::from_le_bytes([props[1], props[2], props[3], props[4]]);
                let mem_kib = lzma_rust2::lzma_get_memory_usage_by_props(dict_size, props[0])
                    .map_err(|e| ArchiveError::invalid(format!("invalid 7z LZMA props: {e}")))?;
                let mem_bytes = u64::from(mem_kib).saturating_mul(1024);
                if mem_bytes > lzma_cap || u64::from(dict_size) > lzma_cap {
                    return Err(ArchiveError::limit(format!(
                        "7z LZMA memory {mem_bytes} exceeds limit {lzma_cap}"
                    )));
                }
                mem_bytes
            } else if method == zesven::codec::method::LZMA2 {
                let props = coder
                    .properties
                    .as_deref()
                    .ok_or_else(|| ArchiveError::invalid("7z LZMA2 coder missing properties"))?;
                if props.is_empty() {
                    return Err(ArchiveError::invalid("7z LZMA2 coder properties empty"));
                }
                let dict_bytes = lzma2_dict_bytes(props[0])?;
                let mem_bytes = dict_bytes.saturating_add(64 * 1024);
                if dict_bytes > lzma_cap {
                    return Err(ArchiveError::limit(format!(
                        "7z LZMA2 dictionary {dict_bytes} exceeds limit {lzma_cap}"
                    )));
                }
                mem_bytes
            } else if method == zesven::codec::method::ZSTD {
                SEVENZ_ZSTD_MAX_MEM
            } else {
                0
            };
            folder_mem = folder_mem.saturating_add(coder_mem);
            if folder_mem > SEVENZ_MEMORY_LIMIT_BYTES as u64 {
                return Err(ArchiveError::limit(format!(
                    "7z folder decoder workspace {folder_mem} exceeds limit {SEVENZ_MEMORY_LIMIT_BYTES}"
                )));
            }
        }
    }
    Ok(())
}

fn validate_sevenz_pack_info(
    pack: Option<&PackInfo>,
    folders: &[Folder],
    source_len: u64,
    sfx_offset: u64,
) -> Result<()> {
    let Some(pack) = pack else {
        return Ok(());
    };
    let start_pos = sfx_offset
        .checked_add(32)
        .and_then(|v| v.checked_add(pack.pack_pos))
        .ok_or_else(|| ArchiveError::invalid("7z pack offset overflow"))?;
    let mut cursor = start_pos;
    let mut pack_idx = 0usize;
    for folder in folders {
        let count = folder.packed_streams.len();
        let mut folder_packed: u64 = 0;
        for _ in 0..count {
            let Some(&sz) = pack.pack_sizes.get(pack_idx) else {
                break;
            };
            pack_idx += 1;
            folder_packed = folder_packed.saturating_add(sz);
            cursor = cursor
                .checked_add(sz)
                .ok_or_else(|| ArchiveError::invalid("7z pack stream overflow"))?;
            if cursor > source_len {
                return Err(ArchiveError::invalid(
                    "7z pack stream extends beyond end of archive",
                ));
            }
        }
        if folder_packed > SEVENZ_MEMORY_LIMIT_BYTES as u64 {
            return Err(ArchiveError::limit(format!(
                "7z packed folder size {folder_packed} exceeds limit {SEVENZ_MEMORY_LIMIT_BYTES}"
            )));
        }
    }
    for &sz in pack.pack_sizes.iter().skip(pack_idx) {
        cursor = cursor
            .checked_add(sz)
            .ok_or_else(|| ArchiveError::invalid("7z pack stream overflow"))?;
        if cursor > source_len {
            return Err(ArchiveError::invalid(
                "7z pack stream extends beyond end of archive",
            ));
        }
        if sz > SEVENZ_MEMORY_LIMIT_BYTES as u64 {
            return Err(ArchiveError::limit(format!(
                "7z packed stream size {sz} exceeds limit {SEVENZ_MEMORY_LIMIT_BYTES}"
            )));
        }
    }
    Ok(())
}

fn preflight_sevenz_source_reader<R: Read + Seek>(
    reader: &mut R,
    source_len: u64,
    limits: Option<&Limits>,
    powers_out: &mut Vec<u8>,
    isolated: bool,
) -> Result<u64> {
    if let Err(e) = reader.seek(SeekFrom::Start(0)) {
        if isolated {
            return Err(ArchiveError::Io(e));
        }
        return Ok(0);
    }
    let start = match StartHeader::parse(reader) {
        Ok(header) => header,
        Err(e) if isolated => return Err(map_err(e)),
        Err(_) => {
            if reader.seek(SeekFrom::Start(0)).is_err() {
                return Ok(0);
            }
            let Ok(Some(offset)) = find_signature(reader, None) else {
                return Ok(0);
            };
            if reader.seek(SeekFrom::Start(offset)).is_err() {
                return Ok(0);
            }
            let Ok(mut header) = StartHeader::parse(reader) else {
                return Ok(0);
            };
            header.sfx_offset = offset;
            header
        }
    };
    if start.next_header_size == 0 {
        return Ok(start.sfx_offset);
    }
    if start.next_header_size > ENCODED_HEADER_INSPECT_MAX_BYTES {
        return Err(ArchiveError::limit(format!(
            "7z next header size {} exceeds limit {ENCODED_HEADER_INSPECT_MAX_BYTES}",
            start.next_header_size
        )));
    }
    let next_pos = start.next_header_position();
    let next_end = next_pos
        .checked_add(start.next_header_size)
        .ok_or_else(|| ArchiveError::invalid("7z next header offset overflow"))?;
    if next_end > source_len {
        return Err(ArchiveError::invalid(
            "7z next header extends beyond end of archive",
        ));
    }
    reader
        .seek(SeekFrom::Start(next_pos))
        .map_err(ArchiveError::Io)?;
    let mut buf = vec![0u8; start.next_header_size as usize];
    reader.read_exact(&mut buf).map_err(ArchiveError::Io)?;
    if buf.first().copied() != Some(property_id::ENCODED_HEADER) {
        return Ok(start.sfx_offset);
    }
    let mut cur = Cursor::new(&buf[1..]);
    let res_limits = if isolated {
        ResourceLimits::default()
            .max_entries(super::ISOLATED_MAX_ENTRIES)
            .max_header_bytes(8 * 1024 * 1024)
    } else {
        ResourceLimits::default()
    };
    let mut pack_info: Option<PackInfo> = None;
    loop {
        let mut prop = [0u8; 1];
        if let Err(e) = cur.read_exact(&mut prop) {
            if isolated {
                return Err(ArchiveError::Io(e));
            }
            break;
        }
        match prop[0] {
            property_id::END => break,
            property_id::PACK_INFO => match PackInfo::parse(&mut cur, &res_limits) {
                Ok(pack) => pack_info = Some(pack),
                Err(e) if isolated => return Err(map_err(e)),
                Err(_) => break,
            },
            property_id::UNPACK_INFO => {
                let parsed = UnpackInfo::parse(&mut cur, &res_limits);
                let parsed = match parsed {
                    Ok(v) => Some(v),
                    Err(e) if isolated => return Err(map_err(e)),
                    Err(_) => None,
                };
                if let Some(unpack) = parsed {
                    if isolated
                        && unpack
                            .folders
                            .iter()
                            .flat_map(|f| &f.unpack_sizes)
                            .try_fold(0u64, |a, b| a.checked_add(*b))
                            .is_none_or(|n| n > res_limits.max_header_bytes)
                    {
                        return Err(ArchiveError::limit("7z decoded header budget"));
                    }
                    collect_aes_powers_from_folders(&unpack.folders, powers_out);
                    validate_sevenz_pack_info(
                        pack_info.as_ref(),
                        &unpack.folders,
                        source_len,
                        start.sfx_offset,
                    )?;
                    validate_sevenz_folders(&unpack.folders, limits)?;
                    if isolated {
                        // Encoded-header streams must have a bounded pack description.
                        if pack_info.is_none() {
                            return Err(ArchiveError::invalid(
                                "7z encoded header missing pack metadata",
                            ));
                        }
                    }
                }
                break;
            }
            _ if isolated => {
                return Err(ArchiveError::invalid(
                    "unsupported encoded 7z header metadata",
                ));
            }
            _ => break,
        }
    }
    Ok(start.sfx_offset)
}

fn open_streaming_from_file(
    file: File,
    pw: Password,
    have_password: bool,
    limits: Option<&Limits>,
) -> Result<StreamingArchive<SevenZSource>> {
    let probe_file = file.try_clone().ok();
    let source = SevenZSource::Single(BufReader::with_capacity(IO_BUF_CAP, file));
    open_streaming_from_source(source, probe_file, pw, have_password, limits, false)
}

fn open_streaming_from_source<R: Read + Seek>(
    mut source: SevenZSource,
    probe_file: Option<R>,
    pw: Password,
    have_password: bool,
    limits: Option<&Limits>,
    isolated: bool,
) -> Result<StreamingArchive<SevenZSource>> {
    let source_len = match source.seek(SeekFrom::End(0)) {
        Ok(len) => len,
        Err(e) if isolated => return Err(ArchiveError::Io(e)),
        Err(_) => 0,
    };
    let mut preflight_powers = Vec::new();
    let sfx_offset = preflight_sevenz_source_reader(
        &mut source,
        source_len,
        limits,
        &mut preflight_powers,
        isolated,
    )?;
    let seek = source.seek(SeekFrom::Start(0));
    if isolated {
        seek?;
    }
    validate_kdf_powers_for_open(&preflight_powers)?;
    let mut config = streaming_config_for(limits);
    if isolated {
        config = config
            .max_memory_buffer(64 * 1024 * 1024)
            .decoder_pool_capacity(None);
    }
    let reader = StreamingArchive::open_with_config(source, pw, config).map_err(|e| {
        if isolated && (matches!(&e, zesven::Error::Cancelled | zesven::Error::ResourceLimitExceeded(_))
            || matches!(&e, zesven::Error::Io(inner) if inner.to_string().contains(CANCEL_MARKER) || inner.to_string().contains(LIMIT_MARKER))) {
            return map_open_err_pw(e, have_password);
        }
        if let Some(pf) = probe_file {
            let encrypted_header = probe_encrypted_header(
                BufReader::with_capacity(IO_BUF_CAP, pf), limits, isolated
            );
            if encrypted_header {
                return if have_password {
                    ArchiveError::wrong_password("incorrect password")
                } else {
                    ArchiveError::password_required("archive header is encrypted")
                };
            }
        }
        map_open_err_pw(e, have_password)
    })?;
    let mut all_powers = preflight_powers;
    collect_aes_powers_from_folders(reader.header().folders(), &mut all_powers);
    validate_kdf_powers_for_open(&all_powers)?;
    validate_sevenz_pack_info(
        reader.header().pack_info.as_ref(),
        reader.header().folders(),
        source_len,
        sfx_offset,
    )?;
    validate_sevenz_folders(reader.header().folders(), limits)?;
    if let Some(notice) = detect_weak_kdf_notice(&all_powers) {
        log_warn(format!("7z open KDF notice: {notice}"));
        set_last_kdf_notice(Some(notice));
    }
    Ok(reader)
}

fn open_source(archive: &Path) -> Result<SevenZSource> {
    match resolve_split_segments(archive)? {
        Some(segments) => {
            let concat = ConcatReader::open(&segments)?;
            Ok(SevenZSource::Split(BufReader::with_capacity(
                IO_BUF_CAP, concat,
            )))
        }
        None => {
            let file = File::open(archive)?;
            Ok(SevenZSource::Single(BufReader::with_capacity(
                IO_BUF_CAP, file,
            )))
        }
    }
}

fn open_streaming(
    archive: &Path,
    pw: Password,
    have_password: bool,
    limits: Option<&Limits>,
) -> Result<StreamingArchive<SevenZSource>> {
    let mut source = open_source(archive)?;
    let source_len = source.seek(SeekFrom::End(0)).unwrap_or(0);
    let mut preflight_powers = Vec::new();
    let sfx_offset = preflight_sevenz_source_reader(
        &mut source,
        source_len,
        limits,
        &mut preflight_powers,
        false,
    )?;
    let _ = source.seek(SeekFrom::Start(0));
    validate_kdf_powers_for_open(&preflight_powers)?;
    let reader = StreamingArchive::open_with_config(source, pw, streaming_config_for(limits))
        .map_err(|e| {
            if let Ok(probe_src) = open_source(archive)
                && probe_encrypted_header(probe_src, limits, false)
            {
                return if have_password {
                    ArchiveError::wrong_password("incorrect password")
                } else {
                    ArchiveError::password_required("archive header is encrypted")
                };
            }
            map_open_err_pw(e, have_password)
        })?;
    let mut all_powers = preflight_powers;
    collect_aes_powers_from_folders(reader.header().folders(), &mut all_powers);
    validate_kdf_powers_for_open(&all_powers)?;
    validate_sevenz_pack_info(
        reader.header().pack_info.as_ref(),
        reader.header().folders(),
        source_len,
        sfx_offset,
    )?;
    validate_sevenz_folders(reader.header().folders(), limits)?;
    if let Some(notice) = detect_weak_kdf_notice(&all_powers) {
        log_warn(format!("7z open KDF notice: {notice}"));
        set_last_kdf_notice(Some(notice));
    }
    Ok(reader)
}

fn entry_mtime_millis(entry: &Entry) -> u64 {
    entry
        .modified()
        .and_then(|st| st.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn system_time_to_filetime(st: SystemTime) -> Option<u64> {
    Timestamp::from_system_time(st).map(|t| t.as_filetime())
}

fn millis_to_filetime(ms: u64) -> Result<u64> {
    let st = UNIX_EPOCH
        .checked_add(Duration::from_millis(ms))
        .ok_or_else(|| ArchiveError::invalid("modified time out of range"))?;
    system_time_to_filetime(st).ok_or_else(|| ArchiveError::invalid("modified time out of range"))
}

fn archive_path_for(name: &str) -> Result<ArchivePath> {
    let trimmed = trim_name(name);
    ArchivePath::new(&trimmed).map_err(|e| ArchiveError::invalid(e.to_string()))
}

pub(crate) fn lzma2_thread_cap(level: i32, available: usize) -> u32 {
    let max_threads: usize = match level {
        7.. => 2,
        5..=6 => 4,
        _ => 6,
    };
    available.clamp(1, max_threads) as u32
}

pub(crate) fn parse_proc_meminfo(contents: &str) -> (Option<u64>, Option<u64>) {
    let mut available: Option<u64> = None;
    let mut total: Option<u64> = None;
    for line in contents.lines() {
        let (target, rest) = if let Some(r) = line.strip_prefix("MemAvailable:") {
            (&mut available, r)
        } else if let Some(r) = line.strip_prefix("MemTotal:") {
            (&mut total, r)
        } else {
            continue;
        };
        if let Some(kib) = rest
            .split_whitespace()
            .next()
            .and_then(|num| num.parse::<u64>().ok())
            .filter(|&v| v > 0)
        {
            *target = Some(kib.saturating_mul(1024));
        }
        if available.is_some() && total.is_some() {
            break;
        }
    }
    (available, total)
}

fn detect_system_memory() -> (Option<u64>, Option<u64>) {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        let (available, mut total) = std::fs::read_to_string("/proc/meminfo")
            .ok()
            .map(|text| parse_proc_meminfo(&text))
            .unwrap_or((None, None));
        if total.is_none() {
            // SAFETY: `sysconf` with `_SC_PHYS_PAGES` / `_SC_PAGESIZE` is thread-safe and has no pointer arguments.
            let pages = unsafe { libc::sysconf(libc::_SC_PHYS_PAGES) };
            let page_size = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
            if pages > 0 && page_size > 0 {
                total = (pages as u64).checked_mul(page_size as u64);
            }
        }
        (available, total)
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        (None, None)
    }
}

pub(crate) fn compute_write_memory_limit(
    available_bytes: Option<u64>,
    total_bytes: Option<u64>,
) -> u64 {
    if let Some(avail) = available_bytes.filter(|&v| v > 0) {
        (avail / 4).clamp(SEVENZ_WRITE_MIN_MEMORY_BYTES, SEVENZ_WRITE_MAX_MEMORY_BYTES)
    } else if let Some(total) = total_bytes.filter(|&v| v > 0) {
        (total / 8).clamp(SEVENZ_WRITE_MIN_MEMORY_BYTES, SEVENZ_WRITE_MAX_MEMORY_BYTES)
    } else {
        SEVENZ_WRITE_FALLBACK_MEMORY_BYTES
    }
}

/// Resolves an explicit write memory budget for `zesven` without pulling in `sysinfo`.
/// Without `sysinfo`, `MemoryLimit::Auto` falls back to a fixed 512 MiB desktop ceiling on Android.
fn sevenz_write_memory_limit() -> MemoryLimit {
    let (avail, total) = detect_system_memory();
    MemoryLimit::bytes_or_auto(compute_write_memory_limit(avail, total))
}

fn build_write_options(
    level: Option<i32>,
    password: Option<&str>,
    encrypt_header: bool,
) -> WriteOptions {
    build_write_options_with_cycles(level, password, encrypt_header, AES_KDF_CYCLES_POWER)
}

fn build_write_options_with_cycles(
    level: Option<i32>,
    password: Option<&str>,
    encrypt_header: bool,
    kdf_cycles_power: u8,
) -> WriteOptions {
    let avail = std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(2);
    let clamped = level.unwrap_or(LZMA2_DEFAULT_LEVEL).clamp(0, 9);
    let threads = lzma2_thread_cap(clamped, avail) as usize;
    let effective_power = kdf_cycles_power.clamp(AES_KDF_CYCLES_POWER, MAX_NUM_CYCLES_POWER);
    let mut opts = WriteOptions::new()
        .method(CodecMethod::Lzma2)
        .level_clamped(clamped as u32)
        .threads(Threads::count_or_single(threads))
        .memory_limit(sevenz_write_memory_limit())
        .solid_options(
            SolidOptions::enabled()
                .block_size(SOLID_MAX_BYTES)
                .files_per_block(SOLID_MAX_FILES),
        );
    if let Some(pw) = password.filter(|p| !p.is_empty()) {
        opts = opts
            .password(Password::new(pw))
            .nonce_policy(NoncePolicy::random_with_params(
                effective_power,
                AES_SALT_BYTES,
            ))
            .encrypt_header(encrypt_header);
    }
    opts
}

fn collect_aes_powers_from_folders(folders: &[Folder], out: &mut Vec<u8>) {
    for folder in folders {
        for coder in &folder.coders {
            if coder.method_id.as_slice() == zesven::codec::method::AES
                && let Some(props) = coder.properties.as_deref()
                && let Ok(aes_props) = AesProperties::parse(props)
            {
                out.push(aes_props.num_cycles_power);
            }
        }
    }
}

fn inspect_encoded_header_kdf_powers_reader<R: Read + Seek>(reader: &mut R, out: &mut Vec<u8>) {
    if reader.seek(SeekFrom::Start(0)).is_err() {
        return;
    }
    let start = match StartHeader::parse(reader) {
        Ok(header) => header,
        Err(_) => {
            if reader.seek(SeekFrom::Start(0)).is_err() {
                return;
            }
            let Ok(Some(offset)) = find_signature(reader, None) else {
                return;
            };
            if reader.seek(SeekFrom::Start(offset)).is_err() {
                return;
            }
            let Ok(mut header) = StartHeader::parse(reader) else {
                return;
            };
            header.sfx_offset = offset;
            header
        }
    };
    if start.next_header_size == 0 || start.next_header_size > ENCODED_HEADER_INSPECT_MAX_BYTES {
        return;
    }
    if reader
        .seek(SeekFrom::Start(start.next_header_position()))
        .is_err()
    {
        return;
    }
    let mut buf = vec![0u8; start.next_header_size as usize];
    if reader.read_exact(&mut buf).is_err() {
        return;
    }
    if buf.first().copied() != Some(property_id::ENCODED_HEADER) {
        return;
    }
    let mut cur = Cursor::new(&buf[1..]);
    let limits = ResourceLimits::default();
    loop {
        let mut prop = [0u8; 1];
        if cur.read_exact(&mut prop).is_err() {
            break;
        }
        match prop[0] {
            property_id::END => break,
            property_id::PACK_INFO => {
                if PackInfo::parse(&mut cur, &limits).is_err() {
                    break;
                }
            }
            property_id::UNPACK_INFO => {
                if let Ok(unpack) = UnpackInfo::parse(&mut cur, &limits) {
                    collect_aes_powers_from_folders(&unpack.folders, out);
                }
                break;
            }
            _ => break,
        }
    }
}

fn inspect_encoded_header_kdf_powers(archive: &Path, out: &mut Vec<u8>) {
    let Ok(mut file) = File::open(archive) else {
        return;
    };
    inspect_encoded_header_kdf_powers_reader(&mut file, out);
}

fn inspect_archive_kdf_powers(archive: &Path, header: &ArchiveHeader) -> Vec<u8> {
    let mut powers = Vec::new();
    collect_aes_powers_from_folders(header.folders(), &mut powers);
    inspect_encoded_header_kdf_powers(archive, &mut powers);
    powers
}

fn validate_kdf_powers_for_open(powers: &[u8]) -> Result<()> {
    for &power in powers {
        if power == AES_KDF_NO_DERIVATION_SENTINEL {
            return Err(ArchiveError::security(
                "rejected 7z archive with disabled key derivation (7zAES cycles_power=0x3F / raw password key)",
            ));
        }
        if power > MAX_NUM_CYCLES_POWER {
            return Err(ArchiveError::limit(format!(
                "7z key derivation cycles_power {power} exceeds maximum supported {MAX_NUM_CYCLES_POWER}"
            )));
        }
    }
    Ok(())
}

// Preserve all FILETIME bits through Android JSON, whose integer type is signed.
#[derive(serde::Serialize)]
struct MoltMetadata {
    created: Option<i64>,
    accessed: Option<i64>,
    modified: Option<i64>,
    attributes: Option<u32>,
}

impl From<&zesven::format::files::ArchiveEntry> for MoltMetadata {
    fn from(entry: &zesven::format::files::ArchiveEntry) -> Self {
        Self {
            created: entry.ctime.map(|t| t as i64),
            accessed: entry.atime.map(|t| t as i64),
            modified: entry.mtime.map(|t| t as i64),
            attributes: entry.attributes,
        }
    }
}

#[derive(serde::Serialize)]
struct MoltSubstream<'a> {
    metadata: MoltMetadata,
    name: &'a str,
    size: u64,
    crc: u32,
}

#[derive(serde::Serialize)]
struct MoltFolder<'a> {
    stream_codec: Option<i32>,
    stream_filter: i32,
    stream_filters: Vec<i64>,
    codec_properties: Vec<u8>,
    stream_aes: Option<Vec<u8>>,
    compressed_size: Option<u64>,
    packed_parts: Vec<u64>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    packed_crcs: Vec<Option<u32>>,
    bcj2_plan: Vec<i64>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    bcj2_aes: Vec<Option<MoltBcj2Aes>>,
    metadata: MoltMetadata,
    members: Vec<MoltSubstream<'a>>,
    directory: bool,
    direct: bool,
    name: &'a str,
    size: u64,
    packed: u64,
    crc: u32,
    folder: MoltBytes,
    unpack_sizes: MoltBytes,
    encrypted: bool,
}

/// The legacy JNI shape uses number arrays. The adaptive layout uses compact
/// ASCII hex: a multi-megabyte metadata property must not create a boxed JSON
/// number object for every byte on Android.
#[derive(serde::Serialize)]
#[serde(untagged)]
enum MoltBytes {
    Legacy(Vec<u8>),
    Hex(String),
}

impl MoltBytes {
    fn new(bytes: Vec<u8>, compact: bool) -> Self {
        if !compact {
            return Self::Legacy(bytes);
        }
        const HEX: &[u8; 16] = b"0123456789abcdef";
        let mut hex = String::with_capacity(bytes.len() * 2);
        for byte in bytes {
            hex.push(HEX[(byte >> 4) as usize] as char);
            hex.push(HEX[(byte & 15) as usize] as char);
        }
        Self::Hex(hex)
    }
}

struct BoundedLayout {
    data: Vec<u8>,
    limit: usize,
}

impl Write for BoundedLayout {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        if bytes.len() > self.limit - self.data.len() {
            return Err(io::ErrorKind::InvalidData.into());
        }
        self.data.extend_from_slice(bytes);
        Ok(bytes.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn encode_molt_folder(
    folder: &Folder,
    definition: &mut Vec<u8>,
    sizes: &mut Vec<u8>,
) -> io::Result<()> {
    use zesven::format::reader::write_variable_u64 as number;
    number(definition, folder.coders.len() as u64)?;
    for coder in &folder.coders {
        let complex = coder.num_in_streams != 1 || coder.num_out_streams != 1;
        definition.push(
            coder.method_id.len() as u8
                | (u8::from(complex) << 4)
                | (u8::from(coder.properties.is_some()) << 5),
        );
        definition.extend_from_slice(&coder.method_id);
        if complex {
            number(definition, coder.num_in_streams)?;
            number(definition, coder.num_out_streams)?;
        }
        if let Some(properties) = &coder.properties {
            number(definition, properties.len() as u64)?;
            definition.extend_from_slice(properties);
        }
    }
    for bind in &folder.bind_pairs {
        number(definition, bind.in_index)?;
        number(definition, bind.out_index)?;
    }
    if folder.packed_streams.len() > 1 {
        for &stream in &folder.packed_streams {
            number(definition, stream)?;
        }
    }
    for &size in &folder.unpack_sizes {
        number(sizes, size)?;
    }
    Ok(())
}

// Stock 7-Zip's Enhanced Deflate method ID is absent from the pinned
// general-purpose decoder. Molt admits only an exact known stream graph.
const MOLT_DEFLATE64_ID: &[u8] = &[0x04, 0x01, 0x09];
// External Brotli codec: raw RFC 7932 and documented 7-Zip ZS frames.
const MOLT_BROTLI_ID: &[u8] = &[0x04, 0xf7, 0x11, 0x02];
// Standard 7-Zip byte-order filter IDs, not part of the pinned generic
// decoder. They only participate in exact length-preserving linear graphs.
const MOLT_SWAP2_ID: &[u8] = &[0x02, 0x03, 0x02];
const MOLT_SWAP4_ID: &[u8] = &[0x02, 0x03, 0x04];
const MOLT_SEVENZ_MAX_BLOCK: u64 = 8 * 1024 * 1024;
const MOLT_SEVENZ_MAX_HEADER: u64 = 1024 * 1024;
const MOLT_SEVENZ_MAX_PLAIN_HEADER: u64 = 4 * 1024 * 1024;
const MOLT_SEVENZ_BYTES_PER_RECORD: u64 = 256;
// Must match LowSpaceZipJournal.MAX_ATOMIC_OUTPUTS; the serialized path budget
// is also checked by Kotlin before any outputs are staged.
const MOLT_SEVENZ_MAX_ATOMIC_MEMBERS: u64 = 4096;

/// A single packed stream with an exact linear decoder graph. Any incomplete,
/// cyclic or multi-input graph stays on the bounded legacy path.
#[derive(Debug, PartialEq, Eq)]
struct MoltStreamPlan {
    codec: i32,
    filters: Vec<i64>,
    codec_properties: Vec<u8>,
    aes: Option<Vec<u8>>,
    compressed_size: u64,
}

// Avoid blocking Molt on pathological KDF costs when using the streaming path.
const MOLT_STREAM_KDF_MAX: u8 = 22;

/// Decode one bounded filter descriptor. Low 32 bits select the filter
/// (positive=Delta distance, negative=BCJ architecture), high 32 bits hold
/// the unsigned start position. Only architecturally aligned offsets apply.
pub(crate) fn molt_filter_descriptor(spec: i64) -> Option<(i32, usize)> {
    let tag = spec as i32;
    let offset = ((spec as u64) >> 32) as u32;
    let alignment = match tag {
        1..=256 if offset == 0 => 1,
        -1 => 1,                      // x86
        -2 | -4 | -5 | -6 => 4,       // ARM, ARM64, PPC, SPARC
        -3 | -8 => 2,                 // Thumb, RISC-V
        -7 => 16,                     // IA-64
        -9 | -10 if offset == 0 => 1, // Swap2 / Swap4 have no start position
        _ => return None,
    };
    if !offset.is_multiple_of(alignment) {
        return None;
    }
    Some((tag, offset as usize))
}

pub(crate) fn molt_lzma1_properties(properties: &[u8]) -> Option<(u8, u32)> {
    let [props, dict @ ..] = properties else {
        return None;
    };
    let dictionary = u32::from_le_bytes(dict.try_into().ok()?);
    if dictionary > 32 * 1024 * 1024
        || lzma_rust2::lzma_get_memory_usage_by_props(dictionary, *props).ok()? > 40 * 1024
    {
        return None;
    }
    Some((*props, dictionary))
}

pub(crate) fn molt_ppmd7_properties(properties: &[u8]) -> Option<(u32, u32)> {
    let [order, a, b, c, d] = properties else {
        return None;
    };
    let order = u32::from(*order);
    let model = u32::from_le_bytes([*a, *b, *c, *d]);
    if !(ppmd_rust::PPMD7_MIN_ORDER..=ppmd_rust::PPMD7_MAX_ORDER).contains(&order)
        || !(ppmd_rust::PPMD7_MIN_MEM_SIZE..=32 * 1024 * 1024).contains(&model)
    {
        return None;
    }
    Some((order, model))
}

pub(crate) fn molt_brotli_properties(properties: &[u8]) -> Option<()> {
    // Version and quality describe the encoder; the actual dictionary/window
    // is self-describing. Unknown versions and nonstandard framing stay out.
    matches!(properties, [1, 0..=2, 0..=11]).then_some(())
}

fn molt_stream_filter(id: &[u8], properties: &[u8]) -> Option<i64> {
    use zesven::codec::method;
    if id == method::DELTA {
        let [distance] = properties else {
            return None;
        };
        return Some(i64::from(*distance) + 1);
    }
    if id == MOLT_SWAP2_ID || id == MOLT_SWAP4_ID {
        return properties
            .is_empty()
            .then_some(i64::from(
                if id == MOLT_SWAP2_ID { -9i32 } else { -10i32 } as u32
            ));
    }
    let tag: i32 = match id {
        method::BCJ_X86 => -1,
        method::BCJ_ARM => -2,
        method::BCJ_ARM_THUMB => -3,
        method::BCJ_ARM64 => -4,
        method::BCJ_PPC => -5,
        method::BCJ_SPARC => -6,
        method::BCJ_IA64 => -7,
        method::BCJ_RISCV => -8,
        _ => return None,
    };
    let offset = if properties.is_empty() {
        0
    } else {
        u32::from_le_bytes(properties.try_into().ok()?)
    };
    let spec = ((offset as u64) << 32 | u64::from(tag as u32)) as i64;
    molt_filter_descriptor(spec)?;
    Some(spec)
}

/// Accept one exact single-input linear graph, with either one compression
/// coder or a length-preserving Copy. Each output filter has bounded state;
/// no graph may bypass, re-use, or branch from a coder.
fn molt_stream_plan(folder: &Folder, count: u64, packed: u64) -> Option<MoltStreamPlan> {
    use zesven::codec::method;
    if !(1..=MOLT_SEVENZ_MAX_ATOMIC_MEMBERS).contains(&count)
        || !(1..=16).contains(&folder.coders.len())
        || folder
            .coders
            .iter()
            .any(|c| c.num_in_streams != 1 || c.num_out_streams != 1)
        || folder.bind_pairs.len() + 1 != folder.coders.len()
        || folder.unpack_sizes.len() != folder.coders.len()
    {
        return None;
    }
    let [first] = folder.packed_streams.as_slice() else {
        return None;
    };
    let mut at = usize::try_from(*first).ok()?;
    let mut visited = 0u32;
    let mut codec = None;
    let mut codec_properties = Vec::new();
    let mut filters = Vec::new();
    let mut aes = None;
    let mut compressed_size = packed;
    let mut previous_size = packed;
    loop {
        let coder = folder.coders.get(at)?;
        if visited & (1 << at) != 0 {
            return None;
        }
        let size = folder.unpack_sizes[at];
        let properties = coder.properties.as_deref().unwrap_or_default();
        match (coder.method_id.as_slice(), properties) {
            (method::AES, props) if visited == 0 => {
                let parsed = AesProperties::parse(props).ok()?;
                if parsed.num_cycles_power > MOLT_STREAM_KDF_MAX
                    || size == 0
                    || size.checked_add(15)? & !15 != packed
                {
                    return None;
                }
                aes = Some(props.to_vec());
                compressed_size = size;
            }
            (method::COPY, []) if codec.is_none() && size == previous_size => codec = Some(-4),
            (method::LZMA, props) if codec.is_none() => {
                molt_lzma1_properties(props)?;
                codec = Some(-20);
                codec_properties = props.to_vec();
            }
            (method::PPMD, props) if codec.is_none() => {
                molt_ppmd7_properties(props)?;
                codec = Some(-22);
                codec_properties = props.to_vec();
            }
            (method::LZMA2, [property @ 0..=26]) if codec.is_none() => {
                codec = Some((2 | i32::from(property & 1)) << (11 + property / 2));
            }
            (method::DEFLATE, []) if codec.is_none() => codec = Some(-1),
            (MOLT_DEFLATE64_ID, []) if codec.is_none() => codec = Some(-15),
            (method::BZIP2, []) if codec.is_none() => codec = Some(-2),
            (MOLT_BROTLI_ID, props) if codec.is_none() => {
                molt_brotli_properties(props)?;
                codec = Some(-23);
                codec_properties = props.to_vec();
            }
            (method::ZSTD, []) if codec.is_none() => codec = Some(-3),
            (id, props) if size == previous_size => {
                // A filter-only graph is also a stored stream.
                filters.push(molt_stream_filter(id, props)?);
                codec.get_or_insert(-4);
            }
            _ => return None,
        }
        visited |= 1 << at;
        previous_size = size;
        let mut successors = folder
            .bind_pairs
            .iter()
            .filter(|b| b.out_index == at as u64);
        match successors.next() {
            Some(next) if successors.next().is_none() => {
                at = usize::try_from(next.in_index).ok()?
            }
            None => break,
            _ => return None,
        }
    }
    if visited.count_ones() as usize != folder.coders.len() {
        return None;
    }
    let codec = codec.or_else(|| aes.as_ref().map(|_| -4))?;
    if filters.is_empty() && codec == -4 && aes.is_none() {
        return None;
    } // unfiltered direct path
    Some(MoltStreamPlan {
        codec,
        filters,
        codec_properties,
        aes,
        compressed_size,
    })
}

/// Maximum estimated concurrent decoder memory for BCJ2's four branches.
/// The stream buffers and BCJ2 filter have separate small fixed allocations.
const MOLT_BCJ2_DECODER_MEMORY: u64 = 64 * 1024 * 1024;

fn molt_bcj2_codec(coder: &zesven::format::streams::Coder) -> Option<(i32, Vec<u8>)> {
    use zesven::codec::method;
    let props = coder.properties.as_deref().unwrap_or_default();
    match (coder.method_id.as_slice(), props) {
        (method::COPY, []) => Some((-4, Vec::new())),
        (method::LZMA, props) => {
            molt_lzma1_properties(props)?;
            Some((-20, props.to_vec()))
        }
        (method::LZMA2, [p @ 0..=26]) => Some(((2 | i32::from(p & 1)) << (11 + p / 2), Vec::new())),
        (method::DEFLATE, []) => Some((-1, Vec::new())),
        (MOLT_DEFLATE64_ID, []) => Some((-15, Vec::new())),
        (method::BZIP2, []) => Some((-2, Vec::new())),
        (method::ZSTD, []) => Some((-3, Vec::new())),
        _ => None,
    }
}

pub(crate) fn molt_bcj2_memory(codec: i32, properties: &[u8]) -> Option<u64> {
    match codec {
        -4 if properties.is_empty() => Some(128 * 1024),
        -1 if properties.is_empty() => Some(1024 * 1024),
        -15 if properties.is_empty() => Some(1024 * 1024),
        -2 if properties.is_empty() => Some(4 * 1024 * 1024),
        -3 if properties.is_empty() => Some(32 * 1024 * 1024),
        -20 => {
            let (props, dictionary) = molt_lzma1_properties(properties)?;
            Some(
                u64::from(lzma_rust2::lzma_get_memory_usage_by_props(dictionary, props).ok()?)
                    * 1024,
            )
        }
        4096..=33_554_432 if properties.is_empty() => Some(codec as u64 + 1024 * 1024),
        _ => None,
    }
}

pub(crate) fn molt_bcj2_budget(memory: u64) -> bool {
    memory <= MOLT_BCJ2_DECODER_MEMORY
}

#[derive(serde::Serialize, Clone, Debug)]
struct MoltBcj2Aes {
    // Excludes block padding. No passwords or key material cross the plan.
    compressed_size: u64,
    properties: Vec<u8>,
}

struct MoltBcj2Plan {
    descriptors: Vec<i64>,
    // Physical packed order, not BCJ2 MAIN/CALL/JUMP/RC order.
    aes: Vec<Option<MoltBcj2Aes>>,
}

/// Four exact BCJ2 input extents. A branch is direct, a bounded codec,
/// an AES packed root, or an AES root feeding one bounded codec. All
/// supported paths end at BCJ2 and consume every physical extent once.
fn molt_bcj2_plan(folder: &Folder, parts: &[u64], total: u64) -> Option<MoltBcj2Plan> {
    use zesven::codec::method;
    if parts.len() != 4
        || folder.packed_streams.len() != 4
        || !(1..=9).contains(&folder.coders.len())
        || folder.unpack_sizes.len() != folder.coders.len()
        || folder.bind_pairs.len() + 1 != folder.coders.len()
    {
        return None;
    }
    let mut bcj = None;
    for (i, coder) in folder.coders.iter().enumerate() {
        if coder.method_id.as_slice() == method::BCJ2 {
            if bcj.replace(i).is_some()
                || coder.num_in_streams != 4
                || coder.num_out_streams != 1
                || coder.properties.as_ref().is_some_and(|p| !p.is_empty())
            {
                return None;
            }
        } else if coder.num_in_streams != 1 || coder.num_out_streams != 1 {
            return None;
        }
    }
    let bcj = bcj?;
    if folder.unpack_sizes[bcj] != total {
        return None;
    }
    let offsets = folder.coder_stream_offsets();
    let bcj_input = offsets[bcj].0 as u64;
    let mut used_coders = HashSet::new();
    used_coders.insert(bcj);
    let mut used_packs = HashSet::new();
    let mut branch_sizes = [0; 4];
    let mut memory = 0u64;
    let mut plan = Vec::with_capacity(20);
    let mut encrypted = vec![None; 4];
    let mut branches = Vec::with_capacity(4);
    let mut kdf_work = 0u64;
    for (i, branch_size) in branch_sizes.iter_mut().enumerate() {
        let mut input = bcj_input + i as u64;
        let mut codec = None;
        let mut aes = None;
        // Walk backwards from the BCJ2 input toward its unique packed root.
        loop {
            let mut predecessors = folder.bind_pairs.iter().filter(|b| b.in_index == input);
            let Some(bind) = predecessors.next() else {
                break;
            };
            if predecessors.next().is_some() || aes.is_some() {
                return None;
            }
            let idx = usize::try_from(bind.out_index).ok()?;
            if !used_coders.insert(idx) {
                return None;
            }
            let coder = folder.coders.get(idx)?;
            let unpacked = folder.unpack_sizes[idx];
            if coder.method_id.as_slice() == method::AES {
                let properties = coder.properties.as_ref()?;
                let parsed = AesProperties::parse(properties).ok()?;
                if parsed.num_cycles_power > MOLT_STREAM_KDF_MAX {
                    return None;
                }
                // The whole folder, not each of four branches, shares the
                // ordinary single-stream maximum for password derivation.
                kdf_work = kdf_work.checked_add(1u64 << parsed.num_cycles_power)?;
                if kdf_work > (1u64 << MOLT_STREAM_KDF_MAX) {
                    return None;
                }
                aes = Some(MoltBcj2Aes {
                    compressed_size: unpacked,
                    properties: properties.clone(),
                });
            } else if codec.is_none() {
                codec = Some((molt_bcj2_codec(coder)?, unpacked));
            } else {
                return None;
            }
            input = offsets[idx].0 as u64;
        }
        let mut packed = folder
            .packed_streams
            .iter()
            .enumerate()
            .filter(|(_, v)| **v == input);
        let (pack, _) = packed.next()?;
        if packed.next().is_some() || !used_packs.insert(pack) {
            return None;
        }
        let packed_size = if let Some(a) = &aes {
            if (a.compressed_size.checked_add(15)? & !15) != parts[pack] {
                return None;
            }
            a.compressed_size
        } else {
            parts[pack]
        };
        encrypted[pack] = aes;
        let ((codec, props), output_size) = codec.unwrap_or(((-4, Vec::new()), packed_size));
        if codec == -4 && packed_size != output_size {
            return None;
        }
        *branch_size = output_size;
        memory = memory.checked_add(molt_bcj2_memory(codec, &props)?)?;
        let mut encoded_props = [0u8; 8];
        encoded_props[..props.len()].copy_from_slice(&props);
        branches.push((
            pack,
            [
                0,
                i64::try_from(packed_size).ok()?,
                i64::try_from(output_size).ok()?,
                i64::from(codec),
                i64::from_le_bytes(encoded_props),
            ],
        ));
    }
    if used_packs.len() != 4
        || used_coders.len() != folder.coders.len()
        || branch_sizes[0]
            .checked_add(branch_sizes[1])?
            .checked_add(branch_sizes[2])?
            != total
        || !branch_sizes[1].is_multiple_of(4)
        || !branch_sizes[2].is_multiple_of(4)
        || !(5..=total.checked_add(64)?).contains(&branch_sizes[3])
        || !molt_bcj2_budget(memory)
    {
        return None;
    }
    // Decoders see a virtual concatenation with padding removed. The
    // index writer still gets the physical packed sizes and original graph.
    let mut logical_offsets = [0; 4];
    let mut logical_length = 0u64;
    for (i, encryption) in encrypted.iter().enumerate() {
        logical_offsets[i] = i64::try_from(logical_length).ok()?;
        logical_length = logical_length
            .checked_add(encryption.as_ref().map_or(parts[i], |a| a.compressed_size))?;
    }
    i64::try_from(logical_length).ok()?;
    for (pack, mut descriptor) in branches {
        descriptor[0] = logical_offsets[pack];
        plan.extend_from_slice(&descriptor);
    }
    if encrypted.iter().all(Option::is_none) {
        encrypted.clear();
    } else if encrypted.iter().flatten().all(|a| a.compressed_size == 0) {
        return None; // No encrypted bytes on which to validate a password.
    }
    Some(MoltBcj2Plan {
        descriptors: plan,
        aes: encrypted,
    })
}

/// Non-secret, canonical KDF identity followed by the padded per-stream IV.
/// Keeping this parser in Rust avoids a second interpretation of malformed
/// AES properties in the Android key-cache path.
pub(crate) fn molt_sevenz_key_descriptor(properties: &[u8]) -> Option<Vec<u8>> {
    let p = AesProperties::parse(properties).ok()?;
    if p.num_cycles_power > MOLT_STREAM_KDF_MAX || p.salt.len() > 16 || p.iv.len() != 16 {
        return None;
    }
    let mut result = Vec::with_capacity(2 + p.salt.len() + 16);
    result.extend_from_slice(&[p.num_cycles_power, p.salt.len() as u8]);
    result.extend_from_slice(&p.salt);
    result.extend_from_slice(&p.iv);
    Some(result)
}

pub(crate) fn molt_sevenz_key(properties: &[u8], password: &str) -> Option<[u8; 48]> {
    let properties = AesProperties::parse(properties).ok()?;
    if properties.num_cycles_power > MOLT_STREAM_KDF_MAX || password.is_empty() {
        return None;
    }
    let mut key = zesven::crypto::derive_key(
        &Password::new(password),
        &properties.salt,
        properties.num_cycles_power,
    )
    .ok()?;
    let mut key_iv = [0; 48];
    key_iv[..32].copy_from_slice(&key);
    crate::io_util::wipe_bytes(&mut key);
    key_iv[32..].copy_from_slice(&properties.iv);
    Some(key_iv)
}

fn molt_empty_record(
    file: &zesven::format::files::ArchiveEntry,
    compact: bool,
) -> Option<MoltFolder<'_>> {
    if file.size != 0 || file.has_stream {
        return None;
    }
    Some(MoltFolder {
        stream_codec: None,
        stream_filter: 0,
        stream_filters: Vec::new(),
        codec_properties: Vec::new(),
        stream_aes: None,
        compressed_size: None,
        packed_parts: Vec::new(),
        packed_crcs: Vec::new(),
        bcj2_plan: Vec::new(),
        bcj2_aes: Vec::new(),
        metadata: file.into(),
        members: Vec::new(),
        directory: file.is_directory,
        direct: false,
        name: &file.name,
        size: 0,
        packed: 0,
        crc: 0,
        folder: MoltBytes::new(Vec::new(), compact),
        unpack_sizes: MoltBytes::new(Vec::new(), compact),
        encrypted: false,
    })
}

pub(crate) fn molt_sevenz_layout(start: &[u8], tail: &[u8], boundary: u64) -> Option<String> {
    molt_layout(
        start,
        tail,
        boundary,
        MOLT_SEVENZ_MAX_HEADER,
        4096,
        false,
        &mut ProtectedIndex::default(),
    )
}

pub(crate) fn molt_sevenz_layout_budgeted(
    start: &[u8],
    tail: &[u8],
    boundary: u64,
    header_budget: u64,
    entry_budget: u64,
) -> Option<String> {
    if !(MOLT_SEVENZ_MAX_HEADER..=MOLT_SEVENZ_MAX_PLAIN_HEADER).contains(&header_budget)
        || entry_budget == 0
        || entry_budget > header_budget / MOLT_SEVENZ_BYTES_PER_RECORD
    {
        return None;
    }
    molt_layout(
        start,
        tail,
        boundary,
        header_budget,
        entry_budget,
        true,
        &mut ProtectedIndex::default(),
    )
}

/// The legacy layout APIs continue to reject hidden-name archives; only the
/// explicit password-bearing operation can admit/rewrite them.
pub(crate) fn molt_sevenz_layout_password(
    start: &[u8],
    tail: &[u8],
    boundary: u64,
    header_budget: u64,
    entry_budget: u64,
    password: &str,
) -> Option<String> {
    if !(MOLT_SEVENZ_MAX_HEADER..=MOLT_SEVENZ_MAX_PLAIN_HEADER).contains(&header_budget)
        || entry_budget == 0
        || entry_budget > header_budget / MOLT_SEVENZ_BYTES_PER_RECORD
    {
        return None;
    }
    let mut protection = ProtectedIndex {
        password: Some(password),
        ..ProtectedIndex::default()
    };
    let layout = molt_layout(
        start,
        tail,
        boundary,
        header_budget,
        entry_budget,
        true,
        &mut protection,
    );
    if let Some(rows) = layout {
        let cycles = protection
            .cycles
            .map(|p| p.to_string())
            .unwrap_or_else(|| "null".into());
        Some(format!(r#"{{"rows":{rows},"header_kdf":{cycles}}}"#))
    } else if protection.awaiting {
        // A malformed ciphertext or incorrect password are indistinguishable
        // after the plaintext checksum fails. No file paths are returned.
        Some(if password.is_empty() {
            r#"{"password_required":true}"#.into()
        } else {
            r#"{"wrong_password":true}"#.into()
        })
    } else {
        None
    }
}

fn molt_layout(
    start: &[u8],
    tail: &[u8],
    boundary: u64,
    header_budget: u64,
    entry_budget: u64,
    compact: bool,
    protection: &mut ProtectedIndex<'_>,
) -> Option<String> {
    if start.len() != 32
        || tail.len() as u64 > header_budget
        || boundary.checked_add(tail.len() as u64).is_none()
    {
        return None;
    }
    let start_header = StartHeader::parse(&mut Cursor::new(start)).ok()?;
    if 32u64
        .checked_add(start_header.next_header_offset)?
        .checked_add(start_header.next_header_size)?
        != boundary + tail.len() as u64
    {
        return None;
    }
    // Both encoded and plain metadata use the caller's heap-scaled budget.
    // Every metadata packed byte, decoded byte count, and coder workspace is
    // still bounded before decoding. The legacy layout entry point supplies
    // its original 1 MiB / 4096-record limits and never gains a larger budget.
    let limits = ResourceLimits::default()
        .max_header_bytes(header_budget)
        .max_entries(usize::try_from(entry_budget).ok()?);
    let next = start_header.next_header_position();
    let bytes = tail.get(usize::try_from(next.checked_sub(boundary)?).ok()?..)?;
    if bytes.len() as u64 != start_header.next_header_size
        || crc32fast::hash(bytes) != start_header.next_header_crc
    {
        return None;
    }
    // Stock 7-Zip uses a zero-length next header for a completely empty
    // archive. Accept only the exact 32-byte container, never orphan data
    // concealed by an empty file table or omitted next header.
    if bytes.is_empty() {
        return (next == 32 && boundary == 32 && tail.is_empty()).then(|| "[]".into());
    }
    let (header, packed_end) = if let [property_id::ENCODED_HEADER, desc @ ..] = bytes {
        molt_read_encoded_index(desc, tail, boundary, next, &limits, protection)?
    } else {
        (molt_parse_plain_header(bytes, &limits)?, next)
    };
    let files = header.entries();
    // Empty file tables still have to pass the complete packed extent,
    // folder census and metadata-boundary checks below.
    if files.iter().any(|file| {
        file.is_anti
            || file.attributes.is_some_and(|attrs| {
                let ftype = (attrs >> 16) & 0xf000;
                attrs & 0x440 != 0 || (ftype != 0 && !matches!(ftype, 0x8000 | 0x4000))
            })
    }) {
        return None;
    }
    let pack = header.pack_info.as_ref();
    let packed_sizes = pack.map(|p| p.pack_sizes.as_slice()).unwrap_or_default();
    let folders = header.folders();
    let counts = header
        .substreams_info
        .as_ref()
        .map(|info| &info.num_unpack_streams_in_folders);
    if header.header_encrypted
        || pack.is_some_and(|p| {
            p.pack_pos != 0
                || p.pack_crcs.len() != p.pack_sizes.len()
                || (!compact && p.pack_crcs.iter().any(Option::is_some))
        })
        || packed_sizes.len()
            != folders
                .iter()
                .try_fold(0usize, |sum, f| sum.checked_add(f.packed_streams.len()))?
        || counts.is_some_and(|c| c.len() != folders.len())
    {
        return None;
    }
    let mut position = 32u64;
    let mut layout = Vec::with_capacity(files.len());
    let mut streams = folders.iter().enumerate();
    let mut pack_cursor = 0usize;
    let mut remaining = files;
    while let Some(file) = remaining.first() {
        if !file.has_stream {
            remaining = &remaining[1..];
            layout.push(molt_empty_record(file, compact)?);
            continue;
        }
        let (index, folder) = streams.next()?;
        let pack_end = pack_cursor.checked_add(folder.packed_streams.len())?;
        let parts = packed_sizes.get(pack_cursor..pack_end)?;
        let checksums = pack?.pack_crcs.get(pack_cursor..pack_end)?;
        let has_checksums = checksums.iter().any(Option::is_some);
        pack_cursor = pack_end;
        let packed = parts
            .iter()
            .try_fold(0u64, |sum, size| sum.checked_add(*size))?;
        let count = counts.map_or(1, |c| c[index]);
        // A single unfiltered Copy stream has no dictionary shared across files.
        let direct = matches!(folder.coders.as_slice(), [coder]
            if coder.method_id.as_slice() == zesven::codec::method::COPY
            && coder.num_in_streams == 1 && coder.num_out_streams == 1
            && coder.properties.is_none() && folder.bind_pairs.is_empty());
        if count == 0 || (!direct && count > MOLT_SEVENZ_MAX_ATOMIC_MEMBERS) {
            return None;
        }
        // Empty records consume no bytes and may be interspersed with the
        // substreams of a single folder. Normalize these records to the
        // beginning of that folder; a cut may retain them without retaining
        // a fragment of the shared dictionary.
        let group_end = remaining
            .iter()
            .enumerate()
            .filter(|(_, member)| member.has_stream)
            .nth(usize::try_from(count - 1).ok()?)?
            .0
            + 1;
        let group = &remaining[..group_end];
        remaining = &remaining[group_end..];
        let mut aggregate = crc32fast::Hasher::new();
        let mut members = Vec::new();
        let mut total = 0u64;
        for member in group {
            if !member.has_stream {
                layout.push(molt_empty_record(member, compact)?);
                continue;
            }
            if member.is_directory {
                return None;
            }
            let crc = member.crc?;
            total = total.checked_add(member.size)?;
            aggregate.combine(&crc32fast::Hasher::new_with_initial_len(crc, member.size));
            if count > 1 {
                members.push(MoltSubstream {
                    metadata: member.into(),
                    name: &member.name,
                    size: member.size,
                    crc,
                });
            }
        }
        // Android JSON/JNI represents byte counts as signed Long. Check the
        // complete folder before exporting it (this covers every component).
        if total > i64::MAX as u64 || packed == 0 || folder.final_unpack_size()? != total {
            return None;
        }
        let block_crc = aggregate.finalize();
        // In a direct Copy folder the packed bytes are the exact ordered
        // concatenation of its substreams. Reject inconsistent metadata before
        // projecting its whole-pack checksum onto verified per-slice CRCs.
        if direct && checksums[0].is_some_and(|crc| crc != block_crc) {
            return None;
        }
        if folder.unpack_crc.is_some_and(|crc| crc != block_crc) || (direct && packed != total) {
            return None;
        }
        let bcj2 = if parts.len() == 1 {
            None
        } else {
            Some(molt_bcj2_plan(folder, parts, total)?)
        };
        if !compact && bcj2.as_ref().is_some_and(|p| !p.aes.is_empty()) {
            return None; // Legacy callers cannot supply per-branch decryption.
        }
        let plan = molt_stream_plan(folder, count, packed);
        let stream_codec = plan
            .as_ref()
            .map(|p| p.codec)
            .or_else(|| bcj2.as_ref().map(|_| -21));
        if !direct
            && stream_codec.is_none()
            && (molt_fallback_workspace(folder).is_none()
                || count > 64
                || packed > MOLT_SEVENZ_MAX_BLOCK
                || total > MOLT_SEVENZ_MAX_BLOCK
                || folder
                    .unpack_sizes
                    .iter()
                    .any(|&n| n > MOLT_SEVENZ_MAX_BLOCK + 16))
        {
            return None;
        }
        position = position.checked_add(packed)?;
        let mut powers = Vec::new();
        collect_aes_powers_from_folders(std::slice::from_ref(folder), &mut powers);
        validate_kdf_powers_for_open(&powers).ok()?;
        let mut definition = Vec::new();
        let mut unpack_sizes = Vec::new();
        encode_molt_folder(folder, &mut definition, &mut unpack_sizes).ok()?;
        if direct && count > 1 {
            // Each retained slice becomes an independent Copy folder in the new
            // index. Its bytes stay at their original offset, even after a pause.
            for member in members {
                let mut sizes = Vec::new();
                zesven::format::reader::write_variable_u64(&mut sizes, member.size).ok()?;
                if member.size == 0 && member.crc != 0 {
                    return None;
                }
                layout.push(MoltFolder {
                    stream_codec: None,
                    stream_filter: 0,
                    stream_filters: Vec::new(),
                    codec_properties: Vec::new(),
                    stream_aes: None,
                    compressed_size: None,
                    packed_parts: Vec::new(),
                    packed_crcs: if has_checksums {
                        vec![Some(member.crc)]
                    } else {
                        Vec::new()
                    },
                    bcj2_plan: Vec::new(),
                    bcj2_aes: Vec::new(),
                    metadata: member.metadata,
                    members: Vec::new(),
                    directory: false,
                    direct: true,
                    name: member.name,
                    size: member.size,
                    packed: member.size,
                    crc: member.crc,
                    folder: MoltBytes::new(definition.clone(), compact),
                    unpack_sizes: MoltBytes::new(sizes, compact),
                    encrypted: false,
                });
            }
            continue;
        }
        let packed_parts = if bcj2.is_some() {
            parts.to_vec()
        } else {
            Vec::new()
        };
        let (bcj2_plan, bcj2_aes) = bcj2.map(|p| (p.descriptors, p.aes)).unwrap_or_default();
        layout.push(MoltFolder {
            stream_codec,
            stream_filter: plan
                .as_ref()
                .and_then(|p| p.filters.first())
                .map_or(0, |s| *s as i32),
            stream_filters: plan.as_ref().map_or_else(Vec::new, |p| p.filters.clone()),
            codec_properties: plan
                .as_ref()
                .map_or_else(Vec::new, |p| p.codec_properties.clone()),
            compressed_size: plan.as_ref().map(|p| p.compressed_size),
            packed_parts,
            packed_crcs: if has_checksums {
                checksums.to_vec()
            } else {
                Vec::new()
            },
            bcj2_plan,
            bcj2_aes,
            stream_aes: plan.and_then(|p| p.aes),
            metadata: file.into(),
            name: &file.name,
            directory: false,
            direct,
            size: total,
            members,
            packed,
            crc: block_crc,
            folder: MoltBytes::new(definition, compact),
            unpack_sizes: MoltBytes::new(unpack_sizes, compact),
            encrypted: !powers.is_empty(),
        });
    }
    // The first cut replaces everything after the last retained pack stream.
    // A permissive archive reader may ignore arbitrary bytes in this gap;
    // a destructive extractor must account for them before advertising support.
    if streams.next().is_some() || position != packed_end {
        return None;
    }
    // Bound the layout transport as well as its input. This includes names,
    // JSON-escaped paths, descriptor expansion and fixed per-record overhead.
    let mut json = BoundedLayout {
        data: Vec::new(),
        limit: usize::try_from(
            header_budget
                .checked_mul(6)?
                .checked_add(entry_budget.checked_mul(384)?)?,
        )
        .ok()?,
    };
    serde_json::to_writer(&mut json, &layout).ok()?;
    String::from_utf8(json.data).ok()
}

pub(crate) fn decode_molt_sevenz(frame: Vec<u8>, size: usize, password: &str) -> Option<Vec<u8>> {
    if frame.len() as u64 > MOLT_SEVENZ_MAX_BLOCK + MOLT_SEVENZ_MAX_HEADER
        || size as u64 > MOLT_SEVENZ_MAX_BLOCK
    {
        return None;
    }
    let mut reader = Cursor::new(frame);
    let limits = resource_limits_for(Some(&Limits::default()))
        .max_header_bytes(MOLT_SEVENZ_MAX_HEADER)
        .max_entries(32) // Also bounds coder streams and bind pairs inside zesven.
        .max_total_unpacked(size as u64)
        .max_entry_unpacked(size as u64);
    // This entry point receives the single plain-header frame reconstructed by
    // Kotlin. Do not send an arbitrary encoded descriptor to a general decoder.
    let start = StartHeader::parse(&mut reader).ok()?;
    let next = usize::try_from(start.next_header_position()).ok()?;
    let bytes = reader.get_ref().get(next..)?;
    if bytes.len() as u64 != start.next_header_size
        || bytes.len() as u64 > limits.max_header_bytes
        || crc32fast::hash(bytes) != start.next_header_crc
    {
        return None;
    }
    let header = molt_parse_plain_header(bytes, &limits)?;
    let [folder] = header.folders() else {
        return None;
    };
    molt_fallback_workspace(folder)?;
    if folder.final_unpack_size()? != size as u64
        || folder
            .unpack_sizes
            .iter()
            .any(|n| *n > MOLT_SEVENZ_MAX_BLOCK + 16)
        || header.entries().len() != 1
    {
        return None;
    }
    let expected_crc = header.entries().first()?.crc?;
    reader.set_position(0);
    let mut archive =
        zesven::Archive::open_with_password_and_limits(reader, Password::new(password), limits)
            .ok()?;
    let output = archive.extract_entry_to_vec_by_index(0).ok()?;
    (output.len() == size && crc32fast::hash(&output) == expected_crc).then_some(output)
}

fn detect_weak_kdf_notice(powers: &[u8]) -> Option<String> {
    let min_weak = powers
        .iter()
        .copied()
        .filter(|&p| p < AES_KDF_CYCLES_POWER)
        .min()?;
    Some(format!("7z_kdf_weak:{min_weak}:{AES_KDF_CYCLES_POWER}"))
}

fn resolve_edit_kdf_policy(powers: &[u8]) -> Result<(u8, Option<String>)> {
    validate_kdf_powers_for_open(powers)?;
    let mut min_valid: Option<u8> = None;
    let mut max_valid: Option<u8> = None;
    for &power in powers {
        min_valid = Some(min_valid.map_or(power, |m| m.min(power)));
        max_valid = Some(max_valid.map_or(power, |m| m.max(power)));
    }
    let effective = max_valid
        .unwrap_or(0)
        .clamp(AES_KDF_CYCLES_POWER, MAX_NUM_CYCLES_POWER);
    let notice = if effective > AES_KDF_CYCLES_POWER {
        Some(format!("7z_kdf_preserved:{effective}"))
    } else {
        min_valid
            .filter(|&p| p < AES_KDF_CYCLES_POWER)
            .map(|weak| format!("7z_kdf_upgraded:{weak}:{effective}"))
    };
    Ok((effective, notice))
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
    password: &str,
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
    password: Option<&str>,
    options: &CompressionOptions,
) -> Result<()> {
    let af = AtomicFile::new(dest)?;
    let entries = collect_sources(sources, &[dest, af.path()], limits)?;
    let mut state = LimitState::new(limits);
    let write_opts = build_write_options(
        options.level_for(LevelScale::Lzma),
        password,
        options.encrypt_header,
    );
    let out_file = BufWriter::with_capacity(IO_BUF_CAP, File::create(af.path())?);
    let mut writer = Writer::create(out_file)
        .map_err(map_err)?
        .options(write_opts);

    for e in &entries {
        check_cancelled()?;
        let arch_path = archive_path_for(&e.name)?;
        if e.is_dir {
            let meta = EntryMeta::from_path(&e.path).unwrap_or_else(|_| EntryMeta::directory());
            writer.add_directory(arch_path, meta).map_err(map_err)?;
            continue;
        }
        state.begin_entry(&e.name, Some(e.size))?;
        let meta = EntryMeta::from_path(&e.path).unwrap_or_else(|_| EntryMeta::file(e.size));
        let allowance = state.allowance(Some(e.size));
        if e.size == 0 {
            let mut empty = io::empty();
            writer
                .add_stream(arch_path, &mut empty, meta)
                .map_err(map_err)?;
            state.finish_entry(&e.name, Some(0), 0)?;
        } else {
            let src = BufReader::with_capacity(READ_BUF_CAP, File::open(&e.path)?);
            let mut limited = LimitedReader::new(CancelReader::new(src), allowance);
            writer
                .add_stream(arch_path, &mut limited, meta)
                .map_err(map_err)?;
            let actual = limited.count();
            state.finish_entry(&e.name, Some(e.size), actual)?;
        }
    }

    let (_, mut inner) = writer.finish_into_inner().map_err(map_err)?;
    inner.flush()?;
    drop(inner);
    af.commit()
}

fn archive_compressed_size(archive: &Path) -> u64 {
    if let Ok(Some(segments)) = resolve_split_segments(archive) {
        segments
            .iter()
            .filter_map(|p| std::fs::metadata(p).ok().map(|m| m.len()))
            .fold(0u64, u64::saturating_add)
    } else {
        std::fs::metadata(archive).map(|m| m.len()).unwrap_or(0)
    }
}

fn is_likely_decrypt_io(err: &io::Error) -> bool {
    err.raw_os_error().is_none()
        && matches!(
            err.kind(),
            io::ErrorKind::InvalidData
                | io::ErrorKind::InvalidInput
                | io::ErrorKind::UnexpectedEof
                | io::ErrorKind::Other
        )
}

fn check_skipped_entries_for_extract(
    archive: &StreamingArchive<SevenZSource>,
    archive_compressed: u64,
    state: &mut LimitState,
) -> Result<()> {
    let raw_entries = archive.header().entries();
    if let Some(skipped) = archive.skipped_entries().first() {
        let raw_name = skipped
            .raw_path
            .as_deref()
            .map(|b| String::from_utf8_lossy(b).into_owned())
            .unwrap_or_else(|| format!("entry#{}", skipped.index));
        let declared = raw_entries.get(skipped.index).map(|e| e.size).unwrap_or(0);
        state.begin_entry(&raw_name, Some(declared))?;
        if archive_compressed > 0 && declared > 0 {
            state.check_ratio(
                &raw_name,
                archive_compressed,
                state.total_out().saturating_add(declared),
            )?;
        }
        return Err(ArchiveError::security(format!(
            "unsafe archive entry path: {raw_name}"
        )));
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn extract_entry(
    entry: &Entry,
    data: &mut dyn Read,
    root: &Path,
    state: &mut LimitState,
    archive_compressed: u64,
    dir_mtimes: &mut Vec<(PathBuf, u64)>,
    have_password: bool,
    source_guard: &ArchiveSourceGuard,
) -> Result<()> {
    check_cancelled()?;
    let name = entry.path.as_str().to_string();
    let mtime_millis = entry_mtime_millis(entry);
    if entry.is_directory {
        state.begin_entry(&name, Some(0))?;
        if crate::io_util::is_root_dir_entry(&name) {
            if mtime_millis > 0 {
                dir_mtimes.push((root.to_path_buf(), mtime_millis));
            }
            return Ok(());
        }
        let out = safe_join(root, &name)?;
        create_dir_all_checked(root, &out)?;
        if mtime_millis > 0 {
            dir_mtimes.push((out, mtime_millis));
        }
        return Ok(());
    }

    if entry.is_symlink {
        let declared = entry.size;
        return drain_entry(data, state, archive_compressed, &name, declared);
    }

    let declared = entry.size;
    if entry.is_encrypted && !have_password {
        return Err(ArchiveError::password_required(
            "archive requires a password",
        ));
    }
    let out = safe_join(root, &name)?;
    source_guard.reject_overwrite(&out)?;
    let parent = out
        .parent()
        .ok_or_else(|| ArchiveError::invalid("entry has no parent"))?;
    create_dir_all_checked(root, parent)?;
    reject_symlink_ancestors(root, &out)?;
    source_guard.reject_overwrite(&out)?;

    state.begin_entry(&name, Some(declared))?;
    if archive_compressed > 0 {
        state.check_ratio(
            &name,
            archive_compressed,
            state.total_out().saturating_add(declared),
        )?;
    }
    let (pending, file) = PendingOutput::new(&out)?;
    {
        let writer = BufWriter::with_capacity(IO_BUF_CAP, file);
        let mut tee = TeeSink::new(writer, Crc32Sink::new());
        let ratio_rem = if archive_compressed > 0 {
            state
                .ratio_allowance(archive_compressed)
                .saturating_sub(state.total_out())
        } else {
            u64::MAX
        };
        let allowance = state.allowance(Some(declared)).min(ratio_rem);
        let mut limited = LimitedReader::new(CancelReader::new(data), allowance);
        let copy_res = fast_copy(&mut limited, &mut tee).map_err(classify_io);
        let (mut writer, crc_sink) = tee.into_inner();
        match copy_res {
            Ok(_) => {}
            Err(ArchiveError::Io(ref io_err))
                if entry.is_encrypted && have_password && is_likely_decrypt_io(io_err) =>
            {
                return Err(ArchiveError::wrong_password("incorrect password"));
            }
            Err(ArchiveError::Io(ref io_err))
                if entry.is_encrypted && !have_password && is_likely_decrypt_io(io_err) =>
            {
                return Err(ArchiveError::password_required(
                    "archive requires a password",
                ));
            }
            Err(e) => return Err(e),
        }
        writer.flush()?;
        drop(writer);
        let written = limited.count();
        if let Some(expected_crc) = entry.crc32 {
            let actual_crc = crc_sink.finalize();
            if actual_crc != expected_crc {
                if entry.is_encrypted && have_password {
                    return Err(ArchiveError::wrong_password("incorrect password"));
                }
                return Err(ArchiveError::invalid(format!(
                    "CRC mismatch on '{name}': expected {expected_crc:#010x}, got {actual_crc:#010x}"
                )));
            }
        }
        set_file_mode(pending.path())?;
        if mtime_millis > 0 {
            let _ = set_file_mtime(pending.path(), mtime_millis);
        }
        if archive_compressed > 0 {
            state.check_ratio(
                &name,
                archive_compressed,
                state.total_out().saturating_add(written),
            )?;
        }
        state.finish_entry(&name, Some(declared), written)?;
    }
    pending.commit()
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
    extract_impl(archive, dest, limits, Some(password), None)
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
    extract_impl(archive, dest, limits, Some(password), Some(&filters))
}

pub fn extract_from_file(
    file: File,
    dest: &Path,
    limits: &Limits,
    password: Option<&str>,
) -> Result<()> {
    let source_guard = ArchiveSourceGuard::from_file(&file);
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let (pw, have_password) = match password.filter(|p| !p.is_empty()) {
        Some(p) => password_of(p),
        None => (Password::new(""), false),
    };
    let reader = open_streaming_from_file(file, pw, have_password, Some(limits))?;
    extract_with_archive(
        reader,
        archive_compressed,
        dest,
        limits,
        have_password,
        None,
        &source_guard,
    )
}

fn extract_impl(
    archive: &Path,
    dest: &Path,
    limits: &Limits,
    password: Option<&str>,
    filter: Option<&[String]>,
) -> Result<()> {
    let source_guard = match resolve_split_segments(archive)? {
        Some(segs) => ArchiveSourceGuard::from_paths(&segs),
        None => ArchiveSourceGuard::from_path(archive),
    };
    let (pw, have_password) = match password {
        Some(p) => password_of(p),
        None => (Password::new(""), false),
    };
    let reader = open_streaming(archive, pw, have_password, Some(limits))?;
    let archive_compressed = archive_compressed_size(archive);
    extract_with_archive(
        reader,
        archive_compressed,
        dest,
        limits,
        have_password,
        filter,
        &source_guard,
    )
}

fn extract_with_archive(
    mut archive: StreamingArchive<SevenZSource>,
    archive_compressed: u64,
    dest: &Path,
    limits: &Limits,
    have_password: bool,
    filter: Option<&[String]>,
    source_guard: &ArchiveSourceGuard,
) -> Result<()> {
    std::fs::create_dir_all(dest)?;
    let dest_root = std::fs::canonicalize(dest)?;
    let total = archive
        .entries_list()
        .iter()
        .filter(|f| !f.is_directory)
        .filter(|f| filter.is_none_or(|flt| crate::backend::filter_matches(f.path.as_str(), flt)))
        .fold(0u64, |acc, f| acc.saturating_add(f.size));
    progress_reset(total);

    let mut state = LimitState::new(limits);
    check_skipped_entries_for_extract(&archive, archive_compressed, &mut state)?;

    let mut dir_mtimes: Vec<(PathBuf, u64)> = Vec::new();
    let mut iter = archive
        .entries()
        .map_err(|e| map_open_err_pw(e, have_password))?;
    while let Some(entry_res) = iter.next() {
        check_cancelled()?;
        let item = entry_res.map_err(|e| map_open_err_pw(e, have_password))?;
        let entry = item.entry().clone();
        let name = entry.path.as_str().to_string();
        if filter.is_some_and(|f| !crate::backend::filter_matches(&name, f)) {
            if entry.is_directory {
                state.begin_entry(&name, Some(0))?;
            } else {
                let mut reader = EntryReader(&mut iter);
                match drain_entry(
                    &mut reader,
                    &mut state,
                    archive_compressed,
                    &name,
                    entry.size,
                ) {
                    Ok(()) => {}
                    Err(ArchiveError::Io(ref io_err))
                        if entry.is_encrypted && have_password && is_likely_decrypt_io(io_err) =>
                    {
                        return Err(ArchiveError::wrong_password("incorrect password"));
                    }
                    Err(e) => return Err(e),
                }
            }
            continue;
        }
        let mut reader = EntryReader(&mut iter);
        extract_entry(
            &entry,
            &mut reader,
            &dest_root,
            &mut state,
            archive_compressed,
            &mut dir_mtimes,
            have_password,
            source_guard,
        )?;
    }

    apply_dir_mtimes_bottom_up(dir_mtimes);
    Ok(())
}

pub fn list(archive: &Path) -> Result<Vec<String>> {
    let reader = open_streaming(archive, Password::new(""), false, None)?;
    Ok(reader
        .entries_list()
        .iter()
        .map(|f| f.path.as_str().to_string())
        .collect())
}

pub fn list_detailed(archive: &Path) -> Result<PreviewListing> {
    list_detailed_impl(archive, None)
}

pub fn list_detailed_with_password(archive: &Path, password: &str) -> Result<PreviewListing> {
    if password.is_empty() {
        return list_detailed_impl(archive, None);
    }
    list_detailed_impl(archive, Some(password))
}

fn list_detailed_with_archive(archive: StreamingArchive<SevenZSource>) -> Result<PreviewListing> {
    list_detailed_entries(archive, |_| Ok(()))
}

fn list_detailed_entries(
    archive: StreamingArchive<SevenZSource>,
    mut inspect: impl FnMut(&PreviewEntry) -> Result<()>,
) -> Result<PreviewListing> {
    let entries = archive.entries_list();
    let mut out = Vec::with_capacity(entries.len());
    for f in entries {
        check_cancelled()?;
        let is_dir = f.is_directory;
        let modified = entry_mtime_millis(f);
        let item = PreviewEntry {
            name: f.path.as_str().to_string(),
            size: if is_dir { 0 } else { f.size },
            is_dir,
            encrypted: f.is_encrypted,
            modified,
            mode: f.unix_mode().unwrap_or(0),
        };
        inspect(&item)?;
        out.push(item);
    }
    Ok(PreviewListing::new(out))
}

fn list_detailed_impl(archive: &Path, password: Option<&str>) -> Result<PreviewListing> {
    set_last_kdf_notice(None);
    let (pw, have_password) = match password {
        Some(p) => password_of(p),
        None => (Password::new(""), false),
    };
    let reader = open_streaming(archive, pw, have_password, None)?;
    list_detailed_with_archive(reader)
}

pub fn list_detailed_from_file(file: File, password: Option<&str>) -> Result<PreviewListing> {
    set_last_kdf_notice(None);
    let (pw, have_password) = match password.filter(|p| !p.is_empty()) {
        Some(p) => password_of(p),
        None => (Password::new(""), false),
    };
    let reader = open_streaming_from_file(file, pw, have_password, None)?;
    list_detailed_with_archive(reader)
}

#[cfg(feature = "isolated-zip-inspection")]
fn open_inspection_archive(
    file: super::inspection::InspectionReader,
    password: Option<&str>,
    limits: &Limits,
) -> Result<(StreamingArchive<SevenZSource>, bool)> {
    set_last_kdf_notice(None);
    let (pw, have_password) = match password.filter(|p| !p.is_empty()) {
        Some(p) => password_of(p),
        None => (Password::new(""), false),
    };
    let probe_file = Some(file.clone());
    let source = SevenZSource::Inspection(BufReader::with_capacity(IO_BUF_CAP, file));
    let reader =
        open_streaming_from_source(source, probe_file, pw, have_password, Some(limits), true)?;
    if reader.has_skipped_entries() {
        return Err(ArchiveError::invalid("7z catalog contains skipped entries"));
    }
    Ok((reader, have_password))
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn inspect_from_file(
    file: super::inspection::InspectionReader,
    password: Option<&str>,
    budget: &mut super::inspection::CatalogBudget,
) -> Result<PreviewListing> {
    let limits = Limits {
        max_entries: super::inspection::MAX_ENTRIES,
        ..Limits::default()
    };
    let (reader, _) = open_inspection_archive(file, password, &limits)?;
    list_detailed_entries(reader, |entry| budget.check(entry))
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn extract_isolated(
    file: super::inspection::InspectionReader,
    password: Option<&str>,
    limits: &Limits,
    spool: &mut super::inspection::transaction::Spool,
) -> Result<()> {
    let (mut archive, have_password) = open_inspection_archive(file, password, limits)?;
    let mut iter = archive
        .entries()
        .map_err(|e| map_open_err_pw(e, have_password))?;
    while let Some(item) = iter.next() {
        check_cancelled()?;
        let entry = item
            .map_err(|e| map_open_err_pw(e, have_password))?
            .entry()
            .clone();
        let name = entry.path.as_str();
        let modified = entry_mtime_millis(&entry);
        if entry.is_directory {
            if spool.selected(name) {
                spool.record(name, 0, modified, true)?;
            }
        } else if entry.is_symlink {
            return Err(ArchiveError::Unsupported("isolated link extraction".into()));
        } else {
            if entry.is_encrypted && !have_password {
                return Err(ArchiveError::password_required(
                    "archive requires a password",
                ));
            }
            let result = spool.copy(
                name,
                modified,
                Some(entry.size),
                0,
                &mut EntryReader(&mut iter),
                entry.crc32,
            );
            match result {
                Err(ArchiveError::Io(ref e)) if entry.is_encrypted && is_likely_decrypt_io(e) => {
                    return Err(ArchiveError::wrong_password("incorrect password"));
                }
                Err(ArchiveError::Invalid(ref reason))
                    if entry.is_encrypted && reason == "member CRC mismatch" =>
                {
                    return Err(ArchiveError::wrong_password("incorrect password"));
                }
                other => other?,
            }
        }
    }
    Ok(())
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn inspect_read_from_file(
    file: super::inspection::InspectionReader,
    entry_name: &str,
    password: Option<&str>,
    max_bytes: u64,
    limits: &Limits,
) -> Result<Vec<u8>> {
    let compressed = file.len();
    let (archive, have_password) = open_inspection_archive(file, password, limits)?;
    let target = trim_name(&sanitize_entry_name(entry_name)?);
    let mut found = None;
    let mut pre_state = LimitState::new(limits);
    if let Some(unpack) = archive.header().unpack_info.as_ref() {
        let mut total_folder_out = 0u64;
        for folder in &unpack.folders {
            let folder_out = folder
                .final_unpack_size()
                .ok_or_else(|| ArchiveError::limit("7z folder unpack size overflow"))?;
            total_folder_out = total_folder_out
                .checked_add(folder_out)
                .ok_or_else(|| ArchiveError::limit("7z folder unpack budget overflow"))?;
        }
        if total_folder_out > limits.max_total_size {
            return Err(ArchiveError::limit("isolated 7z folder output budget"));
        }
        if compressed > 0 {
            pre_state.check_ratio("7z-folders", compressed, total_folder_out)?;
        }
    }
    for entry in archive.entries_list() {
        check_cancelled()?;
        let name = entry.path.as_str();
        let is_target = trim_name(name) == target;
        if found.is_none() && !entry.is_directory {
            pre_state.begin_entry(name, Some(entry.size))?;
            pre_state.account_bytes(entry.size)?;
            if compressed > 0 {
                pre_state.check_ratio(name, compressed, pre_state.total_out())?;
            }
        }
        if is_target {
            if found.is_some() {
                return Err(ArchiveError::invalid("ambiguous 7z entry"));
            }
            if entry.is_directory || entry.is_symlink {
                return Err(ArchiveError::invalid("entry is not a regular file"));
            }
            if entry.size > max_bytes {
                return Err(ArchiveError::limit("isolated 7z member output"));
            }
            if entry.size != 0 && entry.crc32.is_none() {
                return Err(ArchiveError::Unsupported(
                    "7z selected member lacks a stored CRC".into(),
                ));
            }
            found = Some(entry.size);
        }
    }
    let declared = found.ok_or_else(|| ArchiveError::invalid("entry not found"))?;
    let data = read_entry_bytes_with_archive(
        archive,
        compressed,
        entry_name,
        have_password,
        max_bytes,
        limits,
    )?;
    if data.len() as u64 != declared {
        return Err(ArchiveError::invalid("isolated 7z member size mismatch"));
    }
    Ok(data)
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn inspect_test_from_file(
    file: super::inspection::InspectionReader,
    password: Option<&str>,
    limits: &Limits,
) -> Result<TestReport> {
    let compressed = file.len();
    let (archive, have_password) = open_inspection_archive(file, password, limits)?;
    test_with_archive(archive, compressed, limits, have_password)
}

fn search_content_with_archive(
    mut archive: StreamingArchive<SevenZSource>,
    archive_compressed: u64,
    needle: &str,
    case_sensitive: bool,
    have_password: bool,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    let limits = Limits::default();
    let mut state = LimitState::new(&limits);
    check_skipped_entries_for_extract(&archive, archive_compressed, &mut state)?;
    let mut out: Vec<ContentMatch> = Vec::new();
    let mut iter = archive
        .entries()
        .map_err(|e| map_open_err_pw(e, have_password))?;
    while let Some(entry_res) = iter.next() {
        check_cancelled()?;
        if out.len() >= MAX_SEARCH_MATCHES {
            break;
        }
        let item = entry_res.map_err(|e| map_open_err_pw(e, have_password))?;
        let entry = item.entry().clone();
        let name = entry.path.as_str().to_string();
        state.begin_entry(&name, Some(0))?;
        if entry.is_directory {
            continue;
        }
        if entry.is_encrypted && !have_password {
            return Err(ArchiveError::password_required(
                "archive requires a password",
            ));
        }
        let Some(mut scanner) = Scanner::new(needle, case_sensitive, max_bytes) else {
            break;
        };
        let ratio_rem = if archive_compressed > 0 {
            state
                .ratio_allowance(archive_compressed)
                .saturating_sub(state.total_out())
        } else {
            u64::MAX
        };
        let allowance = state.allowance(None).min(ratio_rem);
        let mut reader = EntryReader(&mut iter);
        let mut limited = LimitedReader::without_progress(&mut reader, allowance);
        let scan_err: Option<ArchiveError> = crate::content_search::with_scan_buf(|buf| {
            while !scanner.is_done() {
                if is_cancelled() {
                    return Some(ArchiveError::Cancelled);
                }
                match scanner.read_chunk(&mut limited, buf).map_err(classify_io) {
                    Ok(0) => break,
                    Ok(n) => scanner.feed(&buf[..n]),
                    Err(e) => return Some(e),
                }
            }
            None
        });
        let read_bytes = limited.count();
        state.account_bytes(read_bytes)?;
        if archive_compressed > 0 {
            state.check_ratio(&name, archive_compressed, state.total_out())?;
        }
        if let Some(err) = scan_err {
            return Err(match err {
                ArchiveError::Io(ref io_err)
                    if entry.is_encrypted && have_password && is_likely_decrypt_io(io_err) =>
                {
                    ArchiveError::wrong_password("incorrect password")
                }
                other => other,
            });
        }
        if let Some(m) = scanner.finish() {
            out.push(ContentMatch {
                name: name.clone(),
                line: m.line,
                snippet: m.snippet,
            });
            if out.len() >= MAX_SEARCH_MATCHES {
                break;
            }
        }
        let before_drain = limited.count();
        let drain_res = fast_copy(&mut limited, &mut io::sink()).map_err(classify_io);
        let extra = limited.count().saturating_sub(before_drain);
        if extra > 0 {
            state.account_bytes(extra)?;
            if archive_compressed > 0 {
                state.check_ratio(&name, archive_compressed, state.total_out())?;
            }
        }
        if let Err(e) = drain_res {
            return Err(match e {
                ArchiveError::Io(ref io_err)
                    if entry.is_encrypted && have_password && is_likely_decrypt_io(io_err) =>
                {
                    ArchiveError::wrong_password("incorrect password")
                }
                other => other,
            });
        }
    }
    Ok(out)
}

pub fn search_content(
    archive: &Path,
    needle: &str,
    case_sensitive: bool,
    password: Option<&str>,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    let (pw, have_password) = match password {
        Some(p) => password_of(p),
        None => (Password::new(""), false),
    };
    let archive_compressed = archive_compressed_size(archive);
    let default_limits = Limits::default();
    let reader = open_streaming(archive, pw, have_password, Some(&default_limits))?;
    search_content_with_archive(
        reader,
        archive_compressed,
        needle,
        case_sensitive,
        have_password,
        max_bytes,
    )
}

pub fn search_content_from_file(
    file: File,
    needle: &str,
    case_sensitive: bool,
    password: Option<&str>,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    let (pw, have_password) = match password.filter(|p| !p.is_empty()) {
        Some(p) => password_of(p),
        None => (Password::new(""), false),
    };
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let default_limits = Limits::default();
    let reader = open_streaming_from_file(file, pw, have_password, Some(&default_limits))?;
    search_content_with_archive(
        reader,
        archive_compressed,
        needle,
        case_sensitive,
        have_password,
        max_bytes,
    )
}

pub fn read_entry_bytes(
    archive: &Path,
    entry_name: &str,
    password: Option<&str>,
    max_bytes: u64,
) -> Result<Vec<u8>> {
    let (pw, have_password) = match password.filter(|p| !p.is_empty()) {
        Some(p) => password_of(p),
        None => (Password::new(""), false),
    };
    let archive_compressed = archive_compressed_size(archive);
    let default_limits = Limits::default();
    let reader = open_streaming(archive, pw, have_password, Some(&default_limits))?;
    read_entry_bytes_with_archive(
        reader,
        archive_compressed,
        entry_name,
        have_password,
        max_bytes,
        &default_limits,
    )
}

pub fn read_entry_bytes_from_file(
    file: File,
    entry_name: &str,
    password: Option<&str>,
    max_bytes: u64,
) -> Result<Vec<u8>> {
    let (pw, have_password) = match password.filter(|p| !p.is_empty()) {
        Some(p) => password_of(p),
        None => (Password::new(""), false),
    };
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let default_limits = Limits::default();
    let reader = open_streaming_from_file(file, pw, have_password, Some(&default_limits))?;
    read_entry_bytes_with_archive(
        reader,
        archive_compressed,
        entry_name,
        have_password,
        max_bytes,
        &default_limits,
    )
}

fn read_entry_bytes_with_archive(
    mut archive: StreamingArchive<SevenZSource>,
    archive_compressed: u64,
    entry_name: &str,
    have_password: bool,
    max_bytes: u64,
    limits: &Limits,
) -> Result<Vec<u8>> {
    let target = trim_name(&sanitize_entry_name(entry_name)?);
    if target.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    if !have_password {
        for f in archive.entries_list() {
            if trim_name(f.path.as_str()) == target && !f.is_directory && f.is_encrypted {
                return Err(ArchiveError::password_required(
                    "archive entry requires a password",
                ));
            }
        }
    }
    let mut state = LimitState::new(limits);
    check_skipped_entries_for_extract(&archive, archive_compressed, &mut state)?;
    let mut iter = archive
        .entries()
        .map_err(|e| map_open_err_pw(e, have_password))?;
    while let Some(entry_res) = iter.next() {
        check_cancelled()?;
        let item = entry_res.map_err(|e| map_open_err_pw(e, have_password))?;
        let entry = item.entry().clone();
        let name = entry.path.as_str().to_string();
        let trimmed = trim_name(&name);
        state.begin_entry(&name, Some(entry.size))?;
        if entry.is_directory {
            if trimmed == target {
                return Err(ArchiveError::invalid("entry is a directory"));
            }
            continue;
        }
        if archive_compressed > 0 {
            state.check_ratio(
                &name,
                archive_compressed,
                state.total_out().saturating_add(entry.size),
            )?;
        }
        let ratio_rem = if archive_compressed > 0 {
            state
                .ratio_allowance(archive_compressed)
                .saturating_sub(state.total_out())
        } else {
            u64::MAX
        };
        let allowance = state.allowance(None).min(ratio_rem);
        let mut reader = EntryReader(&mut iter);
        if trimmed == target {
            if entry.size > max_bytes {
                return Err(ArchiveError::limit(format!(
                    "entry '{target}' size {} exceeds max {} bytes",
                    entry.size, max_bytes
                )));
            }
            let cap = max_bytes.min(allowance).saturating_add(1);
            let mut limited = LimitedReader::without_progress(&mut reader, cap);
            let buf = Vec::with_capacity((entry.size.min(max_bytes).min(1024 * 1024)) as usize);
            let mut tee = TeeSink::new(buf, Crc32Sink::new());
            let read_res = fast_copy(&mut limited, &mut tee).map_err(classify_io);
            let (buf, crc_sink) = tee.into_inner();
            let read_bytes = limited.count();
            state.account_bytes(read_bytes)?;
            if archive_compressed > 0 {
                state.check_ratio(&name, archive_compressed, state.total_out())?;
            }
            if let Err(err) = read_res {
                return Err(match err {
                    ArchiveError::Io(ref io_err)
                        if have_password && is_likely_decrypt_io(io_err) =>
                    {
                        ArchiveError::wrong_password("incorrect password")
                    }
                    ArchiveError::Io(ref io_err)
                        if !have_password && is_likely_decrypt_io(io_err) =>
                    {
                        ArchiveError::password_required("archive entry requires a password")
                    }
                    other => other,
                });
            }
            if (buf.len() as u64) > max_bytes {
                return Err(ArchiveError::limit(format!(
                    "entry '{target}' exceeds max {} bytes",
                    max_bytes
                )));
            }
            if let Some(expected_crc) = entry.crc32 {
                let actual_crc = crc_sink.finalize();
                if actual_crc != expected_crc {
                    if entry.is_encrypted && have_password {
                        return Err(ArchiveError::wrong_password("incorrect password"));
                    }
                    return Err(ArchiveError::invalid(format!(
                        "CRC mismatch on '{target}': expected {expected_crc:#010x}, got {actual_crc:#010x}"
                    )));
                }
            }
            return Ok(buf);
        }

        let mut limited = LimitedReader::without_progress(&mut reader, allowance);
        let drain_res = fast_copy(&mut limited, &mut io::sink()).map_err(classify_io);
        let drained = limited.count();
        state.account_bytes(drained)?;
        if archive_compressed > 0 {
            state.check_ratio(&name, archive_compressed, state.total_out())?;
        }
        if let Err(err) = drain_res {
            return Err(match err {
                ArchiveError::Io(ref io_err) if have_password && is_likely_decrypt_io(io_err) => {
                    ArchiveError::wrong_password("incorrect password")
                }
                ArchiveError::Io(ref io_err) if !have_password && is_likely_decrypt_io(io_err) => {
                    ArchiveError::password_required("archive entry requires a password")
                }
                other => other,
            });
        }
    }
    Err(ArchiveError::invalid(format!("entry '{target}' not found")))
}

pub fn test(archive: &Path, limits: &Limits) -> Result<TestReport> {
    test_impl(archive, limits, None)
}

pub fn test_with_password(archive: &Path, limits: &Limits, password: &str) -> Result<TestReport> {
    if password.is_empty() {
        return test_impl(archive, limits, None);
    }
    test_impl(archive, limits, Some(password))
}

pub fn test_from_file(file: File, limits: &Limits, password: Option<&str>) -> Result<TestReport> {
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let (pw, have_password) = match password.filter(|p| !p.is_empty()) {
        Some(p) => password_of(p),
        None => (Password::new(""), false),
    };
    let reader = open_streaming_from_file(file, pw, have_password, Some(limits))?;
    test_with_archive(reader, archive_compressed, limits, have_password)
}

fn test_impl(archive: &Path, limits: &Limits, password: Option<&str>) -> Result<TestReport> {
    let (pw, have_password) = match password {
        Some(p) => password_of(p),
        None => (Password::new(""), false),
    };
    let reader = open_streaming(archive, pw, have_password, Some(limits))?;
    let archive_compressed = archive_compressed_size(archive);
    test_with_archive(reader, archive_compressed, limits, have_password)
}

fn test_with_archive(
    mut archive: StreamingArchive<SevenZSource>,
    archive_compressed: u64,
    limits: &Limits,
    have_password: bool,
) -> Result<TestReport> {
    progress_reset(0);
    let mut state = LimitState::new(limits);
    let mut failures: Vec<TestFailure> = Vec::new();
    let mut total_size: u64 = 0;
    let mut count: usize = 0;

    {
        let raw_entries = archive.header().entries();
        for skipped in archive.skipped_entries() {
            check_cancelled()?;
            count += 1;
            let raw_name = skipped
                .raw_path
                .as_deref()
                .map(|b| String::from_utf8_lossy(b).into_owned())
                .unwrap_or_else(|| format!("entry#{}", skipped.index));
            let declared = raw_entries.get(skipped.index).map(|e| e.size).unwrap_or(0);
            state.begin_entry(&raw_name, Some(declared))?;
            if archive_compressed > 0 && declared > 0 {
                state.check_ratio(
                    &raw_name,
                    archive_compressed,
                    state.total_out().saturating_add(declared),
                )?;
            }
            push_test_failure(&mut failures, raw_name, "unsafe entry name".to_string());
        }
    }

    let mut iter = archive
        .entries()
        .map_err(|e| map_open_err_pw(e, have_password))?;
    while let Some(entry_res) = iter.next() {
        check_cancelled()?;
        let item = entry_res.map_err(|e| map_open_err_pw(e, have_password))?;
        let entry = item.entry().clone();
        let name = entry.path.as_str().to_string();
        count += 1;
        if entry.is_directory {
            match state.begin_entry(&name, Some(0)) {
                Ok(()) => {}
                Err(e) if e.is_fatal() => return Err(e),
                Err(e) => push_test_failure(&mut failures, name, e.to_string()),
            }
            continue;
        }

        let declared = entry.size;
        if sanitize_entry_name(&name).is_err() {
            state.begin_entry(&name, Some(0))?;
            push_test_failure(&mut failures, name.clone(), "unsafe entry name".to_string());
            let mut reader = EntryReader(&mut iter);
            if let Err(e) =
                drain_entry(&mut reader, &mut state, archive_compressed, &name, declared)
                && e.is_fatal()
            {
                return Err(e);
            }
            continue;
        }

        match state.begin_entry(&name, Some(declared)) {
            Ok(()) => {}
            Err(e) if e.is_fatal() => return Err(e),
            Err(e) => {
                push_test_failure(&mut failures, name.clone(), e.to_string());
                let mut reader = EntryReader(&mut iter);
                if let Err(de) =
                    drain_entry(&mut reader, &mut state, archive_compressed, &name, declared)
                    && de.is_fatal()
                {
                    return Err(de);
                }
                continue;
            }
        }

        if entry.is_encrypted && !have_password {
            return Err(ArchiveError::password_required(
                "archive requires a password",
            ));
        }
        if archive_compressed > 0 {
            state.check_ratio(
                &name,
                archive_compressed,
                state.total_out().saturating_add(declared),
            )?;
        }
        let ratio_rem = if archive_compressed > 0 {
            state
                .ratio_allowance(archive_compressed)
                .saturating_sub(state.total_out())
        } else {
            u64::MAX
        };
        let allowance = state.allowance(Some(declared)).min(ratio_rem);
        let mut reader = EntryReader(&mut iter);
        let mut limited = LimitedReader::new(CancelReader::new(&mut reader), allowance);
        let mut crc_sink = Crc32Sink::new();
        match fast_copy(&mut limited, &mut crc_sink).map_err(classify_io) {
            Ok(_) => {
                let written = limited.count();
                if archive_compressed > 0 {
                    state.check_ratio(
                        &name,
                        archive_compressed,
                        state.total_out().saturating_add(written),
                    )?;
                }
                if let Some(expected_crc) = entry.crc32 {
                    let actual_crc = crc_sink.finalize();
                    if actual_crc != expected_crc {
                        if entry.is_encrypted && have_password {
                            return Err(ArchiveError::wrong_password("incorrect password"));
                        }
                        state.account_bytes(written)?;
                        push_test_failure(
                            &mut failures,
                            name,
                            format!(
                                "CRC mismatch: expected {expected_crc:#010x}, got {actual_crc:#010x}"
                            ),
                        );
                        continue;
                    }
                }
                match state.finish_entry(&name, Some(declared), written) {
                    Ok(()) => {
                        total_size = total_size.saturating_add(written);
                    }
                    Err(e) if e.is_fatal() => return Err(e),
                    Err(e) => push_test_failure(&mut failures, name, e.to_string()),
                }
            }
            Err(e) if e.is_fatal() => return Err(e),
            Err(ArchiveError::Io(ref io_err))
                if entry.is_encrypted && have_password && is_likely_decrypt_io(io_err) =>
            {
                return Err(ArchiveError::wrong_password("incorrect password"));
            }
            Err(e) => {
                let already = limited.count();
                state.account_bytes(already)?;
                push_test_failure(&mut failures, name, e.to_string());
                // Solid folder decoders (notably lzma-rust2's Lzma2Reader) can
                // enter a poisoned infinite loop if read again after a decode
                // error. Stop instead of draining or advancing the folder.
                break;
            }
        }
    }

    Ok(TestReport {
        entries: count,
        total_size,
        failures,
        password_required: false,
    })
}

fn trim_name(value: &str) -> String {
    let normalized = value.replace('\\', "/");
    let mut s = normalized.as_str();
    while let Some(rest) = s.strip_prefix("./") {
        s = rest;
    }
    s.trim_end_matches('/').to_string()
}

fn entry_matches(entry: &str, target: &str) -> bool {
    let e = trim_name(entry);
    let t = trim_name(target);
    if t.is_empty() {
        return false;
    }
    e == t || e.starts_with(&format!("{t}/"))
}

fn normalize_targets(names: &[String]) -> Result<Vec<String>> {
    let mut out = Vec::with_capacity(names.len());
    for n in names {
        let s = sanitize_entry_name(n)?;
        if s.is_empty() {
            return Err(ArchiveError::invalid("empty entry name"));
        }
        out.push(trim_name(&s));
    }
    Ok(out)
}

fn normalize_dest_dir(dest_dir: &str) -> Result<String> {
    let t = dest_dir.trim().replace('\\', "/");
    let t = t.trim_matches('/').to_string();
    if t.is_empty() {
        return Ok(String::new());
    }
    Ok(trim_name(&sanitize_entry_name(&t)?))
}

enum EditKind {
    Delete(Vec<String>),
    Rename {
        from: String,
        to: String,
    },
    Add {
        replace: HashSet<String>,
    },
    Meta {
        target: String,
        modified_millis: u64,
    },
}

fn validate_rename(existing: &[String], from: &str, to: &str) -> Result<()> {
    let mut from_found = false;
    for n in existing {
        if entry_matches(n, from) {
            from_found = true;
            break;
        }
    }
    if !from_found {
        return Err(ArchiveError::invalid(format!("entry '{from}' not found")));
    }
    let outside: HashSet<String> = existing
        .iter()
        .filter(|n| !entry_matches(n, from))
        .cloned()
        .collect();
    for n in existing {
        if entry_matches(n, from) {
            let rest = n[from.len()..].to_string();
            let candidate = format!("{to}{rest}");
            if outside.contains(&candidate) {
                return Err(ArchiveError::invalid(format!(
                    "entry '{candidate}' already exists"
                )));
            }
        }
    }
    if outside.contains(to) {
        return Err(ArchiveError::invalid(format!(
            "entry '{to}' already exists"
        )));
    }
    Ok(())
}

fn drain_entry(
    data: &mut dyn Read,
    state: &mut LimitState,
    archive_compressed: u64,
    name: &str,
    declared: u64,
) -> Result<()> {
    state.begin_entry(name, Some(declared))?;
    if archive_compressed > 0 {
        state.check_ratio(
            name,
            archive_compressed,
            state.total_out().saturating_add(declared),
        )?;
    }
    let ratio_rem = if archive_compressed > 0 {
        state
            .ratio_allowance(archive_compressed)
            .saturating_sub(state.total_out())
    } else {
        u64::MAX
    };
    let allowance = state.allowance(Some(declared)).min(ratio_rem);
    let mut limited = LimitedReader::without_progress(CancelReader::new(data), allowance);
    let drain_res = fast_copy(&mut limited, &mut io::sink()).map_err(classify_io);
    let drained = limited.count();
    if let Err(e) = drain_res {
        state.account_bytes(drained)?;
        if archive_compressed > 0 {
            state.check_ratio(name, archive_compressed, state.total_out())?;
        }
        return Err(e);
    }
    if archive_compressed > 0 {
        state.check_ratio(
            name,
            archive_compressed,
            state.total_out().saturating_add(drained),
        )?;
    }
    state.finish_entry(name, Some(declared), drained)?;
    progress_add(drained);
    Ok(())
}

fn entry_meta_from_entry(entry: &Entry, override_mtime_ms: Option<u64>) -> Result<EntryMeta> {
    let mut meta = if entry.is_directory {
        EntryMeta::directory()
    } else {
        EntryMeta::file(entry.size)
    };
    if let Some(ms) = override_mtime_ms {
        meta = meta.modification_time(millis_to_filetime(ms)?);
    } else if let Some(ft) = entry.modification_time {
        meta = meta.modification_time(ft);
    }
    if let Some(ct) = entry.creation_time {
        meta = meta.creation_time(ct);
    }
    if let Some(attrs) = entry.attributes {
        meta = meta.attributes(attrs);
    }
    Ok(meta)
}

fn edit_impl(
    archive: &Path,
    password: Option<&str>,
    kind: EditKind,
    additions: &[SourceEntry],
) -> Result<()> {
    edit_impl_with_limits(archive, password, kind, additions, &Limits::default())
}

fn edit_impl_with_limits(
    archive: &Path,
    password: Option<&str>,
    kind: EditKind,
    additions: &[SourceEntry],
    limits: &Limits,
) -> Result<()> {
    edit_impl_full(archive, password, kind, additions, &[], limits)
}

fn edit_impl_full(
    archive: &Path,
    password: Option<&str>,
    kind: EditKind,
    additions: &[SourceEntry],
    mem_additions: &[(&str, &[u8])],
    limits: &Limits,
) -> Result<()> {
    if resolve_split_segments(archive)?.is_some() {
        return Err(ArchiveError::Unsupported(
            "Editing split 7z archives is not supported".to_string(),
        ));
    }
    let lock = archive_edit_lock(archive)?;
    let _edit = lock.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    edit_to(
        EditTarget::Path(archive),
        password,
        kind,
        additions,
        mem_additions,
        limits,
    )
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn edit_isolated(
    files: &super::inspection::edit::Files,
    change: Change<'_>,
    password: Option<&str>,
) -> Result<()> {
    let limits = Limits {
        max_entries: super::inspection::MAX_ENTRIES,
        ..Limits::default()
    };
    let target = EditTarget::Worker(files);
    let kind = match change {
        Change::Delete(names) => EditKind::Delete(names),
        Change::Rename(from, to) => EditKind::Rename { from, to },
        Change::Meta(target, Some(modified_millis), None) => EditKind::Meta {
            target,
            modified_millis,
        },
        Change::Meta(..) => return Err(ArchiveError::Unsupported("7z metadata mode".into())),
        Change::Add => EditKind::Add {
            replace: files.sources.iter().map(|e| e.name.clone()).collect(),
        },
        Change::Update(name, content) => {
            return edit_to(
                target,
                password,
                EditKind::Add {
                    replace: HashSet::from([name.clone()]),
                },
                &[],
                &[(&name, content)],
                &limits,
            );
        }
    };
    edit_to(target, password, kind, &files.sources, &[], &limits)
}

fn edit_to(
    archive: EditTarget<'_>,
    password: Option<&str>,
    kind: EditKind,
    additions: &[SourceEntry],
    mem_additions: &[(&str, &[u8])],
    limits: &Limits,
) -> Result<()> {
    check_cancelled()?;
    let (mut reader, have_password, archive_compressed) = match archive {
        EditTarget::Path(path) => {
            let (pw, supplied) = password
                .map(password_of)
                .unwrap_or_else(|| (Password::new(""), false));
            (
                open_streaming(path, pw, supplied, Some(limits))?,
                supplied,
                archive_compressed_size(path),
            )
        }
        #[cfg(feature = "isolated-zip-inspection")]
        EditTarget::Worker(files) => {
            let (reader, supplied) =
                open_inspection_archive(files.input.clone(), password, limits)?;
            (reader, supplied, files.input.len())
        }
    };
    let (existing, existing_dirs, has_encrypted, existing_bytes): (
        Vec<String>,
        HashSet<String>,
        bool,
        u64,
    ) = {
        let entries = reader.entries_list();
        let names = entries.iter().map(|f| trim_name(f.path.as_str())).collect();
        let dirs = entries
            .iter()
            .filter(|f| f.is_directory)
            .map(|f| trim_name(f.path.as_str()))
            .collect();
        let enc = entries.iter().any(|f| !f.is_directory && f.is_encrypted);
        let bytes = entries
            .iter()
            .filter(|f| !f.is_directory)
            .fold(0u64, |acc, f| acc.saturating_add(f.size));
        (names, dirs, enc, bytes)
    };
    if has_encrypted && !have_password {
        return Err(ArchiveError::password_required(
            "archive requires a password",
        ));
    }
    if let EditKind::Rename { from, to } = &kind {
        validate_rename(&existing, from, to)?;
    }
    if let EditKind::Meta { target, .. } = &kind
        && !existing.iter().any(|n| n == target)
    {
        return Err(ArchiveError::invalid(format!("entry '{target}' not found")));
    }
    for (name, _) in mem_additions {
        if existing_dirs.contains(*name) {
            return Err(ArchiveError::invalid(format!(
                "entry '{name}' is a directory"
            )));
        }
        if !existing.iter().any(|n| n == name) {
            return Err(ArchiveError::invalid(format!("entry '{name}' not found")));
        }
    }

    set_last_kdf_notice(None);
    let (af, out) = archive.output()?;
    let mut state = LimitState::new(limits);
    check_skipped_entries_for_extract(&reader, archive_compressed, &mut state)?;
    let encrypt_header = reader.header().header_encrypted || have_password;
    let (kdf_cycles_power, kdf_notice) = if have_password {
        let existing_powers = match archive {
            EditTarget::Path(path) => inspect_archive_kdf_powers(path, reader.header()),
            #[cfg(feature = "isolated-zip-inspection")]
            EditTarget::Worker(files) => {
                let mut powers = Vec::new();
                collect_aes_powers_from_folders(reader.header().folders(), &mut powers);
                inspect_encoded_header_kdf_powers_reader(&mut files.input.clone(), &mut powers);
                powers
            }
        };
        resolve_edit_kdf_policy(&existing_powers)?
    } else {
        (AES_KDF_CYCLES_POWER, None)
    };
    let write_opts =
        build_write_options_with_cycles(None, password, encrypt_header, kdf_cycles_power);
    let out_file = BufWriter::with_capacity(IO_BUF_CAP, out);
    let mut writer = Writer::create(out_file)
        .map_err(map_err)?
        .options(write_opts);

    let addition_bytes = additions
        .iter()
        .filter(|e| !e.is_dir)
        .fold(0u64, |acc, e| acc.saturating_add(e.size))
        .saturating_add(
            mem_additions
                .iter()
                .fold(0u64, |acc, (_, b)| acc.saturating_add(b.len() as u64)),
        );
    progress_reset(existing_bytes.saturating_add(addition_bytes));

    {
        let mut iter = reader
            .entries()
            .map_err(|e| map_open_err_pw(e, have_password))?;
        while let Some(entry_res) = iter.next() {
            check_cancelled()?;
            let item = entry_res.map_err(|e| map_open_err_pw(e, have_password))?;
            let entry = item.entry().clone();
            let name = entry.path.as_str().to_string();
            let trimmed = trim_name(&name);

            let mut skip_this = false;
            match &kind {
                EditKind::Delete(targets) => {
                    if targets.iter().any(|t| entry_matches(&name, t)) {
                        skip_this = true;
                    }
                }
                EditKind::Add { replace } => {
                    if replace.contains(&trimmed) {
                        skip_this = true;
                    }
                }
                EditKind::Rename { .. } | EditKind::Meta { .. } => {}
            }
            if skip_this {
                if !entry.is_directory {
                    let mut entry_reader = EntryReader(&mut iter);
                    match drain_entry(
                        &mut entry_reader,
                        &mut state,
                        archive_compressed,
                        &name,
                        entry.size,
                    ) {
                        Ok(()) => {}
                        Err(ArchiveError::Io(ref io_err))
                            if entry.is_encrypted
                                && have_password
                                && is_likely_decrypt_io(io_err) =>
                        {
                            return Err(ArchiveError::wrong_password("incorrect password"));
                        }
                        Err(e) => return Err(e),
                    }
                }
                continue;
            }

            let mut final_name = trimmed.clone();
            let mut override_mtime: Option<u64> = None;
            match &kind {
                EditKind::Rename { from, to } => {
                    if entry_matches(&name, from) {
                        let rest = &trimmed[from.len()..];
                        final_name = format!("{to}{rest}");
                    }
                }
                EditKind::Meta {
                    target,
                    modified_millis,
                } => {
                    if trimmed == *target {
                        override_mtime = Some(*modified_millis);
                    }
                }
                EditKind::Delete(_) | EditKind::Add { .. } => {}
            }

            let arch_path = archive_path_for(&final_name)?;
            let meta = entry_meta_from_entry(&entry, override_mtime)?;
            if entry.is_directory {
                writer.add_directory(arch_path, meta).map_err(map_err)?;
                continue;
            }

            let declared = entry.size;
            state.begin_entry(&final_name, Some(declared))?;
            if archive_compressed > 0 {
                state.check_ratio(
                    &final_name,
                    archive_compressed,
                    state.total_out().saturating_add(declared),
                )?;
            }
            let ratio_rem = if archive_compressed > 0 {
                state
                    .ratio_allowance(archive_compressed)
                    .saturating_sub(state.total_out())
            } else {
                u64::MAX
            };
            let allowance = state.allowance(Some(declared)).min(ratio_rem);
            let mut entry_reader = EntryReader(&mut iter);
            let mut limited = LimitedReader::new(CancelReader::new(&mut entry_reader), allowance);
            match writer
                .add_stream(arch_path, &mut limited, meta)
                .map_err(map_err)
            {
                Ok(()) => {}
                Err(ArchiveError::Io(ref io_err))
                    if entry.is_encrypted && have_password && is_likely_decrypt_io(io_err) =>
                {
                    return Err(ArchiveError::wrong_password("incorrect password"));
                }
                Err(e) => {
                    state.account_bytes(limited.count())?;
                    if archive_compressed > 0 {
                        state.check_ratio(&final_name, archive_compressed, state.total_out())?;
                    }
                    return Err(e);
                }
            }
            let written = limited.count();
            if archive_compressed > 0 {
                state.check_ratio(
                    &final_name,
                    archive_compressed,
                    state.total_out().saturating_add(written),
                )?;
            }
            state.finish_entry(&final_name, Some(declared), written)?;
        }
    }

    for e in additions {
        check_cancelled()?;
        let arch_path = archive_path_for(&e.name)?;
        if e.is_dir {
            let meta = EntryMeta::from_path(&e.path).unwrap_or_else(|_| EntryMeta::directory());
            writer.add_directory(arch_path, meta).map_err(map_err)?;
            continue;
        }
        state.begin_entry(&e.name, Some(e.size))?;
        let meta = EntryMeta::from_path(&e.path).unwrap_or_else(|_| EntryMeta::file(e.size));
        let allowance = state.allowance(Some(e.size));
        if e.size == 0 {
            let mut empty = io::empty();
            writer
                .add_stream(arch_path, &mut empty, meta)
                .map_err(map_err)?;
            state.finish_entry(&e.name, Some(0), 0)?;
        } else {
            let src = BufReader::with_capacity(READ_BUF_CAP, archive.addition(&e.path, &e.name)?);
            let mut limited = LimitedReader::new(CancelReader::new(src), allowance);
            writer
                .add_stream(arch_path, &mut limited, meta)
                .map_err(map_err)?;
            let actual = limited.count();
            state.finish_entry(&e.name, Some(e.size), actual)?;
        }
    }

    for (name, bytes) in mem_additions {
        check_cancelled()?;
        let arch_path = archive_path_for(name)?;
        let size = bytes.len() as u64;
        state.begin_entry(name, Some(size))?;
        let mut meta = EntryMeta::file(size);
        if let Some(ft) = system_time_to_filetime(SystemTime::now()) {
            meta = meta.modification_time(ft);
        }
        let allowance = state.allowance(Some(size));
        struct WipedCursor(io::Cursor<Vec<u8>>);
        impl Read for WipedCursor {
            fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
                self.0.read(buf)
            }
        }
        impl Drop for WipedCursor {
            fn drop(&mut self) {
                crate::io_util::wipe_bytes(self.0.get_mut());
            }
        }
        let mut limited = LimitedReader::new(
            CancelReader::new(WipedCursor(io::Cursor::new(bytes.to_vec()))),
            allowance,
        );
        writer
            .add_stream(arch_path, &mut limited, meta)
            .map_err(map_err)?;
        let actual = limited.count();
        state.finish_entry(name, Some(size), actual)?;
    }

    let (_, mut inner) = writer.finish_into_inner().map_err(map_err)?;
    inner.flush()?;
    drop(inner);
    af.commit()?;
    if let Some(ref notice) = kdf_notice {
        log_warn(format!("7z edit KDF notice: {notice}"));
    }
    set_last_kdf_notice(kdf_notice);
    Ok(())
}

pub fn delete_entries(archive: &Path, names: &[String]) -> Result<()> {
    delete_impl(archive, names, None)
}

pub fn delete_entries_with_password(
    archive: &Path,
    names: &[String],
    password: &str,
) -> Result<()> {
    if password.is_empty() {
        return delete_entries(archive, names);
    }
    delete_impl(archive, names, Some(password))
}

fn delete_impl(archive: &Path, names: &[String], password: Option<&str>) -> Result<()> {
    let targets = normalize_targets(names)?;
    if targets.is_empty() {
        return Ok(());
    }
    edit_impl(archive, password, EditKind::Delete(targets), &[])
}

pub fn rename_entry(archive: &Path, from: &str, to: &str) -> Result<()> {
    rename_impl(archive, from, to, None)
}

pub fn rename_entry_with_password(
    archive: &Path,
    from: &str,
    to: &str,
    password: &str,
) -> Result<()> {
    if password.is_empty() {
        return rename_entry(archive, from, to);
    }
    rename_impl(archive, from, to, Some(password))
}

fn rename_impl(archive: &Path, from: &str, to: &str, password: Option<&str>) -> Result<()> {
    let from_s = trim_name(&sanitize_entry_name(from)?);
    let to_s = trim_name(&sanitize_entry_name(to)?);
    if from_s.is_empty() || to_s.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    if from_s == to_s {
        return Ok(());
    }
    if to_s.starts_with(&format!("{from_s}/")) {
        return Err(ArchiveError::invalid(format!(
            "cannot rename '{from_s}' onto '{to_s}'"
        )));
    }
    edit_impl(
        archive,
        password,
        EditKind::Rename {
            from: from_s,
            to: to_s,
        },
        &[],
    )
}

pub fn add_files(archive: &Path, sources: &[PathBuf], dest_dir: &str) -> Result<()> {
    add_impl(archive, sources, dest_dir, None)
}

pub fn add_files_with_password(
    archive: &Path,
    sources: &[PathBuf],
    dest_dir: &str,
    password: &str,
) -> Result<()> {
    if password.is_empty() {
        return add_files(archive, sources, dest_dir);
    }
    add_impl(archive, sources, dest_dir, Some(password))
}

pub fn update_entry_bytes(
    archive: &Path,
    entry_name: &str,
    content: &[u8],
    password: Option<&str>,
) -> Result<()> {
    let target = trim_name(&sanitize_entry_name(entry_name)?);
    if target.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    let pw = password.filter(|p| !p.is_empty());
    let mut replace = HashSet::new();
    replace.insert(target.clone());
    edit_impl_full(
        archive,
        pw,
        EditKind::Add { replace },
        &[],
        &[(target.as_str(), content)],
        &Limits::default(),
    )
}

fn add_impl(
    archive: &Path,
    sources: &[PathBuf],
    dest_dir: &str,
    password: Option<&str>,
) -> Result<()> {
    let prefix = normalize_dest_dir(dest_dir)?;
    super::source_names::check_edit_roots(sources)?;
    let mut additions = collect_sources(sources, &[archive], &Limits::default())?;
    if !prefix.is_empty() {
        for e in &mut additions {
            e.name = format!("{prefix}/{}", e.name);
        }
    }
    if additions.is_empty() {
        return Err(ArchiveError::invalid("no files to add"));
    }
    let replace: HashSet<String> = additions.iter().map(|e| trim_name(&e.name)).collect();
    edit_impl(archive, password, EditKind::Add { replace }, &additions)
}

pub fn set_entry_meta(
    archive: &Path,
    name: &str,
    modified_millis: Option<u64>,
    mode: Option<u32>,
    password: Option<&str>,
) -> Result<()> {
    if mode.is_some() {
        return Err(ArchiveError::Unsupported(
            "7z archives do not support changing entry metadata".to_string(),
        ));
    }
    let Some(ms) = modified_millis else {
        return Ok(());
    };
    let target = trim_name(&sanitize_entry_name(name)?);
    if target.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    edit_impl(
        archive,
        password,
        EditKind::Meta {
            target,
            modified_millis: ms,
        },
        &[],
    )
}

#[cfg(test)]
mod edit_tests {
    use super::*;
    use crate::backend::list_detailed;
    use crate::format::Format;
    use tempfile::tempdir;

    const PASSWORD: &str = "correct-horse-7";

    #[test]
    fn molt_vendor_brotli_exact_stream_and_frames() {
        let fixture = include_bytes!("../../../app/src/test/resources/molt/brotli-independent.7z");
        let (_, header) = zesven::format::parser::read_archive_header(
            &mut Cursor::new(fixture),
            Some(ResourceLimits::default()),
        )
        .unwrap();
        let folder = &header.folders()[0];
        let packed = header.pack_info.as_ref().unwrap().pack_sizes[0];
        let size = folder.final_unpack_size().unwrap();
        let plan = molt_stream_plan(folder, 1, packed).unwrap();
        assert_eq!(plan.codec, -23);
        assert!(molt_fallback_workspace(folder).is_none());
        let payload = &fixture[32..32 + packed as usize];
        let first_frame_size = u32::from_le_bytes(payload[8..12].try_into().unwrap()) as usize;
        assert_eq!(
            &payload[16 + first_frame_size..20 + first_frame_size],
            &[0x50, 0x2a, 0x4d, 0x18]
        ); // two genuine vendor frames
        let decode = |data: &[u8], size: u64, capacity| -> Option<(u32, u64)> {
            let mut decoder = molt_codec::MoltSevenZDecoder::new(
                BufReader::with_capacity(capacity, Cursor::new(data)),
                plan.codec,
                &plan.codec_properties,
                size,
            )?;
            let mut crc = crc32fast::Hasher::new();
            let mut total = 0;
            let mut out = [0; 65536];
            loop {
                let count = decoder.read(&mut out).ok()?;
                if count == 0 {
                    break;
                }
                total += count as u64;
                crc.update(&out[..count]);
            }
            if decoder.input().get_ref().position() != data.len() as u64 {
                return None;
            }
            decoder.verify_finished()?;
            Some((crc.finalize(), total))
        };
        assert_eq!(decode(payload, size, 65536), Some((0x90ff3212, size)));
        assert_eq!(decode(payload, size, 7), Some((0x90ff3212, size)));
        // Raw RFC 7932 payload independently obtained from first vendor frame.
        assert_eq!(
            decode(&payload[16..16 + first_frame_size], 5 * 1024 * 1024, 7)
                .unwrap()
                .1,
            5 * 1024 * 1024
        );
        assert!(decode(&payload[..payload.len() - 1], size, 65536).is_none());
        assert!(decode(payload, size - 1, 65536).is_none());
        assert!(decode(payload, size + 1, 65536).is_none());
        let mut raw_extra = payload[16..16 + first_frame_size].to_vec();
        raw_extra.push(0);
        assert!(decode(&raw_extra, 5 * 1024 * 1024, 7).is_none());
        let mut extra = payload.to_vec();
        extra.push(0);
        assert!(decode(&extra, size, 65536).is_none());
        for index in [4, 8, 12] {
            let mut damaged = payload.to_vec();
            damaged[index] ^= 0xff;
            assert!(decode(&damaged, size, 65536).is_none());
        }
        let mut bad_hint = payload.to_vec();
        bad_hint[14..16].copy_from_slice(&1u16.to_le_bytes());
        assert!(decode(&bad_hint, size, 65536).is_none());
        let mut bad_payload = payload.to_vec();
        bad_payload[97] ^= 0x80;
        assert_ne!(decode(&bad_payload, size, 65536), Some((0x90ff3212, size)));
        assert!(molt_brotli_properties(&[1, 3, 5]).is_none());
        assert!(molt_brotli_properties(&[1, 2, 12]).is_none());
        assert!(molt_brotli_properties(&[]).is_none());
    }

    #[test]
    fn molt_stock_swap_filters_keep_word_boundaries_and_exact_tail() {
        use std::io::{BufReader, Read};
        for (tag, expected) in [
            (-9, vec![1, 0, 3, 2, 5, 4, 6]),
            (-10, vec![3, 2, 1, 0, 4, 5, 6]),
        ] {
            let mut decoder = molt_codec::MoltSevenZDecoder::new(
                BufReader::new(Cursor::new(b"\x00\x01\x02\x03\x04\x05\x06")),
                -4,
                &[],
                7,
            )
            .unwrap()
            .filter(i64::from(tag as u32))
            .unwrap();
            let mut actual = Vec::new();
            let mut byte = [0];
            while decoder.read(&mut byte).unwrap() != 0 {
                actual.push(byte[0]);
            }
            assert_eq!(actual, expected);
            assert!(decoder.verify_finished().is_some());
            assert!(molt_filter_descriptor((1i64 << 32) | i64::from(tag as u32)).is_none());
        }
        assert!(molt_stream_filter(MOLT_SWAP2_ID, &[0]).is_none());
        assert!(molt_stream_filter(MOLT_SWAP4_ID, &[0, 0, 0, 0]).is_none());
        let fixture = include_bytes!("../../../app/src/test/resources/molt/swap2.7z");
        let (_, header) = zesven::format::parser::read_archive_header(
            &mut Cursor::new(fixture),
            Some(ResourceLimits::default()),
        )
        .unwrap();
        let folder = &header.folders()[0];
        let packed = header.pack_info.as_ref().unwrap().pack_sizes[0];
        let size = folder.final_unpack_size().unwrap();
        assert_eq!(size, 8 * 1024 * 1024 + 3);
        let plan = molt_stream_plan(folder, 1, packed).unwrap();
        assert_eq!(plan.filters, [i64::from(-9i32 as u32)]);
        assert!(molt_fallback_workspace(folder).is_none());
        let end = 32 + packed as usize;
        let mut decoder = molt_codec::MoltSevenZDecoder::new(
            BufReader::new(Cursor::new(&fixture[32..end])),
            plan.codec,
            &plan.codec_properties,
            size,
        )
        .unwrap()
        .filter(i64::from(-9i32 as u32))
        .unwrap();
        let mut actual_crc = crc32fast::Hasher::new();
        let mut output = [0; 4093]; // deliberately not a whole number of words
        let mut total = 0u64;
        loop {
            let n = decoder.read(&mut output).unwrap();
            if n == 0 {
                break;
            }
            total += n as u64;
            actual_crc.update(&output[..n]);
        }
        assert_eq!(total, size);
        assert_eq!(actual_crc.finalize(), header.entries()[0].crc.unwrap());
        assert!(decoder.input().buffer().is_empty());
        assert_eq!(decoder.input().get_ref().position(), packed);
        assert!(decoder.verify_finished().is_some());

        let encrypted = include_bytes!("../../../app/src/test/resources/molt/swap4.7z");
        let layout = |pw| {
            molt_sevenz_layout_password(&encrypted[..32], &encrypted[32..], 32, 1 << 20, 4096, pw)
        };
        assert_eq!(layout("").as_deref(), Some(r#"{"password_required":true}"#));
        assert_eq!(
            layout("wrong").as_deref(),
            Some(r#"{"wrong_password":true}"#)
        );
        let data: serde_json::Value =
            serde_json::from_str(&layout("molt-swap-test").unwrap()).unwrap();
        assert_eq!(data["header_kdf"], 19);
        let entries = data["rows"].as_array().unwrap();
        assert_eq!(entries.len(), 2);
        assert!(entries.iter().all(|entry| entry["stream_codec"] == -15
            && entry["stream_filters"] == serde_json::json!([i64::from(-10i32 as u32)])
            && entry["encrypted"] == true));
    }

    #[test]
    fn molt_empty_sevenz_requires_no_unowned_payload() {
        let stock = include_bytes!("../../../app/src/test/resources/molt/empty-sevenZ-stock.7z");
        assert_eq!(stock.len(), 32);
        let layout = |bytes: &[u8]| {
            molt_sevenz_layout_budgeted(&bytes[..32], &bytes[32..], 32, 1 << 20, 4096)
        };
        let prefix = |offset: u64, header: &[u8]| {
            let mut start = stock.to_vec();
            start[12..20].copy_from_slice(&offset.to_le_bytes());
            start[20..28].copy_from_slice(&(header.len() as u64).to_le_bytes());
            start[28..32].copy_from_slice(&crc32fast::hash(header).to_le_bytes());
            let checksum = crc32fast::hash(&start[12..32]);
            start[8..12].copy_from_slice(&checksum.to_le_bytes());
            start
        };
        assert_eq!(layout(stock).as_deref(), Some("[]"));
        let plain = [property_id::HEADER, property_id::END];
        let mut canonical = prefix(0, &plain);
        canonical.extend_from_slice(&plain);
        assert_eq!(canonical.len(), 34);
        assert_eq!(layout(&canonical).as_deref(), Some("[]"));
        for raw in [&plain[..], &[][..]] {
            let mut malformed = prefix(6, raw);
            malformed.extend_from_slice(b"orphan");
            malformed.extend_from_slice(raw);
            assert!(layout(&malformed).is_none());
        }

        // AES-encrypted empty encoded index, independently readable by
        // stock 7-Zip; relocating it after unexplained bytes is not empty.
        let protected =
            include_bytes!("../../../app/src/test/resources/molt/empty-sevenZ-protected.7z");
        let protected_layout = |bytes: &[u8], password: &str| {
            molt_sevenz_layout_password(&bytes[..32], &bytes[32..], 32, 1 << 20, 4096, password)
        };
        let password = "molt-empty-test";
        assert_eq!(
            protected_layout(protected, password).as_deref(),
            Some(r#"{"rows":[],"header_kdf":19}"#)
        );
        assert_eq!(
            protected_layout(protected, "").as_deref(),
            Some(r#"{"password_required":true}"#)
        );
        assert_eq!(
            protected_layout(protected, "wrong").as_deref(),
            Some(r#"{"wrong_password":true}"#)
        );
        let next = StartHeader::parse(&mut Cursor::new(protected))
            .unwrap()
            .next_header_position() as usize;
        let mut desc = protected[next..].to_vec();
        assert_eq!(
            &desc[..3],
            &[property_id::ENCODED_HEADER, property_id::PACK_INFO, 0]
        );
        desc[2] = 6;
        let mut orphaned = prefix((next - 32 + 6) as u64, &desc);
        orphaned.extend_from_slice(b"orphan");
        orphaned.extend_from_slice(&protected[32..next]);
        orphaned.extend_from_slice(&desc);
        assert!(protected_layout(&orphaned, password).is_none());
    }

    #[test]
    fn molt_stock_deflate64_7z_stream_proves_end_and_extent() {
        use std::io::{BufReader, Read};
        let fixture = include_bytes!("../../../app/src/test/resources/molt/deflate64-solid.7z");
        let (_, header) = zesven::format::parser::read_archive_header(
            &mut Cursor::new(fixture),
            Some(ResourceLimits::default()),
        )
        .unwrap();
        let packs = &header.pack_info.as_ref().unwrap().pack_sizes;
        let folder = header.folders().last().unwrap();
        let packed = *packs.last().unwrap();
        let unpacked = folder.final_unpack_size().unwrap();
        assert!(unpacked > MOLT_SEVENZ_MAX_BLOCK);
        let plan = molt_stream_plan(folder, 2, packed).unwrap();
        assert_eq!(plan.codec, -15);
        assert!(plan.codec_properties.is_empty());
        assert!(molt_fallback_workspace(folder).is_none()); // never generic decode
        let mut malformed = folder.clone();
        malformed.coders[0].properties = Some(vec![1]);
        assert!(molt_stream_plan(&malformed, 2, packed).is_none());
        let offset = 32 + packs[..packs.len() - 1].iter().sum::<u64>() as usize;
        let bytes = &fixture[offset..offset + packed as usize];
        let decode = |input: &[u8]| {
            let mut decoder = molt_codec::MoltSevenZDecoder::new(
                BufReader::new(Cursor::new(input)),
                plan.codec,
                &plan.codec_properties,
                unpacked,
            )?;
            let mut crc = crc32fast::Hasher::new();
            let mut out = [0; 8192];
            let mut size = 0;
            loop {
                let n = decoder.read(&mut out).ok()?;
                if n == 0 {
                    break;
                }
                size += n as u64;
                if size > unpacked {
                    return None;
                }
                crc.update(&out[..n]);
            }
            if size != unpacked || decoder.input().get_ref().position() != input.len() as u64 {
                return None;
            }
            decoder.verify_finished()?;
            Some(crc.finalize())
        };
        let checksum = decode(bytes).expect("stock Deflate64 stream must have a verified end");
        let mut crc = crc32fast::Hasher::new();
        for member in header.entries().iter().rev().take(2).rev() {
            crc.combine(&crc32fast::Hasher::new_with_initial_len(
                member.crc.unwrap(),
                member.size,
            ));
        }
        assert_eq!(checksum, crc.finalize());
        assert!(decode(&bytes[..bytes.len() - 1]).is_none());
        let mut trailing = bytes.to_vec();
        trailing.push(0);
        assert!(decode(&trailing).is_none());
    }

    #[test]
    fn molt_stock_deflate64_bcj2_graph_is_bounded_and_password_aware() {
        let fixture = include_bytes!("../../../app/src/test/resources/molt/deflate64-bcj2.7z");
        let (_, header) = zesven::format::parser::read_archive_header(
            &mut Cursor::new(fixture),
            Some(ResourceLimits::default()),
        )
        .unwrap();
        let packs = &header.pack_info.as_ref().unwrap().pack_sizes;
        let folder = header.folders().first().unwrap();
        let unpacked = folder.final_unpack_size().unwrap();
        let plan = molt_bcj2_plan(folder, packs, unpacked).unwrap();
        assert_eq!(plan.descriptors.len(), 20);
        assert_eq!(plan.aes.iter().filter(|a| a.is_some()).count(), 4);
        assert!(
            plan.descriptors
                .as_chunks::<5>()
                .0
                .iter()
                .any(|d| d[3] == -15)
        );
        assert!(molt_bcj2_plan(folder, packs, unpacked + 1).is_none());
        assert!(molt_bcj2_memory(-15, &[1]).is_none());
    }

    #[test]
    fn molt_ppmd7_stream_checks_known_length_extent_and_model() {
        use std::io::{BufReader, Read};
        let fixture = include_bytes!("../../../app/src/test/resources/molt/ppmd7-solid.7z");
        let (_, header) = zesven::format::parser::read_archive_header(
            &mut Cursor::new(fixture),
            Some(ResourceLimits::default()),
        )
        .unwrap();
        let packs = &header.pack_info.as_ref().unwrap().pack_sizes;
        let folder = header.folders().last().unwrap();
        let packed = *packs.last().unwrap();
        let unpacked = folder.final_unpack_size().unwrap();
        assert!(unpacked > MOLT_SEVENZ_MAX_BLOCK);
        let plan = molt_stream_plan(folder, 2, packed).unwrap();
        assert_eq!(plan.codec, -22);
        assert_eq!(
            molt_ppmd7_properties(&plan.codec_properties),
            Some((6, 8 << 20))
        );
        assert!(molt_ppmd7_properties(&[6, 1, 0, 0, 2]).is_none()); // 32 MiB + 1
        assert!(molt_ppmd7_properties(&[0, 0, 0, 1, 0]).is_none());
        let offset = 32 + packs[..packs.len() - 1].iter().sum::<u64>() as usize;
        let bytes = &fixture[offset..offset + packed as usize];
        let decode = |input: &[u8]| {
            let mut decoder = molt_codec::MoltSevenZDecoder::new(
                BufReader::new(Cursor::new(input)),
                plan.codec,
                &plan.codec_properties,
                unpacked,
            )?;
            let mut crc = crc32fast::Hasher::new();
            let mut out = [0; 8192];
            let mut size = 0;
            loop {
                let n = decoder.read(&mut out).ok()?;
                if n == 0 {
                    break;
                }
                crc.update(&out[..n]);
                size += n as u64;
            }
            if size != unpacked || decoder.input().get_ref().position() != input.len() as u64 {
                return None;
            }
            decoder.verify_finished()?;
            Some(crc.finalize())
        };
        let checksum = decode(bytes).expect("stock 7-Zip PPMd7 must consume its declared extent");
        let mut crc = crc32fast::Hasher::new();
        for member in header.entries().iter().rev().take(2).rev() {
            crc.combine(&crc32fast::Hasher::new_with_initial_len(
                member.crc.unwrap(),
                member.size,
            ));
        }
        assert_eq!(checksum, crc.finalize());
        assert!(decode(&bytes[..bytes.len() - 1]).is_none());
        let mut trailing = bytes.to_vec();
        trailing.push(0);
        assert!(decode(&trailing).is_none());
    }

    #[test]
    fn molt_bcj2_requires_four_unique_bounded_branches() {
        use zesven::codec::method;
        let fixture = include_bytes!("../../../app/src/test/resources/molt/bcj2-large.7z");
        let (_, header) = zesven::format::parser::read_archive_header(
            &mut Cursor::new(fixture),
            Some(ResourceLimits::default()),
        )
        .unwrap();
        let mut folder = header.folders()[0].clone();
        let sizes = &header.pack_info.as_ref().unwrap().pack_sizes[..4];
        let total = folder.final_unpack_size().unwrap();
        assert_eq!(
            molt_bcj2_plan(&folder, sizes, total)
                .unwrap()
                .descriptors
                .len(),
            20
        );
        assert!(molt_bcj2_plan(&folder, sizes, total - 1).is_none());
        let original = folder.packed_streams.clone();
        folder.packed_streams[1] = folder.packed_streams[0];
        assert!(molt_bcj2_plan(&folder, sizes, total).is_none());
        folder.packed_streams = original;
        for coder in &mut folder.coders {
            if coder.method_id.as_slice() == method::LZMA2 {
                coder.properties = Some(vec![26]); // aggregate budget, not just per-branch cap
            }
        }
        assert!(molt_bcj2_plan(&folder, sizes, total).is_none());
    }

    #[test]
    fn molt_encoded_metadata_uses_the_explicit_budget_not_its_compressed_length() {
        let fixture = include_bytes!("../../../app/src/test/resources/molt/large-encoded-index.7z");
        assert!(fixture.len() < 1 << 20);
        let layout = |budget| {
            molt_sevenz_layout_budgeted(&fixture[..32], &fixture[32..], 32, budget, budget / 256)
        };
        assert!(layout(1 << 20).is_none()); // decoded metadata exceeds one MiB
        let rows: serde_json::Value = serde_json::from_str(&layout(4 << 20).unwrap()).unwrap();
        assert_eq!(rows.as_array().unwrap().len(), 3);
        assert_eq!(rows[1]["members"].as_array().unwrap().len(), 2000);
        assert_eq!(rows[2]["members"].as_array().unwrap().len(), 400);
        assert!(molt_sevenz_layout(&fixture[..32], &fixture[32..], 32).is_none());
    }

    #[test]
    fn molt_hidden_names_require_password_and_valid_plaintext_checksum() {
        let fixture = include_bytes!("../../../app/src/test/resources/molt/hidden-names.7z");
        let layout =
            |pw| molt_sevenz_layout_password(&fixture[..32], &fixture[32..], 32, 1 << 20, 4096, pw);
        assert_eq!(layout("").as_deref(), Some(r#"{"password_required":true}"#));
        assert_eq!(
            layout("wrong").as_deref(),
            Some(r#"{"wrong_password":true}"#)
        );
        let data: serde_json::Value =
            serde_json::from_str(&layout("Molt-hidden-test-λ").unwrap()).unwrap();
        assert_eq!(data["header_kdf"], 19);
        assert_eq!(data["rows"].as_array().unwrap().len(), 2);
        assert!(
            molt_sevenz_layout_budgeted(&fixture[..32], &fixture[32..], 32, 1 << 20, 4096)
                .is_none()
        );
    }

    #[test]
    fn molt_reads_official_bounded_compressed_index_but_not_nested_descriptors() {
        let fixture = include_bytes!("../../../app/src/test/resources/molt/bounded-index.7z");
        let rows =
            molt_sevenz_layout_budgeted(&fixture[..32], &fixture[32..], 32, 1 << 20, 4096).unwrap();
        let rows: serde_json::Value = serde_json::from_str(&rows).unwrap();
        assert_eq!(rows.as_array().unwrap().len(), 40);
        assert_eq!(rows[0]["name"], "row-00-bounded-metadata.txt");
        let limits = ResourceLimits::default()
            .max_header_bytes(1024 * 1024)
            .max_entries(4096);
        let next = StartHeader::parse(&mut Cursor::new(fixture))
            .unwrap()
            .next_header_position();
        assert_eq!(fixture[next as usize], property_id::ENCODED_HEADER);
        let desc = &fixture[next as usize + 1..];
        assert!(
            molt_read_encoded_index(
                desc,
                &fixture[32..],
                32,
                next,
                &limits,
                &mut ProtectedIndex::default()
            )
            .is_some()
        );
        // Sparse capture never reads earlier bytes, even when all descriptor
        // bytes are present. No guessed header or fallback path.
        assert!(
            molt_read_encoded_index(
                desc,
                &fixture[next as usize..],
                next,
                next,
                &limits,
                &mut ProtectedIndex::default()
            )
            .is_none()
        );
        assert!(molt_parse_plain_header(&fixture[next as usize..], &limits).is_none());
        assert!(
            molt_parse_plain_header(&[property_id::HEADER, property_id::END, 0], &limits).is_none()
        );
    }

    #[test]
    fn molt_fallback_bounds_declared_decoder_workspace_before_opening() {
        let f = include_bytes!("../../../app/src/test/resources/molt/bcj2-large.7z");
        let (_, header) =
            zesven::format::parser::read_archive_header(&mut Cursor::new(f), None).unwrap();
        let mut folder = header.folders()[0].clone();
        use zesven::format::streams::Coder;
        let model = |mib: u32| {
            let mut properties = vec![5];
            properties.extend_from_slice(&(mib << 20).to_le_bytes());
            Coder {
                method_id: zesven::codec::method::PPMD.to_vec(),
                num_in_streams: 1,
                num_out_streams: 1,
                properties: Some(properties),
            }
        };
        folder.coders = vec![model(16)];
        assert!(molt_fallback_workspace(&folder).is_some());
        folder.coders = vec![model(33)];
        assert!(molt_fallback_workspace(&folder).is_none());
        folder.coders = vec![model(24), model(24), model(24)];
        assert!(molt_fallback_workspace(&folder).is_none());
    }

    #[test]
    fn molt_bcj2_validates_four_encrypted_extent_lengths_and_aggregate_kdf() {
        use zesven::codec::method;
        let fixture = include_bytes!("../../../app/src/test/resources/molt/bcj2-visible-aes.7z");
        let (_, header) = zesven::format::parser::read_archive_header(
            &mut Cursor::new(fixture),
            Some(ResourceLimits::default()),
        )
        .unwrap();
        let mut folder = header.folders()[0].clone();
        let mut packs = header.pack_info.as_ref().unwrap().pack_sizes.clone();
        let total = folder.final_unpack_size().unwrap();
        let plan = molt_bcj2_plan(&folder, &packs, total).unwrap();
        assert_eq!(plan.aes.len(), 4);
        assert_eq!(plan.descriptors.len(), 20);
        let declared: u64 = plan
            .aes
            .iter()
            .map(|a| a.as_ref().unwrap().compressed_size)
            .sum();
        let virtual_length: i64 = plan
            .descriptors
            .as_chunks::<5>()
            .0
            .iter()
            .map(|d| d[1])
            .sum();
        assert_eq!(declared, virtual_length as u64);
        assert!(declared < packs.iter().sum());
        // A whole extra block is not block padding.
        packs[1] += 16;
        assert!(molt_bcj2_plan(&folder, &packs, total).is_none());
        packs[1] -= 16;
        // Four individually acceptable high-cost streams exceed a single
        // folder's budget. Reject at inspection (without deriving anything).
        for coder in &mut folder.coders {
            if coder.method_id.as_slice() == method::AES {
                let p = coder.properties.as_mut().unwrap();
                p[0] = (p[0] & 0xc0) | MOLT_STREAM_KDF_MAX;
            }
        }
        assert!(molt_bcj2_plan(&folder, &packs, total).is_none());
    }

    #[test]
    fn molt_stream_plan_requires_an_exact_bounded_filter_chain() {
        use zesven::codec::method;
        use zesven::format::streams::{BindPair, Coder};
        let mut folder = Folder {
            coders: vec![
                Coder {
                    method_id: method::LZMA2.to_vec(),
                    num_in_streams: 1,
                    num_out_streams: 1,
                    properties: Some(vec![26]),
                },
                Coder {
                    method_id: method::BCJ_ARM64.to_vec(),
                    num_in_streams: 1,
                    num_out_streams: 1,
                    properties: None,
                },
            ],
            bind_pairs: vec![BindPair {
                in_index: 1,
                out_index: 0,
            }],
            packed_streams: vec![0],
            unpack_sizes: vec![54321; 2],
            unpack_crc: None,
        };
        assert_eq!(
            molt_stream_plan(&folder, 1, 12345),
            Some(MoltStreamPlan {
                codec: 32 << 20,
                filters: vec![i64::from(-4_i32 as u32)],
                codec_properties: vec![],
                aes: None,
                compressed_size: 12345
            })
        );
        assert_eq!(molt_stream_plan(&folder, 2, 12345).unwrap().codec, 32 << 20); // whole-folder decode
        assert_eq!(molt_stream_plan(&folder, 4097, 12345), None);
        folder.coders[0].properties = Some(vec![27]);
        assert_eq!(molt_stream_plan(&folder, 1, 12345), None); // dictionary exceeds budget
        folder.coders[0].properties = Some(vec![0]);
        folder.coders[1].properties = Some(vec![4, 0, 0, 0]);
        assert_eq!(
            molt_stream_plan(&folder, 1, 12345).unwrap().filters,
            vec![((4u64 << 32) | u64::from(-4i32 as u32)) as i64]
        );
        folder.coders[1].properties = Some(vec![1, 0, 0, 0]);
        assert_eq!(molt_stream_plan(&folder, 1, 12345), None); // unaligned BCJ offset
        folder.coders[1].properties = None;
        folder.bind_pairs[0].out_index = 1;
        assert_eq!(molt_stream_plan(&folder, 1, 12345), None); // self-loop
        folder.bind_pairs[0].out_index = 0;
        folder.unpack_sizes[0] += 1;
        assert_eq!(molt_stream_plan(&folder, 1, 12345), None);
        folder.unpack_sizes[0] -= 1;
        folder.packed_streams.push(1);
        assert_eq!(molt_stream_plan(&folder, 1, 12345), None);
    }

    fn make_7z(dir: &Path) -> PathBuf {
        let src = dir.join("src");
        std::fs::create_dir_all(src.join("mydir/sub")).unwrap();
        std::fs::write(src.join("a.txt"), b"aaa").unwrap();
        std::fs::write(src.join("mydir/b.txt"), b"bbb").unwrap();
        std::fs::write(src.join("mydir/sub/c.txt"), b"ccc").unwrap();
        let dest = dir.join("t.7z");
        crate::backend::compress(
            std::slice::from_ref(&src),
            &dest,
            Format::SevenZ,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();
        dest
    }

    fn names_of(archive: &Path) -> Vec<String> {
        let listing = list_detailed(archive, Format::SevenZ).unwrap();
        let mut v: Vec<String> = listing.entries.iter().map(|e| e.name.clone()).collect();
        v.sort();
        v
    }

    fn has_entry(archive: &Path, suffix: &str) -> bool {
        names_of(archive).iter().any(|n| n.ends_with(suffix))
    }

    fn extract_to(archive: &Path, dir: &Path) -> PathBuf {
        let out = dir.join("out");
        crate::backend::extract(archive, &out, Format::SevenZ, &Limits::default()).unwrap();
        out
    }

    #[test]
    fn delete_file_keeps_others() {
        let dir = tempdir().unwrap();
        let archive = make_7z(dir.path());
        crate::backend::delete_entries(&archive, Format::SevenZ, &["src/a.txt".to_string()])
            .unwrap();
        assert!(!has_entry(&archive, "a.txt"));
        assert!(has_entry(&archive, "b.txt"));
        let out = extract_to(&archive, dir.path());
        assert!(!out.join("src/a.txt").exists());
        assert_eq!(
            std::fs::read_to_string(out.join("src/mydir/b.txt")).unwrap(),
            "bbb"
        );
        assert_eq!(
            std::fs::read_to_string(out.join("src/mydir/sub/c.txt")).unwrap(),
            "ccc"
        );
    }

    #[test]
    fn delete_dir_subtree() {
        let dir = tempdir().unwrap();
        let archive = make_7z(dir.path());
        crate::backend::delete_entries(&archive, Format::SevenZ, &["src/mydir".to_string()])
            .unwrap();
        let names = names_of(&archive);
        assert!(names.iter().all(|n| !n.contains("mydir")));
        assert!(has_entry(&archive, "a.txt"));
        let out = extract_to(&archive, dir.path());
        assert_eq!(
            std::fs::read_to_string(out.join("src/a.txt")).unwrap(),
            "aaa"
        );
        assert!(!out.join("src/mydir").exists());
    }

    #[test]
    fn rename_file() {
        let dir = tempdir().unwrap();
        let archive = make_7z(dir.path());
        crate::backend::rename_entry(&archive, Format::SevenZ, "src/a.txt", "src/z.txt").unwrap();
        assert!(!has_entry(&archive, "a.txt"));
        assert!(has_entry(&archive, "z.txt"));
        let out = extract_to(&archive, dir.path());
        assert_eq!(
            std::fs::read_to_string(out.join("src/z.txt")).unwrap(),
            "aaa"
        );
        assert_eq!(
            std::fs::read_to_string(out.join("src/mydir/b.txt")).unwrap(),
            "bbb"
        );
    }

    #[test]
    fn rename_dir_prefix() {
        let dir = tempdir().unwrap();
        let archive = make_7z(dir.path());
        crate::backend::rename_entry(&archive, Format::SevenZ, "src/mydir", "src/renamed").unwrap();
        assert!(has_entry(&archive, "renamed/b.txt"));
        assert!(has_entry(&archive, "renamed/sub/c.txt"));
        assert!(!names_of(&archive).iter().any(|n| n.contains("mydir")));
        let out = extract_to(&archive, dir.path());
        assert_eq!(
            std::fs::read_to_string(out.join("src/renamed/b.txt")).unwrap(),
            "bbb"
        );
        assert_eq!(
            std::fs::read_to_string(out.join("src/renamed/sub/c.txt")).unwrap(),
            "ccc"
        );
        assert_eq!(
            std::fs::read_to_string(out.join("src/a.txt")).unwrap(),
            "aaa"
        );
    }

    #[test]
    fn rename_collision_errors() {
        let dir = tempdir().unwrap();
        let archive = make_7z(dir.path());
        let r =
            crate::backend::rename_entry(&archive, Format::SevenZ, "src/a.txt", "src/mydir/b.txt");
        assert!(r.is_err());
        assert!(has_entry(&archive, "a.txt"));
        assert!(has_entry(&archive, "mydir/b.txt"));
    }

    #[test]
    fn rename_missing_entry_errors() {
        let dir = tempdir().unwrap();
        let archive = make_7z(dir.path());
        let r = crate::backend::rename_entry(&archive, Format::SevenZ, "src/nope.txt", "src/z.txt");
        assert!(matches!(r, Err(ArchiveError::Invalid(_))));
    }

    #[test]
    fn add_files_nested() {
        let dir = tempdir().unwrap();
        let archive = make_7z(dir.path());
        let extra = dir.path().join("extra");
        std::fs::create_dir_all(extra.join("nest")).unwrap();
        std::fs::write(extra.join("new.txt"), b"new").unwrap();
        std::fs::write(extra.join("nest/deep.txt"), b"deep").unwrap();
        crate::backend::add_files(&archive, Format::SevenZ, &[extra], "added").unwrap();
        assert!(has_entry(&archive, "added/extra/new.txt"));
        assert!(has_entry(&archive, "added/extra/nest/deep.txt"));
        assert!(has_entry(&archive, "a.txt"));
        let out = extract_to(&archive, dir.path());
        assert_eq!(
            std::fs::read_to_string(out.join("added/extra/new.txt")).unwrap(),
            "new"
        );
        assert_eq!(
            std::fs::read_to_string(out.join("src/a.txt")).unwrap(),
            "aaa"
        );
        assert_eq!(
            std::fs::read_to_string(out.join("src/mydir/sub/c.txt")).unwrap(),
            "ccc"
        );
    }

    #[test]
    fn add_single_file() {
        let dir = tempdir().unwrap();
        let archive = make_7z(dir.path());
        let extra = dir.path().join("extra.txt");
        std::fs::write(&extra, b"new").unwrap();
        crate::backend::add_files(&archive, Format::SevenZ, &[extra], "added").unwrap();
        assert!(has_entry(&archive, "added/extra.txt"));
        assert!(has_entry(&archive, "a.txt"));
        let out = extract_to(&archive, dir.path());
        assert_eq!(
            std::fs::read_to_string(out.join("added/extra.txt")).unwrap(),
            "new"
        );
        assert_eq!(
            std::fs::read_to_string(out.join("src/a.txt")).unwrap(),
            "aaa"
        );
    }

    #[test]
    fn password_delete_roundtrip() {
        let dir = tempdir().unwrap();
        let src = dir.path().join("src");
        std::fs::create_dir_all(&src).unwrap();
        std::fs::write(src.join("a.txt"), b"secret").unwrap();
        std::fs::write(src.join("keep.txt"), b"keep").unwrap();
        let dest = dir.path().join("p.7z");
        crate::backend::compress_with_password(
            std::slice::from_ref(&src),
            &dest,
            Format::SevenZ,
            &Limits::default(),
            PASSWORD,
            &CompressionOptions::default(),
        )
        .unwrap();
        crate::backend::delete_entries_with_password(
            &dest,
            Format::SevenZ,
            &["src/a.txt".to_string()],
            PASSWORD.as_bytes(),
        )
        .unwrap();

        match crate::backend::list_detailed(&dest, Format::SevenZ) {
            Err(ArchiveError::PasswordRequired(_)) => {}
            other => panic!("expected PasswordRequired, got {other:?}"),
        }
        let out = dir.path().join("out");
        match crate::backend::extract(&dest, &out, Format::SevenZ, &Limits::default()) {
            Err(ArchiveError::PasswordRequired(_)) => {}
            other => panic!("expected PasswordRequired, got {other:?}"),
        }

        crate::backend::extract_with_password(
            &dest,
            &out,
            Format::SevenZ,
            &Limits::default(),
            PASSWORD,
        )
        .unwrap();
        assert!(!out.join("src/a.txt").exists());
        assert_eq!(
            std::fs::read_to_string(out.join("src/keep.txt")).unwrap(),
            "keep"
        );
    }

    #[test]
    fn password_rename_roundtrip() {
        let dir = tempdir().unwrap();
        let src = dir.path().join("src");
        std::fs::create_dir_all(&src).unwrap();
        std::fs::write(src.join("old.txt"), b"old").unwrap();
        let dest = dir.path().join("p.7z");
        crate::backend::compress_with_password(
            std::slice::from_ref(&src),
            &dest,
            Format::SevenZ,
            &Limits::default(),
            PASSWORD,
            &CompressionOptions::default(),
        )
        .unwrap();
        crate::backend::rename_entry_with_password(
            &dest,
            Format::SevenZ,
            "src/old.txt",
            "src/new.txt",
            PASSWORD.as_bytes(),
        )
        .unwrap();
        let out = dir.path().join("out");
        crate::backend::extract_with_password(
            &dest,
            &out,
            Format::SevenZ,
            &Limits::default(),
            PASSWORD,
        )
        .unwrap();
        assert!(!out.join("src/old.txt").exists());
        assert_eq!(
            std::fs::read_to_string(out.join("src/new.txt")).unwrap(),
            "old"
        );
    }

    #[test]
    fn password_add_roundtrip() {
        let dir = tempdir().unwrap();
        let src = dir.path().join("src");
        std::fs::create_dir_all(&src).unwrap();
        std::fs::write(src.join("a.txt"), b"aaa").unwrap();
        let dest = dir.path().join("p.7z");
        crate::backend::compress_with_password(
            std::slice::from_ref(&src),
            &dest,
            Format::SevenZ,
            &Limits::default(),
            PASSWORD,
            &CompressionOptions::default(),
        )
        .unwrap();
        let extra = dir.path().join("extra.txt");
        std::fs::write(&extra, b"new").unwrap();
        crate::backend::add_files_with_password(
            &dest,
            Format::SevenZ,
            &[extra],
            "added",
            PASSWORD.as_bytes(),
        )
        .unwrap();
        let out = dir.path().join("out");
        crate::backend::extract_with_password(
            &dest,
            &out,
            Format::SevenZ,
            &Limits::default(),
            PASSWORD,
        )
        .unwrap();
        assert_eq!(
            std::fs::read_to_string(out.join("added/extra.txt")).unwrap(),
            "new"
        );
        assert_eq!(
            std::fs::read_to_string(out.join("src/a.txt")).unwrap(),
            "aaa"
        );
    }

    #[test]
    fn encrypted_create_and_edit_use_7zaes19_kdf() {
        let dir = tempdir().unwrap();
        let src = dir.path().join("src");
        std::fs::create_dir_all(&src).unwrap();
        std::fs::write(src.join("secret.txt"), b"classified payload").unwrap();
        let dest = dir.path().join("kdf.7z");
        crate::backend::compress_with_password(
            std::slice::from_ref(&src),
            &dest,
            Format::SevenZ,
            &Limits::default(),
            PASSWORD,
            &CompressionOptions::default(),
        )
        .unwrap();

        let opened =
            zesven::Archive::open_path_with_password(&dest, Password::new(PASSWORD)).unwrap();
        let enc_info = opened
            .info()
            .encryption_info
            .as_ref()
            .expect("expected encryption_info on created encrypted 7z");
        assert_eq!(enc_info.num_cycles_power, 19);
        assert!(opened.info().has_encrypted_header);
        if let Ok(output) = std::process::Command::new("7z")
            .args(["l", "-slt", &format!("-p{PASSWORD}")])
            .arg(&dest)
            .output()
        {
            assert!(
                output.status.success(),
                "7z l -slt failed on created archive"
            );
            let stdout = String::from_utf8_lossy(&output.stdout);
            assert!(
                stdout.contains("7zAES:19"),
                "expected 7zAES:19 in created archive 7z l -slt output:\n{stdout}"
            );
        }

        crate::backend::rename_entry_with_password(
            &dest,
            Format::SevenZ,
            "src/secret.txt",
            "src/renamed.txt",
            PASSWORD.as_bytes(),
        )
        .unwrap();

        let reopened =
            zesven::Archive::open_path_with_password(&dest, Password::new(PASSWORD)).unwrap();
        let edited_enc = reopened
            .info()
            .encryption_info
            .as_ref()
            .expect("expected encryption_info on edited encrypted 7z");
        assert_eq!(edited_enc.num_cycles_power, 19);
        assert!(reopened.info().has_encrypted_header);
        if let Ok(output) = std::process::Command::new("7z")
            .args(["l", "-slt", &format!("-p{PASSWORD}")])
            .arg(&dest)
            .output()
        {
            assert!(
                output.status.success(),
                "7z l -slt failed on edited archive"
            );
            let stdout = String::from_utf8_lossy(&output.stdout);
            assert!(
                stdout.contains("7zAES:19"),
                "expected 7zAES:19 in edited archive 7z l -slt output:\n{stdout}"
            );
        }
    }

    #[test]
    fn plain_edit_of_encrypted_requires_password() {
        let dir = tempdir().unwrap();
        let src = dir.path().join("src");
        std::fs::create_dir_all(&src).unwrap();
        std::fs::write(src.join("a.txt"), b"secret").unwrap();
        let dest = dir.path().join("p.7z");
        crate::backend::compress_with_password(
            std::slice::from_ref(&src),
            &dest,
            Format::SevenZ,
            &Limits::default(),
            PASSWORD,
            &CompressionOptions::default(),
        )
        .unwrap();
        match crate::backend::delete_entries(&dest, Format::SevenZ, &["src/a.txt".to_string()]) {
            Err(ArchiveError::PasswordRequired(_)) => {}
            other => panic!("expected PasswordRequired, got {other:?}"),
        }
        let listing =
            crate::backend::list_detailed_with_password(&dest, Format::SevenZ, PASSWORD).unwrap();
        assert!(listing.entries.iter().any(|e| e.name.ends_with("a.txt")));
    }

    #[test]
    fn set_entry_meta_updates_mtime() {
        let dir = tempdir().unwrap();
        let archive = make_7z(dir.path());
        let before = list_detailed(&archive, Format::SevenZ).unwrap();
        let other_modified = before
            .entries
            .iter()
            .find(|e| e.name.ends_with("b.txt"))
            .unwrap()
            .modified;

        let target_ms = 1_600_000_000_000u64;
        crate::backend::set_entry_meta(
            &archive,
            Format::SevenZ,
            "src/a.txt",
            Some(target_ms),
            None,
            None,
        )
        .unwrap();

        let after = list_detailed(&archive, Format::SevenZ).unwrap();
        let a = after
            .entries
            .iter()
            .find(|e| e.name.ends_with("a.txt"))
            .unwrap();
        assert_eq!(a.modified, target_ms);
        let b = after
            .entries
            .iter()
            .find(|e| e.name.ends_with("b.txt"))
            .unwrap();
        assert_eq!(b.modified, other_modified);

        let out = extract_to(&archive, dir.path());
        assert_eq!(
            std::fs::read_to_string(out.join("src/a.txt")).unwrap(),
            "aaa"
        );
        assert_eq!(
            std::fs::read_to_string(out.join("src/mydir/b.txt")).unwrap(),
            "bbb"
        );
    }

    #[test]
    fn set_entry_meta_mode_stays_unsupported() {
        let dir = tempdir().unwrap();
        let archive = make_7z(dir.path());
        let r = crate::backend::set_entry_meta(
            &archive,
            Format::SevenZ,
            "src/a.txt",
            None,
            Some(0o600),
            None,
        );
        assert!(matches!(r, Err(ArchiveError::Unsupported(_))));
        let r2 = crate::backend::set_entry_meta(
            &archive,
            Format::SevenZ,
            "src/a.txt",
            Some(1_600_000_000_000),
            Some(0o600),
            None,
        );
        assert!(matches!(r2, Err(ArchiveError::Unsupported(_))));
        assert!(has_entry(&archive, "a.txt"));
    }

    #[test]
    fn set_entry_meta_missing_entry_errors() {
        let dir = tempdir().unwrap();
        let archive = make_7z(dir.path());
        let r = crate::backend::set_entry_meta(
            &archive,
            Format::SevenZ,
            "src/nope.txt",
            Some(1_600_000_000_000),
            None,
            None,
        );
        assert!(matches!(r, Err(ArchiveError::Invalid(_))));
    }

    #[test]
    fn lzma2_thread_cap_scales_down_on_high_levels() {
        assert_eq!(lzma2_thread_cap(9, 8), 2);
        assert_eq!(lzma2_thread_cap(8, 8), 2);
        assert_eq!(lzma2_thread_cap(7, 8), 2);
        assert_eq!(lzma2_thread_cap(6, 8), 4);
        assert_eq!(lzma2_thread_cap(5, 8), 4);
        assert_eq!(lzma2_thread_cap(4, 8), 6);
        assert_eq!(lzma2_thread_cap(1, 16), 6);
        assert_eq!(lzma2_thread_cap(9, 1), 1);
    }

    #[test]
    fn proc_meminfo_parsing_extracts_available_and_total() {
        let sample = "\
MemTotal:        8192000 kB
MemFree:         1048576 kB
MemAvailable:    3145728 kB
Buffers:          131072 kB
";
        let (avail, total) = parse_proc_meminfo(sample);
        assert_eq!(avail, Some(3145728 * 1024));
        assert_eq!(total, Some(8192000 * 1024));
        assert_eq!(parse_proc_meminfo("MemTotal: 0 kB\nGarbage"), (None, None));
    }

    #[test]
    fn write_memory_limit_scales_and_clamps_without_sysinfo() {
        const MIB: u64 = 1024 * 1024;
        // Tight phone: 80 MiB available -> clamped to 32 MiB floor
        assert_eq!(
            compute_write_memory_limit(Some(80 * MIB), Some(2048 * MIB)),
            32 * MIB
        );
        // Mid-range phone: 600 MiB available -> 150 MiB (25%)
        assert_eq!(
            compute_write_memory_limit(Some(600 * MIB), Some(4096 * MIB)),
            150 * MIB
        );
        // Flagship: 6 GiB available -> clamped to 256 MiB ceiling
        assert_eq!(
            compute_write_memory_limit(Some(6144 * MIB), Some(12288 * MIB)),
            256 * MIB
        );
        // Total-only fallback: 2 GiB total -> 256 MiB / 8 = 256 MiB; 1 GiB total -> 128 MiB
        assert_eq!(
            compute_write_memory_limit(None, Some(1024 * MIB)),
            128 * MIB
        );
        // Missing both -> 128 MiB safe fallback
        assert_eq!(compute_write_memory_limit(None, None), 128 * MIB);

        let opts = build_write_options(None, None, false);
        assert!(matches!(opts.memory_limit, MemoryLimit::Bytes(_)));
        let bytes = opts.memory_limit.bytes();
        assert!((32 * MIB..=256 * MIB).contains(&bytes));
    }

    #[test]
    fn edit_impl_enforces_limits_when_draining_oversized_entry() {
        let dir = tempdir().unwrap();
        let src = dir.path().join("src");
        std::fs::create_dir_all(&src).unwrap();
        std::fs::write(src.join("big.bin"), vec![b'A'; 4096]).unwrap();
        std::fs::write(src.join("keep.txt"), b"ok").unwrap();
        let archive = dir.path().join("oversized.7z");
        crate::backend::compress(
            std::slice::from_ref(&src),
            &archive,
            Format::SevenZ,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();

        let tight = Limits {
            max_entry_size: 1024,
            max_total_size: 2048,
            ..Limits::default()
        };

        let del_err = edit_impl_with_limits(
            &archive,
            None,
            EditKind::Delete(vec!["src/big.bin".to_string()]),
            &[],
            &tight,
        )
        .unwrap_err();
        assert!(
            matches!(del_err, ArchiveError::LimitExceeded(_)),
            "expected Limit when deleting oversized entry, got {del_err:?}"
        );

        let replace_err = edit_impl_with_limits(
            &archive,
            None,
            EditKind::Add {
                replace: HashSet::from(["src/big.bin".to_string()]),
            },
            &[],
            &tight,
        )
        .unwrap_err();
        assert!(
            matches!(replace_err, ArchiveError::LimitExceeded(_)),
            "expected Limit when replacing oversized entry, got {replace_err:?}"
        );

        let mut state = LimitState::new(&tight);
        let mut oversized_stream = io::Cursor::new(vec![b'B'; 2048]);
        let drain_err =
            drain_entry(&mut oversized_stream, &mut state, 0, "bomb.bin", 64).unwrap_err();
        assert!(
            matches!(drain_err, ArchiveError::LimitExceeded(_)),
            "expected Limit when drained stream exceeds allowance, got {drain_err:?}"
        );
    }

    fn crc32_ieee(data: &[u8]) -> u32 {
        let mut sink = Crc32Sink::new();
        sink.write_all(data).unwrap();
        sink.crc()
    }

    fn rewrite_7z_aes_cycles_power(path: &Path, new_power: u8) -> usize {
        let mut raw = std::fs::read(path).unwrap();
        assert!(raw.len() >= 32);
        let next_off = u64::from_le_bytes(raw[12..20].try_into().unwrap()) as usize;
        let next_size = u64::from_le_bytes(raw[20..28].try_into().unwrap()) as usize;
        let hdr_start = 32 + next_off;
        let hdr_end = hdr_start + next_size;
        assert!(hdr_end <= raw.len());
        let aes_sig: [u8; 5] = [0x24, 0x06, 0xF1, 0x07, 0x01];
        let mut patched = 0usize;
        let mut i = hdr_start;
        while i + aes_sig.len() + 2 <= hdr_end {
            if raw[i..i + aes_sig.len()] == aes_sig {
                let props_len = raw[i + aes_sig.len()] as usize;
                let props_pos = i + aes_sig.len() + 1;
                if props_len > 0 && props_pos + props_len <= hdr_end {
                    raw[props_pos] = (raw[props_pos] & 0xC0) | (new_power & 0x3F);
                    patched += 1;
                    i = props_pos + props_len;
                    continue;
                }
            }
            i += 1;
        }
        assert!(patched > 0, "no 7zAES coder properties found to patch");
        let next_crc = crc32_ieee(&raw[hdr_start..hdr_end]);
        raw[28..32].copy_from_slice(&next_crc.to_le_bytes());
        let start_crc = crc32_ieee(&raw[12..32]);
        raw[8..12].copy_from_slice(&start_crc.to_le_bytes());
        std::fs::write(path, &raw).unwrap();
        patched
    }

    #[test]
    fn resolve_edit_kdf_policy_enforces_floor_preserves_strong_and_rejects_bypass() {
        assert_eq!(resolve_edit_kdf_policy(&[19]).unwrap(), (19, None));
        assert_eq!(
            resolve_edit_kdf_policy(&[8]).unwrap(),
            (19, Some("7z_kdf_upgraded:8:19".to_string()))
        );
        assert!(matches!(
            resolve_edit_kdf_policy(&[AES_KDF_NO_DERIVATION_SENTINEL]),
            Err(ArchiveError::Security(_))
        ));
        assert_eq!(
            resolve_edit_kdf_policy(&[8, 22]).unwrap(),
            (22, Some("7z_kdf_preserved:22".to_string()))
        );
        assert!(matches!(
            resolve_edit_kdf_policy(&[19, 24, AES_KDF_NO_DERIVATION_SENTINEL]),
            Err(ArchiveError::Security(_))
        ));
        assert!(matches!(
            resolve_edit_kdf_policy(&[MAX_NUM_CYCLES_POWER + 2]),
            Err(ArchiveError::LimitExceeded(_))
        ));
        assert_eq!(
            detect_weak_kdf_notice(&[8]).as_deref(),
            Some("7z_kdf_weak:8:19")
        );
        assert_eq!(detect_weak_kdf_notice(&[19]), None);
        assert_eq!(detect_weak_kdf_notice(&[21]), None);
    }

    #[test]
    fn no_kdf_0x3f_archives_fail_closed_with_security_error_without_modification() {
        let dir = tempdir().unwrap();
        let pw = "SentinelTest!2026";
        let limits = Limits::default();

        for (label, encrypt_header) in [("enc_header", true), ("plain_header", false)] {
            let archive = dir.path().join(format!("zero_kdf_{label}.7z"));
            {
                let opts = WriteOptions::new()
                    .method(CodecMethod::Lzma2)
                    .level_clamped(1)
                    .password(Password::new(pw))
                    .nonce_policy(NoncePolicy::random_with_params(19, 16))
                    .encrypt_header(encrypt_header);
                let mut writer = Writer::create_path(&archive).unwrap().options(opts);
                writer
                    .add_bytes(ArchivePath::new("secret.txt").unwrap(), b"classified")
                    .unwrap();
                let _ = writer.finish().unwrap();
            }
            rewrite_7z_aes_cycles_power(&archive, AES_KDF_NO_DERIVATION_SENTINEL);
            let snapshot_before = std::fs::read(&archive).unwrap();

            let list_no_pw = super::list_detailed(&archive).unwrap_err();
            assert!(
                matches!(list_no_pw, ArchiveError::Security(_)),
                "{label}: expected Security on list_detailed, got {list_no_pw:?}"
            );
            let list_pw = list_detailed_with_password(&archive, pw).unwrap_err();
            assert!(
                matches!(list_pw, ArchiveError::Security(_)),
                "{label}: expected Security on list_detailed_with_password, got {list_pw:?}"
            );
            let list_fd =
                list_detailed_from_file(File::open(&archive).unwrap(), Some(pw)).unwrap_err();
            assert!(
                matches!(list_fd, ArchiveError::Security(_)),
                "{label}: expected Security on list_detailed_from_file, got {list_fd:?}"
            );
            let out_dir = dir.path().join(format!("out_{label}"));
            let extract_err = extract_with_password(&archive, &out_dir, &limits, pw).unwrap_err();
            assert!(
                matches!(extract_err, ArchiveError::Security(_)),
                "{label}: expected Security on extract_with_password, got {extract_err:?}"
            );
            let test_err = test_with_password(&archive, &limits, pw).unwrap_err();
            assert!(
                matches!(test_err, ArchiveError::Security(_)),
                "{label}: expected Security on test_with_password, got {test_err:?}"
            );
            let edit_err =
                update_entry_bytes(&archive, "secret.txt", b"modified", Some(pw)).unwrap_err();
            assert!(
                matches!(edit_err, ArchiveError::Security(_)),
                "{label}: expected Security on update_entry_bytes, got {edit_err:?}"
            );
            assert_eq!(
                std::fs::read(&archive).unwrap(),
                snapshot_before,
                "{label}: rejected 0x3F archive must remain byte-for-byte untouched"
            );
        }

        let dos_archive = dir.path().join("excessive_kdf_40.7z");
        {
            let opts = WriteOptions::new()
                .method(CodecMethod::Lzma2)
                .level_clamped(1)
                .password(Password::new(pw))
                .nonce_policy(NoncePolicy::random_with_params(19, 16))
                .encrypt_header(true);
            let mut writer = Writer::create_path(&dos_archive).unwrap().options(opts);
            writer
                .add_bytes(ArchivePath::new("dos.txt").unwrap(), b"dos payload")
                .unwrap();
            let _ = writer.finish().unwrap();
        }
        rewrite_7z_aes_cycles_power(&dos_archive, 40);
        let dos_err = list_detailed_with_password(&dos_archive, pw).unwrap_err();
        assert!(
            matches!(dos_err, ArchiveError::LimitExceeded(_)),
            "expected LimitExceeded for cycles_power=40, got {dos_err:?}"
        );
    }

    #[test]
    fn edit_preserves_strong_kdf_and_upgrades_weak_kdf_with_notices() {
        let _task = crate::io_util::TaskGuard::ephemeral();
        let dir = tempdir().unwrap();
        let pw = "StrongKdfPass!2026";

        let weak_archive = dir.path().join("weak8.7z");
        {
            let opts = WriteOptions::new()
                .method(CodecMethod::Lzma2)
                .level_clamped(1)
                .password(Password::new(pw))
                .nonce_policy(NoncePolicy::random_with_params(8, 16))
                .encrypt_header(true);
            let mut writer = Writer::create_path(&weak_archive).unwrap().options(opts);
            writer
                .add_bytes(ArchivePath::new("a.txt").unwrap(), b"weak payload")
                .unwrap();
            let _ = writer.finish().unwrap();
        }
        let listing = list_detailed_with_password(&weak_archive, pw).unwrap();
        assert_eq!(listing.entries.len(), 1);
        assert_eq!(take_last_kdf_notice().as_deref(), Some("7z_kdf_weak:8:19"));

        update_entry_bytes(&weak_archive, "a.txt", b"upgraded payload", Some(pw)).unwrap();
        assert_eq!(
            take_last_kdf_notice().as_deref(),
            Some("7z_kdf_upgraded:8:19")
        );
        let weak_opened =
            zesven::Archive::open_path_with_password(&weak_archive, Password::new(pw)).unwrap();
        assert_eq!(
            weak_opened
                .info()
                .encryption_info
                .as_ref()
                .unwrap()
                .num_cycles_power,
            19
        );

        let strong_archive = dir.path().join("strong21.7z");
        {
            let opts = WriteOptions::new()
                .method(CodecMethod::Lzma2)
                .level_clamped(1)
                .password(Password::new(pw))
                .nonce_policy(NoncePolicy::random_with_params(21, 16))
                .encrypt_header(true);
            let mut writer = Writer::create_path(&strong_archive).unwrap().options(opts);
            writer
                .add_bytes(ArchivePath::new("s.txt").unwrap(), b"strong payload")
                .unwrap();
            let _ = writer.finish().unwrap();
        }
        update_entry_bytes(&strong_archive, "s.txt", b"strong edited", Some(pw)).unwrap();
        assert_eq!(
            take_last_kdf_notice().as_deref(),
            Some("7z_kdf_preserved:21")
        );
        let strong_opened =
            zesven::Archive::open_path_with_password(&strong_archive, Password::new(pw)).unwrap();
        assert_eq!(
            strong_opened
                .info()
                .encryption_info
                .as_ref()
                .unwrap()
                .num_cycles_power,
            21
        );
        let mut header_powers = Vec::new();
        inspect_encoded_header_kdf_powers(&strong_archive, &mut header_powers);
        assert_eq!(header_powers, vec![21]);
        if let Ok(output) = std::process::Command::new("7z")
            .args(["l", "-slt", &format!("-p{pw}")])
            .arg(&strong_archive)
            .output()
            && output.status.success()
        {
            let stdout = String::from_utf8_lossy(&output.stdout);
            assert!(
                stdout.contains("7zAES:21"),
                "expected 7zAES:21 in 7z l -slt output, got:\n{stdout}"
            );
        }
    }

    #[test]
    fn kdf_notices_are_isolated_per_task_id() {
        let g1 = crate::io_util::TaskGuard::new(91001);
        set_last_kdf_notice(Some("7z_kdf_upgraded:8:19".to_string()));
        drop(g1);

        let g2 = crate::io_util::TaskGuard::new(91002);
        set_last_kdf_notice(Some("7z_kdf_preserved:21".to_string()));
        drop(g2);

        assert_eq!(
            take_kdf_notice_for_task(91001).as_deref(),
            Some("7z_kdf_upgraded:8:19")
        );
        assert_eq!(take_kdf_notice_for_task(91001), None);
        assert_eq!(
            take_kdf_notice_for_task(91002).as_deref(),
            Some("7z_kdf_preserved:21")
        );
        assert_eq!(take_kdf_notice_for_task(91002), None);
    }

    #[test]
    fn stacked_zstd_coders_exceed_folder_memory_budget() {
        let zstd_coder = || zesven::format::streams::Coder {
            method_id: zesven::codec::method::ZSTD.to_vec(),
            num_in_streams: 1,
            num_out_streams: 1,
            properties: None,
        };
        let single = Folder {
            coders: vec![zstd_coder()],
            bind_pairs: Vec::new(),
            packed_streams: vec![0],
            unpack_sizes: vec![16],
            unpack_crc: None,
        };
        assert!(validate_sevenz_folders(&[single], None).is_ok());

        let triple = Folder {
            coders: vec![zstd_coder(), zstd_coder(), zstd_coder()],
            bind_pairs: Vec::new(),
            packed_streams: vec![0],
            unpack_sizes: vec![16],
            unpack_crc: None,
        };
        assert!(validate_sevenz_folders(&[triple], None).is_err());
    }
}
