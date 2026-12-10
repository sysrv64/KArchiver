//! 7-Zip backend (pure-Rust `sevenz-rust2`).

use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{self, BufReader, BufWriter, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

use sevenz_rust2::encoder_options::{AesEncoderOptions, Lzma2Options};
use sevenz_rust2::{ArchiveEntry, ArchiveReader, ArchiveWriter, NtTime, Password, SourceReader};

use crate::backend::collect_sources;
use crate::backend::{
    CompressionOptions, ContentMatch, LevelScale, PreviewEntry, PreviewListing, SourceEntry,
    TestFailure, TestReport, push_test_failure,
};
use crate::content_search::{MAX_SEARCH_MATCHES, Scanner};
use crate::error::{ArchiveError, CANCEL_MARKER, LIMIT_MARKER, Result, classify_io};
use crate::io_util::{
    IO_BUF_CAP, fast_copy,
    AtomicFile, CancelReader, LimitState, LimitedReader, Limits, check_cancelled,
    create_dir_all_checked, PendingOutput, is_cancelled, progress_add,
    ConcatReader, apply_dir_mtimes_bottom_up, progress_reset, reject_symlink_ancestors, safe_join,
    sanitize_entry_name, set_file_mode, set_file_mtime,
};

fn map_err(e: sevenz_rust2::Error) -> ArchiveError {
    if let sevenz_rust2::Error::Io(io_err, _) = &e {
        let msg = io_err.to_string();
        if msg.contains(CANCEL_MARKER) {
            return ArchiveError::Cancelled;
        }
        if msg.contains(LIMIT_MARKER) {
            return ArchiveError::limit(e);
        }
    }
    ArchiveError::backend(e)
}

fn map_open_err_pw(e: sevenz_rust2::Error, have_password: bool) -> ArchiveError {
    match &e {
        sevenz_rust2::Error::PasswordRequired => {
            ArchiveError::password_required("archive header is encrypted")
        }
        sevenz_rust2::Error::MaybeBadPassword(_) => {
            if have_password {
                ArchiveError::wrong_password("incorrect password")
            } else {
                ArchiveError::password_required("archive requires a password")
            }
        }
        _ => map_err(e),
    }
}

fn password_of(password: &str) -> (Password, bool) {
    if password.is_empty() {
        (Password::empty(), false)
    } else {
        (Password::new(password), true)
    }
}

fn split_7z_base(lower: &str) -> Option<(String, usize)> {
    if let Some(i) = lower.rfind(".7z.") {
        let tail = &lower[i + 4..];
        if !tail.is_empty() && tail.bytes().all(|b| b.is_ascii_digit()) {
            return Some((lower[..i + 3].to_string(), tail.len()));
        }
    }
    if let Some(i) = lower.rfind('.') {
        let base = &lower[..i];
        let tail = &lower[i + 1..];
        if !base.is_empty()
            && tail.len() >= 3
            && tail.bytes().all(|b| b.is_ascii_digit())
            && tail.parse::<u32>().is_ok_and(|n| n >= 1)
        {
            return Some((base.to_string(), tail.len()));
        }
    }
    None
}

fn resolve_split_segments(path: &Path) -> Result<Option<Vec<PathBuf>>> {
    let dir: PathBuf = path
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .map(|p| p.to_path_buf())
        .unwrap_or_else(|| PathBuf::from("."));
    let name = path
        .file_name()
        .map(|n| n.to_string_lossy().to_ascii_lowercase())
        .unwrap_or_default();
    let Some((base, width)) = split_7z_base(&name) else {
        return Ok(None);
    };

    let mut siblings: HashMap<String, PathBuf> = HashMap::new();
    if let Ok(entries) = std::fs::read_dir(&dir) {
        for entry in entries.flatten() {
            let lower = entry.file_name().to_string_lossy().to_ascii_lowercase();
            siblings.insert(lower, entry.path());
        }
    }

    let mut parts: HashMap<u32, PathBuf> = HashMap::new();
    for (lower, full) in &siblings {
        if lower.len() > base.len() + 1 && lower.starts_with(&base) {
            let rest = &lower[base.len()..];
            if let Some(digits) = rest.strip_prefix('.')
                && !digits.is_empty()
                && digits.bytes().all(|b| b.is_ascii_digit())
                && let Ok(v) = digits.parse::<u32>()
            {
                parts.insert(v, full.clone());
            }
        }
    }
    if parts.is_empty() {
        return Ok(None);
    }

    let mut indices: Vec<u32> = parts.keys().copied().collect();
    indices.sort_unstable();
    let pad = width.max(3);
    if indices[0] != 1 {
        return Err(ArchiveError::invalid(format!(
            "missing split 7z segment: {}",
            dir.join(format!("{base}.{:0pad$}", 1)).display()
        )));
    }
    for w in indices.windows(2) {
        if w[1] != w[0] + 1 {
            return Err(ArchiveError::invalid(format!(
                "missing split 7z segment: {}",
                dir.join(format!("{base}.{:0pad$}", w[0].saturating_add(1)))
                    .display()
            )));
        }
    }
    Ok(Some(indices.iter().map(|i| parts[i].clone()).collect()))
}

enum SevenZSource {
    Single(BufReader<File>),
    Split(BufReader<ConcatReader>),
}

impl Read for SevenZSource {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        match self {
            Self::Single(r) => r.read(buf),
            Self::Split(r) => r.read(buf),
        }
    }
}

impl Seek for SevenZSource {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        match self {
            Self::Single(r) => r.seek(pos),
            Self::Split(r) => r.seek(pos),
        }
    }
}

const SEVENZ_MEMORY_LIMIT_KB: usize = 256 * 1024;

fn open_reader_from_file(
    file: File,
    pw: Password,
    have_password: bool,
) -> Result<ArchiveReader<SevenZSource>> {
    let source = SevenZSource::Single(BufReader::with_capacity(IO_BUF_CAP, file));
    ArchiveReader::new_with_memory_limit(source, pw, SEVENZ_MEMORY_LIMIT_KB)
        .map_err(|e| map_open_err_pw(e, have_password))
}

