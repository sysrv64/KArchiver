//! Bounded Sift adapters for TAR and single-stream compressors.
//!
//! TAR metadata is parsed one 512-byte header at a time. In particular, GNU
//! LongName/PAX payloads cannot cause unchecked allocations in the tar parser.
//! A plain TAR can seek past rejected entries; a compressed TAR must decode
//! every preceding byte, so its whole decoded stream (headers, skipped files,
//! padding and trailer included) is subject to the query's byte budget.
use std::{
    fs::File,
    io::{self, BufReader, Read, Seek, SeekFrom},
    path::Path,
    sync::atomic::{AtomicBool, Ordering},
    time::UNIX_EPOCH,
};

use bzip2::read::MultiBzDecoder;
use flate2::read::MultiGzDecoder;
use lz4_flex::frame::FrameDecoder;
use lzma_rust2::XzReader;
use tar::Header;
use zstd::stream::read::Decoder as ZstdDecoder;

use super::{Context, PhysicalInput};
use crate::{
    ArchiveError, Format, Result,
    error::{CANCEL_MARKER, LIMIT_MARKER, classify_io},
};

const BLOCK: usize = 512;
const MAX_EXT_HEADER: u64 = 64 * 1024;
const MAX_DECODER_KIB: u32 = 32 * 1024;
const ZSTD_WINDOW_LOG: u32 = 25;
const IO_CHUNK: usize = 16 * 1024;
const MAX_STRUCTURAL_HEADERS: usize = 2 * super::MAX_ENTRIES;

struct Guarded<'a, R> {
    inner: R,
    remaining: u64,
    cancelled: &'a AtomicBool,
}

impl<R: Read> Read for Guarded<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.cancelled.load(Ordering::Relaxed) {
            return Err(io::Error::other(CANCEL_MARKER));
        }
        if buf.is_empty() {
            return Ok(0);
        }
        let max = buf.len().min(IO_CHUNK);
        // Probe one byte at the exact ceiling to distinguish EOF from data.
        let ask = self.remaining.saturating_add(1).min(max as u64) as usize;
        let n = self.inner.read(&mut buf[..ask])?;
        if n as u64 > self.remaining {
            return Err(io::Error::other(LIMIT_MARKER));
        }
        self.remaining -= n as u64;
        Ok(n)
    }
}

// FrameDecoder returns EOF when a block header is missing. Validate a standard
// single frame structurally first so truncated data cannot be reported as a
// successful text match. Block data are skipped by seeking, not decompressed.
fn validate_lz4_frame(file: &mut File, budget: u64, cancelled: &AtomicBool) -> Result<()> {
    let len = file.metadata()?.len();
    if len > budget.saturating_add(1024 * 1024) {
        return Err(ArchiveError::limit("Sift LZ4 input size"));
    }
    let mut head = [0u8; 6];
    file.read_exact(&mut head)?;
    if head[..4] != [0x04, 0x22, 0x4d, 0x18] {
        return Err(ArchiveError::Unsupported(
            "Sift nonstandard LZ4 frame".into(),
        ));
    }
    let flags = head[4];
    if (flags >> 6) != 1 || flags & 0x03 != 0 {
        return Err(ArchiveError::Unsupported(
            "Sift LZ4 dictionary or flags".into(),
        ));
    }
    let max_block = match (head[5] >> 4) & 7 {
        4 => 64 * 1024,
        5 => 256 * 1024,
        6 => 1024 * 1024,
        7 => 4 * 1024 * 1024,
        _ => return Err(ArchiveError::invalid("Sift LZ4 block size")),
    };
    let skip = if flags & 0x08 != 0 { 9 } else { 1 };
    file.seek(SeekFrom::Current(skip))?;
    for _ in 0..MAX_STRUCTURAL_HEADERS {
        if cancelled.load(Ordering::Relaxed) {
            return Err(ArchiveError::Cancelled);
        }
        let mut bytes = [0; 4];
        file.read_exact(&mut bytes)?;
        let block = u32::from_le_bytes(bytes) & 0x7fff_ffff;
        if block == 0 {
            if bytes != [0; 4] {
                return Err(ArchiveError::invalid("Sift LZ4 block length"));
            }
            let trailer = if flags & 0x04 != 0 { 4 } else { 0 };
            if file.stream_position()?.checked_add(trailer) != Some(len) {
                return Err(ArchiveError::Unsupported(
                    "Sift concatenated or truncated LZ4 frame".into(),
                ));
            }
            file.seek(SeekFrom::Start(0))?;
            return Ok(());
        }
        if block > max_block {
            return Err(ArchiveError::invalid("Sift LZ4 oversized block"));
        }
        let checksum = if flags & 0x10 != 0 { 4 } else { 0 };
        let next = u64::from(block) + checksum;
        let target = file
            .stream_position()?
            .checked_add(next)
            .filter(|v| *v < len)
            .ok_or_else(|| ArchiveError::invalid("Sift truncated LZ4 block"))?;
        file.seek(SeekFrom::Start(target))?;
    }
    Err(ArchiveError::limit("Sift LZ4 frame block count"))
}

