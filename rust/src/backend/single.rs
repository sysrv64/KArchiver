//! Single-stream compressor backend (gzip / bzip2 / xz / zstd / lz4).

use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Read, Write};
use std::path::{Path, PathBuf};

use bzip2::Compression as BzCompression;
use bzip2::read::MultiBzDecoder;
use bzip2::write::BzEncoder;
use flate2::Compression as GzCompression;
use flate2::read::MultiGzDecoder;
use flate2::write::GzEncoder;
use lz4_flex::frame::FrameEncoder;
use lzma_rust2::{XzOptions, XzReader, XzWriter};
use zstd::stream::read::Decoder as ZstdDecoder;
use zstd::stream::write::Encoder as ZstdEncoder;

use crate::backend::{
    CompressionOptions, ContentMatch, LevelScale, PreviewEntry, PreviewListing, TestFailure,
    TestReport,
};
use crate::content_search::Scanner;
use crate::error::{ArchiveError, Result, classify_io};
use crate::format::Format;
use crate::io_util::{
    AtomicFile, IO_BUF_CAP, LimitState, LimitedReader, Limits, PendingOutput, check_cancelled,
    fast_copy, finish_bufwriter, progress_reset, reject_symlink_ancestors, safe_join,
    worker_threads,
};

mod lz4;
pub(super) use lz4::open as open_lz4;

const XZ_DEFAULT_PRESET: u32 = 6;
const ZSTD_DEFAULT_LEVEL: i32 = 3;

fn gz_compression(options: &CompressionOptions) -> GzCompression {
    match options.level_for(LevelScale::Deflate) {
        Some(level) => GzCompression::new(level as u32),
        None => GzCompression::default(),
    }
}

fn bz2_compression(options: &CompressionOptions) -> BzCompression {
    match options.level_for(LevelScale::Bzip2) {
        Some(level) => BzCompression::new(level as u32),
        None => BzCompression::default(),
    }
}

fn xz_options(options: &CompressionOptions) -> XzOptions {
    match options.level_for(LevelScale::Lzma) {
        Some(level) => XzOptions::with_preset(level as u32),
        None => XzOptions::with_preset(XZ_DEFAULT_PRESET),
    }
}

fn zstd_level(options: &CompressionOptions) -> i32 {
    options
        .level_for(LevelScale::Zstd)
        .unwrap_or(ZSTD_DEFAULT_LEVEL)
}

