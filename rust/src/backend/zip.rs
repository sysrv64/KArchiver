//! ZIP read/write backend.

use super::edit_target::EditTarget;
#[cfg(feature = "isolated-zip-inspection")]
use super::inspection::edit::Change;
use std::borrow::Cow;
use std::collections::HashMap;
use std::fs::File;
use std::io::{self, BufReader, BufWriter, Read, Seek, Write};
use std::path::{Path, PathBuf};

use crate::backend::collect_sources;
use crate::backend::{
    CompressionOptions, ContentMatch, LevelScale, PreviewEntry, PreviewListing, TestFailure,
    TestReport, push_test_failure,
};
use crate::content_search::{MAX_SEARCH_MATCHES, Scanner};
use crate::error::{ArchiveError, Result, classify_io};
use crate::io_util::{
    ArchiveSourceGuard, AtomicFile, CancelReader, ConcatReader, IO_BUF_CAP, LimitState,
    LimitedReader, Limits, OutputStamp, PendingOutput, XZ_MAX_DECODER_KIB,
    apply_dir_mtimes_bottom_up, check_cancelled, create_dir_all_checked, fast_copy, log_warn,
    progress_add, progress_reset, reject_symlink_ancestors, safe_join, sanitize_entry_name,
    set_file_mode, set_file_mtime,
};
use ::zip::read::{HasZipMetadata, ZipFile, ZipFileEntry};
use ::zip::result::ZipError;
use ::zip::write::{FileOptions, SimpleFileOptions};
use ::zip::{AesMode, CompressionMethod, DateTime, ZipArchive, ZipReadOptions, ZipWriter};

/// Supported split naming: classic `base.z01, base.z02, ..., base.zip` and dotted `base.zip.001, base.zip.002, ...`; given any span path, resolves the ordered segment list, or None for a single-file archive.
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
    if let Some(base) = classic_split_base(&name) {
        return resolve_classic(&dir, &base);
    }
    if let Some(base) = dotted_split_base(&name) {
        return resolve_dotted(&dir, &base, name.len() - base.len() - 1);
    }
    Ok(None)
}

fn classic_split_base(name: &str) -> Option<String> {
    if let Some(stem) = name.strip_suffix(".zip") {
        if stem.is_empty() {
            return None;
        }
        return Some(stem.to_string());
    }
    match name.rfind(".z") {
        Some(i) => {
            let base = &name[..i];
            let tail = &name[i + 2..];
            if base.is_empty() || tail.is_empty() || !tail.bytes().all(|b| b.is_ascii_digit()) {
                return None;
            }
            Some(base.to_string())
        }
        None => None,
    }
}

fn dotted_split_base(name: &str) -> Option<String> {
    match name.rfind(".zip.") {
        Some(i) => {
            let tail = &name[i + 5..];
            if tail.is_empty() || !tail.bytes().all(|b| b.is_ascii_digit()) {
                return None;
            }
            Some(name[..i + 4].to_string())
        }
        None => None,
    }
}

fn sibling_map(dir: &Path) -> HashMap<String, PathBuf> {
    let mut out = HashMap::new();
    if let Ok(entries) = std::fs::read_dir(dir) {
        for entry in entries.flatten() {
            let lower = entry.file_name().to_string_lossy().to_ascii_lowercase();
            out.insert(lower, entry.path());
        }
    }
    out
}