fn decoder<'a>(
    mut file: File,
    format: Format,
    budget: u64,
    cancelled: &'a AtomicBool,
) -> Result<Guarded<'a, Box<dyn Read + 'a>>> {
    if matches!(format, Format::Lz4 | Format::TarLz4) {
        validate_lz4_frame(&mut file, budget, cancelled)?;
    }
    // Bound compressed input independently as malformed streams may produce
    // little or no output. Permit modest format/header overhead.
    let buffered = BufReader::new(Guarded {
        inner: file,
        remaining: budget.saturating_add(1024 * 1024),
        cancelled,
    });
    let reader: Box<dyn Read + 'a> = match format {
        Format::Gzip | Format::TarGz => Box::new(MultiGzDecoder::new(buffered)),
        Format::Bzip2 | Format::TarBz2 => Box::new(MultiBzDecoder::new(buffered)),
        Format::Xz | Format::TarXz => Box::new(crate::io_util::FuseErrorReader::new(
            XzReader::new_mem_limit(buffered, true, MAX_DECODER_KIB),
        )),
        Format::Zstd | Format::TarZst => {
            let mut d = ZstdDecoder::with_buffer(buffered).map_err(classify_io)?;
            d.window_log_max(ZSTD_WINDOW_LOG).map_err(classify_io)?;
            Box::new(d)
        }
        // FrameDecoder restricts block sizes to its fixed BlockSize variants;
        // no arbitrary dictionary size can be selected by a frame header.
        Format::Lz4 | Format::TarLz4 => Box::new(FrameDecoder::new(buffered)),
        _ => return Err(ArchiveError::Unsupported(format.label().into())),
    };
    Ok(Guarded {
        inner: reader,
        remaining: budget,
        cancelled,
    })
}

enum TarSource<'a> {
    Plain {
        file: BufReader<PhysicalInput>,
        len: u64,
        pos: u64,
    },
    Compressed(Guarded<'a, Box<dyn Read + 'a>>),
}

impl Read for TarSource<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        match self {
            Self::Plain { file, pos, .. } => {
                let n = file.read(buf)?;
                *pos += n as u64;
                Ok(n)
            }
            Self::Compressed(reader) => reader.read(buf),
        }
    }
}

impl TarSource<'_> {
    fn skip(&mut self, count: u64, cx: &Context<'_>) -> Result<()> {
        cx.check()?;
        if count == 0 {
            return Ok(());
        }
        match self {
            Self::Plain { file, len, pos } => {
                let target = pos
                    .checked_add(count)
                    .filter(|end| end <= len)
                    .ok_or_else(|| ArchiveError::invalid("Sift truncated TAR entry"))?;
                if let Ok(delta) = i64::try_from(count) {
                    // Small adjacent payloads and padding already in the
                    // read buffer need neither a read nor a seek syscall.
                    file.seek_relative(delta)?;
                } else {
                    file.seek(SeekFrom::Start(target))?;
                }
                *pos = target;
                Ok(())
            }
            Self::Compressed(reader) => drain_exact(reader, count, cx),
        }
    }

    fn check_range(&mut self, count: u64) -> Result<()> {
        if let Self::Plain { pos, len, .. } = self
            && pos.checked_add(count).is_none_or(|end| end > *len)
        {
            return Err(ArchiveError::invalid("Sift truncated TAR entry"));
        }
        Ok(())
    }
}