/// Compress a single regular file as a raw compressed stream.
pub fn compress(
    sources: &[PathBuf],
    dest: &Path,
    format: Format,
    limits: &Limits,
    options: &CompressionOptions,
) -> Result<()> {
    if sources.len() != 1 {
        return Err(ArchiveError::invalid(
            "single-stream formats require exactly one source file",
        ));
    }
    let src = &sources[0];
    let md = fs::symlink_metadata(src)?;
    if !md.is_file() || md.file_type().is_symlink() {
        return Err(ArchiveError::invalid(
            "single-stream source must be a regular file",
        ));
    }
    if md.len() > limits.max_entry_size || md.len() > limits.max_total_size {
        return Err(ArchiveError::limit(
            "source file exceeds configured size limits",
        ));
    }

    let name = src
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .ok_or_else(|| ArchiveError::invalid("source has no file name"))?;

    let af = AtomicFile::new(dest)?;
    let out = File::options()
        .write(true)
        .create_new(true)
        .open(af.path())?;
    let mut state = LimitState::new(limits);
    state.begin_entry(&name, Some(md.len()))?;
    progress_reset(md.len());
    check_cancelled()?;
    let allowance = state.allowance(Some(md.len()));
    let mut limited = LimitedReader::new(
        BufReader::with_capacity(IO_BUF_CAP, File::open(src)?),
        allowance,
    );
    let buf = BufWriter::with_capacity(IO_BUF_CAP, out);

    match format {
        Format::Gzip => {
            let mut enc = GzEncoder::new(buf, gz_compression(options));
            fast_copy(&mut limited, &mut enc).map_err(classify_io)?;
            finish_bufwriter(enc.finish()?)?;
        }
        Format::Bzip2 => {
            let mut enc = BzEncoder::new(buf, bz2_compression(options));
            fast_copy(&mut limited, &mut enc).map_err(classify_io)?;
            finish_bufwriter(enc.finish()?)?;
        }
        Format::Xz => {
            let mut enc = XzWriter::new(buf, xz_options(options))?;
            fast_copy(&mut limited, &mut enc).map_err(classify_io)?;
            finish_bufwriter(enc.finish()?)?;
        }
        Format::Zstd => {
            let level = zstd_level(options);
            let mut enc = ZstdEncoder::new(buf, level)?;
            // At levels 21–22 the streaming libzstd defaults can exceed
            // KArchiver's strictest existing 32 MiB reader window.
            // Preserve the requested level while bounding back-references.
            if level > 20 {
                enc.window_log(25)?;
            }
            // Include the standard frame content checksum; otherwise a valid raw
            // block with changed bytes can silently decode without an integrity error.
            enc.include_checksum(true)?;
            let _ = enc.multithread(worker_threads());
            fast_copy(&mut limited, &mut enc).map_err(classify_io)?;
            finish_bufwriter(enc.finish()?)?;
        }
        Format::Lz4 => {
            let mut enc = FrameEncoder::new(buf);
            fast_copy(&mut limited, &mut enc).map_err(classify_io)?;
            let inner = enc.finish().map_err(ArchiveError::backend)?;
            finish_bufwriter(inner)?;
        }
        other => {
            return Err(ArchiveError::Unsupported(format!(
                "{} is not a single-stream format",
                other.label()
            )));
        }
    }

    state.finish_entry(&name, Some(md.len()), limited.count())?;
    af.commit()
}

fn open_decoder_from_file(file: File, format: Format) -> Result<Box<dyn Read>> {
    open_decoder_source(file, format, false)
}

fn open_decoder_source<R: Read + 'static>(
    source: R,
    format: Format,
    isolated: bool,
) -> Result<Box<dyn Read>> {
    let buffered = BufReader::with_capacity(IO_BUF_CAP, source);
    let reader: Box<dyn Read> = match format {
        Format::Gzip => Box::new(crate::io_util::FuseErrorReader::new(MultiGzDecoder::new(
            buffered,
        ))),
        Format::Bzip2 => Box::new(crate::io_util::FuseErrorReader::new(MultiBzDecoder::new(
            buffered,
        ))),
        Format::Xz => Box::new(crate::io_util::FuseErrorReader::new(
            XzReader::new_mem_limit(
                buffered,
                true,
                if isolated {
                    crate::io_util::XZ_MAX_DECODER_KIB.min(64 * 1024)
                } else {
                    crate::io_util::XZ_MAX_DECODER_KIB
                },
            ),
        )),
        Format::Zstd => {
            let mut decoder = ZstdDecoder::new(buffered)?;
            if isolated {
                decoder.window_log_max(26)?;
            }
            Box::new(crate::io_util::FuseErrorReader::new(decoder))
        }
        Format::Lz4 => Box::new(crate::io_util::FuseErrorReader::new(open_lz4(buffered)?)),
        other => {
            return Err(ArchiveError::Unsupported(format!(
                "{} is not a single-stream format",
                other.label()
            )));
        }
    };
    Ok(reader)
}

fn open_decoder(archive: &Path, format: Format) -> Result<Box<dyn Read>> {
    open_decoder_from_file(File::open(archive)?, format)
}