fn open_reader(
    archive: &Path,
    pw: Password,
    have_password: bool,
) -> Result<ArchiveReader<SevenZSource>> {
    let source = match resolve_split_segments(archive)? {
        Some(segments) => {
            let concat = ConcatReader::open(&segments)?;
            SevenZSource::Split(BufReader::with_capacity(IO_BUF_CAP, concat))
        }
        None => {
            let file = File::open(archive)?;
            SevenZSource::Single(BufReader::with_capacity(IO_BUF_CAP, file))
        }
    };
    ArchiveReader::new_with_memory_limit(source, pw, SEVENZ_MEMORY_LIMIT_KB)
        .map_err(|e| map_open_err_pw(e, have_password))
}

fn entry_mtime_millis(entry: &ArchiveEntry) -> u64 {
    if entry.has_last_modified_date {
        let st: std::time::SystemTime = entry.last_modified_date().into();
        st.duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0)
    } else {
        0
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
    password: &str,
    options: &CompressionOptions,
) -> Result<()> {
    if password.is_empty() {
        return compress_impl(sources, dest, limits, None, options);
    }
    compress_impl(sources, dest, limits, Some(password), options)
}

const SOLID_MAX_FILES: usize = 128;
const SOLID_MAX_BYTES: u64 = 16 * 1024 * 1024;
const READ_BUF_CAP: usize = 65536;
const MT_CHUNK_BYTES: u64 = 4 * 1024 * 1024;

const LZMA2_DEFAULT_LEVEL: i32 = 5;
const LZMA2_HIGH_LEVEL_MAX_DICT_BYTES: u32 = 16 * 1024 * 1024;

/// Scale LZMA2 worker threads down on high compression levels so 8-core
/// Android devices do not exceed lmkd memory budgets.
pub(crate) fn lzma2_thread_cap(level: i32, available: usize) -> u32 {
    let max_threads: usize = match level {
        7.. => 2,
        5..=6 => 4,
        _ => 6,
    };
    available.clamp(1, max_threads) as u32
}

fn lzma2_options(level: Option<i32>) -> Lzma2Options {
    let avail = std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(2);
    let level = level.unwrap_or(LZMA2_DEFAULT_LEVEL);
    let threads = lzma2_thread_cap(level, avail);
    let mut opts = Lzma2Options::from_level_mt(level as u32, threads, MT_CHUNK_BYTES);
    if level >= 8 {
        opts.set_dictionary_size(LZMA2_HIGH_LEVEL_MAX_DICT_BYTES);
    }
    opts
}

/// `Read` adapter that records the exact number of bytes yielded into a shared
/// atomic counter so [`flush_solid_batch`] can verify actual bytes read against
/// the declared size after `sevenz-rust2` consumes the boxed readers.
struct SharedCountReader<R> {
    inner: R,
    count: Arc<AtomicU64>,
}

impl<R: Read> SharedCountReader<R> {
    fn new(inner: R, count: Arc<AtomicU64>) -> Self {
        Self { inner, count }
    }
}

impl<R: Read> Read for SharedCountReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        if n > 0 {
            self.count.fetch_add(n as u64, Ordering::Relaxed);
        }
        Ok(n)
    }
}