fn drain_exact<R: Read + ?Sized>(reader: &mut R, mut count: u64, cx: &Context<'_>) -> Result<()> {
    let mut buf = [0u8; IO_CHUNK];
    while count != 0 {
        cx.check()?;
        let n = reader
            .read(&mut buf[..count.min(IO_CHUNK as u64) as usize])
            .map_err(classify_io)?;
        if n == 0 {
            return Err(ArchiveError::invalid("Sift truncated TAR entry"));
        }
        count -= n as u64;
    }
    Ok(())
}

#[derive(Default, Debug)]
struct Pax {
    path: Option<String>,
    size: Option<u64>,
    mtime_ms: Option<Option<u64>>,
}

fn pax_time(text: &str) -> Result<Option<u64>> {
    let text = text.strip_prefix('+').unwrap_or(text);
    let neg = text.starts_with('-');
    let unsigned = text.strip_prefix('-').unwrap_or(text);
    let (seconds, fraction) = unsigned.split_once('.').unwrap_or((unsigned, ""));
    if seconds.is_empty()
        || !seconds.bytes().all(|b| b.is_ascii_digit())
        || !fraction.bytes().all(|b| b.is_ascii_digit())
    {
        return Err(ArchiveError::invalid("Sift invalid PAX mtime"));
    }
    if neg {
        return Ok(None);
    }
    let s: u64 = seconds.parse().map_err(ArchiveError::invalid)?;
    let mut millis = 0u64;
    for i in 0..3 {
        millis *= 10;
        if let Some(b) = fraction.as_bytes().get(i) {
            millis += u64::from(*b - b'0');
        }
    }
    s.checked_mul(1000)
        .and_then(|v| v.checked_add(millis))
        .map(Some)
        .ok_or_else(|| ArchiveError::invalid("Sift PAX mtime overflow"))
}

fn parse_pax(mut bytes: &[u8]) -> Result<Pax> {
    let mut result = Pax::default();
    while !bytes.is_empty() {
        let sep = bytes
            .iter()
            .take(12)
            .position(|b| *b == b' ')
            .ok_or_else(|| ArchiveError::invalid("Sift malformed PAX length"))?;
        let len: usize = std::str::from_utf8(&bytes[..sep])
            .map_err(ArchiveError::invalid)?
            .parse()
            .map_err(ArchiveError::invalid)?;
        if len <= sep + 2 || len > bytes.len() || bytes[len - 1] != b'\n' {
            return Err(ArchiveError::invalid("Sift truncated PAX record"));
        }
        let field = &bytes[sep + 1..len - 1];
        let eq = field
            .iter()
            .position(|b| *b == b'=')
            .ok_or_else(|| ArchiveError::invalid("Sift malformed PAX field"))?;
        let key = &field[..eq];
        let value = &field[eq + 1..];
        // The sparse format stores separate maps before actual data. It cannot
        // safely be interpreted by a normal-member scanner.
        if key.starts_with(b"GNU.sparse") || key == b"SCHILY.realsize" {
            return Err(ArchiveError::Unsupported("Sift sparse TAR".into()));
        }
        match key {
            b"path" => {
                let path = std::str::from_utf8(value).map_err(ArchiveError::invalid)?;
                if path.len() > super::MAX_NAME || path.is_empty() || path.contains('\0') {
                    return Err(ArchiveError::limit("Sift PAX path"));
                }
                result.path = Some(path.to_owned());
            }
            b"size" => {
                result.size = Some(
                    std::str::from_utf8(value)
                        .map_err(ArchiveError::invalid)?
                        .parse()
                        .map_err(ArchiveError::invalid)?,
                );
            }
            b"mtime" => {
                result.mtime_ms = Some(pax_time(
                    std::str::from_utf8(value).map_err(ArchiveError::invalid)?,
                )?);
            }
            _ => {}
        }
        bytes = &bytes[len..];
    }
    Ok(result)
}

