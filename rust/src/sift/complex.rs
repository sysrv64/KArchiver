//! Bounded adapters for 7z and RAR. Nothing is extracted to disk.
//!
//! 7z streaming APIs buffer packed folders and can allocate a dictionary from
//! untrusted coder properties. Sift instead uses the existing public header
//! parser and individual, bounded codecs; unsupported coder chains are skipped.
//! RAR uses the library's seekable source, private workspace ceilings and
//! verified member reads. Multivolume inputs are not reopened by pathname.

use super::folder_capture::{FOLDER_LIMIT, FolderCapture};
use super::{Context, MAX_ENTRIES, MIB, PhysicalInput};
use crate::{ArchiveError, Format, Result};
use std::io::{BufReader, Cursor, Read, Seek, SeekFrom};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;
use zesven::checksum::{Checksum, Crc32};
use zesven::codec::{self, method};
use zesven::format::{
    SIGNATURE_HEADER_SIZE,
    header::StartHeader,
    parser::{ArchiveHeader, HeaderParser},
    property_id,
    streams::{Folder, PackInfo, UnpackInfo},
};

const HEADER_LIMIT: u64 = 4 * MIB;
const DICT_LIMIT: u64 = 16 * MIB;

pub(super) fn scan(file: PhysicalInput, format: Format, cx: &mut Context<'_>) -> Result<()> {
    match format {
        Format::SevenZ => sevenz(file, cx),
        Format::Rar => rar(file, cx),
        _ => unreachable!("complex format dispatch"),
    }
}

// Metadata parsing itself can contain long loops over archive-supplied tables.
// Observe cancellation on each underlying parser read, not just at entry iteration.
struct CancelReader<'a, R> {
    inner: R,
    cancelled: &'a AtomicBool,
}

impl<R: Read> Read for CancelReader<'_, R> {
    fn read(&mut self, buffer: &mut [u8]) -> std::io::Result<usize> {
        if self.cancelled.load(Ordering::Relaxed) {
            return Err(std::io::Error::other("Sift cancelled"));
        }
        self.inner.read(buffer)
    }
}

fn zerr(error: zesven::Error) -> ArchiveError {
    match error {
        zesven::Error::PasswordRequired => ArchiveError::password_required("7z header"),
        zesven::Error::ResourceLimitExceeded(msg) => ArchiveError::limit(msg),
        _ => ArchiveError::invalid(error),
    }
}

fn bounded_decoder<'a>(
    input: impl std::io::BufRead + Send + 'a,
    folder: &Folder,
    unpack_size: u64,
) -> Result<Box<dyn Read + 'a>> {
    if folder.coders.iter().any(|c| c.method_id == method::AES) {
        return Err(ArchiveError::password_required("encrypted 7z data"));
    }
    if folder.coders.len() != 1
        || folder.packed_streams.as_slice() != [0]
        || !folder.bind_pairs.is_empty()
    {
        return Err(ArchiveError::Unsupported("Sift 7z coder chain".into()));
    }
    let coder = &folder.coders[0];
    if coder.num_in_streams != 1 || coder.num_out_streams != 1 {
        return Err(ArchiveError::Unsupported(
            "Sift 7z multi-stream coder".into(),
        ));
    }
    let props = coder.properties.as_deref().unwrap_or_default();
    Ok(match coder.method_id.as_slice() {
        method::COPY => Box::new(input),
        method::LZMA => {
            if props.len() != 5 {
                return Err(ArchiveError::invalid("7z LZMA properties"));
            }
            let dict = u32::from_le_bytes(props[1..].try_into().unwrap());
            if u64::from(dict) > DICT_LIMIT {
                return Err(ArchiveError::limit("Sift 7z dictionary"));
            }
            Box::new(codec::LzmaDecoder::new(input, props, unpack_size).map_err(zerr)?)
        }
        method::LZMA2 => {
            if props.len() != 1 {
                return Err(ArchiveError::invalid("7z LZMA2 properties"));
            }
            let dict = codec::lzma::decode_lzma2_dict_size(props[0]).map_err(zerr)?;
            if u64::from(dict) > DICT_LIMIT {
                return Err(ArchiveError::limit("Sift 7z dictionary"));
            }
            Box::new(codec::Lzma2Decoder::new(input, props).map_err(zerr)?)
        }
        method::DEFLATE => Box::new(codec::DeflateDecoder::new(input)),
        method::BZIP2 => Box::new(codec::Bzip2Decoder::new(input)),
        _ => return Err(ArchiveError::Unsupported("Sift 7z coder".into())),
    })
}

