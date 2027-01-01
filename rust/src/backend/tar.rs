//! tar backend, with optional gzip / bzip2 / xz / zstd / lz4 wrapping.

use super::edit_target::EditTarget;
#[cfg(feature = "isolated-zip-inspection")]
use super::inspection::edit::Change;
use std::fs::File;
use std::io::{self, BufReader, BufWriter, Read, Write};
use std::path::{Component, Path, PathBuf};

use bzip2::Compression as BzCompression;
use bzip2::read::MultiBzDecoder;
use bzip2::write::BzEncoder;
use flate2::Compression as GzCompression;
use flate2::read::MultiGzDecoder;
use flate2::write::GzEncoder;
use lz4_flex::frame::{FrameDecoder, FrameEncoder};
use lzma_rust2::{XzOptions, XzReader, XzWriter};
use tar::{Archive, Builder, EntryType, Header};
use zstd::stream::read::Decoder as ZstdDecoder;
use zstd::stream::write::Encoder as ZstdEncoder;

use crate::backend::{
    CompressionOptions, ContentMatch, LevelScale, PreviewEntry, PreviewListing, SourceEntry,
    TestFailure, TestReport, collect_sources, push_test_failure,
};
use crate::content_search::{MAX_SEARCH_MATCHES, Scanner};
use crate::error::{ArchiveError, Result, classify_io};
use crate::format::Format;
use crate::io_util::{
    ArchiveSourceGuard, AtomicFile, CancelReader, FuseErrorReader, IO_BUF_CAP, LimitState,
    LimitedReader, Limits, PendingOutput, XZ_MAX_DECODER_KIB, check_cancelled, fast_copy,
    finish_bufwriter, limit_error, log_warn, progress_add, progress_reset,
    reject_symlink_ancestors, safe_join, sanitize_entry_name, worker_threads,
};

fn source_mtime(path: &Path) -> u64 {
    std::fs::metadata(path)
        .and_then(|md| md.modified())
        .ok()
        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn add_entry<W: Write>(
    builder: &mut Builder<W>,
    entry: &SourceEntry,
    state: &mut LimitState,
) -> Result<()> {
    check_cancelled()?;
    let mut header = Header::new_gnu();
    if entry.is_dir {
        header.set_entry_type(EntryType::Directory);
        header.set_mode(0o755);
        header.set_size(0);
        header.set_mtime(source_mtime(&entry.path));
        header.set_cksum();
        builder
            .append_data(&mut header, &entry.name, io::empty())
            .map_err(ArchiveError::backend)?;
        return Ok(());
    }

    header.set_entry_type(EntryType::Regular);
    header.set_mode(0o644);
    header.set_size(entry.size);
    header.set_mtime(source_mtime(&entry.path));
    header.set_cksum();

    state.begin_entry(&entry.name, Some(entry.size))?;
    let allowance = state.allowance(Some(entry.size));
    let reader = BufReader::with_capacity(IO_BUF_CAP, File::open(&entry.path)?);
    let mut limited = LimitedReader::new(reader, allowance);
    builder
        .append_data(&mut header, &entry.name, &mut limited)
        .map_err(ArchiveError::backend)?;
    state.finish_entry(&entry.name, Some(entry.size), limited.count())
}

fn flush_buf(writer: BufWriter<File>) -> Result<()> {
    finish_bufwriter(writer).map(|_| ())
}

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

/// Compress `sources` into a tar (optionally wrapped) at `dest`.
pub fn compress(
    sources: &[PathBuf],
    dest: &Path,
    format: Format,
    limits: &Limits,
    options: &CompressionOptions,
) -> Result<()> {
    let af = AtomicFile::new(dest)?;
    let entries = collect_sources(sources, &[dest, af.path()], limits)?;
    let mut state = LimitState::new(limits);
    let out = File::options()
        .write(true)
        .create_new(true)
        .open(af.path())?;
    let buf = BufWriter::with_capacity(IO_BUF_CAP, out);

    match format {
        Format::Tar => {
            let mut builder = Builder::new(buf);
            for e in &entries {
                check_cancelled()?;
                add_entry(&mut builder, e, &mut state)?;
            }
            let inner = builder.into_inner().map_err(ArchiveError::backend)?;
            flush_buf(inner)?;
        }
        Format::TarGz => {
            let enc = GzEncoder::new(buf, gz_compression(options));
            let mut builder = Builder::new(enc);
            for e in &entries {
                check_cancelled()?;
                add_entry(&mut builder, e, &mut state)?;
            }
            let enc = builder.into_inner().map_err(ArchiveError::backend)?;
            let inner = enc.finish()?;
            flush_buf(inner)?;
        }
        Format::TarBz2 => {
            let enc = BzEncoder::new(buf, bz2_compression(options));
            let mut builder = Builder::new(enc);
            for e in &entries {
                check_cancelled()?;
                add_entry(&mut builder, e, &mut state)?;
            }
            let enc = builder.into_inner().map_err(ArchiveError::backend)?;
            let inner = enc.finish()?;
            flush_buf(inner)?;
        }
        Format::TarXz => {
            let enc = XzWriter::new(buf, xz_options(options))?;
            let mut builder = Builder::new(enc);
            for e in &entries {
                check_cancelled()?;
                add_entry(&mut builder, e, &mut state)?;
            }
            let enc = builder.into_inner().map_err(ArchiveError::backend)?;
            let inner = enc.finish()?;
            flush_buf(inner)?;
        }
        Format::TarZst => {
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
            let mut builder = Builder::new(enc);
            for e in &entries {
                check_cancelled()?;
                add_entry(&mut builder, e, &mut state)?;
            }
            let enc = builder.into_inner().map_err(ArchiveError::backend)?;
            let inner = enc.finish()?;
            flush_buf(inner)?;
        }
        Format::TarLz4 => {
            let enc = FrameEncoder::new(buf);
            let mut builder = Builder::new(enc);
            for e in &entries {
                check_cancelled()?;
                add_entry(&mut builder, e, &mut state)?;
            }
            let enc = builder.into_inner().map_err(ArchiveError::backend)?;
            let inner = enc.finish().map_err(ArchiveError::backend)?;
            flush_buf(inner)?;
        }
        other => {
            return Err(ArchiveError::Unsupported(format!(
                "{} is not a tar format",
                other.label()
            )));
        }
    }

    af.commit()
}

/// A sequential wrapper is one indivisible unit. Decode exactly one data frame
/// and refuse trailing bytes, including a second frame which may hold more data.
pub(crate) fn decode_molt_tar(input: &[u8], codec: i32) -> Option<Vec<u8>> {
    const MAX: usize = 8 * 1024 * 1024;
    if input.is_empty() || input.len() > MAX {
        return None;
    }

    fn bounded(reader: &mut impl Read) -> Option<Vec<u8>> {
        let mut bytes = Vec::new();
        reader.take(MAX as u64 + 1).read_to_end(&mut bytes).ok()?;
        (bytes.len() <= MAX).then_some(bytes)
    }

    // FrameDecoder treats EOF before the LZ4 end marker as a clean stop.
    // Require a real frame terminator, including its checksum when present.
    struct CompleteFrame<'a>(&'a [u8]);
    impl Read for CompleteFrame<'_> {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            if self.0.is_empty() && !buf.is_empty() {
                return Err(io::ErrorKind::InvalidData.into());
            }
            self.0.read(buf)
        }
    }

    let (output, rest) = match codec {
        1 => {
            let mut reader = flate2::bufread::GzDecoder::new(input);
            (bounded(&mut reader)?, reader.into_inner())
        }
        2 => {
            let mut reader = bzip2::bufread::BzDecoder::new(input);
            (bounded(&mut reader)?, reader.into_inner())
        }
        3 => {
            let mut reader = XzReader::new_mem_limit(input, false, 32 * 1024);
            (bounded(&mut reader)?, reader.into_inner())
        }
        4 if input.starts_with(&[0x28, 0xb5, 0x2f, 0xfd]) => {
            let mut reader = ZstdDecoder::with_buffer(input).ok()?.single_frame();
            reader.window_log_max(25).ok()?;
            (bounded(&mut reader)?, reader.into_inner())
        }
        5 if input.starts_with(&[4, 34, 77, 24]) => {
            let mut reader = FrameDecoder::new(CompleteFrame(input));
            (bounded(&mut reader)?, reader.into_inner().0)
        }
        _ => return None,
    };
    rest.is_empty().then_some(output)
}

fn open_tar_reader_from_file(file: File, format: Format) -> Result<Box<dyn Read>> {
    open_tar_reader_source(file, format, false)
}

