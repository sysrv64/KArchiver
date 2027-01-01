//! Backend dispatch plus the shared source-tree walker.

#[cfg(feature = "isolated-zip-inspection")]
pub mod inspection;
mod edit_target;
// The 7z encoded-header preflight is also built in non-worker configurations.
const ISOLATED_MAX_ENTRIES: usize = 65_536;
mod numbered_parts;
pub mod rar;
pub mod sevenz;
pub mod single;
mod source_names;
pub mod tar;
pub mod zip;

use std::collections::HashSet;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};

use walkdir::WalkDir;

pub use crate::content_search::ContentMatch;
use crate::error::{ArchiveError, Result};
use crate::format::Format;
use crate::io_util::{Limits, check_cancelled, log_warn, progress_reset, sanitize_entry_name};

/// Encoder tuning shared by every compression backend.
///
/// `level` is `None` when the caller did not ask for a specific level, which
/// keeps each backend on its own built-in default.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CompressionOptions {
    pub level: Option<i32>,
    /// Encrypt archive headers (file list) when password-protecting 7z archives.
    /// Defaults to `true`.
    pub encrypt_header: bool,
    /// Optional split segment size in bytes for split ZIP creation.
    pub split_size_bytes: Option<u64>,
}

impl Default for CompressionOptions {
    fn default() -> Self {
        Self {
            level: None,
            encrypt_header: true,
            split_size_bytes: None,
        }
    }
}

/// Valid level range of a single encoder family.
#[derive(Debug, Clone, Copy)]
pub(crate) enum LevelScale {
    ZipDeflate,
    Deflate,
    Lzma,
    Bzip2,
    Zstd,
    Rar,
}

impl LevelScale {
    fn bounds(self) -> (i32, i32) {
        match self {
            Self::ZipDeflate => (1, 9),
            Self::Deflate => (0, 9),
            Self::Lzma => (0, 9),
            Self::Bzip2 => (1, 9),
            Self::Zstd => (1, 22),
            Self::Rar => (0, 5),
        }
    }
}

impl CompressionOptions {
    /// Requested level clamped into `scale`, or `None` when no level was asked
    /// for. Callers must keep the `None` branch on the encoder default rather
    /// than substituting a number here.
    pub(crate) fn level_for(&self, scale: LevelScale) -> Option<i32> {
        let (min, max) = scale.bounds();
        self.level.map(|level| level.clamp(min, max))
    }
}

/// Valid `(min, max)` level range for a format, or `None` for formats whose
/// container or codec has no tunable level.
///
/// The Android settings model mirrors these bounds; the unit tests assert the
/// two stay in step.
pub fn format_level_bounds(format: Format) -> Option<(i32, i32)> {
    Some(match format {
        Format::Zip => (1, 9),
        Format::Gzip | Format::TarGz => (0, 9),
        Format::SevenZ | Format::Xz | Format::TarXz => (0, 9),
        Format::TarBz2 | Format::Bzip2 => (1, 9),
        Format::TarZst | Format::Zstd => (1, 22),
        Format::Rar => (0, 5),
        Format::Tar | Format::TarLz4 | Format::Lz4 => return None,
    })
}

/// One file or directory selected for compression.
#[derive(Debug, Clone)]
pub struct SourceEntry {
    /// Absolute / caller-supplied path on disk.
    pub path: PathBuf,
    /// Sanitised archive-relative name.
    pub name: String,
    /// Whether this is a directory.
    pub is_dir: bool,
    /// Uncompressed size for regular files.
    pub size: u64,
}

#[derive(Debug, Clone)]
pub struct PreviewEntry {
    pub name: String,
    pub size: u64,
    pub is_dir: bool,
    pub encrypted: bool,
    pub modified: u64,
    pub mode: u32,
}

#[derive(Debug, Clone)]
pub struct PreviewListing {
    pub entries: Vec<PreviewEntry>,
    pub encrypted: bool,
}

/// Hard cap on collected [`TestFailure`] records during archive verification so
/// malformed archives with hundreds of thousands of bad entries cannot OOM the JVM.
pub const MAX_TEST_FAILURES: usize = 1_000;

#[derive(Debug, Clone)]
pub struct TestFailure {
    pub name: String,
    pub reason: String,
}

/// Append a [`TestFailure`] up to [`MAX_TEST_FAILURES`].
pub(crate) fn push_test_failure(
    failures: &mut Vec<TestFailure>,
    name: String,
    reason: String,
) {
    if failures.len() < MAX_TEST_FAILURES {
        #[cfg(feature = "isolated-zip-inspection")]
        let (name, reason) = (
            inspection::bound_diagnostic(name),
            inspection::bound_diagnostic(reason),
        );
        failures.push(TestFailure { name, reason });
    }
}

#[derive(Debug, Clone)]
pub struct TestReport {
    pub entries: usize,
    pub total_size: u64,
    pub failures: Vec<TestFailure>,
    pub password_required: bool,
}

impl TestReport {
    pub fn ok(&self) -> bool {
        self.failures.is_empty() && !self.password_required
    }
}

impl PreviewListing {
    pub fn new(mut entries: Vec<PreviewEntry>) -> Self {
        entries.sort_by(|a, b| a.name.cmp(&b.name));
        let encrypted = entries.iter().any(|e| e.encrypted);
        Self { entries, encrypted }
    }
}
struct ExcludeSet {
    paths: HashSet<PathBuf>,
    #[cfg(unix)]
    inodes: HashSet<(u64, u64)>,
}

impl ExcludeSet {
    fn new(exclude: &[&Path]) -> Self {
        let mut paths = HashSet::new();
        #[cfg(unix)]
        let mut inodes = HashSet::new();

        for &p in exclude {
            paths.insert(p.to_path_buf());
            if let Ok(canon) = fs::canonicalize(p) {
                paths.insert(canon);
            } else if let (Some(parent), Some(file_name)) = (p.parent(), p.file_name())
                && let Ok(canon_parent) = fs::canonicalize(parent)
            {
                paths.insert(canon_parent.join(file_name));
            }
            #[cfg(unix)]
            {
                use std::os::unix::fs::MetadataExt;
                if let Ok(meta) = fs::metadata(p) {
                    inodes.insert((meta.dev(), meta.ino()));
                }
            }
        }

        Self {
            paths,
            #[cfg(unix)]
            inodes,
        }
    }