fn output_name_opt(archive: Option<&Path>) -> Result<String> {
    let hint = crate::io_util::current_name_hint();
    let effective: Option<&Path> = hint.as_deref().map(Path::new).or(archive);
    let stem = effective
        .and_then(|p| p.file_stem())
        .map(|s| s.to_string_lossy().into_owned())
        .filter(|s| !s.is_empty())
        .ok_or_else(|| ArchiveError::invalid("archive has no usable file name"))?;
    crate::io_util::sanitize_entry_name(&stem)
}

fn output_name(archive: &Path) -> Result<String> {
    output_name_opt(Some(archive))
}

fn extract_with_reader(
    reader: Box<dyn Read>,
    name: String,
    compressed: u64,
    dest: &Path,
    limits: &Limits,
    source_guard: &crate::io_util::ArchiveSourceGuard,
) -> Result<()> {
    progress_reset(0);
    let dest_root = crate::io_util::prepare_extraction_root(dest)?;
    let out = safe_join(&dest_root, &name)?;
    source_guard.reject_overwrite(&out)?;
    reject_symlink_ancestors(&dest_root, &out)?;
    source_guard.reject_overwrite(&out)?;

    let mut state = LimitState::new(limits);
    state.begin_entry(&name, None)?;
    check_cancelled()?;
    let allowance = state.allowance(None).min(state.ratio_allowance(compressed));
    let mut limited = LimitedReader::new(reader, allowance);
    let (pending, file) = PendingOutput::new_under(&dest_root, &out)?;
    let mut writer = BufWriter::with_capacity(IO_BUF_CAP, file);
    fast_copy(&mut limited, &mut writer).map_err(classify_io)?;
    writer.flush()?;
    pending.set_metadata(writer.get_ref(), 0)?;
    drop(writer);
    let written = limited.count();
    state.check_ratio(&name, compressed, written)?;
    state.finish_entry(&name, None, written)?;
    pending.commit()?;
    dest_root.verify()
}

/// Decompress a single stream into `dest`.
pub fn extract(archive: &Path, dest: &Path, format: Format, limits: &Limits) -> Result<()> {
    let source_guard = crate::io_util::ArchiveSourceGuard::from_path(archive);
    let name = output_name(archive)?;
    let compressed = std::fs::metadata(archive).map(|m| m.len()).unwrap_or(0);
    let reader = open_decoder(archive, format)?;
    extract_with_reader(reader, name, compressed, dest, limits, &source_guard)
}

/// Decompress a single stream from an already-open [`File`] into `dest`.
pub fn extract_from_file(file: File, dest: &Path, format: Format, limits: &Limits) -> Result<()> {
    let source_guard = crate::io_util::ArchiveSourceGuard::from_file(&file);
    let name = output_name_opt(None)?;
    let compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let reader = open_decoder_from_file(file, format)?;
    extract_with_reader(reader, name, compressed, dest, limits, &source_guard)
}

pub fn extract_filtered(
    archive: &Path,
    dest: &Path,
    format: Format,
    limits: &Limits,
    names: &[String],
) -> Result<()> {
    let filters = crate::backend::normalize_filter_names(names)?;
    if filters.is_empty() {
        return Ok(());
    }
    let name = output_name(archive)?;
    if !crate::backend::filter_matches(&name, &filters) {
        return Ok(());
    }
    extract(archive, dest, format, limits)
}

/// A single-stream archive contains one logical file.
pub fn list(archive: &Path, _format: Format) -> Result<Vec<String>> {
    Ok(vec![output_name(archive)?])
}

pub fn list_detailed(archive: &Path, _format: Format) -> Result<PreviewListing> {
    check_cancelled()?;
    let name = output_name(archive)?;
    let md = std::fs::metadata(archive).ok();
    let size = md.as_ref().map(|m| m.len()).unwrap_or(0);
    let modified = md
        .as_ref()
        .and_then(|m| m.modified().ok())
        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    Ok(PreviewListing::new(vec![PreviewEntry {
        name,
        size,
        is_dir: false,
        encrypted: false,
        modified,
        mode: 0,
    }]))
}