fn flush_solid_batch(
    writer: &mut ArchiveWriter<File>,
    entries: &mut Vec<ArchiveEntry>,
    readers: &mut Vec<SourceReader<Box<dyn Read>>>,
    meta: &mut Vec<(String, u64, Arc<AtomicU64>)>,
    state: &mut LimitState,
) -> Result<()> {
    if entries.is_empty() {
        return Ok(());
    }
    writer
        .push_archive_entries(std::mem::take(entries), std::mem::take(readers))
        .map_err(map_err)?;
    for (name, declared, counter) in std::mem::take(meta) {
        let actual = counter.load(Ordering::Relaxed);
        state.finish_entry(&name, Some(declared), actual)?;
    }
    Ok(())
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
    let mut writer = ArchiveWriter::create(af.path()).map_err(map_err)?;
    let level = lzma2_options(options.level_for(LevelScale::Lzma));
    if let Some(pw) = password {
        writer.set_encrypt_header(options.encrypt_header);
        writer.set_content_methods(vec![
            AesEncoderOptions::new(Password::new(pw)).into(),
            level.into(),
        ]);
    } else {
        writer.set_content_methods(vec![level.into()]);
    }

    let mut batch_entries: Vec<ArchiveEntry> = Vec::new();
    let mut batch_readers: Vec<SourceReader<Box<dyn Read>>> = Vec::new();
    let mut batch_meta: Vec<(String, u64, Arc<AtomicU64>)> = Vec::new();
    let mut batch_bytes: u64 = 0;

    for e in &entries {
        check_cancelled()?;
        if e.is_dir {
            let entry = ArchiveEntry::new_directory(&e.name);
            writer
                .push_archive_entry::<io::Empty>(entry, None)
                .map_err(map_err)?;
            continue;
        }
        state.begin_entry(&e.name, Some(e.size))?;
        let entry = ArchiveEntry::from_path(&e.path, e.name.clone());
        let allowance = state.allowance(Some(e.size));
        let read_count = Arc::new(AtomicU64::new(0));
        let reader: Box<dyn Read> = if e.size == 0 {
            Box::new(io::empty())
        } else {
            Box::new(SharedCountReader::new(
                LimitedReader::new(
                    BufReader::with_capacity(READ_BUF_CAP, File::open(&e.path)?),
                    allowance,
                ),
                Arc::clone(&read_count),
            ))
        };
        batch_bytes = batch_bytes.saturating_add(e.size);
        batch_entries.push(entry);
        batch_readers.push(SourceReader::new(reader));
        batch_meta.push((e.name.clone(), e.size, read_count));
        if batch_entries.len() >= SOLID_MAX_FILES || batch_bytes >= SOLID_MAX_BYTES {
            flush_solid_batch(
                &mut writer,
                &mut batch_entries,
                &mut batch_readers,
                &mut batch_meta,
                &mut state,
            )?;
            batch_bytes = 0;
        }
    }
    flush_solid_batch(
        &mut writer,
        &mut batch_entries,
        &mut batch_readers,
        &mut batch_meta,
        &mut state,
    )?;

    writer.finish()?;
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

fn extract_entry(
    entry: &ArchiveEntry,
    data: &mut dyn Read,
    root: &Path,
    state: &mut LimitState,
    archive_compressed: u64,
    dir_mtimes: &mut Vec<(PathBuf, u64)>,
) -> Result<()> {
    check_cancelled()?;
    let name = entry.name().to_string();
    let mtime_millis = entry_mtime_millis(entry);
    if entry.is_directory() {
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

    let declared = entry.size();
    let out = safe_join(root, &name)?;
    let parent = out
        .parent()
        .ok_or_else(|| ArchiveError::invalid("entry has no parent"))?;
    create_dir_all_checked(root, parent)?;
    reject_symlink_ancestors(root, &out)?;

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
        let mut writer = BufWriter::with_capacity(IO_BUF_CAP, file);
        let ratio_rem = if archive_compressed > 0 {
            state
                .ratio_allowance(archive_compressed)
                .saturating_sub(state.total_out())
        } else {
            u64::MAX
        };
        let allowance = state.allowance(Some(declared)).min(ratio_rem);
        let mut limited = LimitedReader::new(data, allowance);
        fast_copy(&mut limited, &mut writer).map_err(classify_io)?;
        writer.flush()?;
        drop(writer);
        set_file_mode(pending.path())?;
        if mtime_millis > 0 {
            let _ = set_file_mtime(pending.path(), mtime_millis);
        }
        let written = limited.count();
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

/// Extract a 7z archive into `dest`.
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
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let (pw, have_password) = match password.filter(|p| !p.is_empty()) {
        Some(p) => password_of(p),
        None => (Password::empty(), false),
    };
    let reader = open_reader_from_file(file, pw, have_password)?;
    extract_with_reader(reader, archive_compressed, dest, limits, have_password, None)
}

fn extract_impl(
    archive: &Path,
    dest: &Path,
    limits: &Limits,
    password: Option<&str>,
    filter: Option<&[String]>,
) -> Result<()> {
    let (pw, have_password) = match password {
        Some(p) => password_of(p),
        None => (Password::empty(), false),
    };
    let reader = open_reader(archive, pw, have_password)?;
    let archive_compressed = archive_compressed_size(archive);
    extract_with_reader(reader, archive_compressed, dest, limits, have_password, filter)
}

fn extract_with_reader(
    mut reader: ArchiveReader<SevenZSource>,
    archive_compressed: u64,
    dest: &Path,
    limits: &Limits,
    have_password: bool,
    filter: Option<&[String]>,
) -> Result<()> {
    std::fs::create_dir_all(dest)?;
    let dest_root = std::fs::canonicalize(dest)?;
    let total = reader
        .archive()
        .files
        .iter()
        .filter(|f| !f.is_directory())
        .filter(|f| filter.is_none_or(|flt| crate::backend::filter_matches(f.name(), flt)))
        .fold(0u64, |acc, f| acc.saturating_add(f.size()));
    progress_reset(total);
    let encrypted_names: HashSet<String> = {
        let parsed = reader.archive();
        parsed
            .files
            .iter()
            .enumerate()
            .filter(|(i, f)| !f.is_directory() && entry_is_encrypted(parsed, *i))
            .map(|(_, f)| f.name().to_string())
            .collect()
    };
    let mut state = LimitState::new(limits);
    let mut dir_mtimes: Vec<(PathBuf, u64)> = Vec::new();
    let mut fatal: Option<ArchiveError> = None;

    let result = reader.for_each_entries(|entry, data| {
        if is_cancelled() {
            fatal = Some(ArchiveError::Cancelled);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        if fatal.is_some() {
            return Ok(true);
        }
        let name = entry.name().to_string();
        let is_enc = encrypted_names.contains(&name);
        if filter.is_some_and(|f| !crate::backend::filter_matches(&name, f)) {
            if let Err(e) = state.begin_entry(&name, Some(entry.size())) {
                fatal = Some(e);
                return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
            }
            if !entry.is_directory() {
                let declared = entry.size();
                if archive_compressed > 0
                    && let Err(e) = state.check_ratio(
                        &name,
                        archive_compressed,
                        state.total_out().saturating_add(declared),
                    )
                {
                    fatal = Some(e);
                    return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
                }
                let ratio_rem = if archive_compressed > 0 {
                    state
                        .ratio_allowance(archive_compressed)
                        .saturating_sub(state.total_out())
                } else {
                    u64::MAX
                };
                let allowance = state.allowance(Some(declared)).min(ratio_rem);
                let mut limited = LimitedReader::without_progress(&mut *data, allowance);
                let drain_res = fast_copy(&mut limited, &mut io::sink()).map_err(classify_io);
                let drained = limited.count();
                if let Err(e) = drain_res {
                    let _ = state.account_bytes(drained);
                    fatal = Some(match e {
                        ArchiveError::Io(ref io_err)
                            if is_enc && have_password && is_likely_decrypt_io(io_err) =>
                        {
                            ArchiveError::wrong_password("incorrect password")
                        }
                        other => other,
                    });
                    return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
                }
                if archive_compressed > 0
                    && let Err(e) = state.check_ratio(
                        &name,
                        archive_compressed,
                        state.total_out().saturating_add(drained),
                    )
                {
                    fatal = Some(e);
                    return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
                }
                if let Err(e) = state.finish_entry(&name, Some(declared), drained) {
                    fatal = Some(e);
                    return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
                }
            }
            return Ok(true);
        }
        if is_enc && !have_password {
            fatal = Some(ArchiveError::password_required("archive requires a password"));
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        match extract_entry(entry, &mut *data, &dest_root, &mut state, archive_compressed, &mut dir_mtimes) {
            Ok(()) => Ok(true),
            Err(ArchiveError::Io(ref io_err))
                if is_enc && have_password && is_likely_decrypt_io(io_err) =>
            {
                fatal = Some(ArchiveError::wrong_password("incorrect password"));
                Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()))
            }
            Err(e) => {
                fatal = Some(e);
                Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()))
            }
        }
    });

    if let Some(e) = fatal {
        return Err(e);
    }
    result.map_err(|e| map_open_err_pw(e, have_password))?;

    apply_dir_mtimes_bottom_up(dir_mtimes);
    Ok(())
}