fn padded_size(size: u64) -> Result<u64> {
    size.checked_add((BLOCK - 1) as u64)
        .map(|v| v & !((BLOCK - 1) as u64))
        .ok_or_else(|| ArchiveError::invalid("Sift TAR size overflow"))
}

fn validate_header(h: &Header) -> Result<()> {
    let bytes = h.as_bytes();
    let sum: u32 = bytes
        .iter()
        .enumerate()
        .map(|(i, &b)| u32::from(if (148..156).contains(&i) { b' ' } else { b }))
        .sum();
    if h.cksum()? != sum {
        return Err(ArchiveError::invalid("Sift TAR checksum"));
    }
    Ok(())
}

fn charge_metadata(input: &TarSource<'_>, cx: &mut Context<'_>, bytes: u64) -> Result<()> {
    match input {
        TarSource::Plain { .. } => cx.charge(bytes),
        TarSource::Compressed(_) => Ok(()),
    }
}

fn account_decoded(input: &TarSource<'_>, cx: &mut Context<'_>) -> Result<()> {
    if let TarSource::Compressed(reader) = input {
        cx.charge(cx.remaining.saturating_sub(reader.remaining))?;
    }
    Ok(())
}

fn scan_tar(file: File, format: Format, cx: &mut Context<'_>) -> Result<()> {
    let budget = cx.total_left();
    let mut input = if format == Format::Tar {
        let len = file.metadata()?.len();
        TarSource::Plain {
            file: BufReader::with_capacity(IO_CHUNK, PhysicalInput::new(file, cx.isolated)),
            len,
            pos: 0,
        }
    } else {
        TarSource::Compressed(decoder(file, format, budget, cx.cancelled)?)
    };
    let mut longname = None;
    let mut local = None::<Pax>;
    let mut global = Pax::default();
    let mut header_count = 0;
    let mut longlink = false;
    loop {
        cx.check()?;
        header_count += 1;
        if header_count > MAX_STRUCTURAL_HEADERS {
            return Err(ArchiveError::limit("Sift TAR header count"));
        }
        let mut h = Header::new_old();
        charge_metadata(&input, cx, BLOCK as u64)?;
        input.read_exact(h.as_mut_bytes()).map_err(classify_io)?;
        account_decoded(&input, cx)?;
        if h.as_bytes().iter().all(|&b| b == 0) {
            // A proper TAR end marker consists of two zero blocks. For
            // compressed inputs, drain the trailer to verify the checksum.
            if longname.is_some() || local.is_some() || longlink {
                return Err(ArchiveError::invalid("Sift orphan TAR extension"));
            }
            charge_metadata(&input, cx, BLOCK as u64)?;
            input.read_exact(h.as_mut_bytes()).map_err(classify_io)?;
            if h.as_bytes().iter().any(|&b| b != 0) {
                return Err(ArchiveError::invalid("Sift invalid TAR trailer"));
            }
            if let TarSource::Compressed(reader) = &mut input {
                let mut buf = [0; IO_CHUNK];
                loop {
                    cx.check()?;
                    let n = reader.read(&mut buf).map_err(classify_io)?;
                    if n == 0 {
                        break;
                    }
                    if buf[..n].iter().any(|&b| b != 0) {
                        return Err(ArchiveError::Unsupported("Sift concatenated TAR".into()));
                    }
                }
            }
            account_decoded(&input, cx)?;
            return Ok(());
        }
        validate_header(&h)?;
        let t = h.entry_type();
        let raw_size = h.entry_size()?;
        if t.is_gnu_sparse() {
            return Err(ArchiveError::Unsupported("Sift sparse TAR".into()));
        }
        if t.is_gnu_longname()
            || t.is_gnu_longlink()
            || t.is_pax_local_extensions()
            || t.is_pax_global_extensions()
        {
            if raw_size > MAX_EXT_HEADER {
                return Err(ArchiveError::limit("Sift TAR extension size"));
            }
            let padded = padded_size(raw_size)?;
            input.check_range(padded)?;
            charge_metadata(&input, cx, raw_size)?;
            let mut data = vec![0; raw_size as usize];
            input.read_exact(&mut data).map_err(classify_io)?;
            input.skip(padded - raw_size, cx)?;
            account_decoded(&input, cx)?;
            if t.is_gnu_longname() {
                if longname.is_some() {
                    return Err(ArchiveError::invalid("Sift duplicate GNU LongName"));
                }
                let p = data.split(|b| *b == 0).next().unwrap_or_default();
                if p.is_empty() || p.len() > super::MAX_NAME {
                    return Err(ArchiveError::limit("Sift GNU LongName"));
                }
                longname = Some(String::from_utf8_lossy(p).into_owned());
            } else if t.is_gnu_longlink() {
                if longlink {
                    return Err(ArchiveError::invalid("Sift duplicate GNU LongLink"));
                }
                longlink = true;
            } else if t.is_pax_local_extensions() {
                if local.is_some() {
                    return Err(ArchiveError::invalid("Sift duplicate local PAX"));
                }
                local = Some(parse_pax(&data)?);
            } else {
                let update = parse_pax(&data)?;
                // Global path/size overrides have ambiguous semantics and
                // could make physical and logical member boundaries diverge.
                if update.path.is_some() || update.size.is_some() {
                    return Err(ArchiveError::Unsupported(
                        "Sift global PAX path/size".into(),
                    ));
                }
                if update.mtime_ms.is_some() {
                    global.mtime_ms = update.mtime_ms;
                }
            }
            continue;
        }
        let pax = local.take().unwrap_or_default();
        if let (Some(pax_path), Some(gnu_path)) = (&pax.path, &longname)
            && pax_path != gnu_path
        {
            return Err(ArchiveError::invalid(
                "Sift inconsistent extended TAR paths",
            ));
        }
        let name = pax
            .path
            .or_else(|| longname.take())
            .unwrap_or_else(|| String::from_utf8_lossy(&h.path_bytes()).into_owned())
            .replace('\\', "/");
        longname = None;
        longlink = false;
        let size = pax.size.unwrap_or(raw_size);
        let padded = padded_size(size)?;
        input.check_range(padded)?;
        let modified = pax
            .mtime_ms
            .or(global.mtime_ms)
            .unwrap_or_else(|| h.mtime().ok()?.checked_mul(1000));
        let is_dir = t.is_dir();
        let search = cx.record(
            &name,
            Some(if is_dir { 0 } else { size }),
            modified,
            is_dir,
            false,
        )?;
        if search && (t.is_file() || t.is_contiguous()) {
            let remaining = {
                let mut body = (&mut input).take(size);
                cx.consume(&name, &mut body, Some(size))
                    .map_err(|err| match err {
                        ArchiveError::Io(e) => classify_io(e),
                        _ => err,
                    })?;
                body.limit()
            };
            // consume may stop at the first binary/oversize observation. Still
            // account for bytes needed to reach the next header.
            input.skip(remaining + (padded - size), cx)?;
        } else {
            input.skip(padded, cx)?;
        }
        // For plain TAR, there is no encompassing checksum or decoder trailer.
        // A completed content query can stop here without scanning later entries.
        if cx.done() && format == Format::Tar {
            return Ok(());
        }
        // Budget includes structural bytes and all decoded skipped members,
        // not just those actually examined for text.
        account_decoded(&input, cx)?;
    }
}