pub fn list_detailed_from_file(file: File, _format: Format) -> Result<PreviewListing> {
    list_detailed_from_metadata(file.metadata().ok())
}

pub(crate) fn list_detailed_from_metadata(md: Option<std::fs::Metadata>) -> Result<PreviewListing> {
    check_cancelled()?;
    let name = output_name_opt(None)?;
    let size = md.as_ref().map(|m| m.len()).unwrap_or(0);
    let modified = md
        .as_ref()
        .and_then(|m| m.modified().ok())
        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    Ok(PreviewListing::new(vec![PreviewEntry {
        name,
        size,
        is_dir: false,
        encrypted: false,
        modified,
        mode: 0,
    }]))
}

fn search_content_with_reader(
    mut reader: Box<dyn Read>,
    name: String,
    needle: &str,
    case_sensitive: bool,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    let Some(mut scanner) = Scanner::new(needle, case_sensitive, max_bytes) else {
        return Ok(Vec::new());
    };
    crate::content_search::with_scan_buf(|buf| -> Result<()> {
        while !scanner.is_done() {
            check_cancelled()?;
            let n = scanner.read_chunk(&mut reader, buf)?;
            if n == 0 {
                break;
            }
            scanner.feed(&buf[..n]);
        }
        Ok(())
    })?;
    match scanner.finish() {
        Some(m) => Ok(vec![ContentMatch {
            name,
            line: m.line,
            snippet: m.snippet,
        }]),
        None => Ok(Vec::new()),
    }
}

pub fn read_entry_bytes(
    archive: &Path,
    format: Format,
    entry_name: &str,
    max_bytes: u64,
) -> Result<Vec<u8>> {
    let expected = output_name(archive)?;
    let target = crate::io_util::sanitize_entry_name(entry_name)?
        .trim_matches('/')
        .to_string();
    if target.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    if target != expected.trim_matches('/') {
        return Err(ArchiveError::invalid(format!("entry '{target}' not found")));
    }
    let compressed = std::fs::metadata(archive).map(|m| m.len()).unwrap_or(0);
    let reader = open_decoder(archive, format)?;
    read_entry_bytes_with_reader(reader, &expected, compressed, max_bytes, &Limits::default())
}

pub fn read_entry_bytes_from_file(
    file: File,
    format: Format,
    entry_name: &str,
    max_bytes: u64,
) -> Result<Vec<u8>> {
    let expected = output_name_opt(None)?;
    let target = crate::io_util::sanitize_entry_name(entry_name)?
        .trim_matches('/')
        .to_string();
    if target.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    if target != expected.trim_matches('/') {
        return Err(ArchiveError::invalid(format!("entry '{target}' not found")));
    }
    let compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let reader = open_decoder_from_file(file, format)?;
    read_entry_bytes_with_reader(reader, &expected, compressed, max_bytes, &Limits::default())
}

fn read_entry_bytes_with_reader(
    reader: Box<dyn Read>,
    name: &str,
    compressed: u64,
    max_bytes: u64,
    limits: &Limits,
) -> Result<Vec<u8>> {
    check_cancelled()?;
    let mut state = LimitState::new(limits);
    state.begin_entry(name, None)?;
    let allowance = state.allowance(None).min(state.ratio_allowance(compressed));
    let cap = max_bytes.min(allowance).saturating_add(1);
    let mut limited = LimitedReader::without_progress(reader, cap);
    let mut buf = Vec::new();
    fast_copy(&mut limited, &mut buf).map_err(classify_io)?;
    let read_bytes = limited.count();
    state.account_bytes(read_bytes)?;
    if compressed > 0 {
        state.check_ratio(name, compressed, read_bytes)?;
    }
    if (buf.len() as u64) > max_bytes {
        return Err(ArchiveError::limit(format!(
            "entry '{name}' exceeds max {max_bytes} bytes"
        )));
    }
    Ok(buf)
}