/// List entry names inside a 7z archive.
pub fn list(archive: &Path) -> Result<Vec<String>> {
    let reader = open_reader(archive, Password::empty(), false)?;
    Ok(reader
        .archive()
        .files
        .iter()
        .map(|f| f.name().to_string())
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

fn entry_is_encrypted(archive: &sevenz_rust2::Archive, index: usize) -> bool {
    archive
        .stream_map
        .file_block_index
        .get(index)
        .and_then(|block| *block)
        .and_then(|block| archive.blocks.get(block))
        .is_some_and(|block| {
            block
                .coders
                .iter()
                .any(|c| c.encoder_method_id() == sevenz_rust2::EncoderMethod::ID_AES256_SHA256)
        })
}

fn list_detailed_with_reader(reader: ArchiveReader<SevenZSource>) -> Result<PreviewListing> {
    let parsed = reader.archive();
    let mut out = Vec::with_capacity(parsed.files.len());
    for (index, f) in parsed.files.iter().enumerate() {
        check_cancelled()?;
        let is_dir = f.is_directory();
        let modified = if f.has_last_modified_date {
            let st: std::time::SystemTime = f.last_modified_date().into();
            st.duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_millis() as u64)
                .unwrap_or(0)
        } else {
            0
        };
        out.push(PreviewEntry {
            name: f.name().to_string(),
            size: if is_dir { 0 } else { f.size() },
            is_dir,
            encrypted: entry_is_encrypted(parsed, index),
            modified,
            mode: 0,
        });
    }
    Ok(PreviewListing::new(out))
}

fn list_detailed_impl(archive: &Path, password: Option<&str>) -> Result<PreviewListing> {
    let (pw, have_password) = match password {
        Some(p) => password_of(p),
        None => (Password::empty(), false),
    };
    let reader = open_reader(archive, pw, have_password)?;
    list_detailed_with_reader(reader)
}

pub fn list_detailed_from_file(file: File, password: Option<&str>) -> Result<PreviewListing> {
    let (pw, have_password) = match password.filter(|p| !p.is_empty()) {
        Some(p) => password_of(p),
        None => (Password::empty(), false),
    };
    let reader = open_reader_from_file(file, pw, have_password)?;
    list_detailed_with_reader(reader)
}

fn search_content_with_reader(
    mut reader: ArchiveReader<SevenZSource>,
    archive_compressed: u64,
    needle: &str,
    case_sensitive: bool,
    have_password: bool,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    let limits = Limits::default();
    let mut state = LimitState::new(&limits);
    let mut out: Vec<ContentMatch> = Vec::new();
    let mut fatal: Option<ArchiveError> = None;
    let mut early_stop = false;
    let needle = needle.to_string();
    let result = reader.for_each_entries(|entry, data| {
        if is_cancelled() {
            fatal = Some(ArchiveError::Cancelled);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        if fatal.is_some() || early_stop {
            return Ok(true);
        }
        if out.len() >= MAX_SEARCH_MATCHES {
            early_stop = true;
            return Err(sevenz_rust2::Error::Unsupported("karchiver search done".into()));
        }
        let name = entry.name().to_string();
        if let Err(e) = state.begin_entry(&name, Some(0)) {
            fatal = Some(e);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        if entry.is_directory() {
            return Ok(true);
        }
        let Some(mut scanner) = Scanner::new(&needle, case_sensitive, max_bytes) else {
            early_stop = true;
            return Err(sevenz_rust2::Error::Unsupported("karchiver search done".into()));
        };
        let ratio_rem = if archive_compressed > 0 {
            state
                .ratio_allowance(archive_compressed)
                .saturating_sub(state.total_out())
        } else {
            u64::MAX
        };
        let allowance = state.allowance(None).min(ratio_rem);
        let mut limited = LimitedReader::without_progress(&mut *data, allowance);
        let scan_err: Option<ArchiveError> = crate::content_search::with_scan_buf(|buf| {
            while !scanner.is_done() {
                if is_cancelled() {
                    return Some(ArchiveError::Cancelled);
                }
                match limited.read(buf).map_err(classify_io) {
                    Ok(0) => break,
                    Ok(n) => scanner.feed(&buf[..n]),
                    Err(e) => return Some(e),
                }
            }
            None
        });
        let read_bytes = limited.count();
        if let Err(e) = state.account_bytes(read_bytes) {
            fatal = Some(e);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        if archive_compressed > 0
            && let Err(e) = state.check_ratio(&name, archive_compressed, state.total_out())
        {
            fatal = Some(e);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        if let Some(err) = scan_err {
            fatal = Some(err);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        if let Some(m) = scanner.finish() {
            out.push(ContentMatch {
                name: name.clone(),
                line: m.line,
                snippet: m.snippet,
            });
            if out.len() >= MAX_SEARCH_MATCHES {
                early_stop = true;
                return Err(sevenz_rust2::Error::Unsupported("karchiver search done".into()));
            }
        }
        // Drain any remaining bytes of this entry through `LimitedReader` so
        // `sevenz_rust2` never drains a solid-block tail unboundedly outside `LimitState`.
        let before_drain = limited.count();
        let drain_res = fast_copy(&mut limited, &mut io::sink()).map_err(classify_io);
        let extra = limited.count().saturating_sub(before_drain);
        if extra > 0 {
            if let Err(e) = state.account_bytes(extra) {
                fatal = Some(e);
                return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
            }
            if archive_compressed > 0
                && let Err(e) = state.check_ratio(&name, archive_compressed, state.total_out())
            {
                fatal = Some(e);
                return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
            }
        }
        if let Err(e) = drain_res {
            fatal = Some(e);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        Ok(true)
    });
    if let Some(e) = fatal {
        return Err(e);
    }
    if early_stop {
        return Ok(out);
    }
    result.map_err(|e| map_open_err_pw(e, have_password))?;
    Ok(out)
}

/// True when an `io::Error` from an encrypted 7z entry looks like a decryption /
/// decompression failure (synthetic `InvalidData`/`UnexpectedEof`/`Other` with no
/// OS errno) rather than a destination filesystem error such as `ENOSPC` or `EACCES`.
fn is_likely_decrypt_io(err: &io::Error) -> bool {
    err.raw_os_error().is_none()
        && matches!(
            err.kind(),
            io::ErrorKind::InvalidData | io::ErrorKind::UnexpectedEof | io::ErrorKind::Other
        )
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
        None => (Password::empty(), false),
    };
    let archive_compressed = archive_compressed_size(archive);
    let reader = open_reader(archive, pw, have_password)?;
    search_content_with_reader(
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
        None => (Password::empty(), false),
    };
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let reader = open_reader_from_file(file, pw, have_password)?;
    search_content_with_reader(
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
        None => (Password::empty(), false),
    };
    let archive_compressed = archive_compressed_size(archive);
    let reader = open_reader(archive, pw, have_password)?;
    read_entry_bytes_with_reader(
        reader,
        archive_compressed,
        entry_name,
        have_password,
        max_bytes,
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
        None => (Password::empty(), false),
    };
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let reader = open_reader_from_file(file, pw, have_password)?;
    read_entry_bytes_with_reader(
        reader,
        archive_compressed,
        entry_name,
        have_password,
        max_bytes,
    )
}

fn read_entry_bytes_with_reader(
    mut reader: ArchiveReader<SevenZSource>,
    archive_compressed: u64,
    entry_name: &str,
    have_password: bool,
    max_bytes: u64,
) -> Result<Vec<u8>> {
    let target = trim_name(&sanitize_entry_name(entry_name)?);
    if target.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    if !have_password {
        let parsed = reader.archive();
        for (idx, f) in parsed.files.iter().enumerate() {
            if trim_name(f.name()) == target && !f.is_directory() && entry_is_encrypted(parsed, idx) {
                return Err(ArchiveError::password_required("archive entry requires a password"));
            }
        }
    }
    let limits = Limits::default();
    let mut state = LimitState::new(&limits);
    let mut found: Option<Vec<u8>> = None;
    let mut fatal: Option<ArchiveError> = None;
    let result = reader.for_each_entries_with_decision(|entry, data| {
        if is_cancelled() {
            fatal = Some(ArchiveError::Cancelled);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        if fatal.is_some() || found.is_some() {
            return Ok(sevenz_rust2::EntryDecision::Stop);
        }
        let name = entry.name().to_string();
        let trimmed = trim_name(&name);
        if let Err(e) = state.begin_entry(&name, Some(0)) {
            fatal = Some(e);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        if entry.is_directory() {
            if trimmed == target {
                fatal = Some(ArchiveError::invalid("entry is a directory"));
                return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
            }
            return Ok(sevenz_rust2::EntryDecision::Continue);
        }
        let ratio_rem = if archive_compressed > 0 {
            state
                .ratio_allowance(archive_compressed)
                .saturating_sub(state.total_out())
        } else {
            u64::MAX
        };
        let allowance = state.allowance(None).min(ratio_rem);
        if trimmed == target {
            if entry.size() > max_bytes {
                fatal = Some(ArchiveError::limit(format!(
                    "entry '{target}' size {} exceeds max {} bytes",
                    entry.size(),
                    max_bytes
                )));
                return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
            }
            let cap = max_bytes.min(allowance).saturating_add(1);
            let mut limited = LimitedReader::without_progress(&mut *data, cap);
            let mut buf = Vec::with_capacity((entry.size().min(max_bytes).min(1024 * 1024)) as usize);
            let read_res = fast_copy(&mut limited, &mut buf).map_err(classify_io);
            let read_bytes = limited.count();
            if let Err(e) = state.account_bytes(read_bytes) {
                fatal = Some(e);
                return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
            }
            if archive_compressed > 0
                && let Err(e) = state.check_ratio(&name, archive_compressed, state.total_out())
            {
                fatal = Some(e);
                return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
            }
            if let Err(err) = read_res {
                let err = match err {
                    ArchiveError::Io(ref io_err) if have_password && is_likely_decrypt_io(io_err) => {
                        ArchiveError::wrong_password("incorrect password")
                    }
                    ArchiveError::Io(ref io_err) if !have_password && is_likely_decrypt_io(io_err) => {
                        ArchiveError::password_required("archive entry requires a password")
                    }
                    other => other,
                };
                fatal = Some(err);
                return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
            }
            if (buf.len() as u64) > max_bytes {
                fatal = Some(ArchiveError::limit(format!(
                    "entry '{target}' exceeds max {} bytes",
                    max_bytes
                )));
                return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
            }
            found = Some(buf);
            return Ok(sevenz_rust2::EntryDecision::Stop);
        }

        let mut limited = LimitedReader::without_progress(&mut *data, allowance);
        let drain_res = fast_copy(&mut limited, &mut io::sink()).map_err(classify_io);
        let drained = limited.count();
        if let Err(e) = state.account_bytes(drained) {
            fatal = Some(e);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        if archive_compressed > 0
            && let Err(e) = state.check_ratio(&name, archive_compressed, state.total_out())
        {
            fatal = Some(e);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        if let Err(err) = drain_res {
            let err = match err {
                ArchiveError::Io(ref io_err) if have_password && is_likely_decrypt_io(io_err) => {
                    ArchiveError::wrong_password("incorrect password")
                }
                ArchiveError::Io(ref io_err) if !have_password && is_likely_decrypt_io(io_err) => {
                    ArchiveError::password_required("archive entry requires a password")
                }
                other => other,
            };
            fatal = Some(err);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        Ok(sevenz_rust2::EntryDecision::Continue)
    });
    if let Some(e) = fatal {
        return Err(e);
    }
    if found.is_none() {
        result.map_err(|e| map_open_err_pw(e, have_password))?;
    }
    found.ok_or_else(|| ArchiveError::invalid(format!("entry '{target}' not found")))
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

pub fn test_from_file(
    file: File,
    limits: &Limits,
    password: Option<&str>,
) -> Result<TestReport> {
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let (pw, have_password) = match password.filter(|p| !p.is_empty()) {
        Some(p) => password_of(p),
        None => (Password::empty(), false),
    };
    let reader = open_reader_from_file(file, pw, have_password)?;
    test_with_reader(reader, archive_compressed, limits, have_password)
}

fn test_impl(archive: &Path, limits: &Limits, password: Option<&str>) -> Result<TestReport> {
    let (pw, have_password) = match password {
        Some(p) => password_of(p),
        None => (Password::empty(), false),
    };
    let reader = open_reader(archive, pw, have_password)?;
    let archive_compressed = archive_compressed_size(archive);
    test_with_reader(reader, archive_compressed, limits, have_password)
}

fn test_with_reader(
    mut reader: ArchiveReader<SevenZSource>,
    archive_compressed: u64,
    limits: &Limits,
    have_password: bool,
) -> Result<TestReport> {
    progress_reset(0);
    let encrypted_names: HashSet<String> = {
        let parsed = reader.archive();
        parsed
            .files
            .iter()
            .enumerate()
            .filter(|(i, f)| !f.is_directory() && entry_is_encrypted(parsed, *i))
            .map(|(_, f)| f.name().to_string())
            .collect()
    };
    let mut state = LimitState::new(limits);
    let mut failures: Vec<TestFailure> = Vec::new();
    let mut total_size: u64 = 0;
    let mut count: usize = 0;
    let mut fatal: Option<ArchiveError> = None;

    let result = reader.for_each_entries(|entry, data| {
        if is_cancelled() {
            fatal = Some(ArchiveError::Cancelled);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        if fatal.is_some() {
            return Ok(true);
        }
        if check_cancelled().is_err() {
            fatal = Some(ArchiveError::Cancelled);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        let name = entry.name().to_string();
        count += 1;
        if entry.is_directory() {
            match state.begin_entry(&name, Some(0)) {
                Ok(()) => {}
                Err(e) if e.is_fatal() => {
                    fatal = Some(e);
                    return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
                }
                Err(e) => {
                    push_test_failure(&mut failures, name, e.to_string());
                }
            }
            return Ok(true);
        }
        let drain_bounded = |stream: &mut dyn Read,
                             declared_bytes: u64,
                             st: &mut LimitState,
                             entry_name: &str|
         -> Result<()> {
            let ratio_rem = if archive_compressed > 0 {
                st.ratio_allowance(archive_compressed)
                    .saturating_sub(st.total_out())
            } else {
                u64::MAX
            };
            let allowance = st.allowance(Some(declared_bytes)).min(ratio_rem);
            let mut limited = LimitedReader::without_progress(stream, allowance);
            let drain_res = fast_copy(&mut limited, &mut io::sink()).map_err(classify_io);
            let drained = limited.count();
            if let Err(e) = drain_res {
                st.account_bytes(drained)?;
                if archive_compressed > 0 {
                    st.check_ratio(entry_name, archive_compressed, st.total_out())?;
                }
                return Err(e);
            }
            if archive_compressed > 0 {
                st.check_ratio(
                    entry_name,
                    archive_compressed,
                    st.total_out().saturating_add(drained),
                )?;
            }
            st.account_bytes(drained)?;
            Ok(())
        };
        let declared = entry.size();
        if crate::io_util::sanitize_entry_name(&name).is_err() {
            if let Err(e) = state.begin_entry(&name, Some(0)) {
                fatal = Some(e);
                return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
            }
            push_test_failure(&mut failures, name.clone(), "unsafe entry name".to_string());
            if let Err(e) = drain_bounded(&mut *data, declared, &mut state, &name)
                && e.is_fatal()
            {
                fatal = Some(e);
                return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
            }
            return Ok(true);
        }
        match state.begin_entry(&name, Some(declared)) {
            Ok(()) => {}
            Err(e) if e.is_fatal() => {
                fatal = Some(e);
                return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
            }
            Err(e) => {
                push_test_failure(&mut failures, name.clone(), e.to_string());
                if let Err(de) = drain_bounded(&mut *data, declared, &mut state, &name)
                    && de.is_fatal()
                {
                    fatal = Some(de);
                    return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
                }
                return Ok(true);
            }
        }
        let is_enc = encrypted_names.contains(&name);
        if is_enc && !have_password {
            fatal = Some(ArchiveError::password_required("archive requires a password"));
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        if archive_compressed > 0
            && let Err(e) = state.check_ratio(
                &name,
                archive_compressed,
                state.total_out().saturating_add(declared),
            )
        {
            fatal = Some(e);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        let ratio_rem = if archive_compressed > 0 {
            state
                .ratio_allowance(archive_compressed)
                .saturating_sub(state.total_out())
        } else {
            u64::MAX
        };
        let allowance = state.allowance(Some(declared)).min(ratio_rem);
        let mut limited = LimitedReader::new(&mut *data, allowance);
        let mut sink = io::sink();
        match fast_copy(&mut limited, &mut sink).map_err(classify_io) {
            Ok(_) => {
                let written = limited.count();
                if archive_compressed > 0
                    && let Err(e) = state.check_ratio(
                        &name,
                        archive_compressed,
                        state.total_out().saturating_add(written),
                    )
                {
                    fatal = Some(e);
                    return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
                }
                match state.finish_entry(&name, Some(declared), written) {
                    Ok(()) => {
                        total_size = total_size.saturating_add(written);
                    }
                    Err(e) if e.is_fatal() => {
                        fatal = Some(e);
                        return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
                    }
                    Err(e) => {
                        push_test_failure(&mut failures, name, e.to_string());
                    }
                }
                Ok(true)
            }
            Err(e) if e.is_fatal() => {
                fatal = Some(e);
                Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()))
            }
            Err(ArchiveError::Io(ref io_err))
                if is_enc && have_password && is_likely_decrypt_io(io_err) =>
            {
                fatal = Some(ArchiveError::wrong_password("incorrect password"));
                Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()))
            }
            Err(e) => {
                let already = limited.count();
                if let Err(ae) = state.account_bytes(already) {
                    fatal = Some(ae);
                    return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
                }
                push_test_failure(&mut failures, name.clone(), e.to_string());
                if let Err(de) = drain_bounded(
                    &mut *data,
                    declared.saturating_sub(already),
                    &mut state,
                    &name,
                ) && de.is_fatal()
                {
                    fatal = Some(de);
                    return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
                }
                if is_cancelled() {
                    fatal = Some(ArchiveError::Cancelled);
                    return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
                }
                Ok(true)
            }
        }
    });

    if let Some(e) = fatal {
        return Err(e);
    }
    result.map_err(|e| map_open_err_pw(e, have_password))?;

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
    let (pw, have_password) = match password {
        Some(p) => password_of(p),
        None => (Password::empty(), false),
    };
    let mut reader = ArchiveReader::new_with_memory_limit(
        BufReader::with_capacity(IO_BUF_CAP, File::open(archive)?),
        pw,
        SEVENZ_MEMORY_LIMIT_KB,
    )
    .map_err(|e| map_open_err_pw(e, have_password))?;

    let (existing, existing_dirs, encrypted_names, existing_bytes): (
        Vec<String>,
        HashSet<String>,
        HashSet<String>,
        u64,
    ) = {
        let parsed = reader.archive();
        let names = parsed.files.iter().map(|f| trim_name(f.name())).collect();
        let dirs = parsed
            .files
            .iter()
            .filter(|f| f.is_directory())
            .map(|f| trim_name(f.name()))
            .collect();
        let enc = parsed
            .files
            .iter()
            .enumerate()
            .filter(|(i, f)| !f.is_directory() && entry_is_encrypted(parsed, *i))
            .map(|(_, f)| f.name().to_string())
            .collect();
        let bytes = parsed
            .files
            .iter()
            .filter(|f| !f.is_directory())
            .fold(0u64, |acc, f| acc.saturating_add(f.size()));
        (names, dirs, enc, bytes)
    };
    if !encrypted_names.is_empty() && !have_password {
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
            return Err(ArchiveError::invalid(format!("entry '{name}' is a directory")));
        }
        if !existing.iter().any(|n| n == name) {
            return Err(ArchiveError::invalid(format!("entry '{name}' not found")));
        }
    }

    let archive_compressed = archive_compressed_size(archive);
    let af = AtomicFile::new(archive)?;
    let mut state = LimitState::new(limits);
    let mut writer = ArchiveWriter::create(af.path()).map_err(map_err)?;
    if let Some(pw) = password.filter(|p| !p.is_empty()) {
        writer.set_encrypt_header(true);
        writer.set_content_methods(vec![
            AesEncoderOptions::new(Password::new(pw)).into(),
            lzma2_options(None).into(),
        ]);
    } else {
        writer.set_content_methods(vec![lzma2_options(None).into()]);
    }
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

    let mut batch_entries: Vec<ArchiveEntry> = Vec::new();
    let mut batch_readers: Vec<SourceReader<Box<dyn Read>>> = Vec::new();
    let mut batch_meta: Vec<(String, u64, Arc<AtomicU64>)> = Vec::new();
    let mut batch_bytes: u64 = 0;
    let mut fatal: Option<ArchiveError> = None;

    let mut step = |entry: &ArchiveEntry, data: &mut dyn Read| -> Result<()> {
        let name = entry.name().to_string();
        let trimmed = trim_name(&name);

        let is_enc = encrypted_names.contains(&name);
        match &kind {
            EditKind::Delete(targets) => {
                if targets.iter().any(|t| entry_matches(&name, t)) {
                    let declared = entry.size();
                    return match drain_entry(data, &mut state, archive_compressed, &name, declared)
                    {
                        Ok(()) => Ok(()),
                        Err(ArchiveError::Io(ref io_err))
                            if is_enc && have_password && is_likely_decrypt_io(io_err) =>
                        {
                            Err(ArchiveError::wrong_password("incorrect password"))
                        }
                        Err(e) => Err(e),
                    };
                }
            }
            EditKind::Add { replace } => {
                if replace.contains(&trimmed) {
                    let declared = entry.size();
                    return match drain_entry(data, &mut state, archive_compressed, &name, declared)
                    {
                        Ok(()) => Ok(()),
                        Err(ArchiveError::Io(ref io_err))
                            if is_enc && have_password && is_likely_decrypt_io(io_err) =>
                        {
                            Err(ArchiveError::wrong_password("incorrect password"))
                        }
                        Err(e) => Err(e),
                    };
                }
            }
            EditKind::Rename { .. } | EditKind::Meta { .. } => {}
        }

        let mut out = entry.clone();
        match &kind {
            EditKind::Rename { from, to } => {
                if entry_matches(&name, from) {
                    let rest = trimmed[from.len()..].to_string();
                    out.name = format!("{to}{rest}");
                }
            }
            EditKind::Meta {
                target,
                modified_millis,
            } => {
                if trimmed == *target {
                    let st = std::time::SystemTime::UNIX_EPOCH
                        + std::time::Duration::from_millis(*modified_millis);
                    let nt = NtTime::try_from(st)
                        .map_err(|_| ArchiveError::invalid("modified time out of range"))?;
                    out.last_modified_date = nt;
                    out.has_last_modified_date = true;
                }
            }
            EditKind::Delete(_) | EditKind::Add { .. } => {}
        }

        let final_name = out.name.clone();
        if out.is_directory || !out.has_stream {
            writer
                .push_archive_entry::<io::Empty>(out, None)
                .map_err(map_err)?;
            return Ok(());
        }

        let declared = entry.size();
        state.begin_entry(&final_name, Some(declared))?;
        if archive_compressed > 0 {
            state.check_ratio(
                &final_name,
                archive_compressed,
                state.total_out().saturating_add(batch_bytes).saturating_add(declared),
            )?;
        }
        if declared >= SOLID_MAX_BYTES {
            flush_solid_batch(
                &mut writer,
                &mut batch_entries,
                &mut batch_readers,
                &mut batch_meta,
                &mut state,
            )?;
            batch_bytes = 0;
            let ratio_rem = if archive_compressed > 0 {
                state
                    .ratio_allowance(archive_compressed)
                    .saturating_sub(state.total_out())
            } else {
                u64::MAX
            };
            let allowance = state.allowance(Some(declared)).min(ratio_rem);
            let mut limited = LimitedReader::new(data, allowance);
            match writer
                .push_archive_entry(out, Some(&mut limited))
                .map_err(map_err)
            {
                Ok(_) => {}
                Err(ArchiveError::Io(ref io_err))
                    if is_enc && have_password && is_likely_decrypt_io(io_err) =>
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
        } else {
            if batch_entries.len() >= SOLID_MAX_FILES
                || batch_bytes.saturating_add(declared) > SOLID_MAX_BYTES
            {
                flush_solid_batch(
                    &mut writer,
                    &mut batch_entries,
                    &mut batch_readers,
                    &mut batch_meta,
                    &mut state,
                )?;
                batch_bytes = 0;
            }
            let ratio_rem = if archive_compressed > 0 {
                state
                    .ratio_allowance(archive_compressed)
                    .saturating_sub(state.total_out().saturating_add(batch_bytes))
            } else {
                u64::MAX
            };
            let allowance = state.allowance(Some(declared)).min(ratio_rem);
            let mut limited = LimitedReader::new(data, allowance);
            let mut buf = Vec::with_capacity(declared.min(64 * 1024) as usize);
            match fast_copy(&mut limited, &mut buf).map_err(classify_io) {
                Ok(_) => {}
                Err(ArchiveError::Io(ref io_err))
                    if is_enc && have_password && is_likely_decrypt_io(io_err) =>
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
            let actual = limited.count();
            if archive_compressed > 0 {
                state.check_ratio(
                    &final_name,
                    archive_compressed,
                    state.total_out().saturating_add(batch_bytes).saturating_add(actual),
                )?;
            }
            let reader: Box<dyn Read> = Box::new(io::Cursor::new(buf));
            batch_bytes = batch_bytes.saturating_add(actual);
            batch_entries.push(out);
            batch_readers.push(SourceReader::new(reader));
            batch_meta.push((final_name, declared, Arc::new(AtomicU64::new(actual))));
        }
        Ok(())
    };

    let result = reader.for_each_entries(|entry, data| {
        if fatal.is_some() {
            return Ok(true);
        }
        if is_cancelled() {
            fatal = Some(ArchiveError::Cancelled);
            return Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()));
        }
        match step(entry, data) {
            Ok(()) => Ok(true),
            Err(e) => {
                fatal = Some(e);
                Err(sevenz_rust2::Error::Unsupported("karchiver fatal".into()))
            }
        }
    });
    if let Some(e) = fatal {
        return Err(e);
    }
    result.map_err(|e| map_open_err_pw(e, have_password))?;

    for e in additions {
        check_cancelled()?;
        if e.is_dir {
            let entry = ArchiveEntry::new_directory(&e.name);
            writer
                .push_archive_entry::<io::Empty>(entry, None)
                .map_err(map_err)?;
            continue;
        }
        state.begin_entry(&e.name, Some(e.size))?;
        let entry = ArchiveEntry::from_path(&e.path, e.name.clone());
        let allowance = state.allowance(Some(e.size));
        let read_count = Arc::new(AtomicU64::new(0));
        let reader: Box<dyn Read> = if e.size == 0 {
            Box::new(io::empty())
        } else {
            Box::new(SharedCountReader::new(
                LimitedReader::new(
                    BufReader::with_capacity(READ_BUF_CAP, File::open(&e.path)?),
                    allowance,
                ),
                Arc::clone(&read_count),
            ))
        };
        batch_bytes = batch_bytes.saturating_add(e.size);
        batch_entries.push(entry);
        batch_readers.push(SourceReader::new(reader));
        batch_meta.push((e.name.clone(), e.size, read_count));
        if batch_entries.len() >= SOLID_MAX_FILES || batch_bytes >= SOLID_MAX_BYTES {
            flush_solid_batch(
                &mut writer,
                &mut batch_entries,
                &mut batch_readers,
                &mut batch_meta,
                &mut state,
            )?;
            batch_bytes = 0;
        }
    }
    flush_solid_batch(
        &mut writer,
        &mut batch_entries,
        &mut batch_readers,
        &mut batch_meta,
        &mut state,
    )?;

    for (name, bytes) in mem_additions {
        check_cancelled()?;
        let size = bytes.len() as u64;
        state.begin_entry(name, Some(size))?;
        let mut entry = ArchiveEntry::new_file(name);
        entry.size = size;
        entry.has_stream = !bytes.is_empty();
        let now = NtTime::now();
        entry.last_modified_date = now;
        entry.has_last_modified_date = true;
        let allowance = state.allowance(Some(size));
        let read_count = Arc::new(AtomicU64::new(0));
        let reader: Box<dyn Read> = if bytes.is_empty() {
            Box::new(io::empty())
        } else {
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
            Box::new(SharedCountReader::new(
                LimitedReader::new(WipedCursor(io::Cursor::new(bytes.to_vec())), allowance),
                Arc::clone(&read_count),
            ))
        };
        batch_bytes = batch_bytes.saturating_add(size);
        batch_entries.push(entry);
        batch_readers.push(SourceReader::new(reader));
        batch_meta.push(((*name).to_string(), size, read_count));
        if batch_entries.len() >= SOLID_MAX_FILES || batch_bytes >= SOLID_MAX_BYTES {
            flush_solid_batch(
                &mut writer,
                &mut batch_entries,
                &mut batch_readers,
                &mut batch_meta,
                &mut state,
            )?;
            batch_bytes = 0;
        }
    }
    flush_solid_batch(
        &mut writer,
        &mut batch_entries,
        &mut batch_readers,
        &mut batch_meta,
        &mut state,
    )?;

    writer.finish()?;
    af.commit()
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
    fn flush_solid_batch_detects_actual_exceeding_declared() {
        let dir = tempdir().unwrap();
        let out_path = dir.path().join("solid.7z");
        let mut writer = ArchiveWriter::create(&out_path).unwrap();
        writer.set_content_methods(vec![lzma2_options(Some(1)).into()]);
        let mut state = LimitState::new(&Limits::default());
        state.begin_entry("a.txt", Some(4)).unwrap();

        let payload = b"123456".to_vec(); // 6 bytes > declared 4
        let read_count = Arc::new(AtomicU64::new(0));
        let reader: Box<dyn Read> = Box::new(SharedCountReader::new(
            io::Cursor::new(payload),
            Arc::clone(&read_count),
        ));
        let mut entry = ArchiveEntry::new_file("a.txt");
        entry.size = 4;
        let mut entries = vec![entry];
        let mut readers = vec![SourceReader::new(reader)];
        let mut meta = vec![("a.txt".to_string(), 4u64, read_count)];

        let err = flush_solid_batch(
            &mut writer,
            &mut entries,
            &mut readers,
            &mut meta,
            &mut state,
        )
        .unwrap_err();
        assert!(
            matches!(err, ArchiveError::Invalid(_)),
            "expected Invalid when actual > declared, got {err:?}"
        );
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

        // Also verify drain_entry catches streams that exceed declared/allowance bytes.
        let mut state = LimitState::new(&tight);
        let mut oversized_stream = io::Cursor::new(vec![b'B'; 2048]);
        let drain_err =
            drain_entry(&mut oversized_stream, &mut state, 0, "bomb.bin", 64).unwrap_err();
        assert!(
            matches!(drain_err, ArchiveError::LimitExceeded(_)),
            "expected Limit when drained stream exceeds allowance, got {drain_err:?}"
        );
    }
}