    fn matches_path(&self, path: &Path, _walked_leaf: bool) -> bool {
        if self.paths.is_empty() {
            return false;
        }
        if self.paths.contains(path) {
            return true;
        }
        // A live, non-symlink child enumerated by WalkDir on Linux/Android
        // retains its final component when realpath resolves parent aliases.
        // Check the full canonical path for matching names and for arbitrary
        // caller paths (including roots containing "." or ".."). Different-name
        // hard links are still checked against the excluded inode below.
        #[cfg(any(target_os = "linux", target_os = "android"))]
        if _walked_leaf && !self.paths.iter().any(|p| p.file_name() == path.file_name()) {
            return false;
        }
        fs::canonicalize(path).is_ok_and(|canonical| self.paths.contains(&canonical))
    }

    #[cfg(unix)]
    fn matches_metadata(&self, metadata: &walkdir::Metadata) -> bool {
        use walkdir::os::unix::MetadataExt;
        self.inodes.contains(&(metadata.dev(), metadata.ino()))
    }

    #[cfg(not(unix))]
    fn matches_metadata(&self, _metadata: &walkdir::Metadata) -> bool {
        false
    }

    fn matches(&self, path: &Path) -> bool {
        if self.matches_path(path, false) {
            return true;
        }
        #[cfg(unix)]
        if !self.inodes.is_empty()
            && let Ok(meta) = fs::metadata(path)
        {
            use std::os::unix::fs::MetadataExt;
            return self.inodes.contains(&(meta.dev(), meta.ino()));
        }
        false
    }
}