fn resolve_classic(dir: &Path, base: &str) -> Result<Option<Vec<PathBuf>>> {
    let siblings = sibling_map(dir);
    let mut parts: HashMap<u32, PathBuf> = HashMap::new();
    for (lower, full) in &siblings {
        if lower.len() > base.len() && lower.starts_with(base) {
            let rest = &lower[base.len()..];
            if rest.starts_with(".z")
                && rest.len() > 2
                && rest[2..].bytes().all(|b| b.is_ascii_digit())
                && let Ok(v) = rest[2..].parse::<u32>()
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
    if indices[0] != 1 {
        return Err(ArchiveError::invalid(format!(
            "missing split segment: {}",
            dir.join(format!("{base}.z01")).display()
        )));
    }
    for w in indices.windows(2) {
        if w[1] != w[0] + 1 {
            return Err(ArchiveError::invalid(format!(
                "missing split segment: {}",
                dir.join(format!("{base}.z{:02}", w[0].saturating_add(1)))
                    .display()
            )));
        }
    }
    let mut out: Vec<PathBuf> = indices.iter().map(|i| parts[i].clone()).collect();
    match siblings.get(&format!("{base}.zip")) {
        Some(last) => out.push(last.clone()),
        None => {
            return Err(ArchiveError::invalid(format!(
                "missing split segment: {}",
                dir.join(format!("{base}.zip")).display()
            )));
        }
    }
    Ok(Some(out))
}

fn resolve_dotted(dir: &Path, base: &str, width: usize) -> Result<Option<Vec<PathBuf>>> {
    let siblings = sibling_map(dir);
    // A dated note like x.zip.2026 is not part of x.zip.001. Keep support
    // for external sets which roll over from e.g. .999 to .1000.
    let width = (1..width)
        .find(|&n| {
            siblings.contains_key(&format!("{base}.{:0n$}", 1))
                && siblings.contains_key(&format!("{base}.{}", "9".repeat(n)))
        })
        .unwrap_or(width);
    let mut parts: HashMap<u32, PathBuf> = HashMap::new();
    for (lower, full) in &siblings {
        if lower.len() > base.len() && lower.starts_with(base) {
            let rest = &lower[base.len()..];
            if let Some(digits) = rest.strip_prefix('.')
                && digits.bytes().all(|b| b.is_ascii_digit())
                && let Ok(v) = digits.parse::<u32>()
                && (digits.len() == width
                    || (digits.len() > width
                        && !digits.starts_with('0')
                        && siblings
                            .contains_key(&format!("{base}.{}", "9".repeat(digits.len() - 1)))))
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
    if indices[0] != 1 {
        return Err(ArchiveError::invalid(format!(
            "missing split segment: {}",
            dir.join(format!("{base}.001")).display()
        )));
    }
    for w in indices.windows(2) {
        if w[1] != w[0] + 1 {
            return Err(ArchiveError::invalid(format!(
                "missing split segment: {}",
                dir.join(format!("{base}.{:03}", w[0].saturating_add(1)))
                    .display()
            )));
        }
    }
    Ok(Some(indices.iter().map(|i| parts[i].clone()).collect()))
}

fn open_from_file(file: File) -> Result<ZipArchive<BufReader<File>>> {
    ZipArchive::new(BufReader::with_capacity(IO_BUF_CAP, file)).map_err(ArchiveError::backend)
}

fn open_single(archive: &Path) -> Result<ZipArchive<BufReader<File>>> {
    open_from_file(File::open(archive)?)
}

fn segments_total_len(segments: &[PathBuf]) -> u64 {
    segments
        .iter()
        .filter_map(|p| std::fs::metadata(p).ok().map(|m| m.len()))
        .fold(0u64, u64::saturating_add)
}

const SPLIT_MULTIDISK_MSG: &str = "PKZIP multi-disk split archives are not supported; the file may be a true multi-disk zip rather than a raw-split archive";

fn map_split_open_err(e: ZipError) -> ArchiveError {
    match e {
        ZipError::InvalidArchive(_) => ArchiveError::Unsupported(SPLIT_MULTIDISK_MSG.to_string()),
        other => ArchiveError::backend(other),
    }
}

fn open_split(segments: &[PathBuf]) -> Result<ZipArchive<BufReader<ConcatReader>>> {
    check_cancelled()?;
    let reader = ConcatReader::open(segments)?;
    let mut zip = ZipArchive::new(BufReader::with_capacity(IO_BUF_CAP, reader))
        .map_err(map_split_open_err)?;
    check_cancelled()?;
    if !zip.is_empty() {
        zip.by_index_raw(0).map_err(map_split_open_err)?;
    }
    Ok(zip)
}

fn map_open_err(e: ZipError) -> ArchiveError {
    match e {
        ZipError::InvalidPassword => {
            ArchiveError::wrong_password("incorrect password for archive entry")
        }
        ZipError::UnsupportedArchive(msg) if msg.contains("Password required") => {
            ArchiveError::password_required("archive requires a password")
        }
        other => ArchiveError::backend(other),
    }
}

fn file_options(level: Option<i32>) -> SimpleFileOptions {
    let options = SimpleFileOptions::default()
        .compression_method(CompressionMethod::Deflated)
        .unix_permissions(0o644)
        .large_file(true);
    match level {
        Some(level) => options.compression_level(Some(i64::from(level))),
        None => options,
    }
}

// For metadata-only passes, use the cached central directory instead of opening
// every local header. Opening the selected member still performs the normal
// local-header and payload checks; listing is not an integrity test.
fn catalog_name<'a>(entry: &'a ZipFileEntry<'_>) -> Cow<'a, str> {
    entry
        .name()
        .unwrap_or_else(|_| String::from_utf8_lossy(entry.name_raw()))
}

fn zip_entry_name<R: Read>(entry: &ZipFile<'_, R>) -> String {
    catalog_name(&entry.entry()).into_owned()
}

fn file_options_encrypted(password: &[u8], level: Option<i32>) -> FileOptions<'_, '_, ()> {
    let options = SimpleFileOptions::default()
        .compression_method(CompressionMethod::Deflated)
        .unix_permissions(0o644)
        .large_file(true)
        .with_aes_encryption_bytes(AesMode::Aes256, password);
    match level {
        Some(level) => options.compression_level(Some(i64::from(level))),
        None => options,
    }
}

fn dir_options() -> SimpleFileOptions {
    SimpleFileOptions::default()
        .compression_method(CompressionMethod::Stored)
        .unix_permissions(0o755)
}

fn dir_options_from(mode: Option<u32>, modified: Option<DateTime>) -> SimpleFileOptions {
    let mut opts = SimpleFileOptions::default()
        .compression_method(CompressionMethod::Stored)
        .unix_permissions(mode.unwrap_or(0o755));
    if let Some(dt) = modified {
        opts = opts.last_modified_time(dt);
    }
    opts
}

fn zip_datetime_to_millis(dt: DateTime) -> u64 {
    let days =
        crate::time_util::days_from_civil(dt.year() as i64, dt.month() as u32, dt.day() as u32);
    if days < 0 {
        return 0;
    }
    days as u64 * 86_400_000
        + dt.hour() as u64 * 3_600_000
        + dt.minute() as u64 * 60_000
        + dt.second() as u64 * 1_000
}

fn millis_to_zip_datetime(millis: u64) -> DateTime {
    let total_seconds = millis / 1_000;
    let days = (total_seconds / 86_400) as i64;
    let rem = total_seconds % 86_400;
    let (year, month, day) = crate::time_util::civil_from_days(days);
    if year < 1980 {
        return DateTime::default();
    }
    if year > 2107 {
        return DateTime::from_date_and_time(2107, 12, 31, 23, 59, 58).unwrap_or_default();
    }
    let hour = (rem / 3_600) as u8;
    let minute = ((rem % 3_600) / 60) as u8;
    let second = (rem % 60) as u8;
    DateTime::from_date_and_time(year as u16, month as u8, day as u8, hour, minute, second)
        .unwrap_or_default()
}

/// Compress `sources` into a ZIP file at `dest` (written atomically).
fn path_mtime_millis(path: &Path) -> Option<u64> {
    let mtime = std::fs::metadata(path).ok()?.modified().ok()?;
    let dur = mtime.duration_since(std::time::UNIX_EPOCH).ok()?;
    Some(dur.as_millis().min(u64::MAX as u128) as u64)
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

/// Minimum allowed segment size when creating a split ZIP archive (64 KiB).
pub const MIN_SPLIT_SIZE_BYTES: u64 = 64 * 1024;
/// Maximum allowed number of segments when creating a split ZIP archive.
pub const MAX_SPLIT_PARTS: usize = 100;

/// Snapshot before compression, not after the time-consuming write. A second
/// application might finish another copy of the same archive in the meantime.
struct SplitLayout {
    dir: PathBuf,
    base: String,
    previous: Vec<(PathBuf, OutputStamp)>,
}

impl SplitLayout {
    fn capture(dest: &Path, sources: &[PathBuf]) -> Result<Self> {
        let dir = dest
            .parent()
            .filter(|p| !p.as_os_str().is_empty())
            .unwrap_or_else(|| Path::new("."))
            .to_path_buf();
        let file_name = dest
            .file_name()
            .ok_or_else(|| ArchiveError::invalid("destination has no file name"))?
            .to_string_lossy();
        let base = if file_name.to_ascii_lowercase().ends_with(".zip") {
            file_name.into_owned()
        } else {
            format!("{file_name}.zip")
        };
        let previous = previous_split_parts(&dir, &base, sources)?;
        Ok(Self {
            dir,
            base,
            previous,
        })
    }
}

/// Only a contiguous, complete old set belongs to this overwrite. Never sweep
/// every sibling with a numeric extension or delete another selected source.
fn previous_split_parts(
    dir: &Path,
    base: &str,
    sources: &[PathBuf],
) -> Result<Vec<(PathBuf, OutputStamp)>> {
    let mut old = Vec::new();
    for index in 1..=MAX_SPLIT_PARTS {
        check_cancelled()?;
        let candidate = dir.join(format!("{base}.{index:03}"));
        if let Some(stamp) = OutputStamp::read(&candidate)? {
            if index != old.len() + 1 {
                return Err(ArchiveError::invalid("ambiguous existing split volumes"));
            }
            old.push((candidate, stamp));
        }
    }
    if old.is_empty() {
        return Ok(old);
    }
    let names: Vec<_> = old.iter().map(|(path, _)| path.clone()).collect();
    let paths: Vec<_> = names.iter().map(PathBuf::as_path).collect();
    let existing = super::ExcludeSet::new(&paths);
    for input in sources {
        check_cancelled()?;
        if existing.matches(input) {
            return Err(ArchiveError::invalid(
                "a split volume is also a selected input",
            ));
        }
    }
    if dir.join(format!("{base}.101")).try_exists()? {
        return Err(ArchiveError::invalid(
            "existing split volumes exceed the writer limit",
        ));
    }
    // A ZIP parser can accept trailing bytes. A numeric sibling after the real
    // final volume must not become collateral damage in such a case.
    let zip = open_split(&names)?;
    let comment = zip.comment().len();
    let mut reader = zip.into_inner();
    let mut end = [0; 22];
    reader.seek(io::SeekFrom::End(-((end.len() + comment) as i64)))?;
    reader.read_exact(&mut end)?;
    if end[..4] != *b"PK\x05\x06" || u16::from_le_bytes([end[20], end[21]]) as usize != comment {
        return Err(ArchiveError::invalid("ambiguous final split volume"));
    }
    Ok(old)
}

fn split_zip_segments(src_path: &Path, layout: &SplitLayout, chunk: u64) -> Result<bool> {
    let mut reader = BufReader::with_capacity(IO_BUF_CAP, File::open(src_path)?);
    let total_len = reader.get_ref().metadata()?.len();
    let num_parts = if total_len == 0 {
        1
    } else {
        total_len.div_ceil(chunk)
    };
    if num_parts > MAX_SPLIT_PARTS as u64 {
        return Err(ArchiveError::invalid(
            "split archive would exceed 100 parts",
        ));
    }
    if num_parts <= 1 {
        return Ok(false);
    }

    let dir = &layout.dir;
    let base_name = &layout.base;
    let mut atomic_parts: Vec<(PathBuf, AtomicFile)> = Vec::with_capacity(num_parts as usize);
    crate::io_util::with_copy_buf(|buf| -> Result<()> {
        for part_idx in 1..=num_parts {
            check_cancelled()?;
            let part_path = dir.join(format!("{base_name}.{part_idx:03}"));
            let af = AtomicFile::new(&part_path)?;
            let part_file = File::options()
                .write(true)
                .create_new(true)
                .open(af.path())?;
            let mut out = BufWriter::with_capacity(IO_BUF_CAP, part_file);
            let mut remaining = if part_idx < num_parts {
                chunk
            } else {
                total_len.saturating_sub(chunk.saturating_mul(num_parts - 1))
            };
            while remaining > 0 {
                check_cancelled()?;
                let to_read = (buf.len() as u64).min(remaining) as usize;
                let n = reader.read(&mut buf[..to_read])?;
                if n == 0 {
                    return Err(ArchiveError::invalid(
                        "split source ended before its declared size",
                    ));
                }
                out.write_all(&buf[..n])?;
                remaining -= n as u64;
            }
            out.flush()?;
            let inner = out
                .into_inner()
                .map_err(|e| ArchiveError::Io(e.into_error()))?;
            inner.sync_all()?;
            atomic_parts.push((part_path, af));
        }
        Ok(())
    })?;
    publish_split_parts(layout, atomic_parts)?;
    Ok(true)
}

/// Replace a set of volumes without discarding an older set if a later rename
/// fails. Every backup lives on the same filesystem as the destination.
fn publish_split_parts(layout: &SplitLayout, parts: Vec<(PathBuf, AtomicFile)>) -> Result<()> {
    use std::fs;

    // Include unused slots so newly arrived tails cannot silently become
    // part of the new archive, or get swept into an older backup.
    for i in 0..MAX_SPLIT_PARTS {
        let path = layout.dir.join(format!("{}.{:03}", layout.base, i + 1));
        OutputStamp::verify(&path, layout.previous.get(i).map(|(_, stamp)| stamp))?;
    }
    check_cancelled()?;
    let backup_dir = tempfile::Builder::new()
        .prefix(".karchiver-split-backup-")
        .tempdir_in(&layout.dir)?;
    let mut backups = Vec::new();
    let mut published = Vec::new();
    let result = (|| -> Result<()> {
        // Once publication starts, finish or roll back the entire set even if
        // the task is cancelled concurrently.
        for (index, (path, stamp)) in layout.previous.iter().enumerate() {
            let backup = backup_dir.path().join(index.to_string());
            OutputStamp::verify(path, Some(stamp))?;
            fs::rename(path, &backup)?;
            backups.push((path.clone(), backup));
        }
        for (path, mut part) in parts {
            part.acknowledge_backup();
            let stamp = part.commit_stamped()?;
            published.push((path, stamp));
        }
        Ok(())
    })();
    if let Err(error) = result {
        let mut rollback_errors = Vec::new();
        for (path, stamp) in published.iter().rev() {
            match OutputStamp::read(path) {
                Ok(None) => {}
                Ok(Some(now)) if &now == stamp => {
                    if let Err(e) = fs::remove_file(path) {
                        rollback_errors.push(format!("remove {}: {e}", path.display()));
                    }
                }
                _ => rollback_errors.push(format!("changed output {}", path.display())),
            }
        }
        for (path, backup) in backups.iter().rev() {
            if let Err(e) = OutputStamp::verify(path, None) {
                rollback_errors.push(format!("occupied {}: {e}", path.display()));
            } else if let Err(e) = fs::rename(backup, path) {
                rollback_errors.push(format!("restore {}: {e}", path.display()));
            }
        }
        if !rollback_errors.is_empty() {
            let recovery = backup_dir.keep();
            return Err(ArchiveError::backend(format!(
                "split publication failed: {error}; rollback incomplete: {}; backups retained at {}",
                rollback_errors.join("; "),
                recovery.display()
            )));
        }
        return Err(error);
    }
    Ok(())
}

fn compress_impl(
    sources: &[PathBuf],
    dest: &Path,
    limits: &Limits,
    password: Option<&[u8]>,
    options: &CompressionOptions,
) -> Result<()> {
    if let Some(chunk) = options.split_size_bytes
        && chunk < MIN_SPLIT_SIZE_BYTES
    {
        return Err(ArchiveError::invalid(format!(
            "split size must be at least {MIN_SPLIT_SIZE_BYTES} bytes"
        )));
    }
    let af = AtomicFile::new(dest)?;
    let split = options
        .split_size_bytes
        .map(|_| SplitLayout::capture(dest, sources))
        .transpose()?;
    let entries = collect_sources(sources, &[dest, af.path()], limits)?;
    let file = File::options()
        .write(true)
        .create_new(true)
        .open(af.path())?;
    let mut writer = ZipWriter::new(BufWriter::with_capacity(IO_BUF_CAP, file));
    let mut state = LimitState::new(limits);
    let level = options.level_for(LevelScale::ZipDeflate);

    for e in &entries {
        check_cancelled()?;
        let mtime_dt = path_mtime_millis(&e.path).map(millis_to_zip_datetime);
        if e.is_dir {
            let mut opts = dir_options();
            if let Some(dt) = mtime_dt {
                opts = opts.last_modified_time(dt);
            }
            writer
                .add_directory(e.name.clone(), opts)
                .map_err(ArchiveError::backend)?;
            continue;
        }
        state.begin_entry(&e.name, Some(e.size))?;
        match password {
            Some(pw) => {
                let mut opts = file_options_encrypted(pw, level);
                if let Some(dt) = mtime_dt {
                    opts = opts.last_modified_time(dt);
                }
                writer
                    .start_file(e.name.clone(), opts)
                    .map_err(ArchiveError::backend)?;
            }
            None => {
                let mut opts = file_options(level);
                if let Some(dt) = mtime_dt {
                    opts = opts.last_modified_time(dt);
                }
                writer
                    .start_file(e.name.clone(), opts)
                    .map_err(ArchiveError::backend)?;
            }
        }
        let allowance = state.allowance(Some(e.size));
        let reader = BufReader::with_capacity(IO_BUF_CAP, File::open(&e.path)?);
        let mut limited = LimitedReader::new(reader, allowance);
        fast_copy(&mut limited, &mut writer).map_err(classify_io)?;
        state.finish_entry(&e.name, Some(e.size), limited.count())?;
    }

    let buffered = writer.finish().map_err(ArchiveError::backend)?;
    let out_file = buffered
        .into_inner()
        .map_err(|e| ArchiveError::Io(e.into_error()))?;
    drop(out_file);

    if let (Some(chunk), Some(layout)) = (options.split_size_bytes, split)
        && split_zip_segments(af.path(), &layout, chunk)?
    {
        // Split segments written (.zip.001..N); drop temp file without committing.
        return Ok(());
    }
    af.commit()
}

/// Extract a ZIP into `dest`, propagating entry, security, and limit errors.
pub fn extract(archive: &Path, dest: &Path, limits: &Limits) -> Result<()> {
    extract_impl(archive, dest, limits, None, None)
}

pub fn extract_with_password(
    archive: &Path,
    dest: &Path,
    limits: &Limits,
    password: &[u8],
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
    password: &[u8],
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

fn zip_unpacked_total<R: Read + Seek>(
    zip: &ZipArchive<R>,
    filter: Option<&[String]>,
) -> Result<u64> {
    let mut total = 0u64;
    for i in 0..zip.len() {
        check_cancelled()?;
        let entry = zip.by_index_data(i).map_err(ArchiveError::backend)?;
        if filter.is_some_and(|f| !crate::backend::filter_matches(&catalog_name(&entry), f)) {
            continue;
        }
        total = total.saturating_add(entry.size());
    }
    Ok(total)
}

fn check_zip_lzma_memory<R: Read + Seek>(
    zip: &mut ZipArchive<R>,
    index: usize,
    name: &str,
) -> Result<()> {
    check_zip_lzma_memory_capped(zip, index, name, XZ_MAX_DECODER_KIB)
}

fn check_zip_lzma_memory_capped<R: Read + Seek>(
    zip: &mut ZipArchive<R>,
    index: usize,
    name: &str,
    max_kib: u32,
) -> Result<()> {
    let mut raw = zip.by_index_raw(index).map_err(ArchiveError::backend)?;
    if raw.compression() != CompressionMethod::Lzma || raw.encrypted() {
        return Ok(());
    }
    let mut hdr = [0u8; 9];
    if let Err(e) = raw.read_exact(&mut hdr) {
        if e.kind() == io::ErrorKind::UnexpectedEof {
            return Ok(());
        }
        return Err(ArchiveError::Io(e));
    }
    let prop_size = u16::from_le_bytes([hdr[2], hdr[3]]);
    if prop_size != 5 {
        return Err(ArchiveError::invalid(format!(
            "entry '{name}' has unsupported LZMA property size {prop_size}"
        )));
    }
    let props = hdr[4];
    let dict_size = u32::from_le_bytes([hdr[5], hdr[6], hdr[7], hdr[8]]);
    let mem_kib = lzma_rust2::lzma_get_memory_usage_by_props(dict_size, props).map_err(|e| {
        ArchiveError::invalid(format!("entry '{name}' has invalid LZMA props: {e}"))
    })?;
    if mem_kib > max_kib {
        return Err(ArchiveError::limit(format!(
            "entry '{name}' LZMA decoder requires {mem_kib} KiB, over limit {max_kib} KiB"
        )));
    }
    Ok(())
}

fn check_zip_metadata_before_open<R: Read + Seek>(
    zip: &mut ZipArchive<R>,
    index: usize,
    state: &mut LimitState,
    archive_compressed: u64,
    password: Option<&[u8]>,
    check_size_and_ratio: bool,
) -> Result<(String, u64, u64, bool, bool, bool, CompressionMethod)> {
    let meta = zip.by_index_data(index).map_err(ArchiveError::backend)?;
    let name = catalog_name(&meta).into_owned();
    let declared = meta.size();
    let compressed = meta.compressed_size();
    let is_dir = meta.is_dir();
    let is_symlink = meta.is_symlink();
    let encrypted = meta.encrypted();
    let method = meta.compression();
    if check_size_and_ratio && !is_dir && !is_symlink {
        if encrypted && password.is_none() {
            return Err(ArchiveError::password_required(format!(
                "entry '{name}' is encrypted"
            )));
        }
        state.check_entry_size(&name, declared)?;
        state.check_ratio(&name, compressed, declared)?;
        if archive_compressed > 0 {
            state.check_ratio(
                &name,
                archive_compressed,
                state.total_out().saturating_add(declared),
            )?;
        }
    }
    if method == CompressionMethod::Lzma && !is_dir && !encrypted {
        check_zip_lzma_memory(zip, index, &name)?;
    }
    Ok((
        name, declared, compressed, is_dir, is_symlink, encrypted, method,
    ))
}

fn validate_zip_symlink_target(name: &str, target: &str) -> Result<()> {
    if target.is_empty() {
        return Err(ArchiveError::security("empty symlink target"));
    }
    if target.as_bytes().contains(&0) {
        return Err(ArchiveError::security("NUL byte in symlink target"));
    }
    let normalized = target.replace('\\', "/");
    if normalized.len() >= 2
        && normalized.as_bytes()[0].is_ascii_alphabetic()
        && normalized.as_bytes()[1] == b':'
    {
        return Err(ArchiveError::security(format!(
            "drive letter in symlink target: {target:?}"
        )));
    }
    if Path::new(&normalized).is_absolute() {
        return Err(ArchiveError::security(format!(
            "absolute symlink target: {target:?}"
        )));
    }
    let clean = sanitize_entry_name(name)?;
    let dummy_root = Path::new("/__karchiver_root__");
    let link_path = dummy_root.join(clean);
    let mut depth: isize = link_path
        .parent()
        .and_then(|p| p.strip_prefix(dummy_root).ok())
        .map(|rel| rel.components().count() as isize)
        .unwrap_or(0);
    for comp in Path::new(&normalized).components() {
        match comp {
            std::path::Component::CurDir => {}
            std::path::Component::RootDir | std::path::Component::Prefix(_) => {
                return Err(ArchiveError::security(format!(
                    "absolute symlink target: {target:?}"
                )));
            }
            std::path::Component::ParentDir => {
                if depth == 0 {
                    return Err(ArchiveError::security(format!(
                        "symlink target escapes destination: {target:?}"
                    )));
                }
                depth -= 1;
            }
            std::path::Component::Normal(_) => {
                depth += 1;
            }
        }
    }
    Ok(())
}

pub fn extract_from_file(
    file: File,
    dest: &Path,
    limits: &Limits,
    password: Option<&[u8]>,
) -> Result<()> {
    let source_guard = ArchiveSourceGuard::from_file(&file);
    std::fs::create_dir_all(dest)?;
    let dest_root = std::fs::canonicalize(dest)?;
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let pw = password.filter(|p| !p.is_empty());
    let mut zip = open_from_file(file)?;
    progress_reset(zip_unpacked_total(&zip, None)?);
    extract_entries(
        &mut zip,
        &dest_root,
        limits,
        archive_compressed,
        pw,
        None,
        &source_guard,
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
    match resolve_split_segments(archive)? {
        None => {
            let source_guard = ArchiveSourceGuard::from_path(archive);
            let archive_compressed = std::fs::metadata(archive).map(|m| m.len()).unwrap_or(0);
            let mut zip = open_single(archive)?;
            progress_reset(zip_unpacked_total(&zip, filter)?);
            extract_entries(
                &mut zip,
                &dest_root,
                limits,
                archive_compressed,
                password,
                filter,
                &source_guard,
            )
        }
        Some(segments) => {
            let source_guard = ArchiveSourceGuard::from_paths(&segments);
            let archive_compressed = segments_total_len(&segments);
            let mut zip = open_split(&segments)?;
            progress_reset(zip_unpacked_total(&zip, filter)?);
            extract_entries(
                &mut zip,
                &dest_root,
                limits,
                archive_compressed,
                password,
                filter,
                &source_guard,
            )
        }
    }
}

fn extract_entries<R: Read + Seek>(
    zip: &mut ZipArchive<R>,
    dest_root: &Path,
    limits: &Limits,
    archive_compressed: u64,
    password: Option<&[u8]>,
    filter: Option<&[String]>,
    source_guard: &ArchiveSourceGuard,
) -> Result<()> {
    let mut state = LimitState::new(limits);
    let mut dir_mtimes: Vec<(PathBuf, u64)> = Vec::new();

    for i in 0..zip.len() {
        check_cancelled()?;
        if let Some(f) = filter {
            let metadata = zip.by_index_data(i).map_err(ArchiveError::backend)?;
            if !crate::backend::filter_matches(&catalog_name(&metadata), f) {
                continue;
            }
        }
        let (_meta_name, _meta_declared, _meta_compressed, _meta_is_dir, _meta_is_symlink, _, _) =
            check_zip_metadata_before_open(zip, i, &mut state, archive_compressed, password, true)?;
        let mut entry = open_entry(zip, i, password)?;
        let name = zip_entry_name(&entry);
        let declared = entry.size();
        let compressed = entry.compressed_size();
        let mtime_millis = entry
            .last_modified()
            .map(zip_datetime_to_millis)
            .unwrap_or(0);

        if entry.is_dir() {
            state.begin_entry(&name, Some(0))?;
            if crate::io_util::is_root_dir_entry(&name) {
                if mtime_millis > 0 {
                    dir_mtimes.push((dest_root.to_path_buf(), mtime_millis));
                }
                continue;
            }
            let out = safe_join(dest_root, &name)?;
            create_dir_all_checked(dest_root, &out)?;
            if mtime_millis > 0 {
                dir_mtimes.push((out, mtime_millis));
            }
            continue;
        }

        if entry.is_symlink() {
            state.begin_entry(&name, Some(0))?;
            extract_symlink(&mut entry, &name, dest_root, source_guard)?;
            continue;
        }

        let out = safe_join(dest_root, &name)?;
        source_guard.reject_overwrite(&out)?;
        {
            let parent = out
                .parent()
                .ok_or_else(|| ArchiveError::invalid("entry has no parent"))?;
            create_dir_all_checked(dest_root, parent)?;
            reject_symlink_ancestors(dest_root, &out)?;
            source_guard.reject_overwrite(&out)?;
            state.begin_entry(&name, Some(declared))?;
            state.check_ratio(&name, compressed, declared)?;
            if archive_compressed > 0 {
                state.check_ratio(
                    &name,
                    archive_compressed,
                    state.total_out().saturating_add(declared),
                )?;
            }

            let (pending, file) = PendingOutput::new(&out)?;
            let mut writer = BufWriter::with_capacity(IO_BUF_CAP, file);
            let archive_ratio_rem = if archive_compressed > 0 {
                state
                    .ratio_allowance(archive_compressed)
                    .saturating_sub(state.total_out())
            } else {
                u64::MAX
            };
            let entry_ratio_rem = state.ratio_allowance(compressed);
            let allowance = state
                .allowance(Some(declared))
                .min(archive_ratio_rem)
                .min(entry_ratio_rem);
            let mut limited = LimitedReader::new(&mut entry, allowance);
            let copy_res = fast_copy(&mut limited, &mut writer).map_err(classify_io);
            let written = limited.count();
            if let Err(err) = copy_res {
                drop(writer);
                state.account_bytes(written)?;
                if archive_compressed > 0 {
                    state.check_ratio(&name, archive_compressed, state.total_out())?;
                }
                return Err(err);
            }
            writer.flush()?;
            drop(writer);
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
            pending.commit()?;
        }
    }

    apply_dir_mtimes_bottom_up(dir_mtimes);
    Ok(())
}

fn open_entry<'a, R: Read + Seek>(
    zip: &'a mut ZipArchive<R>,
    index: usize,
    password: Option<&[u8]>,
) -> Result<ZipFile<'a, R>> {
    zip.by_index_with_options(index, ZipReadOptions::new().password(password))
        .map_err(map_open_err)
}

fn extract_symlink<R: Read>(
    entry: &mut R,
    name: &str,
    root: &Path,
    source_guard: &ArchiveSourceGuard,
) -> Result<()> {
    let out = safe_join(root, name)?;
    source_guard.reject_overwrite(&out)?;
    let parent = out
        .parent()
        .ok_or_else(|| ArchiveError::invalid("symlink has no parent"))?;
    create_dir_all_checked(root, parent)?;
    reject_symlink_ancestors(root, parent)?;
    source_guard.reject_overwrite(&out)?;

    let mut limited = LimitedReader::new(entry, 4096);
    let mut target = Vec::new();
    limited.read_to_end(&mut target).map_err(classify_io)?;
    let target =
        String::from_utf8(target).map_err(|_| ArchiveError::invalid("non-UTF-8 symlink target"))?;

    #[cfg(unix)]
    crate::io_util::create_or_replace_symlink(root, &out, &target)?;
    #[cfg(not(unix))]
    {
        crate::io_util::safe_link_target(root, &out, &target)?;
        log_warn(format!("skipping symlink {} -> {}", out.display(), target));
    }

    Ok(())
}

pub fn list_detailed(archive: &Path) -> Result<PreviewListing> {
    match resolve_split_segments(archive)? {
        None => {
            let zip = open_single(archive)?;
            detailed_entries(&zip)
        }
        Some(segments) => {
            let zip = open_split(&segments)?;
            detailed_entries(&zip)
        }
    }
}

fn detailed_entries<R: Read + Seek>(zip: &ZipArchive<R>) -> Result<PreviewListing> {
    detailed_entries_checked(zip, Limits::default().max_entries, |_| Ok(()))
}

fn detailed_entries_checked<R: Read + Seek>(
    zip: &ZipArchive<R>,
    max_entries: usize,
    mut check: impl FnMut(&PreviewEntry) -> Result<()>,
) -> Result<PreviewListing> {
    if zip.len() > max_entries {
        return Err(ArchiveError::limit(format!(
            "entry count {} exceeds limit {}",
            zip.len(),
            max_entries
        )));
    }
    let mut out = Vec::with_capacity(zip.len().min(4096));
    for i in 0..zip.len() {
        check_cancelled()?;
        let entry = zip.by_index_data(i).map_err(ArchiveError::backend)?;
        let is_dir = entry.is_dir();
        let modified = entry
            .last_modified()
            .map(zip_datetime_to_millis)
            .unwrap_or(0);
        let mode = entry.unix_mode().map(|m| m & 0o777).unwrap_or(0);
        let record = PreviewEntry {
            name: catalog_name(&entry).into_owned(),
            size: if is_dir { 0 } else { entry.size() },
            is_dir,
            encrypted: entry.encrypted(),
            modified,
            mode,
        };
        check(&record)?;
        out.push(record);
    }
    Ok(PreviewListing::new(out))
}

/// Maximum plaintext bytes streamed during `verify_zip_password`.
/// Entries `<= 32 MiB` are read to EOF so the full 10-byte AES-256 HMAC is
/// verified; larger legitimate entries still verify the header/PVV + first
/// 32 MiB of decrypted stream without freezing preview on multi-GiB files.
const MAX_VERIFY_BYTES: u64 = 32 * 1024 * 1024;

fn classify_verify_read_err(e: io::Error) -> ArchiveError {
    let mapped = classify_io(e);
    match mapped {
        ArchiveError::Cancelled | ArchiveError::LimitExceeded(_) => mapped,
        ArchiveError::Io(io_err) => {
            if io_err.raw_os_error().is_some() {
                return ArchiveError::Io(io_err);
            }
            match io_err.kind() {
                io::ErrorKind::InvalidData => {
                    let msg = io_err.to_string().to_ascii_lowercase();
                    if msg.contains("authentication code")
                        || msg.contains("invalid password")
                        || msg.contains("hmac")
                    {
                        ArchiveError::wrong_password("incorrect password")
                    } else {
                        ArchiveError::invalid(format!("corrupt encrypted entry: {io_err}"))
                    }
                }
                io::ErrorKind::UnexpectedEof => {
                    ArchiveError::invalid(format!("truncated encrypted entry: {io_err}"))
                }
                _ => ArchiveError::Io(io_err),
            }
        }
        other => other,
    }
}

fn verify_zip_password<R: Read + Seek>(
    zip: &mut ZipArchive<R>,
    password: Option<&[u8]>,
) -> Result<()> {
    verify_zip_password_checked(zip, password, false, 0)
}

fn verify_zip_password_checked<R: Read + Seek>(
    zip: &mut ZipArchive<R>,
    password: Option<&[u8]>,
    isolated: bool,
    archive_compressed: u64,
) -> Result<()> {
    let mut smallest_encrypted: Option<(usize, u64)> = None;
    let mut fallback_dir: Option<usize> = None;
    for i in 0..zip.len() {
        check_cancelled()?;
        let entry = zip.by_index_data(i).map_err(ArchiveError::backend)?;
        if entry.encrypted() {
            if !entry.is_dir() {
                let size = entry.size();
                if smallest_encrypted.is_none_or(|(_, best)| size < best) {
                    smallest_encrypted = Some((i, size));
                }
            } else if fallback_dir.is_none() {
                fallback_dir = Some(i);
            }
        }
    }
    let Some(idx) = smallest_encrypted.map(|(i, _)| i).or(fallback_dir) else {
        return Ok(());
    };
    let pw = password
        .filter(|p| !p.is_empty())
        .ok_or_else(|| ArchiveError::password_required("archive requires a password"))?;
    let limits = Limits::default();
    let state = LimitState::new(&limits);
    {
        let meta = zip.by_index_data(idx).map_err(ArchiveError::backend)?;
        let meta_name = catalog_name(&meta).into_owned();
        let meta_declared = meta.size();
        let meta_compressed = meta.compressed_size();
        if isolated {
            // Never instantiate an unbounded encrypted dictionary decoder in
            // the inspection worker. Authentication must reach member EOF.
            if !matches!(
                meta.compression(),
                CompressionMethod::Stored | CompressionMethod::Deflated | CompressionMethod::Bzip2
            ) {
                return Err(ArchiveError::Unsupported(
                    "isolated ZIP password verification codec".into(),
                ));
            }
        }
        if meta_declared > limits.max_entry_size {
            return Err(ArchiveError::limit(format!(
                "encrypted entry '{meta_name}' declares {meta_declared} bytes, over limit {}",
                limits.max_entry_size
            )));
        }
        if meta_compressed > 0 {
            state.check_ratio(&meta_name, meta_compressed, meta_declared)?;
        }
    }
    let mut entry = open_entry(zip, idx, Some(pw))?;
    let entry_name = zip_entry_name(&entry);
    let declared = entry.size();
    let compressed = entry.compressed_size();
    if declared > limits.max_entry_size {
        return Err(ArchiveError::limit(format!(
            "encrypted entry '{entry_name}' declares {declared} bytes, over limit {}",
            limits.max_entry_size
        )));
    }
    let effective_compressed = if compressed > 0 {
        compressed
    } else {
        archive_compressed
    };
    if effective_compressed > 0 {
        state.check_ratio(&entry_name, effective_compressed, declared)?;
    }
    let ratio_cap = if effective_compressed > 0 {
        state.ratio_allowance(effective_compressed)
    } else {
        u64::MAX
    };
    // The isolated path must observe EOF even at the exact entry limit.
    // Its positional reader and watchdog separately bound input and time.
    let read_cap = if isolated {
        declared.saturating_add(1)
    } else {
        declared
            .saturating_add(1)
            .min(MAX_VERIFY_BYTES)
            .min(limits.max_entry_size)
    };
    let mut buf = vec![0u8; 64 * 1024];
    let mut read_total = 0u64;
    loop {
        check_cancelled()?;
        let rem = read_cap.saturating_sub(read_total);
        if rem == 0 {
            if read_total > declared {
                return Err(ArchiveError::limit(format!(
                    "encrypted entry '{entry_name}' exceeds declared size {declared}"
                )));
            }
            break;
        }
        let to_read = buf.len().min(rem as usize);
        match entry.read(&mut buf[..to_read]) {
            Ok(0) => break,
            Ok(n) => {
                read_total = read_total.saturating_add(n as u64);
                if effective_compressed > 0 && read_total > ratio_cap {
                    state.check_ratio(&entry_name, effective_compressed, read_total)?;
                    return Err(ArchiveError::limit(format!(
                        "encrypted entry '{entry_name}' exceeds compression ratio allowance"
                    )));
                }
                if read_total > declared {
                    return Err(ArchiveError::limit(format!(
                        "encrypted entry '{entry_name}' exceeds declared size {declared}"
                    )));
                }
            }
            Err(e) => return Err(classify_verify_read_err(e)),
        }
    }
    if isolated && read_total != declared {
        return Err(ArchiveError::invalid("encrypted ZIP entry size mismatch"));
    }
    Ok(())
}

pub fn list_detailed_from_file(file: File, password: Option<&[u8]>) -> Result<PreviewListing> {
    let mut zip = open_from_file(file)?;
    if let Some(pw) = password.filter(|p| !p.is_empty()) {
        verify_zip_password(&mut zip, Some(pw))?;
    }
    detailed_entries(&zip)
}

#[cfg(feature = "isolated-zip-inspection")]
fn open_inspection_archive(
    file: super::inspection::InspectionReader,
) -> Result<ZipArchive<BufReader<super::inspection::InspectionReader>>> {
    let (file, count, directory) = crate::sift::admit_inspection(file)?;
    let cfg = ::zip::read::Config {
        archive_offset: ::zip::read::ArchiveOffset::Known(0),
    };
    let reader = BufReader::with_capacity(IO_BUF_CAP, file);
    let archive = ZipArchive::with_config(cfg, reader).map_err(|e| match e {
        ZipError::Io(e) => classify_io(e),
        other => map_open_err(other),
    })?;
    if archive.central_directory_start() != directory
        || archive.len() as u64 != count
        || archive.has_duplicate_names()
    {
        return Err(ArchiveError::invalid("ambiguous ZIP catalog"));
    }
    Ok(archive)
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn inspect_from_file(
    file: super::inspection::InspectionReader,
    password: Option<&[u8]>,
    budget: &mut super::inspection::CatalogBudget,
) -> Result<PreviewListing> {
    let archive_compressed = file.len();
    let mut archive = open_inspection_archive(file)?;
    if let Some(pw) = password.filter(|p| !p.is_empty()) {
        verify_zip_password_checked(&mut archive, Some(pw), true, archive_compressed)?;
    }
    detailed_entries_checked(&archive, super::inspection::MAX_ENTRIES, |entry| {
        budget.check(entry)
    })
}

#[cfg(feature = "isolated-zip-inspection")]
fn admit_inspection_member<R: Read + Seek>(
    archive: &mut ZipArchive<R>,
    index: usize,
) -> Result<()> {
    let entry = archive
        .by_index_data(index)
        .map_err(ArchiveError::backend)?;
    let method = entry.compression();
    let name = catalog_name(&entry).into_owned();
    let encrypted = entry.encrypted();
    match method {
        CompressionMethod::Stored | CompressionMethod::Deflated | CompressionMethod::Bzip2 => {
            Ok(())
        }
        CompressionMethod::Lzma if !encrypted => {
            check_zip_lzma_memory_capped(archive, index, &name, XZ_MAX_DECODER_KIB.min(64 * 1024))
        }
        _ => Err(ArchiveError::Unsupported(
            "isolated ZIP codec has no independent decoder bound".into(),
        )),
    }
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn extract_isolated(
    file: super::inspection::InspectionReader,
    password: Option<&[u8]>,
    limits: &Limits,
    spool: &mut super::inspection::transaction::Spool,
) -> Result<()> {
    let len = file.len();
    let mut archive = open_inspection_archive(file)?;
    if archive.has_overlapping_entries().map_err(map_open_err)? {
        return Err(ArchiveError::security("overlapping ZIP entries"));
    }
    let mut state = LimitState::new(limits);
    for index in 0..archive.len() {
        check_cancelled()?;
        let meta = archive.by_index_data(index).map_err(map_open_err)?;
        if !spool.selected(&catalog_name(&meta)) {
            continue;
        }
        admit_inspection_member(&mut archive, index)?;
        check_zip_metadata_before_open(&mut archive, index, &mut state, len, password, true)?;
        let mut entry = open_entry(&mut archive, index, password)?;
        let name = zip_entry_name(&entry);
        let modified = entry
            .last_modified()
            .map(zip_datetime_to_millis)
            .unwrap_or(0);
        if entry.is_dir() {
            spool.record(&name, 0, modified, true)?;
        } else if entry.is_symlink() {
            return Err(ArchiveError::Unsupported("isolated link extraction".into()));
        } else {
            spool.copy(
                &name,
                modified,
                Some(entry.size()),
                entry.compressed_size(),
                &mut entry,
                None,
            )?;
        }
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
    let mut archive = open_inspection_archive(file)?;
    let target = trim_name(&sanitize_entry_name(entry_name)?);
    let mut found = None;
    for i in 0..archive.len() {
        check_cancelled()?;
        let entry = archive.by_index_data(i).map_err(ArchiveError::backend)?;
        if trim_name(&catalog_name(&entry)) == target {
            if found.is_some() {
                return Err(ArchiveError::invalid("ambiguous ZIP entry"));
            }
            if entry.is_dir() || entry.is_symlink() {
                return Err(ArchiveError::invalid("entry is not a regular file"));
            }
            let declared = entry.size();
            if declared > max_bytes || declared > limits.max_entry_size {
                return Err(ArchiveError::limit("isolated ZIP member output"));
            }
            found = Some((i, declared));
        }
    }
    let (index, declared) = found.ok_or_else(|| ArchiveError::invalid("entry not found"))?;
    admit_inspection_member(&mut archive, index)?;
    let data = read_entry_bytes_inner(&mut archive, compressed, entry_name, password, max_bytes)?;
    if data.len() as u64 != declared {
        return Err(ArchiveError::invalid("isolated ZIP member size mismatch"));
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
    let mut archive = open_inspection_archive(file)?;
    for index in 0..archive.len() {
        check_cancelled()?;
        admit_inspection_member(&mut archive, index)?;
    }
    test_entries(&mut archive, limits, compressed, password)
}

pub fn list_detailed_with_password(archive: &Path, password: &[u8]) -> Result<PreviewListing> {
    if password.is_empty() {
        return list_detailed(archive);
    }
    match resolve_split_segments(archive)? {
        None => {
            let mut zip = open_single(archive)?;
            verify_zip_password(&mut zip, Some(password))?;
            detailed_entries(&zip)
        }
        Some(segments) => {
            let mut zip = open_split(&segments)?;
            verify_zip_password(&mut zip, Some(password))?;
            detailed_entries(&zip)
        }
    }
}

pub fn list(archive: &Path) -> Result<Vec<String>> {
    match resolve_split_segments(archive)? {
        None => {
            let zip = open_single(archive)?;
            list_entries(&zip)
        }
        Some(segments) => {
            let zip = open_split(&segments)?;
            list_entries(&zip)
        }
    }
}

fn list_entries<R: Read + Seek>(zip: &ZipArchive<R>) -> Result<Vec<String>> {
    let limits = Limits::default();
    if zip.len() > limits.max_entries {
        return Err(ArchiveError::limit(format!(
            "entry count {} exceeds limit {}",
            zip.len(),
            limits.max_entries
        )));
    }
    let mut out = Vec::with_capacity(zip.len().min(4096));
    for i in 0..zip.len() {
        check_cancelled()?;
        let entry = zip.by_index_data(i).map_err(ArchiveError::backend)?;
        out.push(catalog_name(&entry).into_owned());
    }
    Ok(out)
}

pub fn search_content_from_file(
    file: File,
    needle: &str,
    case_sensitive: bool,
    password: Option<&[u8]>,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let mut zip = open_from_file(file)?;
    search_entries(
        &mut zip,
        archive_compressed,
        needle,
        case_sensitive,
        password,
        max_bytes,
    )
}

pub fn search_content(
    archive: &Path,
    needle: &str,
    case_sensitive: bool,
    password: Option<&[u8]>,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    match resolve_split_segments(archive)? {
        None => {
            let archive_compressed = std::fs::metadata(archive).map(|m| m.len()).unwrap_or(0);
            let mut zip = open_single(archive)?;
            search_entries(
                &mut zip,
                archive_compressed,
                needle,
                case_sensitive,
                password,
                max_bytes,
            )
        }
        Some(segments) => {
            let archive_compressed = segments_total_len(&segments);
            let mut zip = open_split(&segments)?;
            search_entries(
                &mut zip,
                archive_compressed,
                needle,
                case_sensitive,
                password,
                max_bytes,
            )
        }
    }
}

fn search_entries<R: Read + Seek>(
    zip: &mut ZipArchive<R>,
    archive_compressed: u64,
    needle: &str,
    case_sensitive: bool,
    password: Option<&[u8]>,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    let limits = Limits::default();
    if zip.len() > limits.max_entries {
        return Err(ArchiveError::limit(format!(
            "entry count {} exceeds limit {}",
            zip.len(),
            limits.max_entries
        )));
    }
    let mut state = LimitState::new(&limits);
    let mut out = Vec::new();
    for i in 0..zip.len() {
        check_cancelled()?;
        if out.len() >= MAX_SEARCH_MATCHES {
            break;
        }
        let pre = match check_zip_metadata_before_open(
            zip,
            i,
            &mut state,
            archive_compressed,
            password,
            false,
        ) {
            Ok(v) => v,
            Err(e) if e.is_fatal() => return Err(e),
            Err(_) => continue,
        };
        if pre.3 || pre.4 {
            continue;
        }
        let mut entry = match open_entry(zip, i, password) {
            Ok(e) => e,
            Err(e) if e.is_fatal() => return Err(e),
            Err(_) => continue,
        };
        let name = zip_entry_name(&entry);
        state.begin_entry(&name, Some(0))?;
        if entry.is_dir() {
            continue;
        }
        let compressed = entry.compressed_size();
        let Some(mut scanner) = Scanner::new(needle, case_sensitive, max_bytes) else {
            return Ok(out);
        };
        let archive_ratio_rem = if archive_compressed > 0 {
            state
                .ratio_allowance(archive_compressed)
                .saturating_sub(state.total_out())
        } else {
            u64::MAX
        };
        let entry_ratio_rem = state.ratio_allowance(compressed);
        let allowance = state
            .allowance(None)
            .min(archive_ratio_rem)
            .min(entry_ratio_rem);
        let mut limited = LimitedReader::without_progress(&mut entry, allowance);
        let scan_res = crate::content_search::with_scan_buf(|buf| -> Result<()> {
            while !scanner.is_done() {
                check_cancelled()?;
                let n = scanner.read_chunk(&mut limited, buf).map_err(classify_io)?;
                if n == 0 {
                    break;
                }
                scanner.feed(&buf[..n]);
            }
            Ok(())
        });
        let read_bytes = limited.count();
        state.account_bytes(read_bytes)?;
        if archive_compressed > 0 {
            state.check_ratio(&name, archive_compressed, state.total_out())?;
        }
        if let Err(e) = scan_res {
            if e.is_fatal() {
                return Err(e);
            }
            continue;
        }
        if let Some(m) = scanner.finish() {
            out.push(ContentMatch {
                name,
                line: m.line,
                snippet: m.snippet,
            });
        }
    }
    Ok(out)
}

pub fn read_entry_bytes_from_file(
    file: File,
    entry_name: &str,
    password: Option<&[u8]>,
    max_bytes: u64,
) -> Result<Vec<u8>> {
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let mut zip = open_from_file(file)?;
    read_entry_bytes_inner(
        &mut zip,
        archive_compressed,
        entry_name,
        password,
        max_bytes,
    )
}

pub fn read_entry_bytes(
    archive: &Path,
    entry_name: &str,
    password: Option<&[u8]>,
    max_bytes: u64,
) -> Result<Vec<u8>> {
    match resolve_split_segments(archive)? {
        None => {
            let archive_compressed = std::fs::metadata(archive).map(|m| m.len()).unwrap_or(0);
            let mut zip = open_single(archive)?;
            read_entry_bytes_inner(
                &mut zip,
                archive_compressed,
                entry_name,
                password,
                max_bytes,
            )
        }
        Some(segments) => {
            let archive_compressed = segments_total_len(&segments);
            let mut zip = open_split(&segments)?;
            read_entry_bytes_inner(
                &mut zip,
                archive_compressed,
                entry_name,
                password,
                max_bytes,
            )
        }
    }
}

fn read_entry_bytes_inner<R: Read + Seek>(
    zip: &mut ZipArchive<R>,
    archive_compressed: u64,
    entry_name: &str,
    password: Option<&[u8]>,
    max_bytes: u64,
) -> Result<Vec<u8>> {
    let target = trim_name(&sanitize_entry_name(entry_name)?);
    if target.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    let limits = Limits::default();
    if zip.len() > limits.max_entries {
        return Err(ArchiveError::limit(format!(
            "entry count {} exceeds limit {}",
            zip.len(),
            limits.max_entries
        )));
    }
    let pw = password.filter(|p| !p.is_empty());
    let mut state = LimitState::new(&limits);
    for i in 0..zip.len() {
        check_cancelled()?;
        let (name, is_dir, declared, method, encrypted) = {
            let metadata = zip.by_index_data(i).map_err(ArchiveError::backend)?;
            let name = catalog_name(&metadata);
            if trim_name(&name) != target {
                continue;
            }
            (
                name.into_owned(),
                metadata.is_dir(),
                metadata.size(),
                metadata.compression(),
                metadata.encrypted(),
            )
        };
        if is_dir {
            return Err(ArchiveError::invalid("entry is a directory"));
        }
        if declared > max_bytes {
            return Err(ArchiveError::limit(format!(
                "entry '{target}' size {declared} exceeds max {max_bytes} bytes"
            )));
        }
        if method == CompressionMethod::Lzma && !encrypted {
            check_zip_lzma_memory(zip, i, &name)?;
        }
        let mut entry = open_entry(zip, i, pw)?;
        state.begin_entry(&name, Some(declared))?;
        let compressed = entry.compressed_size();
        let archive_ratio_rem = if archive_compressed > 0 {
            state
                .ratio_allowance(archive_compressed)
                .saturating_sub(state.total_out())
        } else {
            u64::MAX
        };
        let entry_ratio_rem = state.ratio_allowance(compressed);
        let allowance = max_bytes
            .min(state.allowance(Some(declared)))
            .min(archive_ratio_rem)
            .min(entry_ratio_rem)
            .saturating_add(1);
        let mut limited = LimitedReader::without_progress(&mut entry, allowance);
        let mut buf = Vec::with_capacity((declared.min(max_bytes).min(1024 * 1024)) as usize);
        let copy_res = fast_copy(&mut limited, &mut buf).map_err(classify_io);
        let read_bytes = limited.count();
        state.account_bytes(read_bytes)?;
        if compressed > 0 {
            state.check_ratio(&name, compressed, read_bytes)?;
        }
        if archive_compressed > 0 {
            state.check_ratio(&name, archive_compressed, state.total_out())?;
        }
        copy_res?;
        if (buf.len() as u64) > max_bytes {
            return Err(ArchiveError::limit(format!(
                "entry '{target}' exceeds max {max_bytes} bytes"
            )));
        }
        return Ok(buf);
    }
    Err(ArchiveError::invalid(format!("entry '{target}' not found")))
}

pub fn test(archive: &Path, limits: &Limits) -> Result<TestReport> {
    test_impl(archive, limits, None)
}

pub fn test_with_password(archive: &Path, limits: &Limits, password: &[u8]) -> Result<TestReport> {
    if password.is_empty() {
        return test_impl(archive, limits, None);
    }
    test_impl(archive, limits, Some(password))
}

pub fn test_from_file(file: File, limits: &Limits, password: Option<&[u8]>) -> Result<TestReport> {
    progress_reset(0);
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let pw = password.filter(|p| !p.is_empty());
    let mut zip = open_from_file(file)?;
    test_entries(&mut zip, limits, archive_compressed, pw)
}

fn test_impl(archive: &Path, limits: &Limits, password: Option<&[u8]>) -> Result<TestReport> {
    progress_reset(0);
    match resolve_split_segments(archive)? {
        None => {
            let archive_compressed = std::fs::metadata(archive).map(|m| m.len()).unwrap_or(0);
            let mut zip = open_single(archive)?;
            test_entries(&mut zip, limits, archive_compressed, password)
        }
        Some(segments) => {
            let archive_compressed = segments_total_len(&segments);
            let mut zip = open_split(&segments)?;
            test_entries(&mut zip, limits, archive_compressed, password)
        }
    }
}

fn test_entries<R: Read + Seek>(
    zip: &mut ZipArchive<R>,
    limits: &Limits,
    archive_compressed: u64,
    password: Option<&[u8]>,
) -> Result<TestReport> {
    let total = zip.len();
    let mut state = LimitState::new(limits);
    let mut failures: Vec<TestFailure> = Vec::new();
    let mut total_size: u64 = 0;

    for i in 0..total {
        check_cancelled()?;
        let placeholder_name = format!("entry #{i}");
        match state.begin_entry(&placeholder_name, Some(0)) {
            Ok(()) => {}
            Err(e) if e.is_fatal() => return Err(e),
            Err(e) => {
                push_test_failure(&mut failures, placeholder_name, e.to_string());
                continue;
            }
        }
        match check_zip_metadata_before_open(zip, i, &mut state, archive_compressed, password, true)
        {
            Ok(_) => {}
            Err(e) if e.is_fatal() => return Err(e),
            Err(e) => {
                push_test_failure(&mut failures, placeholder_name, e.to_string());
                continue;
            }
        }
        let mut entry = match open_entry(zip, i, password) {
            Ok(e) => e,
            Err(e) if e.is_fatal() => return Err(e),
            Err(e) => {
                push_test_failure(&mut failures, placeholder_name, e.to_string());
                continue;
            }
        };
        let name = zip_entry_name(&entry);
        let declared = entry.size();
        let compressed = entry.compressed_size();
        if entry.encrypted() && password.is_none() {
            return Err(ArchiveError::password_required(format!(
                "entry '{name}' is encrypted"
            )));
        }
        if entry.is_dir() {
            continue;
        }
        if crate::io_util::sanitize_entry_name(&name).is_err() {
            push_test_failure(&mut failures, name, "unsafe entry name".to_string());
            continue;
        }
        if entry.is_symlink() {
            // Read links as metadata, never follow them. Their actual bytes
            // also consume the bounded verification budget.
            state.check_entry_size(&name, declared)?;
            state.check_ratio(&name, compressed, declared)?;
            let mut limited =
                LimitedReader::without_progress(&mut entry, state.allowance(None).min(4096));
            let mut target_bytes = Vec::new();
            let read = limited.read_to_end(&mut target_bytes).map_err(classify_io);
            state.account_bytes(limited.count())?;
            match read {
                Ok(_) if limited.count() != declared => {
                    push_test_failure(&mut failures, name, "symlink size mismatch".into())
                }
                Ok(_) => match String::from_utf8(target_bytes) {
                    Ok(target) => {
                        if let Err(e) = validate_zip_symlink_target(&name, &target) {
                            push_test_failure(&mut failures, name, e.to_string());
                        }
                    }
                    Err(_) => {
                        push_test_failure(
                            &mut failures,
                            name,
                            "non-UTF-8 symlink target".to_string(),
                        );
                    }
                },
                Err(e) if e.is_fatal() => return Err(e),
                Err(e) => push_test_failure(&mut failures, name, e.to_string()),
            }
            continue;
        }
        match state.check_entry_size(&name, declared) {
            Ok(()) => {}
            Err(e) if e.is_fatal() => return Err(e),
            Err(e) => {
                push_test_failure(&mut failures, name, e.to_string());
                continue;
            }
        }
        state.check_ratio(&name, compressed, declared)?;
        if archive_compressed > 0 {
            state.check_ratio(
                &name,
                archive_compressed,
                state.total_out().saturating_add(declared),
            )?;
        }
        let archive_ratio_rem = if archive_compressed > 0 {
            state
                .ratio_allowance(archive_compressed)
                .saturating_sub(state.total_out())
        } else {
            u64::MAX
        };
        let entry_ratio_rem = state.ratio_allowance(compressed);
        let allowance = state
            .allowance(Some(declared))
            .min(archive_ratio_rem)
            .min(entry_ratio_rem);
        let mut limited = LimitedReader::new(&mut entry, allowance);
        let mut sink = io::sink();
        match fast_copy(&mut limited, &mut sink).map_err(classify_io) {
            Ok(_) => {
                let written = limited.count();
                if archive_compressed > 0 {
                    state.check_ratio(
                        &name,
                        archive_compressed,
                        state.total_out().saturating_add(written),
                    )?;
                }
                match state.finish_entry(&name, Some(declared), written) {
                    Ok(()) => {
                        total_size = total_size.saturating_add(written);
                    }
                    Err(e) if e.is_fatal() => return Err(e),
                    Err(e) => {
                        push_test_failure(&mut failures, name, e.to_string());
                    }
                }
            }
            Err(e) if e.is_fatal() => return Err(e),
            Err(e) => {
                state.account_bytes(limited.count())?;
                if archive_compressed > 0 {
                    state.check_ratio(&name, archive_compressed, state.total_out())?;
                }
                push_test_failure(&mut failures, name, e.to_string());
            }
        }
    }

    Ok(TestReport {
        entries: total,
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
    let s = sanitize_entry_name(&t)?;
    Ok(trim_name(&s))
}

struct AddSource {
    name: String,
    path: PathBuf,
    is_dir: bool,
}

fn is_excluded_path(path: &Path, exclude: &Path, exclude_canon: Option<&Path>) -> bool {
    if path == exclude {
        return true;
    }
    if let Some(canon) = exclude_canon
        && std::fs::canonicalize(path).ok().as_deref() == Some(canon)
    {
        return true;
    }
    false
}

fn collect_add_sources(
    sources: &[PathBuf],
    dest_dir: &str,
    archive: &Path,
    limits: &Limits,
) -> Result<Vec<AddSource>> {
    let prefix = normalize_dest_dir(dest_dir)?;
    let archive_canon = std::fs::canonicalize(archive).ok();
    let mut out: Vec<AddSource> = Vec::new();
    let mut total: u64 = 0;
    for src in sources {
        check_cancelled()?;
        let md = std::fs::symlink_metadata(src)?;
        if md.file_type().is_symlink() {
            log_warn(format!("skipping symlink source: {}", src.display()));
            continue;
        }
        if md.is_dir() {
            let base = src.parent().unwrap_or_else(|| Path::new(""));
            for entry in walkdir::WalkDir::new(src)
                .follow_links(false)
                .sort_by_file_name()
            {
                check_cancelled()?;
                let entry = entry.map_err(|e| {
                    let io_err = e
                        .into_io_error()
                        .unwrap_or_else(|| io::Error::other("walk error"));
                    ArchiveError::Io(io_err)
                })?;
                let path = entry.path();
                if is_excluded_path(path, archive, archive_canon.as_deref()) {
                    continue;
                }
                let ft = entry.file_type();
                if ft.is_symlink() {
                    log_warn(format!("skipping symlink: {}", path.display()));
                    continue;
                }
                let rel = path.strip_prefix(base).map_err(|e| {
                    ArchiveError::invalid(format!("cannot relativise {}: {e}", path.display()))
                })?;
                let rel_name = sanitize_entry_name(&rel.to_string_lossy())?;
                let rel_name = trim_name(&rel_name);
                let full = if prefix.is_empty() {
                    rel_name
                } else {
                    format!("{prefix}/{rel_name}")
                };
                if ft.is_file() {
                    let size = entry
                        .metadata()
                        .map_err(|e| {
                            ArchiveError::Io(
                                e.into_io_error()
                                    .unwrap_or_else(|| io::Error::other("metadata error")),
                            )
                        })?
                        .len();
                    total = total.saturating_add(size);
                }
                out.push(AddSource {
                    name: full,
                    path: path.to_path_buf(),
                    is_dir: ft.is_dir(),
                });
                if out.len() > limits.max_entries {
                    return Err(ArchiveError::limit(format!(
                        "source tree has more than {} entries",
                        limits.max_entries
                    )));
                }
                if total > limits.max_total_size {
                    return Err(ArchiveError::limit(
                        "source tree exceeds total size limit".to_string(),
                    ));
                }
            }
        } else if md.is_file() {
            if is_excluded_path(src, archive, archive_canon.as_deref()) {
                continue;
            }
            let file_name = src
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .ok_or_else(|| ArchiveError::invalid("source has no file name"))?;
            let file_name = sanitize_entry_name(&file_name)?;
            let file_name = trim_name(&file_name);
            let full = if prefix.is_empty() {
                file_name
            } else {
                format!("{prefix}/{file_name}")
            };
            total = total.saturating_add(md.len());
            out.push(AddSource {
                name: full,
                path: src.clone(),
                is_dir: false,
            });
            if out.len() > limits.max_entries {
                return Err(ArchiveError::limit(format!(
                    "source tree has more than {} entries",
                    limits.max_entries
                )));
            }
            if total > limits.max_total_size {
                return Err(ArchiveError::limit(
                    "source tree exceeds total size limit".to_string(),
                ));
            }
        } else {
            log_warn(format!("skipping non-file source: {}", src.display()));
        }
    }
    if out.is_empty() {
        return Err(ArchiveError::invalid("no files to add"));
    }
    Ok(out)
}

fn ensure_plain_no_split(archive: &Path) -> Result<()> {
    if resolve_split_segments(archive)?.is_some() {
        return Err(ArchiveError::Unsupported(
            "Editing split archives is not supported".to_string(),
        ));
    }
    Ok(())
}

trait EditReader: Read + Seek {}
impl<T: Read + Seek> EditReader for T {}

fn open_for_edit(
    archive: EditTarget<'_>,
    password: Option<&[u8]>,
) -> Result<ZipArchive<BufReader<Box<dyn EditReader>>>> {
    let file: Box<dyn EditReader> = match archive {
        EditTarget::Path(path) => {
            ensure_plain_no_split(path)?;
            Box::new(File::open(path)?)
        }
        #[cfg(feature = "isolated-zip-inspection")]
        EditTarget::Worker(files) => {
            let (file, _, _) = crate::sift::admit_inspection(files.input.clone())?;
            Box::new(file)
        }
    };
    let mut zip =
        ZipArchive::new(BufReader::with_capacity(IO_BUF_CAP, file)).map_err(map_open_err)?;
    if zip.has_overlapping_entries().map_err(map_open_err)? {
        return Err(ArchiveError::security(
            "ZIP archive has overlapping entries",
        ));
    }
    match archive {
        EditTarget::Path(_) => verify_zip_password(&mut zip, password)?,
        #[cfg(feature = "isolated-zip-inspection")]
        EditTarget::Worker(files) => {
            if zip.has_duplicate_names() || zip.len() > super::inspection::MAX_ENTRIES {
                return Err(ArchiveError::invalid("ambiguous ZIP edit"));
            }
            for index in 0..zip.len() {
                check_cancelled()?;
                admit_inspection_member(&mut zip, index)?;
            }
            verify_zip_password_checked(&mut zip, password, true, files.input.len())?;
        }
    }
    Ok(zip)
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn edit_isolated(
    target: EditTarget<'_>,
    change: Change<'_>,
    pw: Option<&[u8]>,
) -> Result<()> {
    match change {
        Change::Delete(names) => delete_entries_to(target, &names, pw),
        Change::Rename(from, to) => rename_entry_to(target, &from, &to, pw),
        Change::Meta(name, time, mode) => set_entry_meta_to(target, &name, time, mode, pw),
        Change::Update(name, content) => update_entry_bytes_to(target, &name, content, pw),
        Change::Add => add_files_with_limits_to(target, &[], "", pw, &Limits::default()),
    }
}

fn needs_recompress<R: Read>(entry: &ZipFile<'_, R>) -> bool {
    entry.encrypted() && entry.get_metadata().aes_settings().is_none()
}

#[allow(clippy::too_many_arguments)]
fn write_file_entry<R: Read + Seek>(
    writer: &mut ZipWriter<BufWriter<File>>,
    name: &str,
    src: &mut ZipFile<'_, R>,
    mode: Option<u32>,
    modified: Option<DateTime>,
    compression: CompressionMethod,
    password: Option<&[u8]>,
    state: &mut LimitState,
) -> Result<()> {
    check_cancelled()?;
    let declared = src.size();
    let compressed = src.compressed_size();
    state.begin_entry(name, Some(declared))?;
    state.check_ratio(name, compressed, declared)?;
    let entry_ratio_rem = state.ratio_allowance(compressed);
    let allowance = state.allowance(Some(declared)).min(entry_ratio_rem);
    match password {
        Some(pw) if !pw.is_empty() => {
            let mut opts = SimpleFileOptions::default()
                .compression_method(CompressionMethod::Deflated)
                .large_file(true)
                .with_aes_encryption_bytes(AesMode::Aes256, pw);
            if let Some(m) = mode {
                opts = opts.unix_permissions(m);
            } else {
                opts = opts.unix_permissions(0o644);
            }
            if let Some(dt) = modified {
                opts = opts.last_modified_time(dt);
            }
            writer
                .start_file(name.to_string(), opts)
                .map_err(ArchiveError::backend)?;
        }
        _ => {
            let mut opts = SimpleFileOptions::default()
                .compression_method(compression)
                .large_file(true);
            if let Some(m) = mode {
                opts = opts.unix_permissions(m);
            } else {
                opts = opts.unix_permissions(0o644);
            }
            if let Some(dt) = modified {
                opts = opts.last_modified_time(dt);
            }
            writer
                .start_file(name.to_string(), opts)
                .map_err(ArchiveError::backend)?;
        }
    }
    let mut limited = LimitedReader::without_progress(CancelReader::new(src), allowance);
    let copy_res = fast_copy(&mut limited, writer).map_err(classify_io);
    let written = limited.count();
    if let Err(err) = copy_res {
        state.account_bytes(written)?;
        return Err(err);
    }
    state.finish_entry(name, Some(declared), written)
}

pub fn delete_entries(archive: &Path, names: &[String], password: Option<&[u8]>) -> Result<()> {
    delete_entries_to(EditTarget::Path(archive), names, password)
}

fn delete_entries_to(
    archive: EditTarget<'_>,
    names: &[String],
    password: Option<&[u8]>,
) -> Result<()> {
    let targets = normalize_targets(names)?;
    if targets.is_empty() {
        return Ok(());
    }
    let pw = password.filter(|p| !p.is_empty());
    let mut zip = open_for_edit(archive, pw)?;
    let total = zip.len();
    let limits = Limits::default();
    if total > limits.max_entries {
        return Err(ArchiveError::limit(format!(
            "archive has more than {} entries",
            limits.max_entries
        )));
    }
    progress_reset(total as u64);
    let (af, out_file) = archive.output()?;
    let mut state = LimitState::new(&limits);
    let mut writer = ZipWriter::new(BufWriter::with_capacity(IO_BUF_CAP, out_file));
    for i in 0..total {
        check_cancelled()?;
        let entry = zip.by_index_raw(i).map_err(ArchiveError::backend)?;
        let name = zip_entry_name(&entry);
        progress_add(1);
        if targets.iter().any(|t| entry_matches(&name, t)) {
            continue;
        }
        if entry.is_dir() {
            let trimmed = trim_name(&name);
            if trimmed.is_empty() {
                continue;
            }
            let opts = dir_options_from(entry.unix_mode(), entry.last_modified());
            writer
                .add_directory(trimmed, opts)
                .map_err(ArchiveError::backend)?;
            continue;
        }
        if needs_recompress(&entry) {
            let mode = entry.unix_mode();
            let modified = entry.last_modified();
            let compression = entry.compression();
            drop(entry);
            let mut src = open_entry(&mut zip, i, pw)?;
            write_file_entry(
                &mut writer,
                &name,
                &mut src,
                mode,
                modified,
                compression,
                pw,
                &mut state,
            )?;
        } else {
            let entry_bytes = entry.compressed_size().max(entry.size());
            state.begin_entry(&name, Some(entry_bytes))?;
            writer.raw_copy_file(entry).map_err(ArchiveError::backend)?;
            state.finish_entry(&name, Some(entry_bytes), entry_bytes)?;
        }
    }
    let buffered = writer.finish().map_err(ArchiveError::backend)?;
    buffered
        .into_inner()
        .map_err(|e| ArchiveError::Io(e.into_error()))?;
    af.commit()
}

pub fn update_entry_bytes(
    archive: &Path,
    entry_name: &str,
    content: &[u8],
    password: Option<&[u8]>,
) -> Result<()> {
    update_entry_bytes_to(EditTarget::Path(archive), entry_name, content, password)
}

fn update_entry_bytes_to(
    archive: EditTarget<'_>,
    entry_name: &str,
    content: &[u8],
    password: Option<&[u8]>,
) -> Result<()> {
    check_cancelled()?;
    let target = trim_name(&sanitize_entry_name(entry_name)?);
    if target.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    let pw = password.filter(|p| !p.is_empty());
    let mut zip = open_for_edit(archive, pw)?;
    let total = zip.len();
    let limits = Limits::default();
    if total > limits.max_entries {
        return Err(ArchiveError::limit(format!(
            "archive has {} entries, exceeding limit {}",
            total, limits.max_entries
        )));
    }
    let mut found = false;
    let mut orig_mode: Option<u32> = None;
    let mut orig_compression: Option<CompressionMethod> = None;
    for i in 0..total {
        check_cancelled()?;
        let e = zip.by_index_raw(i).map_err(ArchiveError::backend)?;
        let trimmed = trim_name(&zip_entry_name(&e));
        if trimmed == target {
            if e.is_dir() {
                return Err(ArchiveError::invalid(format!(
                    "entry '{target}' is a directory"
                )));
            }
            found = true;
            orig_mode = e.unix_mode();
            orig_compression = Some(e.compression());
        }
    }
    if !found {
        return Err(ArchiveError::invalid(format!("entry '{target}' not found")));
    }
    progress_reset((total + 1) as u64);
    let (af, out_file) = archive.output()?;
    let mut state = LimitState::new(&limits);
    let mut writer = ZipWriter::new(BufWriter::with_capacity(IO_BUF_CAP, out_file));
    for i in 0..total {
        check_cancelled()?;
        let entry = zip.by_index_raw(i).map_err(ArchiveError::backend)?;
        let name = zip_entry_name(&entry);
        progress_add(1);
        if trim_name(&name) == target {
            continue;
        }
        if entry.is_dir() {
            let trimmed = trim_name(&name);
            if trimmed.is_empty() {
                continue;
            }
            let opts = dir_options_from(entry.unix_mode(), entry.last_modified());
            writer
                .add_directory(trimmed, opts)
                .map_err(ArchiveError::backend)?;
            continue;
        }
        if needs_recompress(&entry) {
            let mode = entry.unix_mode();
            let modified = entry.last_modified();
            let compression = entry.compression();
            drop(entry);
            let mut src = open_entry(&mut zip, i, pw)?;
            write_file_entry(
                &mut writer,
                &name,
                &mut src,
                mode,
                modified,
                compression,
                pw,
                &mut state,
            )?;
        } else {
            let entry_bytes = entry.compressed_size().max(entry.size());
            state.begin_entry(&name, Some(entry_bytes))?;
            writer.raw_copy_file(entry).map_err(ArchiveError::backend)?;
            state.finish_entry(&name, Some(entry_bytes), entry_bytes)?;
        }
    }
    let file_size = content.len() as u64;
    state.begin_entry(&target, Some(file_size))?;
    let allowance = state.allowance(Some(file_size));
    let mut opts = match pw {
        Some(p) => file_options_encrypted(p, None),
        None => file_options(None),
    };
    let now_millis = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    if now_millis > 0 {
        opts = opts.last_modified_time(millis_to_zip_datetime(now_millis));
    }
    if let Some(m) = orig_mode {
        opts = opts.unix_permissions(m);
    }
    if let Some(comp) = orig_compression {
        let writable_comp = match comp {
            CompressionMethod::Stored
            | CompressionMethod::Deflated
            | CompressionMethod::Bzip2
            | CompressionMethod::Zstd => comp,
            _ => CompressionMethod::Deflated,
        };
        opts = opts.compression_method(writable_comp);
    }
    writer
        .start_file(target.clone(), opts)
        .map_err(ArchiveError::backend)?;
    let mut limited =
        LimitedReader::without_progress(CancelReader::new(io::Cursor::new(content)), allowance);
    let copy_res = fast_copy(&mut limited, &mut writer).map_err(classify_io);
    let written = limited.count();
    if let Err(err) = copy_res {
        state.account_bytes(written)?;
        return Err(err);
    }
    state.finish_entry(&target, Some(file_size), written)?;
    progress_add(1);
    let buffered = writer.finish().map_err(ArchiveError::backend)?;
    buffered
        .into_inner()
        .map_err(|e| ArchiveError::Io(e.into_error()))?;
    af.commit()
}

pub fn rename_entry(archive: &Path, from: &str, to: &str, password: Option<&[u8]>) -> Result<()> {
    rename_entry_to(EditTarget::Path(archive), from, to, password)
}

fn rename_entry_to(
    archive: EditTarget<'_>,
    from: &str,
    to: &str,
    password: Option<&[u8]>,
) -> Result<()> {
    let from_s = trim_name(&sanitize_entry_name(from)?);
    let to_s = trim_name(&sanitize_entry_name(to)?);
    if from_s.is_empty() || to_s.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    if from_s == to_s {
        return Ok(());
    }
    if to_s == from_s || to_s.starts_with(&format!("{from_s}/")) {
        return Err(ArchiveError::invalid(format!(
            "cannot rename '{from_s}' onto '{to_s}'"
        )));
    }
    let pw = password.filter(|p| !p.is_empty());
    let mut zip = open_for_edit(archive, pw)?;
    let total = zip.len();
    let limits = Limits::default();
    if total > limits.max_entries {
        return Err(ArchiveError::limit(format!(
            "archive has more than {} entries",
            limits.max_entries
        )));
    }
    let mut existing: std::collections::HashSet<String> = std::collections::HashSet::new();
    let mut from_found = false;
    for i in 0..total {
        let e = zip.by_index_raw(i).map_err(ArchiveError::backend)?;
        let n = trim_name(&zip_entry_name(&e));
        existing.insert(n.clone());
        if entry_matches(&zip_entry_name(&e), &from_s) {
            from_found = true;
        }
    }
    if !from_found {
        return Err(ArchiveError::invalid(format!("entry '{from_s}' not found")));
    }
    let outside: std::collections::HashSet<String> = existing
        .iter()
        .filter(|n| !entry_matches(n, &from_s))
        .cloned()
        .collect();
    for i in 0..total {
        let e = zip.by_index_raw(i).map_err(ArchiveError::backend)?;
        let n = trim_name(&zip_entry_name(&e));
        if entry_matches(&zip_entry_name(&e), &from_s) {
            let rest = n[from_s.len()..].to_string();
            let candidate = format!("{to_s}{rest}");
            if outside.contains(&candidate) {
                return Err(ArchiveError::invalid(format!(
                    "entry '{candidate}' already exists"
                )));
            }
        }
    }
    if outside.contains(&to_s) {
        return Err(ArchiveError::invalid(format!(
            "entry '{to_s}' already exists"
        )));
    }
    progress_reset(total as u64);
    let (af, out_file) = archive.output()?;
    let limits = Limits::default();
    let mut state = LimitState::new(&limits);
    let mut writer = ZipWriter::new(BufWriter::with_capacity(IO_BUF_CAP, out_file));
    for i in 0..total {
        check_cancelled()?;
        let entry = zip.by_index_raw(i).map_err(ArchiveError::backend)?;
        let name = zip_entry_name(&entry);
        progress_add(1);
        let new_name = if entry_matches(&name, &from_s) {
            let trimmed = trim_name(&name);
            let rest = trimmed[from_s.len()..].to_string();
            format!("{to_s}{rest}")
        } else {
            name.clone()
        };
        if entry.is_dir() {
            let trimmed = trim_name(&new_name);
            if trimmed.is_empty() {
                continue;
            }
            let opts = dir_options_from(entry.unix_mode(), entry.last_modified());
            writer
                .add_directory(trimmed, opts)
                .map_err(ArchiveError::backend)?;
            continue;
        }
        if needs_recompress(&entry) {
            let mode = entry.unix_mode();
            let modified = entry.last_modified();
            let compression = entry.compression();
            drop(entry);
            let mut src = open_entry(&mut zip, i, pw)?;
            write_file_entry(
                &mut writer,
                &new_name,
                &mut src,
                mode,
                modified,
                compression,
                pw,
                &mut state,
            )?;
        } else {
            let entry_bytes = entry.compressed_size().max(entry.size());
            state.begin_entry(&new_name, Some(entry_bytes))?;
            writer
                .raw_copy_file_rename(entry, new_name.clone())
                .map_err(ArchiveError::backend)?;
            state.finish_entry(&new_name, Some(entry_bytes), entry_bytes)?;
        }
    }
    let buffered = writer.finish().map_err(ArchiveError::backend)?;
    buffered
        .into_inner()
        .map_err(|e| ArchiveError::Io(e.into_error()))?;
    af.commit()
}

pub fn add_files(
    archive: &Path,
    sources: &[PathBuf],
    dest_dir: &str,
    password: Option<&[u8]>,
) -> Result<()> {
    add_files_with_limits(archive, sources, dest_dir, password, &Limits::default())
}

pub(crate) fn add_files_with_limits(
    archive: &Path,
    sources: &[PathBuf],
    dest_dir: &str,
    password: Option<&[u8]>,
    limits: &Limits,
) -> Result<()> {
    add_files_with_limits_to(
        EditTarget::Path(archive),
        sources,
        dest_dir,
        password,
        limits,
    )
}

fn add_files_with_limits_to(
    archive: EditTarget<'_>,
    sources: &[PathBuf],
    dest_dir: &str,
    password: Option<&[u8]>,
    limits: &Limits,
) -> Result<()> {
    check_cancelled()?;
    let pw = password.filter(|p| !p.is_empty());
    let additions = match archive {
        EditTarget::Path(path) => {
            super::source_names::check_edit_roots(sources)?;
            collect_add_sources(sources, dest_dir, path, limits)?
        }
        #[cfg(feature = "isolated-zip-inspection")]
        EditTarget::Worker(files) => files
            .sources
            .iter()
            .map(|e| AddSource {
                name: e.name.clone(),
                path: e.path.clone(),
                is_dir: e.is_dir,
            })
            .collect(),
    };
    let mut zip = open_for_edit(archive, pw)?;
    let total = zip.len();
    if total > limits.max_entries {
        return Err(ArchiveError::limit(format!(
            "archive has more than {} entries",
            limits.max_entries
        )));
    }
    let mut add_names: std::collections::HashSet<String> = std::collections::HashSet::new();
    for a in &additions {
        add_names.insert(trim_name(&a.name));
    }
    // Track only existing entries that will actually be kept in the first loop
    // (i.e. NOT replaced by `add_names`), so re-adding an existing directory
    // still writes its directory entry in the second loop.
    let mut kept_existing: std::collections::HashSet<String> = std::collections::HashSet::new();
    for i in 0..total {
        check_cancelled()?;
        let e = zip.by_index_raw(i).map_err(ArchiveError::backend)?;
        let trimmed = trim_name(&zip_entry_name(&e));
        if trimmed.is_empty() {
            continue;
        }
        if !add_names.contains(&trimmed) {
            kept_existing.insert(trimmed);
        }
    }
    let mut need_dirs: std::collections::HashSet<String> = std::collections::HashSet::new();
    for a in &additions {
        let t = trim_name(&a.name);
        let mut parts: Vec<&str> = t.split('/').collect();
        parts.pop();
        let mut cur = String::new();
        for p in parts {
            if !cur.is_empty() {
                cur.push('/');
            }
            cur.push_str(p);
            if !kept_existing.contains(&cur) && !add_names.contains(&cur) {
                need_dirs.insert(cur.clone());
            }
        }
    }
    progress_reset((total + additions.len() + need_dirs.len()) as u64);
    let (af, out_file) = archive.output()?;
    let mut state = LimitState::new(limits);
    let mut writer = ZipWriter::new(BufWriter::with_capacity(IO_BUF_CAP, out_file));
    for i in 0..total {
        check_cancelled()?;
        let entry = zip.by_index_raw(i).map_err(ArchiveError::backend)?;
        let name = zip_entry_name(&entry);
        progress_add(1);
        if add_names.contains(&trim_name(&name)) {
            continue;
        }
        if entry.is_dir() {
            let trimmed = trim_name(&name);
            if trimmed.is_empty() {
                continue;
            }
            let opts = dir_options_from(entry.unix_mode(), entry.last_modified());
            writer
                .add_directory(trimmed, opts)
                .map_err(ArchiveError::backend)?;
            continue;
        }
        if needs_recompress(&entry) {
            let mode = entry.unix_mode();
            let modified = entry.last_modified();
            let compression = entry.compression();
            drop(entry);
            let mut src = open_entry(&mut zip, i, pw)?;
            write_file_entry(
                &mut writer,
                &name,
                &mut src,
                mode,
                modified,
                compression,
                pw,
                &mut state,
            )?;
        } else {
            let entry_bytes = entry.compressed_size().max(entry.size());
            state.begin_entry(&name, Some(entry_bytes))?;
            writer.raw_copy_file(entry).map_err(ArchiveError::backend)?;
            state.finish_entry(&name, Some(entry_bytes), entry_bytes)?;
        }
    }
    let mut written_dirs: std::collections::HashSet<String> = kept_existing;
    let mut ordered_dirs: Vec<String> = need_dirs.into_iter().collect();
    ordered_dirs.sort();
    let now_dir_dt = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .ok()
        .map(|d| millis_to_zip_datetime(d.as_millis() as u64));
    for d in ordered_dirs {
        check_cancelled()?;
        if written_dirs.insert(d.clone()) {
            let mut opts = dir_options();
            if let Some(dt) = now_dir_dt {
                opts = opts.last_modified_time(dt);
            }
            writer
                .add_directory(d, opts)
                .map_err(ArchiveError::backend)?;
        }
        progress_add(1);
    }
    let mut ordered_add: Vec<&AddSource> = additions.iter().collect();
    ordered_add.sort_by(|a, b| a.name.cmp(&b.name));
    for a in ordered_add {
        check_cancelled()?;
        let mtime_dt = archive
            .addition_time(&a.path, &a.name)
            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
            .map(|d| millis_to_zip_datetime(d.as_millis() as u64));
        if a.is_dir {
            let dir_name = trim_name(&a.name);
            if written_dirs.insert(dir_name.clone()) {
                let mut opts = dir_options();
                if let Some(dt) = mtime_dt {
                    opts = opts.last_modified_time(dt);
                }
                writer
                    .add_directory(dir_name, opts)
                    .map_err(ArchiveError::backend)?;
            }
            progress_add(1);
            continue;
        }
        let f = archive.addition(&a.path, &a.name)?;
        let file_size = f.metadata().ok().map(|m| m.len());
        state.begin_entry(&a.name, file_size)?;
        let allowance = state.allowance(None);
        match pw {
            Some(p) => {
                let mut opts = file_options_encrypted(p, None);
                if let Some(dt) = mtime_dt {
                    opts = opts.last_modified_time(dt);
                }
                writer
                    .start_file(a.name.clone(), opts)
                    .map_err(ArchiveError::backend)?;
            }
            None => {
                let mut opts = file_options(None);
                if let Some(dt) = mtime_dt {
                    opts = opts.last_modified_time(dt);
                }
                writer
                    .start_file(a.name.clone(), opts)
                    .map_err(ArchiveError::backend)?;
            }
        }
        let reader = BufReader::with_capacity(IO_BUF_CAP, f);
        let mut limited = LimitedReader::without_progress(CancelReader::new(reader), allowance);
        let copy_res = fast_copy(&mut limited, &mut writer).map_err(classify_io);
        let written = limited.count();
        if let Err(err) = copy_res {
            state.account_bytes(written)?;
            return Err(err);
        }
        state.finish_entry(&a.name, None, written)?;
        progress_add(1);
    }
    let buffered = writer.finish().map_err(ArchiveError::backend)?;
    buffered
        .into_inner()
        .map_err(|e| ArchiveError::Io(e.into_error()))?;
    af.commit()
}

pub fn set_entry_meta(
    archive: &Path,
    name: &str,
    modified_millis: Option<u64>,
    mode: Option<u32>,
    password: Option<&[u8]>,
) -> Result<()> {
    set_entry_meta_to(
        EditTarget::Path(archive),
        name,
        modified_millis,
        mode,
        password,
    )
}

fn set_entry_meta_to(
    archive: EditTarget<'_>,
    name: &str,
    modified_millis: Option<u64>,
    mode: Option<u32>,
    password: Option<&[u8]>,
) -> Result<()> {
    let target = trim_name(&sanitize_entry_name(name)?);
    if target.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    let pw = password.filter(|p| !p.is_empty());
    let mut zip = open_for_edit(archive, pw)?;
    let total = zip.len();
    let limits = Limits::default();
    if total > limits.max_entries {
        return Err(ArchiveError::limit(format!(
            "archive has more than {} entries",
            limits.max_entries
        )));
    }
    let mut found = false;
    for i in 0..total {
        let e = zip.by_index_raw(i).map_err(ArchiveError::backend)?;
        if trim_name(&zip_entry_name(&e)) == target {
            found = true;
            break;
        }
    }
    if !found {
        return Err(ArchiveError::invalid(format!("entry '{target}' not found")));
    }
    let new_modified = modified_millis.map(millis_to_zip_datetime);
    progress_reset(total as u64);
    let (af, out_file) = archive.output()?;
    let limits = Limits::default();
    let mut state = LimitState::new(&limits);
    let mut writer = ZipWriter::new(BufWriter::with_capacity(IO_BUF_CAP, out_file));
    for i in 0..total {
        check_cancelled()?;
        let entry = zip.by_index_raw(i).map_err(ArchiveError::backend)?;
        let entry_name = zip_entry_name(&entry);
        let orig_mode = entry.unix_mode();
        let orig_modified = entry.last_modified();
        let is_target = trim_name(&entry_name) == target;
        let entry_mode = if is_target {
            mode.or(orig_mode)
        } else {
            orig_mode
        };
        let entry_modified = if is_target {
            new_modified.or(orig_modified)
        } else {
            orig_modified
        };
        progress_add(1);
        if entry.is_dir() {
            let trimmed = trim_name(&entry_name);
            if trimmed.is_empty() {
                continue;
            }
            let mut opts = SimpleFileOptions::default();
            if let Some(m) = entry_mode {
                opts = opts.unix_permissions(m);
            }
            if let Some(dt) = entry_modified {
                opts = opts.last_modified_time(dt);
            }
            writer
                .add_directory(trimmed, opts)
                .map_err(ArchiveError::backend)?;
            continue;
        }
        // A raw copy keeps the original creator OS. DOS readers interpret only
        // its read-only bit and would silently discard a requested Unix mode.
        let change_system = is_target
            && mode.is_some()
            && !entry.is_symlink()
            && entry.system() != ::zip::System::Unix;
        if needs_recompress(&entry) || change_system {
            let compression = entry.compression();
            let encryption = if entry.encrypted() { pw } else { None };
            drop(entry);
            let mut src = open_entry(&mut zip, i, pw)?;
            write_file_entry(
                &mut writer,
                &entry_name,
                &mut src,
                entry_mode,
                entry_modified,
                compression,
                encryption,
                &mut state,
            )?;
        } else if is_target {
            let entry_bytes = entry.compressed_size().max(entry.size());
            state.begin_entry(&entry_name, Some(entry_bytes))?;
            writer
                .raw_copy_file_touch(
                    entry,
                    entry_modified.unwrap_or_else(DateTime::default_for_write),
                    entry_mode,
                )
                .map_err(ArchiveError::backend)?;
            state.finish_entry(&entry_name, Some(entry_bytes), entry_bytes)?;
        } else {
            let entry_bytes = entry.compressed_size().max(entry.size());
            state.begin_entry(&entry_name, Some(entry_bytes))?;
            writer.raw_copy_file(entry).map_err(ArchiveError::backend)?;
            state.finish_entry(&entry_name, Some(entry_bytes), entry_bytes)?;
        }
    }
    let buffered = writer.finish().map_err(ArchiveError::backend)?;
    buffered
        .into_inner()
        .map_err(|e| ArchiveError::Io(e.into_error()))?;
    af.commit()
}

#[cfg(test)]
mod edit_tests {
    use super::*;

    #[test]
    fn split_publication_restores_old_parts_after_late_failure() {
        let dir = tempfile::tempdir().unwrap();
        let first = dir.path().join("archive.zip.001");
        let second = dir.path().join("archive.zip.002");
        std::fs::write(&first, b"old first").unwrap();
        std::fs::write(&second, b"old second").unwrap();
        let first_stage = AtomicFile::new(&first).unwrap();
        let second_stage = AtomicFile::new(&second).unwrap();
        std::fs::write(first_stage.path(), b"new first").unwrap();
        // Deliberately omit the second staged file to trigger a late rename
        // failure, after both original destinations have been backed up.
        let third = dir.path().join("archive.zip.003");
        std::fs::write(&third, b"old third").unwrap();
        let layout = SplitLayout {
            dir: dir.path().to_path_buf(),
            base: "archive.zip".to_owned(),
            previous: [&first, &second, &third]
                .map(|path| (path.clone(), OutputStamp::read(path).unwrap().unwrap()))
                .into_iter()
                .collect(),
        };
        let result = publish_split_parts(
            &layout,
            vec![(first.clone(), first_stage), (second.clone(), second_stage)],
        );
        assert!(result.is_err());
        assert_eq!(std::fs::read(&first).unwrap(), b"old first");
        assert_eq!(std::fs::read(&second).unwrap(), b"old second");
        assert_eq!(std::fs::read(&third).unwrap(), b"old third");
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 3);
    }

    #[test]
    fn split_publication_rejects_a_new_sibling_even_before_staging() {
        let dir = tempfile::tempdir().unwrap();
        let layout = SplitLayout::capture(&dir.path().join("archive.zip"), &[]).unwrap();
        let first = dir.path().join("archive.zip.001");
        let third = dir.path().join("archive.zip.003");
        std::fs::write(&third, b"another application").unwrap();
        let stage = AtomicFile::new(&first).unwrap();
        std::fs::write(stage.path(), b"new first").unwrap();
        assert!(publish_split_parts(&layout, vec![(first.clone(), stage)]).is_err());
        assert_eq!(std::fs::read(&third).unwrap(), b"another application");
        assert!(!first.exists());
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
    }

    use crate::backend::list_detailed;
    use crate::format::Format;
    use tempfile::tempdir;

    fn make_zip(dir: &Path, name: &str) -> PathBuf {
        let src = dir.join("src");
        std::fs::create_dir_all(src.join("mydir/sub")).unwrap();
        std::fs::write(src.join("a.txt"), b"aaa").unwrap();
        std::fs::write(src.join("mydir/b.txt"), b"bbb").unwrap();
        std::fs::write(src.join("mydir/sub/c.txt"), b"ccc").unwrap();
        let dest = dir.join(name);
        crate::backend::compress(
            std::slice::from_ref(&src),
            &dest,
            Format::Zip,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();
        dest
    }

    fn names_of(archive: &Path) -> Vec<String> {
        let listing = list_detailed(archive, Format::Zip).unwrap();
        let mut v: Vec<String> = listing.entries.iter().map(|e| e.name.clone()).collect();
        v.sort();
        v
    }

    fn has_entry(archive: &Path, suffix: &str) -> bool {
        names_of(archive).iter().any(|n| n.ends_with(suffix))
    }

    fn raw_entry_info(archive: &Path, name: &str) -> (CompressionMethod, Vec<u8>) {
        let file = File::open(archive).unwrap();
        let mut zip = ZipArchive::new(BufReader::with_capacity(IO_BUF_CAP, file)).unwrap();
        for i in 0..zip.len() {
            let mut entry = zip.by_index_raw(i).unwrap();
            if zip_entry_name(&entry) == name {
                let method = entry.compression();
                let mut bytes = Vec::new();
                entry.read_to_end(&mut bytes).unwrap();
                return (method, bytes);
            }
        }
        panic!("entry not found: {name}");
    }

    #[test]
    fn delete_file() {
        let dir = tempdir().unwrap();
        let archive = make_zip(dir.path(), "t.zip");
        crate::backend::delete_entries(&archive, Format::Zip, &["src/a.txt".to_string()]).unwrap();
        assert!(!has_entry(&archive, "a.txt"));
        assert!(has_entry(&archive, "b.txt"));
    }

    #[test]
    fn delete_dir_subtree() {
        let dir = tempdir().unwrap();
        let archive = make_zip(dir.path(), "t.zip");
        crate::backend::delete_entries(&archive, Format::Zip, &["src/mydir".to_string()]).unwrap();
        let names = names_of(&archive);
        assert!(names.iter().all(|n| !n.contains("mydir")));
        assert!(has_entry(&archive, "a.txt"));
    }

    #[test]
    fn delete_keeps_compression_method() {
        let dir = tempdir().unwrap();
        let archive = make_zip(dir.path(), "t.zip");
        let before = raw_entry_info(&archive, "src/mydir/b.txt").0;
        crate::backend::delete_entries(&archive, Format::Zip, &["src/a.txt".to_string()]).unwrap();
        let after = raw_entry_info(&archive, "src/mydir/b.txt").0;
        assert_eq!(before, after);
        assert_eq!(after, CompressionMethod::Deflated);
    }

    fn raw_encrypted(archive: &Path, name: &str) -> (bool, Option<AesMode>) {
        let file = File::open(archive).unwrap();
        let mut zip = ZipArchive::new(BufReader::with_capacity(IO_BUF_CAP, file)).unwrap();
        for i in 0..zip.len() {
            let entry = zip.by_index_raw(i).unwrap();
            if zip_entry_name(&entry) == name {
                let aes = entry.get_metadata().aes_settings().map(|(mode, _)| mode);
                return (entry.encrypted(), aes);
            }
        }
        panic!("entry not found: {name}");
    }

    #[test]
    fn delete_preserves_encrypted_entry_bytes() {
        let dir = tempdir().unwrap();
        let src = dir.path().join("src");
        std::fs::create_dir_all(&src).unwrap();
        std::fs::write(src.join("a.txt"), b"secret a").unwrap();
        std::fs::write(src.join("b.txt"), b"secret b").unwrap();
        let dest = dir.path().join("p.zip");
        crate::backend::compress_with_password(
            &[src],
            &dest,
            Format::Zip,
            &Limits::default(),
            "pw123",
            &CompressionOptions::default(),
        )
        .unwrap();
        let before = raw_entry_info(&dest, "src/b.txt");
        let (encrypted_before, aes_before) = raw_encrypted(&dest, "src/b.txt");
        assert!(encrypted_before);
        assert_eq!(aes_before, Some(AesMode::Aes256));
        crate::backend::delete_entries_with_password(
            &dest,
            Format::Zip,
            &["src/a.txt".to_string()],
            b"pw123",
        )
        .unwrap();
        let after = raw_entry_info(&dest, "src/b.txt");
        let (encrypted_after, aes_after) = raw_encrypted(&dest, "src/b.txt");
        assert!(encrypted_after);
        assert_eq!(aes_after, Some(AesMode::Aes256));
        assert_eq!(before.0, after.0);
        assert_eq!(before.1, after.1);
        let out = dir.path().join("out");
        crate::backend::extract_with_password(
            &dest,
            &out,
            Format::Zip,
            &Limits::default(),
            "pw123",
        )
        .unwrap();
        assert_eq!(std::fs::read(out.join("src/b.txt")).unwrap(), b"secret b");
    }

    #[test]
    fn raw_split_archive_lists_and_rejects_edit() {
        let dir = tempdir().unwrap();
        let archive = make_zip(dir.path(), "t.zip");
        let bytes = std::fs::read(&archive).unwrap();
        let a = bytes.len() / 3;
        let b = 2 * bytes.len() / 3;
        std::fs::write(dir.path().join("arch.z01"), &bytes[..a]).unwrap();
        std::fs::write(dir.path().join("arch.z02"), &bytes[a..b]).unwrap();
        std::fs::write(dir.path().join("arch.zip"), &bytes[b..]).unwrap();
        let split = dir.path().join("arch.zip");
        let names = names_of(&split);
        assert!(names.iter().any(|n| n.ends_with("a.txt")));
        assert!(names.iter().any(|n| n.ends_with("c.txt")));
        let out = dir.path().join("out");
        crate::backend::extract_filtered(&split, Format::Zip, &["src/mydir".to_string()], &out)
            .unwrap();
        assert!(out.join("src/mydir/b.txt").is_file());
        let r = crate::backend::delete_entries(&split, Format::Zip, &["src/a.txt".to_string()]);
        assert!(matches!(r, Err(ArchiveError::Unsupported(_))));
    }

    #[test]
    fn rename_file() {
        let dir = tempdir().unwrap();
        let archive = make_zip(dir.path(), "t.zip");
        crate::backend::rename_entry(&archive, Format::Zip, "src/a.txt", "src/z.txt").unwrap();
        assert!(!has_entry(&archive, "a.txt"));
        assert!(has_entry(&archive, "z.txt"));
    }

    #[test]
    fn rename_dir() {
        let dir = tempdir().unwrap();
        let archive = make_zip(dir.path(), "t.zip");
        crate::backend::rename_entry(&archive, Format::Zip, "src/mydir", "src/renamed").unwrap();
        assert!(has_entry(&archive, "renamed/b.txt"));
        assert!(has_entry(&archive, "renamed/sub/c.txt"));
        assert!(!names_of(&archive).iter().any(|n| n.contains("mydir")));
    }

    #[test]
    fn rename_collision_errors() {
        let dir = tempdir().unwrap();
        let archive = make_zip(dir.path(), "t.zip");
        let r = crate::backend::rename_entry(&archive, Format::Zip, "src/a.txt", "src/mydir/b.txt");
        assert!(r.is_err());
    }

    #[test]
    fn add_files_nested() {
        let dir = tempdir().unwrap();
        let archive = make_zip(dir.path(), "t.zip");
        let extra = dir.path().join("extra");
        std::fs::create_dir_all(extra.join("nest")).unwrap();
        std::fs::write(extra.join("new.txt"), b"new").unwrap();
        std::fs::write(extra.join("nest/deep.txt"), b"deep").unwrap();
        crate::backend::add_files(&archive, Format::Zip, &[extra], "added").unwrap();
        assert!(has_entry(&archive, "added/extra/new.txt"));
        assert!(has_entry(&archive, "added/extra/nest/deep.txt"));
        assert!(has_entry(&archive, "a.txt"));
    }

    #[test]
    fn password_roundtrip_edit() {
        let dir = tempdir().unwrap();
        let src = dir.path().join("src");
        std::fs::create_dir_all(&src).unwrap();
        std::fs::write(src.join("a.txt"), b"secret").unwrap();
        let dest = dir.path().join("p.zip");
        crate::backend::compress_with_password(
            &[src],
            &dest,
            Format::Zip,
            &Limits::default(),
            "pw123",
            &CompressionOptions::default(),
        )
        .unwrap();
        crate::backend::delete_entries_with_password(
            &dest,
            Format::Zip,
            &["src/a.txt".to_string()],
            b"pw123",
        )
        .unwrap();
        let listing = list_detailed(&dest, Format::Zip).unwrap();
        assert!(listing.entries.iter().all(|e| !e.name.ends_with("a.txt")));
    }

    #[test]
    fn unsupported_rar_edit() {
        let dir = tempdir().unwrap();
        let fake = dir.path().join("x.rar");
        std::fs::write(&fake, b"rar").unwrap();
        let r = crate::backend::delete_entries(&fake, Format::Rar, &["a".to_string()]);
        assert!(matches!(r, Err(ArchiveError::Unsupported(_))));
        let r2 = crate::backend::rename_entry(&fake, Format::Rar, "a", "b");
        assert!(matches!(r2, Err(ArchiveError::Unsupported(_))));
    }

    #[test]
    fn extract_filtered_single_file() {
        let dir = tempdir().unwrap();
        let archive = make_zip(dir.path(), "f.zip");
        let out = dir.path().join("out");
        crate::backend::extract_filtered(&archive, Format::Zip, &["src/a.txt".to_string()], &out)
            .unwrap();
        assert!(out.join("src/a.txt").is_file());
        assert!(!out.join("src/mydir/b.txt").exists());
    }

    #[test]
    fn extract_filtered_dir_subtree() {
        let dir = tempdir().unwrap();
        let archive = make_zip(dir.path(), "f.zip");
        let out = dir.path().join("out");
        crate::backend::extract_filtered(&archive, Format::Zip, &["src/mydir/".to_string()], &out)
            .unwrap();
        assert!(out.join("src/mydir/b.txt").is_file());
        assert!(out.join("src/mydir/sub/c.txt").is_file());
        assert!(!out.join("src/a.txt").exists());
    }

    #[test]
    fn extract_filtered_empty_is_noop() {
        let dir = tempdir().unwrap();
        let archive = make_zip(dir.path(), "f.zip");
        let out = dir.path().join("out");
        crate::backend::extract_filtered(&archive, Format::Zip, &[], &out).unwrap();
        assert!(!out.exists() || out.read_dir().unwrap().next().is_none());
    }

    #[test]
    fn extract_filtered_rejects_parent_dir() {
        let dir = tempdir().unwrap();
        let archive = make_zip(dir.path(), "f.zip");
        let out = dir.path().join("out");
        let r =
            crate::backend::extract_filtered(&archive, Format::Zip, &["../evil".to_string()], &out);
        assert!(matches!(r, Err(ArchiveError::Invalid(_))));
    }

    #[test]
    fn collect_add_sources_enforces_limits_and_excludes_archive() {
        let dir = tempdir().unwrap();
        let archive = make_zip(dir.path(), "t.zip");
        let extra = dir.path().join("extra.txt");
        std::fs::write(&extra, b"0123456789").unwrap();

        let tight_size = Limits {
            max_total_size: 5,
            ..Limits::default()
        };
        let err = collect_add_sources(std::slice::from_ref(&extra), "", &archive, &tight_size);
        assert!(matches!(err, Err(ArchiveError::LimitExceeded(_))));

        let tight_entries = Limits {
            max_entries: 1,
            ..Limits::default()
        };
        let err2 = collect_add_sources(&[dir.path().to_path_buf()], "", &archive, &tight_entries);
        assert!(matches!(err2, Err(ArchiveError::LimitExceeded(_))));

        // Adding the parent directory must exclude the archive itself.
        let items = collect_add_sources(
            &[dir.path().to_path_buf()],
            "",
            &archive,
            &Limits::default(),
        )
        .unwrap();
        assert!(
            items.iter().all(|i| !i.name.ends_with("t.zip")),
            "archive must never be added into itself: {:?}",
            items.iter().map(|i| &i.name).collect::<Vec<_>>()
        );
    }

    #[test]
    fn extract_filtered_skips_encrypted_entries_without_password() {
        let dir = tempdir().unwrap();
        let archive = dir.path().join("mixed.zip");
        {
            let f = File::create(&archive).unwrap();
            let mut w = ZipWriter::new(f);
            w.start_file(
                "secret.txt",
                SimpleFileOptions::default()
                    .compression_method(CompressionMethod::Deflated)
                    .with_aes_encryption_bytes(AesMode::Aes256, b"s3cr3t"),
            )
            .unwrap();
            w.write_all(b"top secret").unwrap();
            w.start_file(
                "public.txt",
                SimpleFileOptions::default().compression_method(CompressionMethod::Deflated),
            )
            .unwrap();
            w.write_all(b"hello public").unwrap();
            w.finish().unwrap();
        }
        let out = dir.path().join("out");
        extract_filtered(
            &archive,
            &out,
            &Limits::default(),
            &["public.txt".to_string()],
        )
        .unwrap();
        assert_eq!(
            std::fs::read(out.join("public.txt")).unwrap(),
            b"hello public"
        );
        assert!(!out.join("secret.txt").exists());
    }

    #[test]
    fn test_entries_counts_unsafe_names_and_caps_failures() {
        let dir = tempdir().unwrap();
        let archive = dir.path().join("many_bad.zip");
        let total_bad = crate::backend::MAX_TEST_FAILURES + 25;
        {
            let f = File::create(&archive).unwrap();
            let mut w = ZipWriter::new(f);
            let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
            for i in 0..total_bad {
                w.start_file(format!("../evil_{i}.txt"), opts).unwrap();
                w.write_all(b"x").unwrap();
            }
            w.finish().unwrap();
        }

        // Tight max_entries must abort via LimitExceeded even though all names are unsafe.
        let tight = Limits {
            max_entries: 5,
            ..Limits::default()
        };
        let err = test(&archive, &tight).unwrap_err();
        assert!(matches!(err, ArchiveError::LimitExceeded(_)));

        // Default limits must cap collected failures at MAX_TEST_FAILURES.
        let report = test(&archive, &Limits::default()).unwrap();
        assert_eq!(report.entries, total_bad);
        assert_eq!(report.failures.len(), crate::backend::MAX_TEST_FAILURES);
    }

    #[test]
    fn write_file_entry_enforces_limits_and_cancellation() {
        let dir = tempdir().unwrap();
        let src_zip = dir.path().join("src.zip");
        {
            let f = File::create(&src_zip).unwrap();
            let mut w = ZipWriter::new(f);
            w.start_file(
                "big.bin",
                SimpleFileOptions::default().compression_method(CompressionMethod::Stored),
            )
            .unwrap();
            w.write_all(&vec![0xABu8; 4096]).unwrap();
            w.finish().unwrap();
        }

        let mut zip = open_single(&src_zip).unwrap();
        let mut entry = open_entry(&mut zip, 0, None).unwrap();
        let out_file = File::create(dir.path().join("out.zip")).unwrap();
        let mut writer = ZipWriter::new(BufWriter::with_capacity(IO_BUF_CAP, out_file));
        let tight = Limits {
            max_entry_size: 1024,
            ..Limits::default()
        };
        let mut state = LimitState::new(&tight);
        let err = write_file_entry(
            &mut writer,
            "big.bin",
            &mut entry,
            None,
            None,
            CompressionMethod::Stored,
            None,
            &mut state,
        )
        .unwrap_err();
        assert!(matches!(err, ArchiveError::LimitExceeded(_)));
    }

    #[test]
    fn verify_zip_password_handles_empty_and_small_encrypted_entries() {
        let dir = tempdir().unwrap();
        let archive = dir.path().join("enc_empty.zip");
        {
            let f = File::create(&archive).unwrap();
            let mut w = ZipWriter::new(f);
            w.start_file(
                "empty.txt",
                SimpleFileOptions::default()
                    .compression_method(CompressionMethod::Deflated)
                    .with_aes_encryption_bytes(AesMode::Aes256, b"pw123"),
            )
            .unwrap();
            w.finish().unwrap();
        }
        let mut zip = open_single(&archive).unwrap();
        verify_zip_password(&mut zip, Some(b"pw123")).unwrap();
        let err = verify_zip_password(&mut zip, Some(b"wrong")).unwrap_err();
        assert!(matches!(err, ArchiveError::WrongPassword(_)));
    }

    #[test]
    fn add_files_respects_precancellation_and_size_limits() {
        let dir = tempdir().unwrap();
        let archive = make_zip(dir.path(), "edit.zip");
        let extra = dir.path().join("payload.bin");
        std::fs::write(&extra, vec![0x5Au8; 4096]).unwrap();

        // Pre-cancellation must abort with ArchiveError::Cancelled.
        let tid = 910_001;
        crate::io_util::task_request_cancel(tid);
        {
            let _guard = crate::io_util::TaskGuard::new(tid);
            let err = add_files(&archive, std::slice::from_ref(&extra), "", None).unwrap_err();
            assert!(
                matches!(err, ArchiveError::Cancelled),
                "expected Cancelled, got {err:?}"
            );
        }

        // Per-entry size limit must abort with ArchiveError::LimitExceeded inside add_files_with_limits.
        let tight_entry = Limits {
            max_entry_size: 1024,
            ..Limits::default()
        };
        let err = add_files_with_limits(
            &archive,
            std::slice::from_ref(&extra),
            "",
            None,
            &tight_entry,
        )
        .unwrap_err();
        assert!(
            matches!(err, ArchiveError::LimitExceeded(_)),
            "expected LimitExceeded for max_entry_size, got {err:?}"
        );

        // Total size limit must also abort with ArchiveError::LimitExceeded.
        let tight_total = Limits {
            max_total_size: 1024,
            ..Limits::default()
        };
        let err = add_files_with_limits(
            &archive,
            std::slice::from_ref(&extra),
            "",
            None,
            &tight_total,
        )
        .unwrap_err();
        assert!(
            matches!(err, ArchiveError::LimitExceeded(_)),
            "expected LimitExceeded for max_total_size, got {err:?}"
        );
    }
}