pub fn search_content(
    archive: &Path,
    format: Format,
    needle: &str,
    case_sensitive: bool,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    let name = output_name(archive)?;
    let reader = open_decoder(archive, format)?;
    search_content_with_reader(reader, name, needle, case_sensitive, max_bytes)
}

pub fn search_content_from_file(
    file: File,
    format: Format,
    needle: &str,
    case_sensitive: bool,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    let name = output_name_opt(None)?;
    let reader = open_decoder_from_file(file, format)?;
    search_content_with_reader(reader, name, needle, case_sensitive, max_bytes)
}

fn test_with_reader(
    reader: Box<dyn Read>,
    name: String,
    compressed: u64,
    limits: &Limits,
) -> Result<TestReport> {
    progress_reset(0);
    check_cancelled()?;
    let mut state = LimitState::new(limits);
    state.begin_entry(&name, None)?;
    check_cancelled()?;
    let allowance = state.allowance(None).min(state.ratio_allowance(compressed));
    let mut limited = LimitedReader::new(reader, allowance);
    let mut sink = io::sink();
    match fast_copy(&mut limited, &mut sink).map_err(classify_io) {
        Ok(_) => {
            let written = limited.count();
            match state
                .check_ratio(&name, compressed, written)
                .and_then(|()| state.finish_entry(&name, None, written))
            {
                Ok(()) => Ok(TestReport {
                    entries: 1,
                    total_size: written,
                    failures: Vec::new(),
                    password_required: false,
                }),
                Err(e) if e.is_fatal() => Err(e),
                Err(e) => Ok(TestReport {
                    entries: 1,
                    total_size: 0,
                    failures: vec![TestFailure {
                        name,
                        reason: e.to_string(),
                    }],
                    password_required: false,
                }),
            }
        }
        Err(e) if e.is_fatal() => Err(e),
        Err(e) => Ok(TestReport {
            entries: 1,
            total_size: 0,
            failures: vec![TestFailure {
                name,
                reason: e.to_string(),
            }],
            password_required: false,
        }),
    }
}

pub fn test(archive: &Path, format: Format, limits: &Limits) -> Result<TestReport> {
    let name = output_name(archive)?;
    let compressed = std::fs::metadata(archive).map(|m| m.len()).unwrap_or(0);
    let reader = open_decoder(archive, format)?;
    test_with_reader(reader, name, compressed, limits)
}

pub fn test_from_file(file: File, format: Format, limits: &Limits) -> Result<TestReport> {
    let name = output_name_opt(None)?;
    let compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    let reader = open_decoder_from_file(file, format)?;
    test_with_reader(reader, name, compressed, limits)
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn extract_isolated(
    file: super::inspection::InspectionReader,
    format: Format,
    spool: &mut super::inspection::transaction::Spool,
) -> Result<()> {
    let mut reader = open_decoder_source(file, format, true)?;
    spool.copy(&output_name_opt(None)?, 0, None, 0, &mut reader, None)
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn inspect_read_from_file(
    file: super::inspection::InspectionReader,
    format: Format,
    entry_name: &str,
    max_bytes: u64,
    limits: &Limits,
) -> Result<Vec<u8>> {
    let expected = output_name_opt(None)?;
    let target = crate::io_util::sanitize_entry_name(entry_name)?;
    if target.trim_matches('/') != expected.trim_matches('/') {
        return Err(ArchiveError::invalid("entry not found"));
    }
    let compressed = file.len();
    let reader = open_decoder_source(file, format, true)?;
    read_entry_bytes_with_reader(reader, &expected, compressed, max_bytes, limits)
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn inspect_test_from_file(
    file: super::inspection::InspectionReader,
    format: Format,
    limits: &Limits,
) -> Result<TestReport> {
    let name = output_name_opt(None)?;
    let compressed = file.len();
    let reader = open_decoder_source(file, format, true)?;
    test_with_reader(reader, name, compressed, limits)
}