fn checked_read(reader: &mut dyn Read, size: u64, cancelled: &AtomicBool) -> Result<Vec<u8>> {
    let count = usize::try_from(size).map_err(ArchiveError::limit)?;
    let mut data = Vec::new();
    data.try_reserve_exact(count).map_err(ArchiveError::limit)?;
    data.resize(count, 0);
    for chunk in data.chunks_mut(16 * 1024) {
        if cancelled.load(Ordering::Relaxed) {
            return Err(ArchiveError::Cancelled);
        }
        reader.read_exact(chunk)?;
    }
    Ok(data)
}

fn check_crc(data: &[u8], expected: Option<u32>) -> Result<()> {
    if expected.is_some_and(|n| Crc32::compute(data) != n) {
        Err(ArchiveError::invalid("7z CRC mismatch"))
    } else {
        Ok(())
    }
}

fn header(file: &mut PhysicalInput, cx: &Context<'_>) -> Result<(StartHeader, ArchiveHeader)> {
    file.seek(SeekFrom::Start(0))?;
    let start = StartHeader::parse(file).map_err(zerr)?;
    let limit = zesven::ResourceLimits::default()
        .max_entries(MAX_ENTRIES)
        .max_header_bytes(HEADER_LIMIT);
    if start.next_header_size == 0 {
        return Ok((start, ArchiveHeader::default()));
    }
    if start.next_header_size > HEADER_LIMIT {
        return Err(ArchiveError::limit("Sift 7z header bytes"));
    }
    let pos = start.next_header_position();
    let len = file.length()?;
    if pos
        .checked_add(start.next_header_size)
        .is_none_or(|end| end > len)
    {
        return Err(ArchiveError::invalid("7z header outside input"));
    }
    file.seek(SeekFrom::Start(pos))?;
    let bytes = checked_read(file, start.next_header_size, cx.cancelled)?;
    check_crc(&bytes, Some(start.next_header_crc))?;
    let plain = if bytes.first() == Some(&property_id::ENCODED_HEADER) {
        // Parse only the encoded envelope; do not let the general parser recursively
        // decode arbitrary coders/dictionaries embedded in metadata.
        let mut input = CancelReader {
            inner: Cursor::new(&bytes[1..]),
            cancelled: cx.cancelled,
        };
        let mut pack = None;
        let mut folders = None;
        loop {
            cx.check()?;
            let mut marker = [0];
            input.read_exact(&mut marker)?;
            match marker[0] {
                property_id::END => break,
                property_id::PACK_INFO if pack.is_none() => {
                    pack = Some(PackInfo::parse(&mut input, &limit).map_err(zerr)?);
                }
                property_id::UNPACK_INFO if folders.is_none() => {
                    folders = Some(UnpackInfo::parse(&mut input, &limit).map_err(zerr)?);
                }
                property_id::SUBSTREAMS_INFO if folders.is_some() => {
                    let _ = zesven::format::streams::SubStreamsInfo::parse(
                        &mut input,
                        &folders.as_ref().unwrap().folders,
                        &limit,
                    )
                    .map_err(zerr)?;
                }
                _ => return Err(ArchiveError::invalid("7z encoded header structure")),
            }
        }
        let pack = pack.ok_or_else(|| ArchiveError::invalid("missing 7z header pack"))?;
        let folders = folders.ok_or_else(|| ArchiveError::invalid("missing 7z header folder"))?;
        if pack.pack_sizes.len() != 1 || folders.folders.len() != 1 {
            return Err(ArchiveError::Unsupported(
                "Sift 7z encoded header layout".into(),
            ));
        }
        let folder = &folders.folders[0];
        let unpack = folder
            .final_unpack_size()
            .ok_or_else(|| ArchiveError::invalid("7z header size"))?;
        let packed = pack.pack_sizes[0];
        let offset = SIGNATURE_HEADER_SIZE
            .checked_add(pack.pack_pos)
            .ok_or_else(|| ArchiveError::invalid("7z offset"))?;
        if packed > HEADER_LIMIT || unpack > HEADER_LIMIT {
            return Err(ArchiveError::limit("Sift encoded 7z header bytes"));
        }
        if offset.checked_add(packed).is_none_or(|end| end > pos) {
            return Err(ArchiveError::invalid(
                "7z encoded header outside packed data",
            ));
        }
        file.seek(SeekFrom::Start(offset))?;
        let packed_bytes = checked_read(file, packed, cx.cancelled)?;
        check_crc(&packed_bytes, pack.pack_crcs.first().copied().flatten())?;
        let mut decoder = bounded_decoder(Cursor::new(packed_bytes), folder, unpack)?;
        let plain = checked_read(&mut *decoder, unpack, cx.cancelled)?;
        check_crc(&plain, folder.unpack_crc)?;
        plain
    } else {
        bytes
    };
    cx.check()?;
    let hdr = HeaderParser::with_limits(limit)
        .parse_header(&mut CancelReader {
            inner: Cursor::new(plain),
            cancelled: cx.cancelled,
        })
        .map_err(zerr)?;
    Ok((start, hdr))
}