fn open_tar_reader_source<R: Read + 'static>(
    source: R,
    format: Format,
    isolated: bool,
) -> Result<Box<dyn Read>> {
    let buffered = BufReader::with_capacity(IO_BUF_CAP, source);
    let reader: Box<dyn Read> = match format {
        Format::Tar => Box::new(buffered),
        Format::TarGz => Box::new(FuseErrorReader::new(MultiGzDecoder::new(buffered))),
        Format::TarBz2 => Box::new(FuseErrorReader::new(MultiBzDecoder::new(buffered))),
        Format::TarXz => Box::new(FuseErrorReader::new(XzReader::new_mem_limit(
            buffered,
            true,
            if isolated {
                XZ_MAX_DECODER_KIB.min(64 * 1024)
            } else {
                XZ_MAX_DECODER_KIB
            },
        ))),
        Format::TarZst => {
            let mut decoder = ZstdDecoder::new(buffered)?;
            if isolated {
                decoder.window_log_max(26)?;
            }
            Box::new(FuseErrorReader::new(decoder))
        }
        Format::TarLz4 => Box::new(FuseErrorReader::new(super::single::open_lz4(buffered)?)),
        other => {
            return Err(ArchiveError::Unsupported(format!(
                "{} is not a tar format",
                other.label()
            )));
        }
    };
    Ok(reader)
}

fn open_tar_reader(archive: &Path, format: Format) -> Result<Box<dyn Read>> {
    open_tar_reader_from_file(File::open(archive)?, format)
}

const MAX_TAR_EXT_HEADER_BYTES: u64 = 1024 * 1024;

fn parse_tar_header_size(field: &[u8]) -> Option<u64> {
    if field.first().is_some_and(|b| b & 0x80 != 0) {
        // GNU base-256 encoding (only non-negative sizes supported here).
        if field.first().is_some_and(|b| b & 0x40 != 0) {
            return None;
        }
        let mut val: u64 = 0;
        for (i, &b) in field.iter().enumerate() {
            let byte = if i == 0 { b & 0x7f } else { b };
            val = val.checked_shl(8)?.checked_add(u64::from(byte))?;
        }
        return Some(val);
    }
    let s = std::str::from_utf8(field)
        .ok()?
        .trim_matches(|c: char| c == '\0' || c == ' ');
    if s.is_empty() {
        return Some(0);
    }
    u64::from_str_radix(s, 8).ok()
}

/// Inspects 512-byte TAR block boundaries and rejects oversized GNU LongName
/// (`'L'`), GNU LongLink (`'K'`), PAX (`'x'`), or global PAX (`'g'`) extension
/// headers before `tar::Archive::entries()` allocates a `Vec<u8>` via `read_to_end`.
struct TarExtHeaderGuard<R> {
    inner: R,
    header_buf: [u8; 512],
    header_filled: usize,
    header_pos: usize,
    header_ready: bool,
    payload_remaining: u64,
}

impl<R> TarExtHeaderGuard<R> {
    fn new(inner: R) -> Self {
        Self {
            inner,
            header_buf: [0u8; 512],
            header_filled: 0,
            header_pos: 0,
            header_ready: false,
            payload_remaining: 0,
        }
    }
}

impl<R: Read> Read for TarExtHeaderGuard<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        loop {
            if self.header_ready {
                let avail = self.header_filled - self.header_pos;
                let n = buf.len().min(avail);
                buf[..n].copy_from_slice(&self.header_buf[self.header_pos..self.header_pos + n]);
                self.header_pos += n;
                if self.header_pos == self.header_filled {
                    self.header_ready = false;
                    self.header_filled = 0;
                    self.header_pos = 0;
                }
                return Ok(n);
            }
            if self.payload_remaining > 0 {
                let want = buf
                    .len()
                    .min(self.payload_remaining.min(usize::MAX as u64) as usize);
                let n = self.inner.read(&mut buf[..want])?;
                self.payload_remaining = self.payload_remaining.saturating_sub(n as u64);
                return Ok(n);
            }
            let n = match self
                .inner
                .read(&mut self.header_buf[self.header_filled..512])
            {
                Ok(n) => n,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e),
            };
            if n == 0 {
                if self.header_filled == 0 {
                    return Ok(0);
                }
                self.header_pos = 0;
                self.header_ready = true;
                continue;
            }
            self.header_filled += n;
            if self.header_filled == 512 {
                let all_zero = self.header_buf.iter().all(|&b| b == 0);
                if !all_zero {
                    let typeflag = self.header_buf[156];
                    if let Some(size) = parse_tar_header_size(&self.header_buf[124..136]) {
                        if matches!(typeflag, b'L' | b'K' | b'x' | b'g')
                            && size > MAX_TAR_EXT_HEADER_BYTES
                        {
                            return Err(limit_error());
                        }
                        self.payload_remaining = size
                            .checked_add(511)
                            .map(|v| (v / 512) * 512)
                            .unwrap_or(u64::MAX);
                    }
                }
                self.header_pos = 0;
                self.header_ready = true;
            }
        }
    }
}

/// Wrap the outer decompressed TAR stream with cancellation + a stream-level
/// byte budget bounded by `limits.max_total_size`, `limits.read_budget`, and
/// `ratio_allowance` (plus bounded 512-byte TAR header framing slack) so
/// skipped entries and giant PAX/GNU headers (`'L'`/`'x'`) cannot bypass
/// `LimitState` or OOM before `extract_entry`.
fn wrap_outer_stream(
    reader: Box<dyn Read>,
    archive_compressed: u64,
    limits: &Limits,
) -> Box<dyn Read> {
    let ratio_budget = if archive_compressed > 0 {
        LimitState::new(limits).ratio_allowance(archive_compressed)
    } else {
        u64::MAX
    };
    let base_budget = limits
        .max_total_size
        .min(limits.read_budget)
        .min(ratio_budget);
    let header_slack = (base_budget / 4).clamp(4096, 16 * 1024 * 1024);
    let outer_limit = base_budget.saturating_add(header_slack);
    Box::new(LimitedReader::without_progress(
        CancelReader::new(TarExtHeaderGuard::new(reader)),
        outer_limit,
    ))
}

fn link_or_copy(
    root: &crate::io_util::ExtractionRoot,
    target: &Path,
    out: &Path,
    name: &str,
    state: &mut LimitState,
    archive_compressed: u64,
) -> Result<()> {
    check_cancelled()?;
    if let Ok(out_md) = std::fs::symlink_metadata(out)
        && out_md.file_type().is_symlink()
    {
        return Err(ArchiveError::security(format!(
            "refusing to overwrite symlink with hardlink: {}",
            out.display()
        )));
    }
    let target_md = match std::fs::symlink_metadata(target) {
        Ok(md) if md.file_type().is_symlink() => {
            return Err(ArchiveError::security(format!(
                "refusing hardlink to symlink: {}",
                target.display()
            )));
        }
        Ok(md) if !md.is_file() => {
            log_warn(format!(
                "skipping hardlink {}: target is not a regular file",
                out.display()
            ));
            return Ok(());
        }
        Ok(md) => md,
        Err(e) => {
            log_warn(format!(
                "skipping hardlink {}: target unavailable ({e})",
                out.display()
            ));
            return Ok(());
        }
    };
    match crate::io_util::create_checked_hardlink(root, target, out, &target_md) {
        Ok(()) => Ok(()),
        Err(link_err) if link_err.is_fatal() => Err(link_err),
        Err(link_err) => {
            let src_file = match crate::io_util::open_checked_hardlink_source(root, target) {
                Ok(f) => f,
                Err(copy_err) if copy_err.is_fatal() => return Err(copy_err),
                Err(copy_err) => {
                    log_warn(format!(
                        "skipping hardlink {}: {link_err} (open failed: {copy_err})",
                        out.display()
                    ));
                    return Ok(());
                }
            };
            let opened_md = src_file.metadata()?;
            #[cfg(unix)]
            {
                use std::os::unix::fs::MetadataExt;
                if opened_md.dev() != target_md.dev() || opened_md.ino() != target_md.ino() {
                    return Err(ArchiveError::security(format!(
                        "hardlink target changed during open: {}",
                        target.display()
                    )));
                }
            }
            #[cfg(not(unix))]
            let _ = &target_md;

            let src_len = opened_md.len();
            state.check_entry_size(name, src_len)?;
            if archive_compressed > 0 {
                state.check_ratio(
                    name,
                    archive_compressed,
                    state.total_out().saturating_add(src_len),
                )?;
            }
            let ratio_rem = if archive_compressed > 0 {
                state
                    .ratio_allowance(archive_compressed)
                    .saturating_sub(state.total_out())
            } else {
                u64::MAX
            };
            let allowance = state.allowance(Some(src_len)).min(ratio_rem);

            let (pending, dst_file) = PendingOutput::new_under(root, out)?;
            {
                let mut writer = BufWriter::with_capacity(IO_BUF_CAP, dst_file);
                let mut limited = LimitedReader::new(CancelReader::new(src_file), allowance);
                match fast_copy(&mut limited, &mut writer).map_err(classify_io) {
                    Ok(_) => {}
                    Err(copy_err) if copy_err.is_fatal() => {
                        let _ = state.account_bytes(limited.count());
                        return Err(copy_err);
                    }
                    Err(copy_err) => {
                        let _ = state.account_bytes(limited.count());
                        drop(writer);
                        log_warn(format!(
                            "skipping hardlink {}: {link_err} (copy failed: {copy_err})",
                            out.display()
                        ));
                        return Ok(());
                    }
                }
                writer.flush()?;
                pending.set_metadata(writer.get_ref(), 0)?;
                drop(writer);
                let written = limited.count();
                if archive_compressed > 0 {
                    state.check_ratio(
                        name,
                        archive_compressed,
                        state.total_out().saturating_add(written),
                    )?;
                }
                state.finish_entry(name, Some(src_len), written)?;
            }
            pending.commit()
        }
    }
}