pub(super) fn scan(
    file: File,
    format: Format,
    name_hint: &str,
    cx: &mut Context<'_>,
) -> Result<()> {
    if format.is_tar() {
        let result = scan_tar(file, format, cx);
        if format != Format::Tar && result.is_err() {
            // A compressed TAR's outer checksum is only verified at EOF.
            // Do not promote provisional content hits if scanning stops at a
            // budget/format failure before that integrity check.
            cx.report.matches.clear();
            cx.found.fill(false);
        }
        return result;
    }
    if !format.is_single_stream() {
        return Err(ArchiveError::Unsupported(format.label().into()));
    }
    let name = Path::new(name_hint)
        .file_stem()
        .and_then(|s| s.to_str())
        .filter(|s| !s.is_empty())
        .ok_or_else(|| ArchiveError::invalid("Sift stream name"))?;
    let name = crate::io_util::sanitize_entry_name(name)?;
    let modified = file
        .metadata()?
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .and_then(|d| u64::try_from(d.as_millis()).ok());
    // There is no independently authenticated uncompressed size in the metadata.
    // In particular, gzip ISIZE is only modulo 2^32.
    if cx.record(&name, None, modified, false, false)? {
        let budget = cx.total_left().min(cx.member_limit()).saturating_add(1);
        let mut reader = decoder(file, format, budget, cx.cancelled)?;
        cx.consume(&name, &mut reader, None)
            .map_err(|err| match err {
                ArchiveError::Io(e) => classify_io(e),
                _ => err,
            })?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::{Value, json};
    use std::io::{Cursor, Write};

    fn report(bytes: &[u8], name: &str, request: Value) -> Value {
        let mut file = tempfile::tempfile().unwrap();
        file.write_all(bytes).unwrap();
        serde_json::from_str(
            &crate::sift::scan_json(file, name, &request.to_string(), &AtomicBool::new(false))
                .unwrap(),
        )
        .unwrap()
    }

    fn tar(entries: &[(&str, &[u8])]) -> Vec<u8> {
        let mut builder = tar::Builder::new(Vec::new());
        for (name, payload) in entries {
            let mut header = Header::new_gnu();
            header.set_size(payload.len() as u64);
            header.set_mode(0o644);
            header.set_mtime(1200);
            header.set_cksum();
            builder
                .append_data(&mut header, name, Cursor::new(payload))
                .unwrap();
        }
        builder.into_inner().unwrap()
    }

    fn gzip(data: &[u8]) -> Vec<u8> {
        let mut encoder = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::fast());
        encoder.write_all(data).unwrap();
        encoder.finish().unwrap()
    }

    #[test]
    fn tar_names_index_and_multiple_terms() {
        let text = "first\nРусский текст needle".as_bytes();
        let long = format!("folder/{}/note.txt", "a".repeat(180));
        let archive = tar(&[(&long, text), ("folder/other.md", b"second")]);
        for (bytes, name) in [
            (archive.clone(), "fixture.tar"),
            (gzip(&archive), "fixture.tar.gz"),
        ] {
            let result = report(
                &bytes,
                name,
                json!({
                    "includeIndex": true,
                    "needles": ["needle", "second", "русский"],
                    "caseSensitive": false,
                }),
            );
            assert_eq!(result["entries"].as_array().unwrap().len(), 2);
            assert_eq!(result["entries"][0]["name"], long);
            assert_eq!(result["entries"][0]["mtimeMs"], 1200000);
            assert_eq!(result["matches"].as_array().unwrap().len(), 3);
            assert_eq!(result["matches"][0]["line"], 2);
            assert_eq!(result["matches"][1]["name"], "folder/other.md");
        }
    }

    #[test]
    fn plain_tar_seeks_skipped_members_but_compressed_tar_counts_skips() {
        let binary = vec![0u8; 80_000];
        let archive = tar(&[("payload.bin", &binary), ("hit.txt", b"needle")]);
        let request = json!({
            "needles": ["needle"],
            "extensions": ["txt"],
            "totalBytes": 4096,
            "memberBytes": 1024,
            "includeIndex": true
        });
        let plain = report(&archive, "fixture.tar", request.clone());
        assert_eq!(plain["matches"].as_array().unwrap().len(), 1);
        assert_eq!(plain["truncated"], false);
        let compressed = report(&gzip(&archive), "fixture.tar.gz", request);
        assert_eq!(compressed["truncated"], true);
        assert_eq!(compressed["matches"].as_array().unwrap().len(), 0);
    }

    #[test]
    fn single_gzip_checks_entire_payload_utf8_and_limit() {
        let request = json!({"needles": ["needle"], "includeIndex": true,
            "memberBytes": 64, "totalBytes": 4096});
        let found = report(&gzip(b"needle"), "test.txt.gz", request.clone());
        assert_eq!(found["matches"].as_array().unwrap().len(), 1);
        assert_eq!(found["entries"][0]["name"], "test.txt");
        assert!(found["entries"][0]["size"].is_null());
        let binary = report(&gzip(b"needle\n\0"), "test.txt.gz", request.clone());
        assert!(binary["matches"].as_array().unwrap().is_empty());
        assert_eq!(binary["skippedBinary"], 1);
        let large = gzip(&[b'x'; 128]);
        let bounded = report(&large, "test.txt.gz", request);
        assert!(bounded["matches"].as_array().unwrap().is_empty());
        assert_eq!(bounded["skippedLimit"], 1);
    }

    #[test]
    fn bounded_compressor_variants_decode_regular_streams() {
        let payload = b"alpha\nneedle\n";
        let mut bz = bzip2::write::BzEncoder::new(Vec::new(), bzip2::Compression::fast());
        bz.write_all(payload).unwrap();
        let mut xz =
            lzma_rust2::XzWriter::new(Vec::new(), lzma_rust2::XzOptions::with_preset(1)).unwrap();
        xz.write_all(payload).unwrap();
        let mut lz = lz4_flex::frame::FrameEncoder::new(Vec::new());
        lz.write_all(payload).unwrap();
        let fixtures = [
            ("fixture.txt.bz2", bz.finish().unwrap()),
            ("fixture.txt.xz", xz.finish().unwrap()),
            (
                "fixture.txt.zst",
                zstd::stream::encode_all(Cursor::new(payload), 1).unwrap(),
            ),
            ("fixture.txt.lz4", lz.finish().unwrap()),
        ];
        for (name, bytes) in fixtures {
            let found = report(
                &bytes,
                name,
                json!({"needles": ["needle"], "includeIndex": true}),
            );
            assert_eq!(found["matches"].as_array().unwrap().len(), 1, "{name}");
            assert_eq!(found["matches"][0]["line"], 2, "{name}");
        }
    }

    #[test]
    fn pax_metadata_is_bounded_and_malformed_records_rejected() {
        let p = parse_pax(b"15 path=a.txt\n").unwrap_err();
        assert!(matches!(p, ArchiveError::Invalid(_)));
        let p = parse_pax(b"14 path=a.txt\n").unwrap();
        assert_eq!(p.path.as_deref(), Some("a.txt"));
        assert_eq!(pax_time("123.45").unwrap(), Some(123450));
        assert_eq!(pax_time("-123.45").unwrap(), None);
        assert!(pax_time("123.x").is_err());
    }

    #[test]
    fn bounded_reader_handles_cancellation_and_exact_eof() {
        let cancel = AtomicBool::new(false);
        let mut reader = Guarded {
            inner: Cursor::new(b"abcd"),
            remaining: 3,
            cancelled: &cancel,
        };
        let mut buf = [0u8; 3];
        assert_eq!(reader.read(&mut buf).unwrap(), 3);
        assert!(
            reader
                .read(&mut buf)
                .unwrap_err()
                .to_string()
                .contains(LIMIT_MARKER)
        );
        cancel.store(true, Ordering::Relaxed);
        assert!(
            reader
                .read(&mut buf)
                .unwrap_err()
                .to_string()
                .contains(CANCEL_MARKER)
        );

        let cancel = AtomicBool::new(false);
        let mut reader = Guarded {
            inner: Cursor::new(b"abc"),
            remaining: 3,
            cancelled: &cancel,
        };
        assert_eq!(reader.read(&mut buf).unwrap(), 3);
        assert_eq!(reader.read(&mut buf).unwrap(), 0);
    }
}