fn sevenz(mut file: PhysicalInput, cx: &mut Context<'_>) -> Result<()> {
    let (start, hdr) = header(&mut file, cx)?;
    let folders = hdr.folders();
    let mut layout: Vec<Vec<(usize, bool)>> = (0..folders.len()).map(|_| Vec::new()).collect();
    let mut folder_index = 0;
    let mut stream_index = 0;
    for (idx, entry) in hdr.entries().iter().enumerate() {
        cx.check()?;
        if entry.is_anti {
            continue;
        }
        let name = entry.name.replace('\\', "/");
        let folder = if entry.has_stream {
            if let Some(counts) = hdr
                .substreams_info
                .as_ref()
                .map(|ss| &ss.num_unpack_streams_in_folders)
            {
                while folder_index < counts.len() && counts[folder_index] == 0 {
                    folder_index += 1;
                    stream_index = 0;
                }
            }
            Some(
                folders
                    .get(folder_index)
                    .ok_or_else(|| ArchiveError::invalid("7z missing stream folder"))?,
            )
        } else {
            None
        };
        let encrypted = folder.is_some_and(|f| f.coders.iter().any(|c| c.method_id == method::AES));
        let mtime = entry
            .mtime
            .and_then(|raw| raw.checked_sub(116_444_736_000_000_000))
            .map(|raw| raw / 10_000);
        let matches = cx.record(
            &name,
            Some(entry.size),
            mtime,
            entry.is_directory,
            encrypted,
        )?;
        let symlink = entry
            .attributes
            .is_some_and(|attr| attr & 0x400 != 0 || (attr >> 16) & 0o170000 == 0o120000);
        if folder.is_some() {
            layout[folder_index].push((idx, matches && !symlink && entry.size > 0));
            stream_index += 1;
            let streams = hdr
                .substreams_info
                .as_ref()
                .and_then(|ss| ss.num_unpack_streams_in_folders.get(folder_index))
                .copied()
                .unwrap_or(1);
            if stream_index >= streams {
                folder_index += 1;
                stream_index = 0;
            }
        }
    }
    if !layout
        .iter()
        .any(|items| items.iter().any(|(_, selected)| *selected))
    {
        return Ok(());
    }
    let pack = hdr
        .pack_info
        .as_ref()
        .ok_or_else(|| ArchiveError::invalid("7z missing pack info"))?;
    let mut offset = SIGNATURE_HEADER_SIZE
        .checked_add(pack.pack_pos)
        .ok_or_else(|| ArchiveError::invalid("7z pack offset"))?;
    let mut packed_index = 0usize;
    for (f, members) in folders.iter().zip(layout) {
        cx.check()?;
        if cx.found.iter().all(|v| *v) {
            break;
        }
        let count = f.packed_streams.len();
        let sizes = pack
            .pack_sizes
            .get(packed_index..packed_index.saturating_add(count))
            .ok_or_else(|| ArchiveError::invalid("7z packed stream count"))?;
        let size = sizes
            .iter()
            .try_fold(0u64, |a, b| a.checked_add(*b))
            .ok_or_else(|| ArchiveError::invalid("7z packed size overflow"))?;
        let end = offset
            .checked_add(size)
            .ok_or_else(|| ArchiveError::invalid("7z packed offset overflow"))?;
        if end > start.next_header_position() {
            return Err(ArchiveError::invalid("7z packed data outside input"));
        }
        packed_index += count;
        let begin = offset;
        offset = end;
        if !members.iter().any(|(_, selected)| *selected) {
            continue;
        }
        let decoded_size = f
            .final_unpack_size()
            .ok_or_else(|| ArchiveError::invalid("7z folder unpack size"))?;
        let declared_sum = members
            .iter()
            .try_fold(0u64, |n, (idx, _)| n.checked_add(hdr.entries()[*idx].size))
            .ok_or_else(|| ArchiveError::invalid("7z member size overflow"))?;
        if declared_sum != decoded_size {
            return Err(ArchiveError::invalid("7z folder/member size mismatch"));
        }
        if decoded_size > cx.total_left().min(FOLDER_LIMIT)
            || size > FOLDER_LIMIT
            || decoded_size > size.saturating_mul(1000).max(MIB)
        {
            cx.limit();
            continue;
        }
        // Admit selected member spans before decoding. Retain only those bytes;
        // all solid predecessors still count against the existing decode budget.
        let mut spans = Vec::new();
        if spans.try_reserve_exact(members.len()).is_err() {
            cx.limit();
            continue;
        }
        let mut at = 0u64;
        for (idx, selected) in &members {
            cx.check()?;
            let next = at
                .checked_add(hdr.entries()[*idx].size)
                .ok_or_else(|| ArchiveError::invalid("7z member offset overflow"))?;
            if *selected {
                spans.push(at..next);
            }
            at = next;
        }
        let capture = match FolderCapture::new(decoded_size, &spans, f.unpack_crc) {
            Ok(capture) => capture,
            Err(ArchiveError::LimitExceeded(_)) => {
                cx.limit();
                continue;
            }
            Err(error) => return Err(error),
        };
        file.seek(SeekFrom::Start(begin))?;
        let input = BufReader::new((&mut file).take(size));
        let mut decoder = match bounded_decoder(input, f, decoded_size) {
            Ok(d) => d,
            Err(ArchiveError::Unsupported(_)) => {
                cx.unsupported();
                continue;
            }
            Err(ArchiveError::LimitExceeded(_)) => {
                cx.limit();
                continue;
            }
            Err(e) => return Err(e),
        };
        // Verify the entire folder CRC before exposing any selected ranges.
        // A missing CRC is not represented as successful verification.
        let (delivery, ticket) = match capture.decode(&mut *decoder, cx.cancelled) {
            Ok(capture) => capture,
            Err(ArchiveError::Cancelled) => return Err(ArchiveError::Cancelled),
            Err(_) => {
                cx.charge(decoded_size)?;
                cx.report.skipped_corrupt += 1;
                continue;
            }
        };
        let views = match delivery.open(ticket) {
            Ok(views) => views,
            Err(spanvisor::Error::Allocation) => {
                cx.charge(decoded_size)?;
                cx.limit();
                continue;
            }
            Err(error) => return Err(ArchiveError::invalid(error)),
        };
        let mut selected_views = views.into_iter();
        for (idx, selected) in members {
            let entry = &hdr.entries()[idx];
            if !selected {
                cx.charge(entry.size)?;
                continue;
            }
            let bytes = selected_views
                .next()
                .ok_or_else(|| ArchiveError::invalid("missing selected 7z member view"))?;
            if bytes.len() as u64 != entry.size {
                return Err(ArchiveError::invalid("7z selected member view length"));
            }
            if entry.size > cx.member_limit().min(cx.total_left()) {
                cx.charge(entry.size)?;
                continue;
            }
            if check_crc(bytes, entry.crc).is_err() {
                cx.report.skipped_corrupt += 1;
                cx.charge(entry.size)?;
                continue;
            }
            let before = cx.total_left();
            cx.consume(
                &entry.name.replace('\\', "/"),
                &mut Cursor::new(bytes),
                Some(entry.size),
            )?;
            // consume can early-exit on binary data, but the decoder has already
            // produced every byte in this block.
            let counted = before.saturating_sub(cx.total_left());
            cx.charge(entry.size.saturating_sub(counted))?;
        }
    }
    Ok(())
}