fn extract_entry<R: Read>(
    entry: &mut tar::Entry<'_, R>,
    root: &crate::io_util::ExtractionRoot,
    state: &mut LimitState,
    archive_compressed: u64,
    filter: Option<&[String]>,
    dir_mtimes: &mut Vec<(PathBuf, u64)>,
    source_guard: &ArchiveSourceGuard,
) -> Result<()> {
    check_cancelled()?;
    let entry_type = entry.header().entry_type();
    let mtime_millis = entry
        .header()
        .mtime()
        .ok()
        .map(|s| s.saturating_mul(1_000))
        .unwrap_or(0);
    let name = entry
        .path()
        .map(|p| p.to_string_lossy().into_owned())
        .map_err(ArchiveError::backend)?;

    state.begin_entry(&name, Some(0))?;

    if filter.is_some_and(|f| !crate::backend::filter_matches(&name, f)) {
        if entry_type.is_file() || entry.size() > 0 {
            let declared = entry.size();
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
            let mut limited = LimitedReader::without_progress(entry, allowance);
            let drain_res = fast_copy(&mut limited, &mut io::sink()).map_err(classify_io);
            let drained = limited.count();
            if let Err(e) = drain_res {
                let _ = state.account_bytes(drained);
                return Err(e);
            }
            if archive_compressed > 0 {
                state.check_ratio(
                    &name,
                    archive_compressed,
                    state.total_out().saturating_add(drained),
                )?;
            }
            state.finish_entry(&name, Some(declared), drained)?;
        }
        return Ok(());
    }

    if entry_type == EntryType::Directory {
        if crate::io_util::is_root_dir_entry(&name) {
            if mtime_millis > 0 {
                dir_mtimes.push((root.to_path_buf(), mtime_millis));
            }
            return Ok(());
        }
        let out = safe_join(root, &name)?;
        root.create_dirs(&out)?;
        if mtime_millis > 0 {
            dir_mtimes.push((out, mtime_millis));
        }
        return Ok(());
    }

    if entry_type == EntryType::Symlink {
        let out = safe_join(root, &name)?;
        source_guard.reject_overwrite(&out)?;
        let parent = out
            .parent()
            .ok_or_else(|| ArchiveError::invalid("symlink has no parent"))?;
        root.create_dirs(parent)?;
        reject_symlink_ancestors(root, parent)?;
        source_guard.reject_overwrite(&out)?;
        let target = entry
            .link_name()
            .map_err(ArchiveError::backend)?
            .ok_or_else(|| ArchiveError::invalid("symlink without target"))?;
        let target = target.to_string_lossy().into_owned();
        #[cfg(unix)]
        crate::io_util::create_or_replace_symlink(root, &out, &target)?;
        #[cfg(not(unix))]
        {
            safe_link_target(root, &out, &target)?;
            log_warn(format!("skipping symlink {} -> {}", out.display(), target));
        }
        return Ok(());
    }

    if entry_type == EntryType::Link {
        let out = safe_join(root, &name)?;
        source_guard.reject_overwrite(&out)?;
        let parent = out
            .parent()
            .ok_or_else(|| ArchiveError::invalid("hardlink has no parent"))?;
        root.create_dirs(parent)?;
        reject_symlink_ancestors(root, &out)?;
        source_guard.reject_overwrite(&out)?;
        let target = entry
            .link_name()
            .map_err(ArchiveError::backend)?
            .ok_or_else(|| ArchiveError::invalid("hardlink without target"))?;
        let target = safe_join(root, &target.to_string_lossy())?;
        reject_symlink_ancestors(root, &target)?;
        link_or_copy(root, &target, &out, &name, state, archive_compressed)?;
        return Ok(());
    }

    if matches!(
        entry_type,
        EntryType::Fifo | EntryType::Char | EntryType::Block
    ) {
        log_warn(format!(
            "skipping special tar entry {name} ({entry_type:?})"
        ));
        return Ok(());
    }
    if !entry_type.is_file() {
        return Err(ArchiveError::invalid(format!(
            "unsupported tar entry type {entry_type:?} for {name}"
        )));
    }

    let declared = entry.size();
    let out = safe_join(root, &name)?;
    source_guard.reject_overwrite(&out)?;
    let parent = out
        .parent()
        .ok_or_else(|| ArchiveError::invalid("entry has no parent"))?;
    root.create_dirs(parent)?;
    reject_symlink_ancestors(root, &out)?;
    source_guard.reject_overwrite(&out)?;

    state.check_entry_size(&name, declared)?;
    if archive_compressed > 0 {
        state.check_ratio(
            &name,
            archive_compressed,
            state.total_out().saturating_add(declared),
        )?;
    }
    let (pending, file) = PendingOutput::new_under(root, &out)?;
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
        let mut limited = LimitedReader::new(entry, allowance);
        fast_copy(&mut limited, &mut writer).map_err(classify_io)?;
        writer.flush()?;
        pending.set_metadata(writer.get_ref(), mtime_millis)?;
        drop(writer);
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

/// Extract a tar (or wrapped tar) into `dest`.
pub fn extract(archive: &Path, dest: &Path, format: Format, limits: &Limits) -> Result<()> {
    extract_impl(archive, dest, format, limits, None)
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
    extract_impl(archive, dest, format, limits, Some(&filters))
}

pub fn extract_from_file(file: File, dest: &Path, format: Format, limits: &Limits) -> Result<()> {
    let source_guard = ArchiveSourceGuard::from_file(&file);
    let archive_compressed = if format == Format::Tar {
        0
    } else {
        file.metadata().map(|m| m.len()).unwrap_or(0)
    };
    let reader = open_tar_reader_from_file(file, format)?;
    extract_with_reader(
        reader,
        archive_compressed,
        dest,
        limits,
        None,
        &source_guard,
    )
}

fn extract_impl(
    archive: &Path,
    dest: &Path,
    format: Format,
    limits: &Limits,
    filter: Option<&[String]>,
) -> Result<()> {
    let source_guard = ArchiveSourceGuard::from_path(archive);
    let archive_compressed = if format == Format::Tar {
        0
    } else {
        std::fs::metadata(archive).map(|m| m.len()).unwrap_or(0)
    };
    let reader = open_tar_reader(archive, format)?;
    extract_with_reader(
        reader,
        archive_compressed,
        dest,
        limits,
        filter,
        &source_guard,
    )
}

fn extract_with_reader(
    reader: Box<dyn Read>,
    archive_compressed: u64,
    dest: &Path,
    limits: &Limits,
    filter: Option<&[String]>,
    source_guard: &ArchiveSourceGuard,
) -> Result<()> {
    progress_reset(0);
    let dest_root = crate::io_util::prepare_extraction_root(dest)?;
    let bounded_reader = wrap_outer_stream(reader, archive_compressed, limits);
    let mut tar = Archive::new(bounded_reader);
    let mut state = LimitState::new(limits);
    let mut dir_mtimes: Vec<(PathBuf, u64)> = Vec::new();

    for entry in tar.entries().map_err(classify_io)? {
        check_cancelled()?;
        let mut entry = entry.map_err(classify_io)?;
        extract_entry(
            &mut entry,
            &dest_root,
            &mut state,
            archive_compressed,
            filter,
            &mut dir_mtimes,
            source_guard,
        )?;
    }
    // Drain any trailing bytes (bounded by `wrap_outer_stream`) so outer stream
    // decoders (gzip/bzip2/xz/zstd/lz4) always verify their EOF checksum trailer.
    let mut tail = tar.into_inner();
    fast_copy(&mut tail, &mut io::sink()).map_err(classify_io)?;

    dest_root.restore_dir_mtimes(dir_mtimes)
}

/// List entry names inside a tar (or wrapped tar).
pub fn list(archive: &Path, format: Format) -> Result<Vec<String>> {
    let limits = Limits::default();
    let archive_compressed = std::fs::metadata(archive).map(|m| m.len()).unwrap_or(0);
    let reader = wrap_outer_stream(
        open_tar_reader(archive, format)?,
        archive_compressed,
        &limits,
    );
    let mut tar = Archive::new(reader);
    let mut state = LimitState::new(&limits);
    let mut declared_total: u64 = 0;
    let mut out = Vec::new();
    for entry in tar.entries().map_err(classify_io)? {
        check_cancelled()?;
        let entry = entry.map_err(classify_io)?;
        let name = entry
            .path()
            .map(|p| p.to_string_lossy().into_owned())
            .map_err(classify_io)?;
        let size = if entry.header().entry_type() == EntryType::Directory {
            0
        } else {
            entry.size()
        };
        state.begin_entry(&name, Some(size))?;
        declared_total = declared_total.saturating_add(size);
        if archive_compressed > 0 {
            state.check_ratio(&name, archive_compressed, declared_total)?;
        }
        out.push(name);
    }
    Ok(out)
}

fn list_detailed_with_reader(
    reader: Box<dyn Read>,
    archive_compressed: u64,
) -> Result<PreviewListing> {
    list_detailed_with_limits(reader, archive_compressed, &Limits::default(), |_| Ok(()))
}

fn list_detailed_with_limits(
    reader: Box<dyn Read>,
    archive_compressed: u64,
    limits: &Limits,
    mut inspect: impl FnMut(&PreviewEntry) -> Result<()>,
) -> Result<PreviewListing> {
    let bounded = wrap_outer_stream(reader, archive_compressed, limits);
    let mut tar = Archive::new(bounded);
    let mut state = LimitState::new(limits);
    let mut declared_total: u64 = 0;
    let mut out = Vec::new();
    for entry in tar.entries().map_err(classify_io)? {
        check_cancelled()?;
        let entry = entry.map_err(classify_io)?;
        let is_dir = entry.header().entry_type() == EntryType::Directory;
        let name = entry
            .path()
            .map(|p| p.to_string_lossy().into_owned())
            .map_err(classify_io)?;
        let size = if is_dir { 0 } else { entry.size() };
        state.begin_entry(&name, Some(size))?;
        declared_total = declared_total.saturating_add(size);
        if archive_compressed > 0 {
            state.check_ratio(&name, archive_compressed, declared_total)?;
        }
        let modified = entry.header().mtime().unwrap_or(0).saturating_mul(1_000);
        let mode = entry.header().mode().unwrap_or(0) & 0o777;
        let item = PreviewEntry {
            name,
            size,
            is_dir,
            encrypted: false,
            modified,
            mode,
        };
        inspect(&item)?;
        out.push(item);
    }
    Ok(PreviewListing::new(out))
}

pub fn list_detailed(archive: &Path, format: Format) -> Result<PreviewListing> {
    let archive_compressed = std::fs::metadata(archive).map(|m| m.len()).unwrap_or(0);
    list_detailed_with_reader(open_tar_reader(archive, format)?, archive_compressed)
}

pub fn list_detailed_from_file(file: File, format: Format) -> Result<PreviewListing> {
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    list_detailed_with_reader(open_tar_reader_from_file(file, format)?, archive_compressed)
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn inspect_from_file(
    file: super::inspection::InspectionReader,
    format: Format,
    limits: &Limits,
    budget: &mut super::inspection::CatalogBudget,
) -> Result<PreviewListing> {
    let compressed = file.len();
    let reader = open_tar_reader_source(file, format, true)?;
    list_detailed_with_limits(reader, compressed, limits, |entry| budget.check(entry))
}

fn search_content_with_reader(
    reader: Box<dyn Read>,
    archive_compressed: u64,
    needle: &str,
    case_sensitive: bool,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    let limits = Limits::default();
    let bounded = wrap_outer_stream(reader, archive_compressed, &limits);
    let mut tar = Archive::new(bounded);
    let mut state = LimitState::new(&limits);
    let mut out = Vec::new();
    for entry in tar.entries().map_err(classify_io)? {
        check_cancelled()?;
        if out.len() >= MAX_SEARCH_MATCHES {
            break;
        }
        let mut entry = match entry {
            Ok(e) => e,
            Err(e) => {
                let err = classify_io(e);
                if err.is_fatal() {
                    return Err(err);
                }
                continue;
            }
        };
        let name = entry
            .path()
            .map(|p| p.to_string_lossy().into_owned())
            .map_err(classify_io)?;
        state.begin_entry(&name, Some(0))?;
        if entry.header().entry_type() == EntryType::Directory {
            continue;
        }
        let Some(mut scanner) = Scanner::new(needle, case_sensitive, max_bytes) else {
            return Ok(out);
        };
        let ratio_rem = if archive_compressed > 0 {
            state
                .ratio_allowance(archive_compressed)
                .saturating_sub(state.total_out())
        } else {
            u64::MAX
        };
        let allowance = state.allowance(None).min(ratio_rem);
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

pub fn search_content(
    archive: &Path,
    format: Format,
    needle: &str,
    case_sensitive: bool,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    let archive_compressed = std::fs::metadata(archive).map(|m| m.len()).unwrap_or(0);
    search_content_with_reader(
        open_tar_reader(archive, format)?,
        archive_compressed,
        needle,
        case_sensitive,
        max_bytes,
    )
}

pub fn search_content_from_file(
    file: File,
    format: Format,
    needle: &str,
    case_sensitive: bool,
    max_bytes: u64,
) -> Result<Vec<ContentMatch>> {
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    search_content_with_reader(
        open_tar_reader_from_file(file, format)?,
        archive_compressed,
        needle,
        case_sensitive,
        max_bytes,
    )
}

pub fn read_entry_bytes(
    archive: &Path,
    format: Format,
    entry_name: &str,
    max_bytes: u64,
) -> Result<Vec<u8>> {
    let archive_compressed = std::fs::metadata(archive).map(|m| m.len()).unwrap_or(0);
    read_entry_bytes_with_reader(
        open_tar_reader(archive, format)?,
        archive_compressed,
        entry_name,
        max_bytes,
        &Limits::default(),
        false,
    )
}

pub fn read_entry_bytes_from_file(
    file: File,
    format: Format,
    entry_name: &str,
    max_bytes: u64,
) -> Result<Vec<u8>> {
    let archive_compressed = file.metadata().map(|m| m.len()).unwrap_or(0);
    read_entry_bytes_with_reader(
        open_tar_reader_from_file(file, format)?,
        archive_compressed,
        entry_name,
        max_bytes,
        &Limits::default(),
        false,
    )
}

fn read_entry_bytes_with_reader(
    reader: Box<dyn Read>,
    archive_compressed: u64,
    entry_name: &str,
    max_bytes: u64,
    limits: &Limits,
    isolated: bool,
) -> Result<Vec<u8>> {
    let target = trim_tar_name(&sanitize_entry_name(entry_name)?);
    if target.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    let mut state = LimitState::new(limits);
    let outer = wrap_outer_stream(reader, archive_compressed, limits);
    let mut tar = Archive::new(outer);
    let mut selected = None;
    for entry in tar.entries().map_err(classify_io)? {
        check_cancelled()?;
        let entry = entry.map_err(classify_io)?;
        let name = entry
            .path()
            .map(|p| p.to_string_lossy().into_owned())
            .map_err(classify_io)?;
        let trimmed = trim_tar_name(&name);
        let declared = if entry.header().entry_type() == EntryType::Directory {
            0
        } else {
            entry.size()
        };
        state.begin_entry(&name, Some(declared))?;
        if trimmed != target {
            continue;
        }
        if isolated && selected.is_some() {
            return Err(ArchiveError::invalid("ambiguous TAR entry"));
        }
        if entry.header().entry_type() == EntryType::Directory {
            return Err(ArchiveError::invalid("entry is a directory"));
        }
        if !matches!(
            entry.header().entry_type(),
            EntryType::Regular | EntryType::Continuous | EntryType::GNUSparse
        ) {
            return Err(ArchiveError::invalid("entry is not a regular file"));
        }
        if declared > max_bytes {
            return Err(ArchiveError::limit(format!(
                "entry '{target}' size {declared} exceeds max {max_bytes} bytes"
            )));
        }
        let allowance = max_bytes
            .min(state.allowance(Some(declared)))
            .saturating_add(1);
        let mut limited = LimitedReader::without_progress(entry, allowance);
        let mut buf = Vec::with_capacity((declared.min(max_bytes).min(1024 * 1024)) as usize);
        let copy_res = fast_copy(&mut limited, &mut buf).map_err(classify_io);
        state.account_bytes(limited.count())?;
        copy_res?;
        if (buf.len() as u64) > max_bytes {
            return Err(ArchiveError::limit(format!(
                "entry '{target}' exceeds max {max_bytes} bytes"
            )));
        }
        if !isolated {
            return Ok(buf);
        }
        if buf.len() as u64 != declared {
            return Err(ArchiveError::invalid("isolated TAR member size mismatch"));
        }
        selected = Some(buf);
    }
    if isolated {
        // Complete the outer compression stream before publishing selected
        // bytes, including its final checksum/trailer, and reject duplicates.
        let mut tail = tar.into_inner();
        fast_copy(&mut tail, &mut io::sink()).map_err(classify_io)?;
        if let Some(data) = selected {
            return Ok(data);
        }
    }
    Err(ArchiveError::invalid(format!("entry '{target}' not found")))
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn extract_isolated(
    file: super::inspection::InspectionReader,
    format: Format,
    limits: &Limits,
    spool: &mut super::inspection::transaction::Spool,
) -> Result<()> {
    let len = if format == Format::Tar { 0 } else { file.len() };
    let reader = open_tar_reader_source(file, format, true)?;
    let mut tar = Archive::new(wrap_outer_stream(reader, len, limits));
    for (index, entry) in tar.entries().map_err(classify_io)?.enumerate() {
        check_cancelled()?;
        if index >= limits.max_entries {
            return Err(ArchiveError::limit("TAR entry count"));
        }
        let mut entry = entry.map_err(classify_io)?;
        let name = entry.path()?.to_string_lossy().into_owned();
        let modified = entry.header().mtime().unwrap_or(0).saturating_mul(1000);
        let kind = entry.header().entry_type();
        if kind.is_dir() {
            if spool.selected(&name) {
                spool.record(&name, 0, modified, true)?;
            }
        } else if kind.is_file() {
            spool.copy(&name, modified, Some(entry.size()), 0, &mut entry, None)?;
        } else if spool.selected(&name) {
            return Err(ArchiveError::Unsupported(
                "isolated special TAR entry".into(),
            ));
        }
    }
    io::copy(&mut tar.into_inner(), &mut io::sink()).map_err(classify_io)?;
    Ok(())
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn inspect_read_from_file(
    file: super::inspection::InspectionReader,
    format: Format,
    entry_name: &str,
    max_bytes: u64,
    limits: &Limits,
) -> Result<Vec<u8>> {
    let compressed = if format == Format::Tar { 0 } else { file.len() };
    let reader = open_tar_reader_source(file, format, true)?;
    read_entry_bytes_with_reader(reader, compressed, entry_name, max_bytes, limits, true)
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn inspect_test_from_file(
    file: super::inspection::InspectionReader,
    format: Format,
    limits: &Limits,
) -> Result<TestReport> {
    let compressed = if format == Format::Tar { 0 } else { file.len() };
    let reader = open_tar_reader_source(file, format, true)?;
    test_with_reader(reader, compressed, limits)
}

fn test_link_target(entry: &tar::Entry<'_, impl Read>, name: &str) -> Result<()> {
    let target = entry
        .link_name()
        .map_err(ArchiveError::backend)?
        .ok_or_else(|| ArchiveError::invalid(format!("link '{name}' without target")))?;
    let target = target.to_string_lossy().into_owned();
    if target.is_empty() {
        return Err(ArchiveError::invalid(format!(
            "link '{name}' has empty target"
        )));
    }
    if target.as_bytes().contains(&0) {
        return Err(ArchiveError::security(format!(
            "link '{name}' has NUL byte in target"
        )));
    }
    let normalized = target.replace('\\', "/");
    let bytes = normalized.as_bytes();
    if bytes.len() >= 2 && bytes[0].is_ascii_alphabetic() && bytes[1] == b':' {
        return Err(ArchiveError::security(format!(
            "link '{name}' has drive letter in target: {target:?}"
        )));
    }
    let raw = Path::new(&normalized);
    if raw.is_absolute() {
        return Err(ArchiveError::security(format!(
            "link '{name}' has absolute target: {target:?}"
        )));
    }
    if entry.header().entry_type() == EntryType::Link {
        sanitize_entry_name(&target)?;
        return Ok(());
    }
    let clean_name = sanitize_entry_name(name)?;
    let mut depth: usize = Path::new(&clean_name)
        .parent()
        .map(|p| {
            p.components()
                .filter(|c| matches!(c, Component::Normal(_)))
                .count()
        })
        .unwrap_or(0);
    let mut saw_normal = false;
    for component in raw.components() {
        match component {
            Component::CurDir => {}
            Component::RootDir | Component::Prefix(_) => {
                return Err(ArchiveError::security(format!(
                    "link '{name}' has absolute target: {target:?}"
                )));
            }
            Component::ParentDir => {
                if depth == 0 || saw_normal {
                    return Err(ArchiveError::security(format!(
                        "link '{name}' target escapes destination: {target:?}"
                    )));
                }
                depth -= 1;
            }
            Component::Normal(_) => {
                depth += 1;
                saw_normal = true;
            }
        }
    }
    Ok(())
}

pub fn test(archive: &Path, format: Format, limits: &Limits) -> Result<TestReport> {
    let archive_compressed = if format == Format::Tar {
        0
    } else {
        std::fs::metadata(archive).map(|m| m.len()).unwrap_or(0)
    };
    let reader = open_tar_reader(archive, format)?;
    test_with_reader(reader, archive_compressed, limits)
}

pub fn test_from_file(file: File, format: Format, limits: &Limits) -> Result<TestReport> {
    let archive_compressed = if format == Format::Tar {
        0
    } else {
        file.metadata().map(|m| m.len()).unwrap_or(0)
    };
    let reader = open_tar_reader_from_file(file, format)?;
    test_with_reader(reader, archive_compressed, limits)
}

fn test_with_reader(
    reader: Box<dyn Read>,
    archive_compressed: u64,
    limits: &Limits,
) -> Result<TestReport> {
    progress_reset(0);
    let bounded_reader = wrap_outer_stream(reader, archive_compressed, limits);
    let mut tar = Archive::new(bounded_reader);
    let entries = tar.entries().map_err(classify_io)?;
    let mut state = LimitState::new(limits);
    let mut failures: Vec<TestFailure> = Vec::new();
    let mut total_size: u64 = 0;
    let mut count: usize = 0;
    let mut stream_failed = false;

    for entry in entries {
        check_cancelled()?;
        let mut entry = match entry {
            Ok(e) => e,
            Err(e) => {
                let err = classify_io(e);
                if err.is_fatal() {
                    return Err(err);
                }
                state.begin_entry("tar entry", Some(0))?;
                push_test_failure(&mut failures, "tar entry".to_string(), err.to_string());
                stream_failed = true;
                break;
            }
        };
        let entry_type = entry.header().entry_type();
        let name = match entry.path().map(|p| p.to_string_lossy().into_owned()) {
            Ok(n) => n,
            Err(e) => {
                state.begin_entry("tar entry", Some(0))?;
                push_test_failure(&mut failures, "tar entry".to_string(), e.to_string());
                continue;
            }
        };
        count += 1;
        match state.begin_entry(&name, Some(0)) {
            Ok(()) => {}
            Err(e) if e.is_fatal() => return Err(e),
            Err(e) => {
                push_test_failure(&mut failures, name, e.to_string());
                continue;
            }
        }
        if entry_type == EntryType::Directory {
            continue;
        }
        if entry_type == EntryType::Symlink || entry_type == EntryType::Link {
            match test_link_target(&entry, &name)
                .and_then(|_| crate::io_util::sanitize_entry_name(&name).map(|_| ()))
            {
                Ok(()) => {}
                Err(e) if e.is_fatal() => return Err(e),
                Err(e) => {
                    push_test_failure(&mut failures, name, e.to_string());
                }
            }
            continue;
        }
        if !entry_type.is_file() {
            push_test_failure(
                &mut failures,
                name,
                format!("unsupported tar entry type {entry_type:?}"),
            );
            continue;
        }
        if crate::io_util::sanitize_entry_name(&name).is_err() {
            push_test_failure(&mut failures, name, "unsafe entry name".to_string());
            let mut limited = LimitedReader::without_progress(&mut entry, state.allowance(None));
            let mut sink = io::sink();
            if let Err(err) = fast_copy(&mut limited, &mut sink).map_err(classify_io)
                && err.is_fatal()
            {
                return Err(err);
            }
            continue;
        }
        let declared = entry.size();
        match state.check_entry_size(&name, declared) {
            Ok(()) => {}
            Err(e) if e.is_fatal() => return Err(e),
            Err(e) => {
                push_test_failure(&mut failures, name, e.to_string());
                let mut limited =
                    LimitedReader::without_progress(&mut entry, state.allowance(None));
                let mut sink = io::sink();
                if let Err(err) = fast_copy(&mut limited, &mut sink).map_err(classify_io)
                    && err.is_fatal()
                {
                    return Err(err);
                }
                continue;
            }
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
                push_test_failure(&mut failures, name, e.to_string());
            }
        }
    }
    // Drain any trailing bytes (bounded by `wrap_outer_stream`) so outer stream
    // decoders (gzip/bzip2/xz/zstd/lz4) always verify their EOF checksum trailer.
    if !stream_failed {
        let mut tail = tar.into_inner();
        if let Err(e) = fast_copy(&mut tail, &mut io::sink()).map_err(classify_io) {
            if e.is_fatal() {
                return Err(e);
            }
            push_test_failure(&mut failures, String::new(), e.to_string());
        }
    }

    Ok(TestReport {
        entries: count,
        total_size,
        failures,
        password_required: false,
    })
}

fn trim_tar_name(value: &str) -> String {
    let normalized = value.replace('\\', "/");
    let mut s = normalized.as_str();
    while let Some(rest) = s.strip_prefix("./") {
        s = rest;
    }
    s.trim_end_matches('/').to_string()
}

fn tar_matches(entry: &str, target: &str) -> bool {
    let e = trim_tar_name(entry);
    let t = trim_tar_name(target);
    if t.is_empty() {
        return false;
    }
    e == t || e.starts_with(&format!("{t}/"))
}

fn normalize_tar_targets(names: &[String]) -> Result<Vec<String>> {
    let mut out = Vec::with_capacity(names.len());
    for n in names {
        let s = sanitize_entry_name(n)?;
        out.push(trim_tar_name(&s));
    }
    Ok(out)
}

fn normalize_tar_dest(dest_dir: &str) -> Result<String> {
    let t = dest_dir.trim().replace('\\', "/");
    let t = t.trim_matches('/').to_string();
    if t.is_empty() {
        return Ok(String::new());
    }
    Ok(trim_tar_name(&sanitize_entry_name(&t)?))
}

struct TarAddSource {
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

fn collect_tar_add_sources(
    sources: &[PathBuf],
    dest_dir: &str,
    archive: &Path,
    limits: &Limits,
) -> Result<Vec<TarAddSource>> {
    let prefix = normalize_tar_dest(dest_dir)?;
    let archive_canon = std::fs::canonicalize(archive).ok();
    let mut out: Vec<TarAddSource> = Vec::new();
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
                let rel_name = trim_tar_name(&sanitize_entry_name(&rel.to_string_lossy())?);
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
                out.push(TarAddSource {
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
            let file_name = trim_tar_name(&sanitize_entry_name(&file_name)?);
            let full = if prefix.is_empty() {
                file_name
            } else {
                format!("{prefix}/{file_name}")
            };
            total = total.saturating_add(md.len());
            out.push(TarAddSource {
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

enum EditOp<'a> {
    Delete(&'a [String]),
    Rename {
        from: &'a str,
        to: &'a str,
    },
    Add(&'a [TarAddSource]),
    UpdateBytes {
        target: &'a str,
        content: &'a [u8],
    },
    Meta {
        target: &'a str,
        modified_millis: Option<u64>,
        mode: Option<u32>,
    },
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn edit_isolated(
    files: &super::inspection::edit::Files,
    format: Format,
    change: Change<'_>,
) -> Result<()> {
    let run = |op: EditOp<'_>| edit_tar_to(EditTarget::Worker(files), format, &op);
    match change {
        Change::Delete(names) => run(EditOp::Delete(&names)),
        Change::Rename(from, to) => run(EditOp::Rename {
            from: &from,
            to: &to,
        }),
        Change::Meta(name, modified_millis, mode) => run(EditOp::Meta {
            target: &name,
            modified_millis,
            mode,
        }),
        Change::Update(name, content) => run(EditOp::UpdateBytes {
            target: &name,
            content,
        }),
        Change::Add => {
            let sources: Vec<_> = files
                .sources
                .iter()
                .map(|e| TarAddSource {
                    name: e.name.clone(),
                    path: e.path.clone(),
                    is_dir: e.is_dir,
                })
                .collect();
            run(EditOp::Add(&sources))
        }
    }
}

fn edit_tar(archive: &Path, format: Format, op: &EditOp<'_>) -> Result<()> {
    edit_tar_to(EditTarget::Path(archive), format, op)
}

fn edit_tar_to(archive: EditTarget<'_>, format: Format, op: &EditOp<'_>) -> Result<()> {
    progress_reset(0);
    let limits = Limits::default();
    let (reader, compressed) = match archive {
        EditTarget::Path(path) => (
            open_tar_reader(path, format)?,
            std::fs::metadata(path)?.len(),
        ),
        #[cfg(feature = "isolated-zip-inspection")]
        EditTarget::Worker(files) => (
            open_tar_reader_source(files.input.clone(), format, true)?,
            files.input.len(),
        ),
    };
    let mut tar = Archive::new(wrap_outer_stream(reader, compressed, &limits));
    let (af, out) = archive.output()?;
    let buf = BufWriter::with_capacity(IO_BUF_CAP, out);
    match format {
        Format::Tar => {
            let mut builder = Builder::new(buf);
            edit_tar_inner(&mut builder, &mut tar, op, archive)?;
            let inner = builder.into_inner().map_err(ArchiveError::backend)?;
            finish_bufwriter(inner)?;
        }
        Format::TarGz => {
            let enc = GzEncoder::new(buf, GzCompression::default());
            let mut builder = Builder::new(enc);
            edit_tar_inner(&mut builder, &mut tar, op, archive)?;
            let enc = builder.into_inner().map_err(ArchiveError::backend)?;
            let inner = enc.finish()?;
            finish_bufwriter(inner)?;
        }
        Format::TarBz2 => {
            let enc = BzEncoder::new(buf, BzCompression::default());
            let mut builder = Builder::new(enc);
            edit_tar_inner(&mut builder, &mut tar, op, archive)?;
            let enc = builder.into_inner().map_err(ArchiveError::backend)?;
            let inner = enc.finish()?;
            finish_bufwriter(inner)?;
        }
        Format::TarXz => {
            let enc = XzWriter::new(buf, XzOptions::with_preset(6))?;
            let mut builder = Builder::new(enc);
            edit_tar_inner(&mut builder, &mut tar, op, archive)?;
            let enc = builder.into_inner().map_err(ArchiveError::backend)?;
            let inner = enc.finish()?;
            finish_bufwriter(inner)?;
        }
        Format::TarZst => {
            let mut enc = ZstdEncoder::new(buf, 3)?;
            // Include the standard frame content checksum; otherwise a valid raw
            // block with changed bytes can silently decode without an integrity error.
            enc.include_checksum(true)?;
            let _ = enc.multithread(worker_threads());
            let mut builder = Builder::new(enc);
            edit_tar_inner(&mut builder, &mut tar, op, archive)?;
            let enc = builder.into_inner().map_err(ArchiveError::backend)?;
            let inner = enc.finish()?;
            finish_bufwriter(inner)?;
        }
        Format::TarLz4 => {
            let enc = FrameEncoder::new(buf);
            let mut builder = Builder::new(enc);
            edit_tar_inner(&mut builder, &mut tar, op, archive)?;
            let enc = builder.into_inner().map_err(ArchiveError::backend)?;
            let inner = enc.finish().map_err(ArchiveError::backend)?;
            finish_bufwriter(inner)?;
        }
        other => {
            return Err(ArchiveError::Unsupported(format!(
                "{} is not a tar format",
                other.label()
            )));
        }
    }
    if format != Format::Tar {
        // The TAR terminator can precede the outer codec's checksum. Verify the
        // remaining bounded stream before publishing the replacement archive.
        let mut tail = tar.into_inner();
        fast_copy(&mut tail, &mut io::sink()).map_err(classify_io)?;
    }
    af.commit()
}

fn edit_tar_inner<W: Write>(
    builder: &mut Builder<W>,
    tar: &mut Archive<Box<dyn Read>>,
    op: &EditOp<'_>,
    archive: EditTarget<'_>,
) -> Result<()> {
    let mut found = false;
    let mut outside: std::collections::HashSet<String> = std::collections::HashSet::new();
    let mut candidates: Vec<String> = Vec::new();
    let mut orig_mode: Option<u32> = None;
    let limits = Limits::default();
    let mut state = LimitState::new(&limits);
    let add_set: std::collections::HashSet<String> = match op {
        EditOp::Add(additions) => additions.iter().map(|a| trim_tar_name(&a.name)).collect(),
        _ => std::collections::HashSet::new(),
    };
    for entry in tar.entries().map_err(classify_io)? {
        check_cancelled()?;
        let mut entry = entry.map_err(classify_io)?;
        let name = entry
            .path()
            .map(|p| p.to_string_lossy().into_owned())
            .map_err(classify_io)?;
        let entry_size = if entry.header().entry_type() == EntryType::Directory {
            0
        } else {
            entry.size()
        };
        state.begin_entry(&name, Some(entry_size))?;
        if entry.header().entry_type() == EntryType::Directory
            && crate::io_util::is_root_dir_entry(&name)
        {
            progress_add(1);
            continue;
        }
        let out_name = match op {
            EditOp::Delete(targets) => {
                if targets.iter().any(|t| tar_matches(&name, t)) {
                    progress_add(1);
                    continue;
                }
                sanitize_entry_name(&name).unwrap_or_else(|_| name.clone())
            }
            EditOp::Rename { from, to } => {
                let trimmed = trim_tar_name(&name);
                if tar_matches(&name, from) {
                    found = true;
                    let rest = trimmed[from.len()..].to_string();
                    let candidate = format!("{to}{rest}");
                    candidates.push(candidate.clone());
                    candidate
                } else {
                    outside.insert(trimmed.clone());
                    trimmed
                }
            }
            EditOp::Add(_) => {
                let trimmed = trim_tar_name(&name);
                if add_set.contains(&trimmed) {
                    progress_add(1);
                    continue;
                }
                trimmed
            }
            EditOp::UpdateBytes { target, .. } => {
                let trimmed = trim_tar_name(&name);
                if trimmed == *target {
                    if !matches!(
                        entry.header().entry_type(),
                        EntryType::Regular | EntryType::Continuous | EntryType::GNUSparse
                    ) {
                        return Err(ArchiveError::invalid(format!(
                            "entry '{target}' is not a regular file"
                        )));
                    }
                    found = true;
                    orig_mode = entry.header().mode().ok();
                    progress_add(1);
                    continue;
                }
                trimmed
            }
            EditOp::Meta { target, .. } => {
                if trim_tar_name(&name) == *target {
                    found = true;
                }
                name.clone()
            }
        };
        let mut header = entry.header().clone();
        if let EditOp::Meta {
            target,
            modified_millis,
            mode,
        } = op
            && trim_tar_name(&name) == *target
        {
            if let Some(ms) = *modified_millis {
                header.set_mtime(ms / 1_000);
            }
            if let Some(m) = *mode {
                header.set_mode(m);
            }
        }
        let entry_type = header.entry_type();
        if entry_type == EntryType::Symlink || entry_type == EntryType::Link {
            let link_target = entry
                .link_name()
                .map_err(ArchiveError::backend)?
                .map(|p| p.into_owned());
            if let Some(mut target) = link_target {
                if entry_type == EntryType::Link
                    && let EditOp::Rename { from, to } = op
                {
                    let target_str = target.to_string_lossy().into_owned();
                    let trimmed_target = trim_tar_name(&target_str);
                    if tar_matches(&target_str, from)
                        && let Some(rest) = trimmed_target.strip_prefix(from)
                    {
                        target = PathBuf::from(format!("{to}{rest}"));
                    }
                }
                builder
                    .append_link(&mut header, &out_name, &target)
                    .map_err(ArchiveError::backend)?;
            } else {
                builder
                    .append_data(&mut header, &out_name, &mut entry)
                    .map_err(classify_io)?;
            }
        } else {
            builder
                .append_data(&mut header, &out_name, &mut entry)
                .map_err(classify_io)?;
        }
        if entry_size > 0 {
            state.account_bytes(entry_size)?;
        }
        progress_add(1);
    }
    match op {
        EditOp::Rename { from, to } => {
            if !found {
                return Err(ArchiveError::invalid(format!("entry '{from}' not found")));
            }
            for candidate in &candidates {
                if outside.contains(candidate) {
                    return Err(ArchiveError::invalid(format!(
                        "entry '{candidate}' already exists"
                    )));
                }
            }
            if outside.contains(*to) {
                return Err(ArchiveError::invalid(format!(
                    "entry '{to}' already exists"
                )));
            }
        }
        EditOp::Meta { target, .. } | EditOp::UpdateBytes { target, .. } => {
            if !found {
                return Err(ArchiveError::invalid(format!("entry '{target}' not found")));
            }
        }
        EditOp::Delete(_) | EditOp::Add(_) => {}
    }
    if let EditOp::UpdateBytes { target, content } = op {
        check_cancelled()?;
        let size = content.len() as u64;
        state.begin_entry(target, Some(size))?;
        let allowance = state.allowance(Some(size));
        let now_secs = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        let mut header = Header::new_gnu();
        header.set_entry_type(EntryType::Regular);
        header.set_mode(orig_mode.unwrap_or(0o644));
        header.set_size(size);
        header.set_mtime(now_secs);
        header.set_cksum();
        let mut reader = LimitedReader::without_progress(
            CancelReader::new(io::Cursor::new(*content)),
            allowance,
        );
        let append_res = builder
            .append_data(&mut header, *target, &mut reader)
            .map_err(classify_io);
        let written = reader.count();
        if let Err(err) = append_res {
            state.account_bytes(written)?;
            return Err(err);
        }
        state.finish_entry(target, Some(size), written)?;
        progress_add(1);
    }
    if let EditOp::Add(additions) = op {
        let mut ordered: Vec<&TarAddSource> = additions.iter().collect();
        ordered.sort_by(|a, b| a.name.cmp(&b.name));
        for a in ordered {
            check_cancelled()?;
            let mtime = archive
                .addition_time(&a.path, &a.name)
                .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                .map(|d| d.as_secs())
                .unwrap_or(0);
            if a.is_dir {
                state.begin_entry(&a.name, Some(0))?;
                let mut header = Header::new_gnu();
                header.set_entry_type(EntryType::Directory);
                header.set_mode(0o755);
                header.set_size(0);
                header.set_mtime(mtime);
                header.set_cksum();
                builder
                    .append_data(&mut header, &a.name, io::empty())
                    .map_err(ArchiveError::backend)?;
            } else {
                let file = archive.addition(&a.path, &a.name)?;
                let size = file.metadata()?.len();
                state.begin_entry(&a.name, Some(size))?;
                let allowance = state.allowance(Some(size));
                let mut header = Header::new_gnu();
                header.set_entry_type(EntryType::Regular);
                header.set_mode(0o644);
                header.set_size(size);
                header.set_mtime(mtime);
                header.set_cksum();
                let mut reader = LimitedReader::without_progress(
                    CancelReader::new(BufReader::with_capacity(IO_BUF_CAP, file)),
                    allowance,
                );
                let append_res = builder
                    .append_data(&mut header, &a.name, &mut reader)
                    .map_err(classify_io);
                let written = reader.count();
                if let Err(err) = append_res {
                    state.account_bytes(written)?;
                    return Err(err);
                }
                state.finish_entry(&a.name, Some(size), written)?;
            }
            progress_add(1);
        }
    }
    Ok(())
}

pub fn delete_entries(archive: &Path, format: Format, names: &[String]) -> Result<()> {
    let targets = normalize_tar_targets(names)?;
    if targets.is_empty() {
        return Ok(());
    }
    edit_tar(archive, format, &EditOp::Delete(&targets))
}

pub fn rename_entry(archive: &Path, format: Format, from: &str, to: &str) -> Result<()> {
    let from_s = trim_tar_name(&sanitize_entry_name(from)?);
    let to_s = trim_tar_name(&sanitize_entry_name(to)?);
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
    edit_tar(
        archive,
        format,
        &EditOp::Rename {
            from: &from_s,
            to: &to_s,
        },
    )
}

pub fn add_files(
    archive: &Path,
    format: Format,
    sources: &[PathBuf],
    dest_dir: &str,
) -> Result<()> {
    super::source_names::check_edit_roots(sources)?;
    let additions = collect_tar_add_sources(sources, dest_dir, archive, &Limits::default())?;
    edit_tar(archive, format, &EditOp::Add(&additions))
}

pub fn update_entry_bytes(
    archive: &Path,
    format: Format,
    entry_name: &str,
    content: &[u8],
) -> Result<()> {
    let target = trim_tar_name(&sanitize_entry_name(entry_name)?);
    if target.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    edit_tar(
        archive,
        format,
        &EditOp::UpdateBytes {
            target: &target,
            content,
        },
    )
}

pub fn set_entry_meta(
    archive: &Path,
    format: Format,
    name: &str,
    modified_millis: Option<u64>,
    mode: Option<u32>,
) -> Result<()> {
    let target = trim_tar_name(&sanitize_entry_name(name)?);
    if target.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    edit_tar(
        archive,
        format,
        &EditOp::Meta {
            target: &target,
            modified_millis,
            mode,
        },
    )
}

#[cfg(test)]
mod edit_tests {
    use super::*;
    use crate::backend::list_detailed;
    use tempfile::tempdir;

    fn make_tar(dir: &Path) -> PathBuf {
        let src = dir.join("src");
        std::fs::create_dir_all(src.join("mydir/sub")).unwrap();
        std::fs::write(src.join("a.txt"), b"aaa").unwrap();
        std::fs::write(src.join("mydir/b.txt"), b"bbb").unwrap();
        std::fs::write(src.join("mydir/sub/c.txt"), b"ccc").unwrap();
        let dest = dir.join("t.tar");
        crate::backend::compress(
            std::slice::from_ref(&src),
            &dest,
            Format::Tar,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();
        dest
    }

    fn has_suffix(archive: &Path, suffix: &str) -> bool {
        let listing = list_detailed(archive, Format::Tar).unwrap();
        listing.entries.iter().any(|e| e.name.ends_with(suffix))
    }

    #[test]
    fn tar_delete_file() {
        let dir = tempdir().unwrap();
        let archive = make_tar(dir.path());
        crate::backend::delete_entries(&archive, Format::Tar, &["src/a.txt".to_string()]).unwrap();
        assert!(!has_suffix(&archive, "a.txt"));
        assert!(has_suffix(&archive, "b.txt"));
    }

    #[test]
    fn tar_delete_dir() {
        let dir = tempdir().unwrap();
        let archive = make_tar(dir.path());
        crate::backend::delete_entries(&archive, Format::Tar, &["src/mydir".to_string()]).unwrap();
        let listing = list_detailed(&archive, Format::Tar).unwrap();
        assert!(listing.entries.iter().all(|e| !e.name.contains("mydir")));
    }

    #[test]
    fn tar_rename_file() {
        let dir = tempdir().unwrap();
        let archive = make_tar(dir.path());
        crate::backend::rename_entry(&archive, Format::Tar, "src/a.txt", "src/z.txt").unwrap();
        assert!(!has_suffix(&archive, "a.txt"));
        assert!(has_suffix(&archive, "z.txt"));
    }

    #[test]
    fn tar_rename_dir() {
        let dir = tempdir().unwrap();
        let archive = make_tar(dir.path());
        crate::backend::rename_entry(&archive, Format::Tar, "src/mydir", "src/renamed").unwrap();
        assert!(has_suffix(&archive, "renamed/b.txt"));
        assert!(
            !list_detailed(&archive, Format::Tar)
                .unwrap()
                .entries
                .iter()
                .any(|e| e.name.contains("mydir"))
        );
    }

    #[test]
    fn tar_add_files() {
        let dir = tempdir().unwrap();
        let archive = make_tar(dir.path());
        let extra = dir.path().join("extra.txt");
        std::fs::write(&extra, b"new").unwrap();
        crate::backend::add_files(&archive, Format::Tar, &[extra], "added").unwrap();
        assert!(has_suffix(&archive, "added/extra.txt"));
        assert!(has_suffix(&archive, "a.txt"));
    }

    #[test]
    fn tar_add_preserves_source_mtime() {
        let dir = tempdir().unwrap();
        let archive = make_tar(dir.path());
        let extra = dir.path().join("extra.txt");
        std::fs::write(&extra, b"new").unwrap();
        let mtime = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_600_000_000);
        let file = std::fs::OpenOptions::new()
            .write(true)
            .open(&extra)
            .unwrap();
        file.set_modified(mtime).unwrap();
        drop(file);
        crate::backend::add_files(&archive, Format::Tar, &[extra], "added").unwrap();
        let reader = File::open(&archive).unwrap();
        let mut ar = Archive::new(reader);
        let mut found = None;
        for entry in ar.entries().unwrap() {
            let entry = entry.unwrap();
            let name = entry.path().unwrap().to_string_lossy().into_owned();
            if name == "added/extra.txt" {
                found = entry.header().mtime().ok();
            }
        }
        assert_eq!(found, Some(1_600_000_000));
    }

    #[test]
    fn tar_password_unsupported() {
        let dir = tempdir().unwrap();
        let archive = make_tar(dir.path());
        let r = crate::backend::delete_entries_with_password(
            &archive,
            Format::Tar,
            &["a".to_string()],
            b"pw",
        );
        assert!(matches!(r, Err(ArchiveError::Unsupported(_))));
    }

    #[test]
    fn extract_filtered_single_file() {
        let dir = tempdir().unwrap();
        let archive = make_tar(dir.path());
        let out = dir.path().join("out");
        crate::backend::extract_filtered(&archive, Format::Tar, &["src/a.txt".to_string()], &out)
            .unwrap();
        assert!(out.join("src/a.txt").is_file());
        assert!(!out.join("src/mydir/b.txt").exists());
    }

    #[test]
    fn extract_filtered_dir_subtree() {
        let dir = tempdir().unwrap();
        let archive = make_tar(dir.path());
        let out = dir.path().join("out");
        crate::backend::extract_filtered(&archive, Format::Tar, &["src/mydir/".to_string()], &out)
            .unwrap();
        assert!(out.join("src/mydir/b.txt").is_file());
        assert!(out.join("src/mydir/sub/c.txt").is_file());
        assert!(!out.join("src/a.txt").exists());
    }

    #[test]
    fn extract_filtered_empty_is_noop() {
        let dir = tempdir().unwrap();
        let archive = make_tar(dir.path());
        let out = dir.path().join("out");
        crate::backend::extract_filtered(&archive, Format::Tar, &[], &out).unwrap();
        assert!(!out.exists() || out.read_dir().unwrap().next().is_none());
    }

    #[test]
    fn extract_filtered_rejects_parent_dir() {
        let dir = tempdir().unwrap();
        let archive = make_tar(dir.path());
        let out = dir.path().join("out");
        let r =
            crate::backend::extract_filtered(&archive, Format::Tar, &["../evil".to_string()], &out);
        assert!(matches!(r, Err(ArchiveError::Invalid(_))));
    }

    #[test]
    fn link_or_copy_happy_path() {
        let dir = tempdir().unwrap();
        let target = dir.path().join("target.bin");
        let out = dir.path().join("out.bin");
        std::fs::write(&target, b"payload").unwrap();
        let mut state = LimitState::new(&Limits::default());
        let root = crate::io_util::prepare_extraction_root(dir.path()).unwrap();
        link_or_copy(&root, &target, &out, "out.bin", &mut state, 0).unwrap();
        assert_eq!(std::fs::read(&out).unwrap(), b"payload");
    }

    #[test]
    fn collect_tar_add_sources_enforces_limits_and_excludes_archive() {
        let dir = tempdir().unwrap();
        let src = dir.path().join("src.txt");
        std::fs::write(&src, b"hello world").unwrap();
        let archive = dir.path().join("t.tar");
        crate::backend::compress(
            std::slice::from_ref(&src),
            &archive,
            Format::Tar,
            &Limits::default(),
            &CompressionOptions::default(),
        )
        .unwrap();

        let tight_size = Limits {
            max_total_size: 5,
            ..Limits::default()
        };
        let err = collect_tar_add_sources(std::slice::from_ref(&src), "", &archive, &tight_size);
        assert!(matches!(err, Err(ArchiveError::LimitExceeded(_))));

        let items = collect_tar_add_sources(
            &[dir.path().to_path_buf()],
            "",
            &archive,
            &Limits::default(),
        )
        .unwrap();
        assert!(
            items.iter().all(|i| !i.name.ends_with("t.tar")),
            "archive must never be added into itself"
        );
    }

    #[test]
    fn extract_counts_fifo_entries_against_max_entries() {
        let dir = tempdir().unwrap();
        let archive = dir.path().join("fifos.tar");
        {
            let f = File::create(&archive).unwrap();
            let mut b = Builder::new(f);
            for i in 0..4 {
                let mut h = Header::new_gnu();
                h.set_entry_type(EntryType::Fifo);
                h.set_size(0);
                h.set_mode(0o644);
                h.set_cksum();
                b.append_data(&mut h, format!("pipe_{i}"), io::empty())
                    .unwrap();
            }
            b.finish().unwrap();
        }
        let tight = Limits {
            max_entries: 2,
            ..Limits::default()
        };
        let out = dir.path().join("out");
        let err = extract(&archive, &out, Format::Tar, &tight).unwrap_err();
        assert!(matches!(err, ArchiveError::LimitExceeded(_)));
    }

    #[test]
    fn test_tar_counts_symlinks_caps_failures_and_propagates_fatal_on_drain() {
        let dir = tempdir().unwrap();
        // 1. Symlinks count toward max_entries.
        let sym_tar = dir.path().join("syms.tar");
        {
            let f = File::create(&sym_tar).unwrap();
            let mut b = Builder::new(f);
            for i in 0..4 {
                let mut h = Header::new_gnu();
                h.set_entry_type(EntryType::Symlink);
                h.set_size(0);
                h.set_mode(0o777);
                h.set_cksum();
                b.append_link(&mut h, format!("link_{i}"), "target.txt")
                    .unwrap();
            }
            b.finish().unwrap();
        }
        let tight = Limits {
            max_entries: 2,
            ..Limits::default()
        };
        let err = test(&sym_tar, Format::Tar, &tight).unwrap_err();
        assert!(matches!(err, ArchiveError::LimitExceeded(_)));

        // 2. Cap failures at MAX_TEST_FAILURES.
        let bad_tar = dir.path().join("many_bad.tar");
        let total_bad = crate::backend::MAX_TEST_FAILURES + 20;
        {
            let f = File::create(&bad_tar).unwrap();
            let mut b = Builder::new(f);
            for i in 0..total_bad {
                let mut h = Header::new_gnu();
                h.set_entry_type(EntryType::Fifo);
                h.set_size(0);
                h.set_mode(0o644);
                h.set_cksum();
                b.append_data(&mut h, format!("fifo_{i}"), io::empty())
                    .unwrap();
            }
            b.finish().unwrap();
        }
        let report = test(&bad_tar, Format::Tar, &Limits::default()).unwrap();
        assert_eq!(report.entries, total_bad);
        assert_eq!(report.failures.len(), crate::backend::MAX_TEST_FAILURES);

        // 3. Draining an unsafe-named entry must propagate fatal LimitExceeded (read_budget).
        let unsafe_tar = dir.path().join("unsafe_big.tar");
        {
            let f = File::create(&unsafe_tar).unwrap();
            let mut b = Builder::new(f);
            let payload = vec![0x42u8; 4096];
            let mut h = Header::new_gnu();
            h.set_entry_type(EntryType::Regular);
            h.set_size(payload.len() as u64);
            h.set_mode(0o644);
            let raw_name = b"../escape.bin";
            h.as_gnu_mut().unwrap().name[..raw_name.len()].copy_from_slice(raw_name);
            h.set_cksum();
            b.append(&h, &payload[..]).unwrap();
            b.finish().unwrap();
        }
        let tiny_budget = Limits {
            read_budget: 2048,
            ..Limits::default()
        };
        let err = test(&unsafe_tar, Format::Tar, &tiny_budget).unwrap_err();
        assert!(matches!(err, ArchiveError::LimitExceeded(_)));
    }

    #[test]
    fn edit_tar_add_files_honors_cancellation() {
        let dir = tempdir().unwrap();
        let archive = make_tar(dir.path());
        let extra_file = dir.path().join("extra.bin");
        std::fs::write(&extra_file, vec![0x11u8; 1024]).unwrap();

        let _task = crate::io_util::TaskGuard::ephemeral();
        crate::io_util::request_cancel();
        let err = add_files(&archive, Format::Tar, &[extra_file], "").unwrap_err();
        assert!(matches!(err, ArchiveError::Cancelled));
    }
}