/// Recursively collect sources, refusing to follow symlinks and surfacing any
/// `WalkDir` error instead of silently dropping entries.
pub fn collect_sources(
    sources: &[PathBuf],
    exclude: &[&Path],
    limits: &Limits,
) -> Result<Vec<SourceEntry>> {
    let exclude_set = ExcludeSet::new(exclude);
    let mut out: Vec<SourceEntry> = Vec::new();
    let mut total: u64 = 0;
    let mut roots = source_names::SourceNames::new(sources)?;

    for src in sources {
        check_cancelled()?;
        let md = fs::symlink_metadata(src)?;
        if md.file_type().is_symlink() {
            log_warn(format!("skipping symlink source: {}", src.display()));
            continue;
        }
        if md.is_dir() {
            let root = roots.assign(src, true)?;
            for entry in WalkDir::new(src).follow_links(false).sort_by_file_name() {
                check_cancelled()?;
                let entry = entry.map_err(|e| {
                    let io_err = e
                        .into_io_error()
                        .unwrap_or_else(|| io::Error::other("walk error"));
                    ArchiveError::Io(io_err)
                })?;
                let path = entry.path();
                let ft = entry.file_type();
                if ft.is_symlink() || (!ft.is_dir() && !ft.is_file()) {
                    if !exclude_set.matches(path) {
                        if ft.is_symlink() {
                            log_warn(format!("skipping symlink: {}", path.display()));
                        } else {
                            log_warn(format!("skipping non-file source: {}", path.display()));
                        }
                    }
                    continue;
                }
                if exclude_set.matches_path(path, entry.depth() != 0) {
                    continue;
                }
                let size = if ft.is_file() {
                    let metadata = entry.metadata().map_err(|e| {
                        ArchiveError::Io(
                            e.into_io_error()
                                .unwrap_or_else(|| io::Error::other("metadata error")),
                        )
                    })?;
                    // Reuse the non-following stat needed for file length to
                    // recognize an excluded archive under a different hard link.
                    if !metadata.is_file() {
                        return Err(ArchiveError::invalid(format!(
                            "source changed while walking: {}",
                            path.display()
                        )));
                    }
                    if exclude_set.matches_metadata(&metadata) {
                        continue;
                    }
                    metadata.len()
                } else {
                    #[cfg(unix)]
                    if !exclude_set.inodes.is_empty()
                        && let Ok(meta) = entry.metadata()
                        && exclude_set.matches_metadata(&meta)
                    {
                        continue;
                    }
                    0
                };
                let rel = path.strip_prefix(src).map_err(|e| {
                    ArchiveError::invalid(format!("cannot relativise {}: {e}", path.display()))
                })?;
                let name = if rel.as_os_str().is_empty() {
                    root.clone()
                } else {
                    sanitize_entry_name(&format!("{root}/{}", rel.to_string_lossy()))?
                };
                total = total.saturating_add(size);
                out.push(SourceEntry {
                    path: path.to_path_buf(),
                    name,
                    is_dir: ft.is_dir(),
                    size,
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
            if exclude_set.matches(src) {
                continue;
            }
            let name = roots.assign(src, false)?;
            total = total.saturating_add(md.len());
            out.push(SourceEntry {
                path: src.clone(),
                name,
                is_dir: false,
                size: md.len(),
            });
        } else {
            log_warn(format!("skipping non-file source: {}", src.display()));
        }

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
    progress_reset(total);
    Ok(out)
}

/// Reject a selected output, but keep excluding an old output nested inside
/// a selected folder. Call before creating a temporary file or truncating data.
fn check_compression_target(sources: &[PathBuf], dest: &Path) -> Result<()> {
    if dest.try_exists()? {
        let target = ExcludeSet::new(&[dest]);
        for source in sources {
            check_cancelled()?;
            if target.matches(source) {
                return Err(ArchiveError::invalid("archive output is also a selected input"));
            }
        }
    }
    Ok(())
}

/// Compress `sources` into `dest` using the given format.
pub fn compress(
    sources: &[PathBuf],
    dest: &Path,
    format: Format,
    limits: &Limits,
    options: &CompressionOptions,
) -> Result<()> {
    check_compression_target(sources, dest)?;
    match format {
        Format::Zip => zip::compress(sources, dest, limits, options),
        Format::SevenZ => sevenz::compress(sources, dest, limits, options),
        f if f.is_tar() => tar::compress(sources, dest, f, limits, options),
        f if f.is_single_stream() => single::compress(sources, dest, f, limits, options),
        Format::Rar => rar::compress(sources, dest, limits, options),
        other => Err(ArchiveError::Unsupported(format!(
            "compression to {} is not supported",
            other.label()
        ))),
    }
}

/// Extract `archive` into `dest` using the given format.
pub fn extract(archive: &Path, dest: &Path, format: Format, limits: &Limits) -> Result<()> {
    match format {
        Format::Zip => zip::extract(archive, dest, limits),
        Format::SevenZ => sevenz::extract(archive, dest, limits),
        f if f.is_tar() => tar::extract(archive, dest, f, limits),
        f if f.is_single_stream() => single::extract(archive, dest, f, limits),
        Format::Rar => rar::extract(archive, dest, limits),
        other => Err(ArchiveError::Unsupported(format!(
            "extraction of {} is not supported",
            other.label()
        ))),
    }
}

pub fn list(archive: &Path, format: Format) -> Result<Vec<String>> {
    match format {
        Format::Zip => zip::list(archive),
        Format::SevenZ => sevenz::list(archive),
        f if f.is_tar() => tar::list(archive, f),
        f if f.is_single_stream() => single::list(archive, f),
        Format::Rar => rar::list(archive),
        other => Err(ArchiveError::Unsupported(format!(
            "listing of {} is not supported",
            other.label()
        ))),
    }
}

pub fn list_detailed(archive: &Path, format: Format) -> Result<PreviewListing> {
    match format {
        Format::Zip => zip::list_detailed(archive),
        Format::SevenZ => sevenz::list_detailed(archive),
        f if f.is_tar() => tar::list_detailed(archive, f),
        f if f.is_single_stream() => single::list_detailed(archive, f),
        Format::Rar => rar::list_detailed(archive),
        other => Err(ArchiveError::Unsupported(format!(
            "listing of {} is not supported",
            other.label()
        ))),
    }
}

pub fn search_content(
    archive: &Path,
    format: Format,
    needle: &str,
    case_sensitive: bool,
    password: Option<&str>,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    match format {
        Format::Zip => zip::search_content(
            archive,
            needle,
            case_sensitive,
            password.map(str::as_bytes),
            max_bytes,
        ),
        Format::SevenZ => {
            sevenz::search_content(archive, needle, case_sensitive, password, max_bytes)
        }
        f if f.is_tar() => tar::search_content(archive, f, needle, case_sensitive, max_bytes),
        f if f.is_single_stream() => {
            single::search_content(archive, f, needle, case_sensitive, max_bytes)
        }
        Format::Rar => rar::search_content(archive, needle, case_sensitive, password, max_bytes),
        other => Err(ArchiveError::Unsupported(format!(
            "content search of {} is not supported",
            other.label()
        ))),
    }
}

pub fn test_archive(archive: &Path, format: Format, limits: &Limits) -> Result<TestReport> {
    match format {
        Format::Zip => zip::test(archive, limits),
        Format::SevenZ => sevenz::test(archive, limits),
        f if f.is_tar() => tar::test(archive, f, limits),
        f if f.is_single_stream() => single::test(archive, f, limits),
        Format::Rar => rar::test(archive, limits),
        other => Err(ArchiveError::Unsupported(format!(
            "verification of {} is not supported",
            other.label()
        ))),
    }
}

fn reject_password<T>(format: Format, op: &str) -> Result<T> {
    Err(ArchiveError::Unsupported(format!(
        "password protection for {op} of {} is not supported",
        format.label()
    )))
}

pub fn compress_with_password(
    sources: &[PathBuf],
    dest: &Path,
    format: Format,
    limits: &Limits,
    password: &str,
    options: &CompressionOptions,
) -> Result<()> {
    if password.is_empty() {
        return compress(sources, dest, format, limits, options);
    }
    check_compression_target(sources, dest)?;
    match format {
        Format::Zip => {
            zip::compress_with_password(sources, dest, limits, password.as_bytes(), options)
        }
        Format::SevenZ => sevenz::compress_with_password(sources, dest, limits, password, options),
        Format::Rar => {
            rar::compress_with_password(sources, dest, limits, password.as_bytes(), options)
        }
        other => reject_password(other, "compression"),
    }
}

pub fn extract_with_password(
    archive: &Path,
    dest: &Path,
    format: Format,
    limits: &Limits,
    password: &str,
) -> Result<()> {
    if password.is_empty() {
        return extract(archive, dest, format, limits);
    }
    match format {
        Format::Zip => zip::extract_with_password(archive, dest, limits, password.as_bytes()),
        Format::SevenZ => sevenz::extract_with_password(archive, dest, limits, password),
        Format::Rar => rar::extract_with_password(archive, dest, limits, password),
        other => reject_password(other, "extraction"),
    }
}

pub(crate) fn normalize_filter_names(names: &[String]) -> Result<Vec<String>> {
    let mut out = Vec::with_capacity(names.len());
    for name in names {
        check_cancelled()?;
        if name.split(['/', '\\']).any(|segment| segment == "..") {
            return Err(ArchiveError::invalid(format!("invalid entry name: {name}")));
        }
        let clean = sanitize_entry_name(name)?;
        out.push(clean.trim_end_matches('/').to_string());
    }
    // Selections are sets. Keep one sorted list for bounded prefix lookups,
    // rather than formatting every selected path again for every archive entry.
    out.sort_unstable();
    out.dedup();
    check_cancelled()?;
    Ok(out)
}

fn normalize_entry_for_filter(entry: &str) -> String {
    if let Ok(clean) = sanitize_entry_name(entry) {
        return clean.trim_end_matches('/').to_string();
    }
    let normalized = entry.replace('\\', "/");
    let mut s = normalized.as_str();
    loop {
        if let Some(rest) = s.strip_prefix("./") {
            s = rest;
        } else if let Some(rest) = s.strip_prefix('/') {
            s = rest;
        } else {
            break;
        }
    }
    s.trim_end_matches('/').to_string()
}

/// Require the sorted, deduplicated output of [normalize_filter_names].
/// Match full path components only; selecting "album" must not include "album2".
pub(crate) fn filter_matches(entry: &str, filters: &[String]) -> bool {
    let entry = normalize_entry_for_filter(entry);
    let selected = |name: &str| {
        !name.is_empty() && filters.binary_search_by(|s| s.as_str().cmp(name)).is_ok()
    };
    selected(&entry) || entry.match_indices('/').any(|(end, _)| selected(&entry[..end]))
}

pub fn extract_filtered_with_limits(
    archive: &Path,
    format: Format,
    names: &[String],
    dest: &Path,
    limits: &Limits,
    password: &[u8],
) -> Result<()> {
    let filters = normalize_filter_names(names)?;
    if filters.is_empty() {
        return Ok(());
    }
    if password.is_empty() {
        return match format {
            Format::Zip => zip::extract_filtered(archive, dest, limits, &filters),
            Format::SevenZ => sevenz::extract_filtered(archive, dest, limits, &filters),
            f if f.is_tar() => tar::extract_filtered(archive, dest, f, limits, &filters),
            f if f.is_single_stream() => {
                single::extract_filtered(archive, dest, f, limits, &filters)
            }
            Format::Rar => rar::extract_filtered(archive, dest, limits, &filters),
            other => Err(ArchiveError::Unsupported(format!(
                "Filtered extraction of {} archives is not supported",
                other.label()
            ))),
        };
    }
    match format {
        Format::Zip => {
            zip::extract_filtered_with_password(archive, dest, limits, &filters, password)
        }
        Format::SevenZ => {
            let pw = std::str::from_utf8(password)
                .map_err(|_| ArchiveError::invalid("password is not valid UTF-8"))?;
            sevenz::extract_filtered_with_password(archive, dest, limits, &filters, pw)
        }
        Format::Rar => {
            let pw = std::str::from_utf8(password)
                .map_err(|_| ArchiveError::invalid("password is not valid UTF-8"))?;
            rar::extract_filtered_with_password(archive, dest, limits, &filters, pw)
        }
        other => reject_password(other, "extraction"),
    }
}

pub fn extract_filtered(
    archive: &Path,
    format: Format,
    names: &[String],
    dest: &Path,
) -> Result<()> {
    extract_filtered_with_limits(archive, format, names, dest, &Limits::default(), &[])
}

pub fn extract_filtered_with_password(
    archive: &Path,
    format: Format,
    names: &[String],
    dest: &Path,
    password: &[u8],
) -> Result<()> {
    extract_filtered_with_limits(archive, format, names, dest, &Limits::default(), password)
}

pub fn list_detailed_with_password(
    archive: &Path,
    format: Format,
    password: &str,
) -> Result<PreviewListing> {
    if password.is_empty() {
        return list_detailed(archive, format);
    }
    match format {
        Format::Zip => zip::list_detailed_with_password(archive, password.as_bytes()),
        Format::SevenZ => sevenz::list_detailed_with_password(archive, password),
        Format::Rar => rar::list_detailed_with_password(archive, password),
        other => reject_password(other, "listing"),
    }
}

pub fn test_archive_with_password(
    archive: &Path,
    format: Format,
    limits: &Limits,
    password: &str,
) -> Result<TestReport> {
    if password.is_empty() {
        return test_archive(archive, format, limits);
    }
    match format {
        Format::Zip => zip::test_with_password(archive, limits, password.as_bytes()),
        Format::SevenZ => sevenz::test_with_password(archive, limits, password),
        Format::Rar => rar::test_with_password(archive, limits, password),
        other => reject_password(other, "verification"),
    }
}

pub fn delete_entries(archive: &Path, format: Format, names: &[String]) -> Result<()> {
    match format {
        Format::Zip => zip::delete_entries(archive, names, None),
        f if f.is_tar() => tar::delete_entries(archive, f, names),
        Format::SevenZ => sevenz::delete_entries(archive, names),
        Format::Rar => Err(ArchiveError::Unsupported(
            "Editing RAR archives is not supported".to_string(),
        )),
        f if f.is_single_stream() => Err(ArchiveError::Unsupported(format!(
            "Editing {} archives is not supported",
            f.label()
        ))),
        other => Err(ArchiveError::Unsupported(format!(
            "Editing {} archives is not supported",
            other.label()
        ))),
    }
}

pub fn rename_entry(archive: &Path, format: Format, from: &str, to: &str) -> Result<()> {
    match format {
        Format::Zip => zip::rename_entry(archive, from, to, None),
        f if f.is_tar() => tar::rename_entry(archive, f, from, to),
        Format::SevenZ => sevenz::rename_entry(archive, from, to),
        Format::Rar => Err(ArchiveError::Unsupported(
            "Editing RAR archives is not supported".to_string(),
        )),
        f if f.is_single_stream() => Err(ArchiveError::Unsupported(format!(
            "Editing {} archives is not supported",
            f.label()
        ))),
        other => Err(ArchiveError::Unsupported(format!(
            "Editing {} archives is not supported",
            other.label()
        ))),
    }
}

pub fn add_files(
    archive: &Path,
    format: Format,
    sources: &[PathBuf],
    dest_dir: &str,
) -> Result<()> {
    match format {
        Format::Zip => zip::add_files(archive, sources, dest_dir, None),
        f if f.is_tar() => tar::add_files(archive, f, sources, dest_dir),
        Format::SevenZ => sevenz::add_files(archive, sources, dest_dir),
        Format::Rar => Err(ArchiveError::Unsupported(
            "Editing RAR archives is not supported".to_string(),
        )),
        f if f.is_single_stream() => Err(ArchiveError::Unsupported(format!(
            "Editing {} archives is not supported",
            f.label()
        ))),
        other => Err(ArchiveError::Unsupported(format!(
            "Editing {} archives is not supported",
            other.label()
        ))),
    }
}

fn edit_password(password: &[u8]) -> Option<&[u8]> {
    if password.is_empty() {
        None
    } else {
        Some(password)
    }
}

pub fn delete_entries_with_password(
    archive: &Path,
    format: Format,
    names: &[String],
    password: &[u8],
) -> Result<()> {
    match format {
        Format::Zip => zip::delete_entries(archive, names, edit_password(password)),
        f if f.is_tar() => Err(ArchiveError::Unsupported(format!(
            "Password-protected editing of {} archives is not supported",
            f.label()
        ))),
        Format::SevenZ => {
            let pw = std::str::from_utf8(password)
                .map_err(|_| ArchiveError::invalid("password is not valid UTF-8"))?;
            sevenz::delete_entries_with_password(archive, names, pw)
        }
        Format::Rar => Err(ArchiveError::Unsupported(
            "Editing RAR archives is not supported".to_string(),
        )),
        f if f.is_single_stream() => Err(ArchiveError::Unsupported(format!(
            "Editing {} archives is not supported",
            f.label()
        ))),
        other => Err(ArchiveError::Unsupported(format!(
            "Editing {} archives is not supported",
            other.label()
        ))),
    }
}

pub fn rename_entry_with_password(
    archive: &Path,
    format: Format,
    from: &str,
    to: &str,
    password: &[u8],
) -> Result<()> {
    match format {
        Format::Zip => zip::rename_entry(archive, from, to, edit_password(password)),
        f if f.is_tar() => Err(ArchiveError::Unsupported(format!(
            "Password-protected editing of {} archives is not supported",
            f.label()
        ))),
        Format::SevenZ => {
            let pw = std::str::from_utf8(password)
                .map_err(|_| ArchiveError::invalid("password is not valid UTF-8"))?;
            sevenz::rename_entry_with_password(archive, from, to, pw)
        }
        Format::Rar => Err(ArchiveError::Unsupported(
            "Editing RAR archives is not supported".to_string(),
        )),
        f if f.is_single_stream() => Err(ArchiveError::Unsupported(format!(
            "Editing {} archives is not supported",
            f.label()
        ))),
        other => Err(ArchiveError::Unsupported(format!(
            "Editing {} archives is not supported",
            other.label()
        ))),
    }
}

pub fn add_files_with_password(
    archive: &Path,
    format: Format,
    sources: &[PathBuf],
    dest_dir: &str,
    password: &[u8],
) -> Result<()> {
    match format {
        Format::Zip => zip::add_files(archive, sources, dest_dir, edit_password(password)),
        f if f.is_tar() => Err(ArchiveError::Unsupported(format!(
            "Password-protected editing of {} archives is not supported",
            f.label()
        ))),
        Format::SevenZ => {
            let pw = std::str::from_utf8(password)
                .map_err(|_| ArchiveError::invalid("password is not valid UTF-8"))?;
            sevenz::add_files_with_password(archive, sources, dest_dir, pw)
        }
        Format::Rar => Err(ArchiveError::Unsupported(
            "Editing RAR archives is not supported".to_string(),
        )),
        f if f.is_single_stream() => Err(ArchiveError::Unsupported(format!(
            "Editing {} archives is not supported",
            f.label()
        ))),
        other => Err(ArchiveError::Unsupported(format!(
            "Editing {} archives is not supported",
            other.label()
        ))),
    }
}

pub fn read_entry_bytes(
    archive: &Path,
    format: Format,
    entry_name: &str,
    password: &[u8],
    max_bytes: u64,
) -> Result<Vec<u8>> {
    let pw_bytes = edit_password(password);
    let pw_str = match pw_bytes {
        Some(p) => Some(
            std::str::from_utf8(p)
                .map_err(|_| ArchiveError::invalid("password is not valid UTF-8"))?,
        ),
        None => None,
    };
    match format {
        Format::Zip => zip::read_entry_bytes(archive, entry_name, pw_bytes, max_bytes),
        Format::SevenZ => sevenz::read_entry_bytes(archive, entry_name, pw_str, max_bytes),
        Format::Rar => rar::read_entry_bytes(archive, entry_name, pw_str, max_bytes),
        f if f.is_tar() => tar::read_entry_bytes(archive, f, entry_name, max_bytes),
        Format::Gzip | Format::Bzip2 | Format::Xz | Format::Zstd | Format::Lz4 => {
            single::read_entry_bytes(archive, format, entry_name, max_bytes)
        }
        other => Err(ArchiveError::Unsupported(format!(
            "reading entry bytes from {} is not supported",
            other.label()
        ))),
    }
}

pub fn read_entry_bytes_from_fd(
    fd: i32,
    entry_name: &str,
    password: &[u8],
    max_bytes: u64,
    name_hint: Option<&str>,
) -> Result<Vec<u8>> {
    let _hint = crate::io_util::NameHintGuard::new(name_hint.map(str::to_string));
    let pw_bytes = edit_password(password);
    let pw_str = match pw_bytes {
        Some(p) => Some(
            std::str::from_utf8(p)
                .map_err(|_| ArchiveError::invalid("password is not valid UTF-8"))?,
        ),
        None => None,
    };
    let limits = Limits::default();
    match prepare_fd_source(fd, name_hint, &limits)? {
        FdSource::Direct(file, format) => match format {
            Format::Zip => zip::read_entry_bytes_from_file(file, entry_name, pw_bytes, max_bytes),
            Format::SevenZ => {
                sevenz::read_entry_bytes_from_file(file, entry_name, pw_str, max_bytes)
            }
            f if f.is_tar() => tar::read_entry_bytes_from_file(file, f, entry_name, max_bytes),
            Format::Gzip | Format::Bzip2 | Format::Xz | Format::Zstd | Format::Lz4 => {
                single::read_entry_bytes_from_file(file, format, entry_name, max_bytes)
            }
            other => Err(ArchiveError::Unsupported(format!(
                "reading entry bytes from {} is not supported",
                other.label()
            ))),
        },
        FdSource::Spooled(tmp, format) => {
            read_entry_bytes(tmp.path(), format, entry_name, password, max_bytes)
        }
    }
}

pub fn update_entry_bytes_with_password(
    archive: &Path,
    format: Format,
    entry_name: &str,
    content: &[u8],
    password: &[u8],
) -> Result<()> {
    match format {
        Format::Zip => zip::update_entry_bytes(archive, entry_name, content, edit_password(password)),
        f if f.is_tar() => {
            if !password.is_empty() {
                return Err(ArchiveError::Unsupported(format!(
                    "Password-protected editing of {} archives is not supported",
                    f.label()
                )));
            }
            tar::update_entry_bytes(archive, f, entry_name, content)
        }
        Format::SevenZ => {
            let pw = if password.is_empty() {
                None
            } else {
                Some(
                    std::str::from_utf8(password)
                        .map_err(|_| ArchiveError::invalid("password is not valid UTF-8"))?,
                )
            };
            sevenz::update_entry_bytes(archive, entry_name, content, pw)
        }
        Format::Rar => Err(ArchiveError::Unsupported(
            "Editing RAR archives is not supported".to_string(),
        )),
        f if f.is_single_stream() => Err(ArchiveError::Unsupported(format!(
            "Editing {} archives is not supported",
            f.label()
        ))),
        other => Err(ArchiveError::Unsupported(format!(
            "Editing {} archives is not supported",
            other.label()
        ))),
    }
}

pub fn set_entry_meta(
    archive: &Path,
    format: Format,
    name: &str,
    modified_millis: Option<u64>,
    mode: Option<u32>,
    password: Option<&str>,
) -> Result<()> {
    if modified_millis.is_none() && mode.is_none() {
        return Ok(());
    }
    match format {
        Format::Zip => zip::set_entry_meta(
            archive,
            name,
            modified_millis,
            mode,
            password.map(str::as_bytes),
        ),
        f if f.is_tar() => tar::set_entry_meta(archive, f, name, modified_millis, mode),
        Format::Rar => Err(ArchiveError::Unsupported(format!(
            "{} archives do not support changing entry metadata",
            Format::Rar.label()
        ))),
        Format::SevenZ => sevenz::set_entry_meta(archive, name, modified_millis, mode, password),
        other => Err(ArchiveError::Unsupported(format!(
            "{} archives do not support changing entry metadata",
            other.label()
        ))),
    }
}

enum FdSource {
    Direct(fs::File, Format),
    Spooled(tempfile::NamedTempFile, Format),
}

fn prepare_fd_source(fd: i32, name_hint: Option<&str>, limits: &Limits) -> Result<FdSource> {
    use std::io::{Seek, SeekFrom};
    let mut file = crate::io_util::clone_raw_fd(fd)?;
    if file.seek(SeekFrom::Start(0)).is_ok() {
        let head = crate::io_util::read_head_from_reader(&mut file)?;
        let format = crate::format::detect_from_head(&head, name_hint)?;
        file.seek(SeekFrom::Start(0))?;
        if format == Format::Rar {
            let tmp = crate::io_util::spool_to_tempfile(&mut file, &[], limits)?;
            Ok(FdSource::Spooled(tmp, format))
        } else {
            Ok(FdSource::Direct(file, format))
        }
    } else {
        let head = crate::io_util::read_head_from_reader(&mut file)?;
        let format = crate::format::detect_from_head(&head, name_hint)?;
        let tmp = crate::io_util::spool_to_tempfile(&mut file, &head, limits)?;
        Ok(FdSource::Spooled(tmp, format))
    }
}

/// Extract an archive from a caller-owned raw file descriptor without re-opening
/// `/proc/self/fd/<N>`. Seekable non-RAR streams are read directly; pipes and
/// RAR archives are spooled to a bounded temporary file removed on drop.
pub fn extract_from_fd(
    fd: i32,
    dest: &Path,
    limits: &Limits,
    password: Option<&str>,
    name_hint: Option<&str>,
) -> Result<()> {
    let _hint = crate::io_util::NameHintGuard::new(name_hint.map(str::to_string));
    let pw = password.filter(|p| !p.is_empty());
    match prepare_fd_source(fd, name_hint, limits)? {
        FdSource::Direct(file, format) => match format {
            Format::Zip => zip::extract_from_file(file, dest, limits, pw.map(str::as_bytes)),
            Format::SevenZ => sevenz::extract_from_file(file, dest, limits, pw),
            f if f.is_tar() => {
                if pw.is_some() {
                    reject_password(f, "extraction")
                } else {
                    tar::extract_from_file(file, dest, f, limits)
                }
            }
            f if f.is_single_stream() => {
                if pw.is_some() {
                    reject_password(f, "extraction")
                } else {
                    single::extract_from_file(file, dest, f, limits)
                }
            }
            other => Err(ArchiveError::Unsupported(format!(
                "extraction of {} is not supported",
                other.label()
            ))),
        },
        FdSource::Spooled(tmp, format) => match pw {
            Some(p) => extract_with_password(tmp.path(), dest, format, limits, p),
            None => extract(tmp.path(), dest, format, limits),
        },
    }
}

/// List detailed archive entries from a caller-owned raw file descriptor.
pub fn list_detailed_from_fd(
    fd: i32,
    password: Option<&str>,
    name_hint: Option<&str>,
) -> Result<PreviewListing> {
    let _hint = crate::io_util::NameHintGuard::new(name_hint.map(str::to_string));
    let pw = password.filter(|p| !p.is_empty());
    let limits = Limits::default();
    match prepare_fd_source(fd, name_hint, &limits)? {
        FdSource::Direct(file, format) => match format {
            Format::Zip => zip::list_detailed_from_file(file, pw.map(str::as_bytes)),
            Format::SevenZ => sevenz::list_detailed_from_file(file, pw),
            f if f.is_tar() => {
                if pw.is_some() {
                    reject_password(f, "listing")
                } else {
                    tar::list_detailed_from_file(file, f)
                }
            }
            f if f.is_single_stream() => {
                if pw.is_some() {
                    reject_password(f, "listing")
                } else {
                    single::list_detailed_from_file(file, f)
                }
            }
            other => Err(ArchiveError::Unsupported(format!(
                "listing of {} is not supported",
                other.label()
            ))),
        },
        FdSource::Spooled(tmp, format) => match pw {
            Some(p) => list_detailed_with_password(tmp.path(), format, p),
            None => list_detailed(tmp.path(), format),
        },
    }
}

/// Verify archive integrity from a caller-owned raw file descriptor.
pub fn test_archive_from_fd(
    fd: i32,
    limits: &Limits,
    password: Option<&str>,
    name_hint: Option<&str>,
) -> Result<TestReport> {
    let _hint = crate::io_util::NameHintGuard::new(name_hint.map(str::to_string));
    let pw = password.filter(|p| !p.is_empty());
    match prepare_fd_source(fd, name_hint, limits)? {
        FdSource::Direct(file, format) => match format {
            Format::Zip => zip::test_from_file(file, limits, pw.map(str::as_bytes)),
            Format::SevenZ => sevenz::test_from_file(file, limits, pw),
            f if f.is_tar() => {
                if pw.is_some() {
                    reject_password(f, "verification")
                } else {
                    tar::test_from_file(file, f, limits)
                }
            }
            f if f.is_single_stream() => {
                if pw.is_some() {
                    reject_password(f, "verification")
                } else {
                    single::test_from_file(file, f, limits)
                }
            }
            other => Err(ArchiveError::Unsupported(format!(
                "verification of {} is not supported",
                other.label()
            ))),
        },
        FdSource::Spooled(tmp, format) => match pw {
            Some(p) => test_archive_with_password(tmp.path(), format, limits, p),
            None => test_archive(tmp.path(), format, limits),
        },
    }
}

/// Search archive text content from a caller-owned raw file descriptor.
pub fn search_content_from_fd(
    fd: i32,
    needle: &str,
    case_sensitive: bool,
    password: Option<&str>,
    max_bytes: u64,
    name_hint: Option<&str>,
) -> Result<Vec<ContentMatch>> {
    let _hint = crate::io_util::NameHintGuard::new(name_hint.map(str::to_string));
    let pw = password.filter(|p| !p.is_empty());
    let limits = Limits::default();
    match prepare_fd_source(fd, name_hint, &limits)? {
        FdSource::Direct(file, format) => match format {
            Format::Zip => {
                zip::search_content_from_file(file, needle, case_sensitive, pw.map(str::as_bytes), max_bytes)
            }
            Format::SevenZ => {
                sevenz::search_content_from_file(file, needle, case_sensitive, pw, max_bytes)
            }
            f if f.is_tar() => {
                tar::search_content_from_file(file, f, needle, case_sensitive, max_bytes)
            }
            f if f.is_single_stream() => {
                single::search_content_from_file(file, f, needle, case_sensitive, max_bytes)
            }
            other => Err(ArchiveError::Unsupported(format!(
                "content search of {} is not supported",
                other.label()
            ))),
        },
        FdSource::Spooled(tmp, format) => {
            search_content(tmp.path(), format, needle, case_sensitive, pw, max_bytes)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[cfg(unix)]
    #[test]
    fn collect_sources_excludes_archive_across_symlink_alias() {
        use std::os::unix::fs::symlink;

        let dir = tempdir().unwrap();
        let real_root = dir.path().join("real_root");
        let real_sub = real_root.join("sub");
        fs::create_dir_all(&real_sub).unwrap();
        fs::write(real_sub.join("keep.txt"), b"hello").unwrap();
        let real_archive = real_sub.join("out.zip");
        fs::write(&real_archive, b"archive-placeholder").unwrap();

        let alias_root = dir.path().join("alias_root");
        symlink(&real_root, &alias_root).unwrap();
        let alias_sub = alias_root.join("sub");
        let alias_archive = alias_sub.join("out.zip");

        // Source walked via symlink alias, archive excluded via canonical path.
        let entries_a =
            collect_sources(std::slice::from_ref(&alias_sub), &[real_archive.as_path()], &Limits::default())
                .unwrap();
        assert!(
            entries_a.iter().any(|e| e.name.ends_with("keep.txt")),
            "expected keep.txt in entries: {:?}",
            entries_a.iter().map(|e| &e.name).collect::<Vec<_>>()
        );
        assert!(
            entries_a.iter().all(|e| !e.name.ends_with("out.zip")),
            "archive must be excluded via canonical path when walking symlink alias: {:?}",
            entries_a.iter().map(|e| &e.name).collect::<Vec<_>>()
        );

        // Source walked via canonical path, archive excluded via symlink alias.
        let entries_b =
            collect_sources(std::slice::from_ref(&real_sub), &[alias_archive.as_path()], &Limits::default())
                .unwrap();
        assert!(entries_b.iter().any(|e| e.name.ends_with("keep.txt")));
        assert!(
            entries_b.iter().all(|e| !e.name.ends_with("out.zip")),
            "archive must be excluded via symlink alias when walking canonical path: {:?}",
            entries_b.iter().map(|e| &e.name).collect::<Vec<_>>()
        );

        // Direct file source via symlink alias excluded via canonical path.
        let entries_c = collect_sources(
            std::slice::from_ref(&alias_archive),
            &[real_archive.as_path()],
            &Limits::default(),
        )
        .unwrap();
        assert!(entries_c.is_empty(), "direct file source must be excluded across alias");
    }

    #[test]
    fn filter_matches_normalizes_dot_slash_and_backslashes() {
        let file_filter = normalize_filter_names(&["dir/file.txt".to_string()]).unwrap();
        let dir_filter = normalize_filter_names(&["dir".to_string()]).unwrap();

        assert!(filter_matches("./file.txt", &["file.txt".to_string()]));
        assert!(filter_matches("./dir/file.txt", &file_filter));
        assert!(filter_matches("./dir/file.txt", &dir_filter));
        assert!(filter_matches(".\\dir\\file.txt", &file_filter));
        assert!(filter_matches("dir\\file.txt", &file_filter));
        assert!(filter_matches("dir\\sub\\file.txt", &dir_filter));
        assert!(!filter_matches("dir\\other.txt", &file_filter));
        assert!(!filter_matches("./", &dir_filter));
        assert!(!filter_matches("dir2/file.txt", &dir_filter));
    }

    #[test]
    fn extract_filtered_tar_with_dot_slash_prefix() {
        let dir = tempdir().unwrap();
        let archive = dir.path().join("dot_slash.tar");
        {
            let file = fs::File::create(&archive).unwrap();
            let mut builder = ::tar::Builder::new(file);

            for (entry_name, data) in [
                ("./dir/file.txt", b"hello tar".as_slice()),
                ("./dir/other.txt", b"skip me".as_slice()),
            ] {
                let mut header = ::tar::Header::new_gnu();
                header.set_size(data.len() as u64);
                header.set_mode(0o644);
                header.set_cksum();
                builder.append_data(&mut header, entry_name, data).unwrap();
            }
            builder.finish().unwrap();
        }

        let out_file = dir.path().join("out_file");
        extract_filtered(&archive, Format::Tar, &["dir/file.txt".to_string()], &out_file).unwrap();
        assert_eq!(
            fs::read_to_string(out_file.join("dir/file.txt")).unwrap(),
            "hello tar"
        );
        assert!(!out_file.join("dir/other.txt").exists());

        let out_dir = dir.path().join("out_dir");
        extract_filtered(&archive, Format::Tar, &["dir".to_string()], &out_dir).unwrap();
        assert_eq!(
            fs::read_to_string(out_dir.join("dir/file.txt")).unwrap(),
            "hello tar"
        );
        assert_eq!(
            fs::read_to_string(out_dir.join("dir/other.txt")).unwrap(),
            "skip me"
        );
    }

    #[test]
    fn extract_filtered_zip_with_backslash_separators() {
        use std::io::Write;
        let dir = tempdir().unwrap();
        let archive = dir.path().join("windows_sep.zip");
        {
            let file = fs::File::create(&archive).unwrap();
            let mut writer = ::zip::ZipWriter::new(file);
            let opts = ::zip::write::SimpleFileOptions::default();

            writer.start_file("dir\\file.txt", opts).unwrap();
            writer.write_all(b"hello zip").unwrap();

            writer.start_file("dir\\other.txt", opts).unwrap();
            writer.write_all(b"skip me").unwrap();

            writer.finish().unwrap();
        }

        let out_file = dir.path().join("out_file");
        extract_filtered(&archive, Format::Zip, &["dir/file.txt".to_string()], &out_file).unwrap();
        assert_eq!(
            fs::read_to_string(out_file.join("dir/file.txt")).unwrap(),
            "hello zip"
        );
        assert!(!out_file.join("dir/other.txt").exists());

        let out_dir = dir.path().join("out_dir");
        extract_filtered(&archive, Format::Zip, &["dir".to_string()], &out_dir).unwrap();
        assert_eq!(
            fs::read_to_string(out_dir.join("dir/file.txt")).unwrap(),
            "hello zip"
        );
        assert_eq!(
            fs::read_to_string(out_dir.join("dir/other.txt")).unwrap(),
            "skip me"
        );
    }

    #[test]
    fn read_and_update_encrypted_7z_in_memory_preserves_encryption_and_siblings() {
        let dir = tempdir().unwrap();
        let src = dir.path().join("src");
        fs::create_dir_all(&src).unwrap();
        fs::write(src.join("notes.md"), b"# Hello\ninitial").unwrap();
        fs::write(src.join("keep.json"), br#"{"ok":true}"#).unwrap();

        let archive = dir.path().join("secret.7z");
        let pw = b"s3cret-pass";
        let opts = CompressionOptions {
            encrypt_header: true,
            ..CompressionOptions::default()
        };
        compress_with_password(
            &[src.join("notes.md"), src.join("keep.json")],
            &archive,
            Format::SevenZ,
            &Limits::default(),
            "s3cret-pass",
            &opts,
        )
        .unwrap();

        let original = read_entry_bytes(&archive, Format::SevenZ, "notes.md", pw, 1024 * 1024).unwrap();
        assert_eq!(original, b"# Hello\ninitial");

        // Wrong password fails on both read and update without touching archive.
        assert!(read_entry_bytes(&archive, Format::SevenZ, "notes.md", b"wrong", 1024 * 1024).is_err());
        assert!(update_entry_bytes_with_password(
            &archive,
            Format::SevenZ,
            "notes.md",
            b"corrupt",
            b"wrong"
        )
        .is_err());

        // Update in-memory with correct password.
        update_entry_bytes_with_password(
            &archive,
            Format::SevenZ,
            "notes.md",
            b"# Hello\nupdated in memory",
            pw,
        )
        .unwrap();

        // Still requires password (encryption preserved!).
        assert!(list_detailed(&archive, Format::SevenZ).is_err());
        let updated = read_entry_bytes(&archive, Format::SevenZ, "notes.md", pw, 1024 * 1024).unwrap();
        assert_eq!(updated, b"# Hello\nupdated in memory");
        let sibling = read_entry_bytes(&archive, Format::SevenZ, "keep.json", pw, 1024 * 1024).unwrap();
        assert_eq!(sibling, br#"{"ok":true}"#);
    }

    #[test]
    fn read_and_update_encrypted_zip_and_targz_in_memory() {
        let dir = tempdir().unwrap();
        let src = dir.path().join("src");
        fs::create_dir_all(&src).unwrap();
        fs::write(src.join("doc.tex"), b"\\section{Init}").unwrap();
        fs::write(src.join("other.txt"), b"keep").unwrap();

        let zip_path = dir.path().join("enc.zip");
        let pw = b"zip-pass";
        compress_with_password(
            &[src.join("doc.tex"), src.join("other.txt")],
            &zip_path,
            Format::Zip,
            &Limits::default(),
            "zip-pass",
            &CompressionOptions::default(),
        )
        .unwrap();

        update_entry_bytes_with_password(
            &zip_path,
            Format::Zip,
            "doc.tex",
            b"\\section{Updated}",
            pw,
        )
        .unwrap();
        assert_eq!(
            read_entry_bytes(&zip_path, Format::Zip, "doc.tex", pw, 1024 * 1024).unwrap(),
            b"\\section{Updated}"
        );
        assert_eq!(
            read_entry_bytes(&zip_path, Format::Zip, "other.txt", pw, 1024 * 1024).unwrap(),
            b"keep"
        );

        let tar_path = dir.path().join("bundle.tar.gz");
        compress(
            &[src.join("doc.tex"), src.join("other.txt")],
            &tar_path,
            Format::TarGz,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();
        update_entry_bytes_with_password(
            &tar_path,
            Format::TarGz,
            "doc.tex",
            b"\\section{TarUpdated}",
            b"",
        )
        .unwrap();
        assert_eq!(
            read_entry_bytes(&tar_path, Format::TarGz, "doc.tex", b"", 1024 * 1024).unwrap(),
            b"\\section{TarUpdated}"
        );
        assert_eq!(
            read_entry_bytes(&tar_path, Format::TarGz, "other.txt", b"", 1024 * 1024).unwrap(),
            b"keep"
        );
    }

    #[test]
    fn read_entry_bytes_fd_limits_empty_7z_unencrypted_header_and_mode_preservation() {
        use std::os::fd::AsRawFd;
        use std::os::unix::fs::PermissionsExt;

        let dir = tempdir().unwrap();
        let src = dir.path().join("src");
        fs::create_dir_all(&src).unwrap();
        let script = src.join("run.sh");
        fs::write(&script, b"#!/bin/sh\necho hi\n").unwrap();
        fs::set_permissions(&script, fs::Permissions::from_mode(0o755)).unwrap();
        fs::write(src.join("empty.txt"), b"").unwrap();
        fs::write(src.join("exact.txt"), b"12345").unwrap();

        // 1. Zip: FD read, empty file, exact max_bytes boundary, >128KB update, and unix_mode preservation
        let zip_path = dir.path().join("test.zip");
        compress(
            &[script.clone(), src.join("empty.txt"), src.join("exact.txt")],
            &zip_path,
            Format::Zip,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();
        let f = fs::File::open(&zip_path).unwrap();
        assert_eq!(
            read_entry_bytes_from_fd(f.as_raw_fd(), "empty.txt", b"", 1024, Some("test.zip")).unwrap(),
            b""
        );
        assert_eq!(
            read_entry_bytes_from_fd(f.as_raw_fd(), "exact.txt", b"", 5, Some("test.zip")).unwrap(),
            b"12345"
        );
        let err = read_entry_bytes_from_fd(f.as_raw_fd(), "exact.txt", b"", 4, Some("test.zip")).unwrap_err();
        assert!(err.to_string().contains("max"), "unexpected error: {err}");
        drop(f);

        set_entry_meta(&zip_path, Format::Zip, "run.sh", None, Some(0o755), None).unwrap();
        let large_payload = vec![b'A'; 150_000];
        update_entry_bytes_with_password(&zip_path, Format::Zip, "run.sh", &large_payload, b"").unwrap();
        assert_eq!(
            read_entry_bytes(&zip_path, Format::Zip, "run.sh", b"", 256 * 1024).unwrap(),
            large_payload
        );
        let zip_listing = list_detailed(&zip_path, Format::Zip).unwrap();
        let sh_entry = zip_listing.entries.iter().find(|e| e.name == "run.sh").unwrap();
        assert_eq!(sh_entry.mode & 0o777, 0o755);

        // 2. Tar: unix_mode preservation across update_entry_bytes
        let tar_path = dir.path().join("test.tar");
        compress(
            std::slice::from_ref(&script),
            &tar_path,
            Format::Tar,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();
        set_entry_meta(&tar_path, Format::Tar, "run.sh", None, Some(0o755), None).unwrap();
        update_entry_bytes_with_password(&tar_path, Format::Tar, "run.sh", b"#!/bin/sh\necho ok\n", b"").unwrap();
        let tar_listing = list_detailed(&tar_path, Format::Tar).unwrap();
        let tar_sh = tar_listing.entries.iter().find(|e| e.name == "run.sh").unwrap();
        assert_eq!(tar_sh.mode & 0o777, 0o755);

        // 3. 7z with encrypt_header = false without password -> PasswordRequired
        let sz_path = dir.path().join("plain_hdr.7z");
        let opts = CompressionOptions {
            level: Some(5),
            encrypt_header: false,
            ..CompressionOptions::default()
        };
        compress_with_password(
            &[src.join("exact.txt")],
            &sz_path,
            Format::SevenZ,
            &Limits::default(),
            "secret7z",
            &opts,
        )
        .unwrap();
        let err = read_entry_bytes(&sz_path, Format::SevenZ, "exact.txt", b"", 1024).unwrap_err();
        assert!(matches!(err, ArchiveError::PasswordRequired(_)));
        assert_eq!(
            read_entry_bytes(&sz_path, Format::SevenZ, "exact.txt", b"secret7z", 1024).unwrap(),
            b"12345"
        );
    }
}