fn rerr(error: rars::Error) -> ArchiveError {
    if error.to_string().contains(crate::error::LIMIT_MARKER) {
        return ArchiveError::limit("Sift physical RAR read budget");
    }
    match error.root_cause() {
        rars::Error::Cancelled => ArchiveError::Cancelled,
        rars::Error::NeedPassword | rars::Error::WrongPasswordOrCorruptData => {
            ArchiveError::password_required("RAR password")
        }
        rars::Error::MemoryLimitExceeded { .. }
        | rars::Error::MemberOutputLimitExceeded { .. }
        | rars::Error::TotalOutputLimitExceeded { .. }
        | rars::Error::Rar50BufferedDecodeLimitExceeded { .. }
        | rars::Error::Rar50ScratchLimitExceeded { .. } => ArchiveError::limit(error),
        _ => ArchiveError::invalid(error),
    }
}

fn rar_options(
    token: &rars::ReadCancellation,
    member: u64,
    total: u64,
) -> rars::ArchiveReadOptions<'_> {
    rars::ArchiveReadOptions::new()
        .with_max_header_count(MAX_ENTRIES as u64)
        .with_max_header_bytes(HEADER_LIMIT)
        .with_max_reader_workspace_bytes(32 * MIB)
        .with_max_rar50_dictionary_bytes(DICT_LIMIT)
        .with_max_rar50_buffered_member_bytes(member)
        .with_max_member_output_bytes(member)
        .with_max_total_output_bytes(total)
        .with_threads(1)
        .with_rar50_decode_workers(0)
        .with_strict_member_sizes(true)
        .with_cancellation(token)
}

fn rar(file: PhysicalInput, cx: &mut Context<'_>) -> Result<()> {
    let token = rars::ReadCancellation::new();
    let cancelled = cx.cancelled;
    // Bridge the external flag into the decoder's native polling token. This
    // helper is scoped (always joined); an unwind also signals its shutdown.
    std::thread::scope(|scope| {
        let worker_token = token.clone();
        let done = std::sync::Arc::new(AtomicBool::new(false));
        let worker_done = done.clone();
        let handle = scope.spawn(move || {
            while !worker_done.load(Ordering::Relaxed) {
                if cancelled.load(Ordering::Relaxed) {
                    worker_token.cancel();
                    break;
                }
                std::thread::park_timeout(Duration::from_millis(4));
            }
        });
        struct Stop(std::sync::Arc<AtomicBool>, std::thread::Thread);
        impl Drop for Stop {
            fn drop(&mut self) {
                self.0.store(true, Ordering::Relaxed);
                self.1.unpark();
            }
        }
        let _stop = Stop(done, handle.thread().clone());
        rar_inner(file, cx, &token)
    })
}

fn rar_inner(
    file: PhysicalInput,
    cx: &mut Context<'_>,
    token: &rars::ReadCancellation,
) -> Result<()> {
    let options = rar_options(token, cx.member_limit(), cx.total_left());
    let volumes = match file {
        #[cfg(feature = "isolated-zip-inspection")]
        PhysicalInput::Isolated(reader) => {
            crate::backend::rar::open_inspection_archive(reader, options, false)?
        }
        other => {
            let archive =
                rars::ArchiveReader::read_reader_with_options(other, options).map_err(rerr)?;
            if archive.is_volume() {
                return Err(ArchiveError::Unsupported("Sift multipart RAR".into()));
            }
            vec![archive]
        }
    };
    let archive = &volumes[0];
    let members: Box<dyn Iterator<Item = _> + '_> = if volumes.len() == 1 {
        Box::new(archive.members())
    } else {
        Box::new(rars::volume_members(&volumes).map_err(rerr)?.into_iter())
    };
    let mut selected = Vec::new();
    let mut solid_total = 0u64;
    let mut solid_blocked = false;
    for (idx, member) in members.enumerate() {
        cx.check()?;
        let meta = &member.meta;
        solid_total = solid_total.saturating_add(meta.unpacked_size);
        solid_blocked |= meta.is_encrypted
            || meta.unpacked_size > cx.member_limit()
            || meta.unpacked_size > meta.packed_size.saturating_mul(1000).max(MIB);
        let name = meta.name_lossy().replace('\\', "/");
        let mtime = member
            .times()
            .ok()
            .and_then(|t| t.modified)
            .or_else(|| meta.modification_time())
            .map(|t| {
                (t.unix_seconds().max(0) as u64)
                    .saturating_mul(1000)
                    .saturating_add(u64::from(t.nanoseconds() / 1_000_000))
            });
        let matches = cx.record(
            &name,
            Some(meta.unpacked_size),
            mtime,
            meta.is_directory,
            meta.is_encrypted,
        )?;
        if matches
            && !meta.is_redirection
            && !(meta.attr_source() == rars::AttrSource::Unix
                && meta.file_attr & 0o170000 == 0o120000)
            && meta.unpacked_size != 0
        {
            selected.push((idx, name, meta.unpacked_size, meta.packed_size));
        }
    }
    // Solid members share history. Process selections in one bounded session;
    // its budget includes decoded predecessors even when their output is thrown
    // away. Keep total result buffers under a lower hard cap than ordinary
    // independent member scans. Reserve the entire solid archive conservatively.
    if volumes.iter().any(rars::Archive::is_solid) && !selected.is_empty() {
        if solid_blocked || solid_total > cx.total_left().min(16 * MIB) {
            cx.limit();
            cx.unsupported();
            return Ok(());
        }
        let indices: Vec<_> = selected.iter().map(|(i, _, _, _)| *i).collect();
        let before = cx.total_left();
        let opts =
            rar_options(token, cx.member_limit(), solid_total).with_solid_skip_budget(solid_total);
        let buffers = if volumes.len() == 1 {
            archive.read_members_at_with_options(&indices, opts)
        } else {
            rars::read_volume_members_at_with_options(&volumes, &indices, opts)
        };
        match buffers {
            Ok(buffers) => {
                for ((_, name, bytes, _), data) in selected.into_iter().zip(buffers) {
                    if let Some(data) = data.filter(|data| data.len() as u64 == bytes) {
                        cx.consume(&name, &mut Cursor::new(data), Some(bytes))?;
                    } else {
                        cx.report.skipped_corrupt += 1;
                    }
                }
            }
            Err(error) => match rerr(error) {
                ArchiveError::Cancelled => return Err(ArchiveError::Cancelled),
                ArchiveError::LimitExceeded(_) => cx.limit(),
                ArchiveError::PasswordRequired(_) => cx.encrypted(),
                _ => cx.report.skipped_corrupt += 1,
            },
        }
        cx.charge(solid_total.saturating_sub(before.saturating_sub(cx.total_left())))?;
        return Ok(());
    }
    for (idx, name, bytes, packed) in selected {
        cx.check()?;
        if cx.found.iter().all(|v| *v) {
            break;
        }
        if bytes > cx.total_left().min(cx.member_limit())
            || bytes > packed.saturating_mul(1000).max(MIB)
        {
            cx.limit();
            continue;
        }
        let opts = rar_options(token, bytes, bytes);
        let result = if volumes.len() == 1 {
            archive.read_member_at_with_options(idx, opts)
        } else {
            rars::read_volume_member_at_with_options(&volumes, idx, opts)
        };
        match result {
            Ok(Some(data)) if data.len() as u64 == bytes => {
                let before = cx.total_left();
                cx.consume(&name, &mut Cursor::new(data), Some(bytes))?;
                cx.charge(bytes.saturating_sub(before.saturating_sub(cx.total_left())))?;
            }
            Err(error) => {
                cx.charge(bytes)?;
                match rerr(error) {
                    ArchiveError::Cancelled => return Err(ArchiveError::Cancelled),
                    ArchiveError::LimitExceeded(_) => cx.limit(),
                    ArchiveError::PasswordRequired(_) => cx.encrypted(),
                    _ => cx.report.skipped_corrupt += 1,
                }
            }
            _ => {
                cx.charge(bytes)?;
                cx.report.skipped_corrupt += 1;
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;
    use std::path::Path;

    fn report(path: &Path, query: &str) -> Value {
        let file = std::fs::File::open(path).unwrap();
        let cancel = AtomicBool::new(false);
        serde_json::from_str(
            &super::super::scan_json(file, path.to_str().unwrap(), query, &cancel).unwrap(),
        )
        .unwrap()
    }

    #[test]
    fn sevenz_member_search_and_index_for_solid_and_independent() {
        let temp = tempfile::tempdir().unwrap();
        for solid in [false, true] {
            let path = temp.path().join(format!("{solid}.7z"));
            let mut opts = zesven::WriteOptions::new()
                .method(zesven::codec::CodecMethod::Lzma2)
                .level_clamped(1);
            if solid {
                opts = opts.solid();
            }
            let mut writer = zesven::Writer::create_path(&path).unwrap().options(opts);
            writer
                .add_bytes(zesven::ArchivePath::new("a.txt").unwrap(), b"one\nalpha\n")
                .unwrap();
            writer
                .add_bytes(
                    zesven::ArchivePath::new("nested/b.txt").unwrap(),
                    "ПРИВЕТ beta".as_bytes(),
                )
                .unwrap();
            writer
                .add_bytes(
                    zesven::ArchivePath::new("photo.png").unwrap(),
                    b"fake alpha\0",
                )
                .unwrap();
            let _ = writer.finish().unwrap();
            let r = report(
                &path,
                r#"{"needles":["alpha","привет"],"extensions":["txt"],"includeIndex":true}"#,
            );
            assert_eq!(r["entries"].as_array().unwrap().len(), 3, "{r}");
            assert_eq!(r["matches"].as_array().unwrap().len(), 2, "{r}");
            assert_eq!(r["matches"][0]["line"], 2, "{r}");
            let r = report(
                &path,
                r#"{"needles":["alpha"],"globs":["b*"],"includeIndex":true}"#,
            );
            assert_eq!(r["matches"].as_array().unwrap().len(), 0, "{r}");
        }
    }

    #[test]
    fn sevenz_encrypted_metadata_and_payloads_are_not_decoded() {
        let temp = tempfile::tempdir().unwrap();
        for encrypted_header in [false, true] {
            let path = temp.path().join(format!("encrypted-{encrypted_header}.7z"));
            let opts = zesven::WriteOptions::new()
                .method(zesven::codec::CodecMethod::Lzma2)
                .level_clamped(1)
                .password(zesven::Password::new("fixture password"))
                .encrypt_header(encrypted_header);
            let mut writer = zesven::Writer::create_path(&path).unwrap().options(opts);
            writer
                .add_bytes(zesven::ArchivePath::new("private.txt").unwrap(), b"alpha")
                .unwrap();
            let _ = writer.finish().unwrap();
            let r = report(&path, r#"{"needles":["alpha"],"includeIndex":true}"#);
            assert!(r["matches"].as_array().unwrap().is_empty(), "{r}");
            assert!(r["skippedEncrypted"].as_u64().unwrap() > 0, "{r}");
            assert_eq!(r["scannedBytes"], 0, "{r}");
        }
    }

    #[test]
    fn rar_selected_entries_with_pruning_and_index() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path().join("source");
        std::fs::create_dir(&dir).unwrap();
        std::fs::write(dir.join("a.txt"), b"alpha\n").unwrap();
        std::fs::write(dir.join("b.txt"), b"beta\n").unwrap();
        std::fs::write(dir.join("photo.png"), b"beta\0").unwrap();
        let path = temp.path().join("test.rar");
        crate::backend::compress(
            &[dir],
            &path,
            Format::Rar,
            &crate::Limits::default(),
            &crate::backend::CompressionOptions::default(),
        )
        .unwrap();
        let r = report(
            &path,
            r#"{"needles":["alpha","beta"],"extensions":["txt"],"includeIndex":true}"#,
        );
        assert_eq!(r["matches"].as_array().unwrap().len(), 2, "{r}");
        assert!(r["entries"].as_array().unwrap().len() >= 3, "{r}");
    }
}
