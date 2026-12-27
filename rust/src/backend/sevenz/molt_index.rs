//! Bounded decoder admission and single-layer metadata parsing for Molt.
//! Ordinary (non-destructive) 7z extraction keeps its own codec policy.

use std::io::{BufReader, Cursor, Read};
use zesven::crypto::AesProperties;
use zesven::format::parser::ArchiveHeader;
use zesven::format::property_id;
use zesven::format::streams::{Folder, PackInfo, ResourceLimits, UnpackInfo};

use super::{
    MOLT_STREAM_KDF_MAX, molt_bcj2_budget, molt_bcj2_codec, molt_bcj2_memory, molt_stream_filter,
    molt_stream_plan,
};

/// Output and packed lengths alone do not cap workspace for dictionary/model
/// codecs. Inspect properties before giving a small fallback folder to the
/// generic decoder. Reject self-describing Zstd in this fallback: the native
/// streaming route sets its window cap on the decoder itself. Deflate64
/// likewise requires Molt's explicit strict streaming graph.
pub(super) fn molt_fallback_workspace(folder: &Folder) -> Option<u64> {
    use zesven::codec::method;
    if !(1..=16).contains(&folder.coders.len()) {
        return None;
    }
    let mut total = 0u64;
    let mut kdf = 0u64;
    for coder in &folder.coders {
        let props = coder.properties.as_deref().unwrap_or_default();
        let workspace = match (coder.method_id.as_slice(), props) {
            (method::PPMD, [order, a, b, c, d]) => {
                let (_, model) = super::molt_ppmd7_properties(&[*order, *a, *b, *c, *d])?;
                u64::from(model) + 1024 * 1024
            }
            (method::AES, props) => {
                let parsed = AesProperties::parse(props).ok()?;
                if parsed.num_cycles_power > MOLT_STREAM_KDF_MAX {
                    return None;
                }
                kdf = kdf.checked_add(1u64 << parsed.num_cycles_power)?;
                if kdf > 1u64 << MOLT_STREAM_KDF_MAX {
                    return None;
                }
                128 * 1024
            }
            // Budget a legacy 8 MiB source block and up to two destination
            // blocks plus the 64 KiB history window, even across frames.
            (method::LZ4, _) => 25 * 1024 * 1024,
            (
                method::ZSTD
                | super::MOLT_DEFLATE64_ID
                | super::MOLT_BROTLI_ID
                | super::MOLT_SWAP2_ID
                | super::MOLT_SWAP4_ID,
                _,
            ) => return None,
            (id, props) if molt_stream_filter(id, props).is_some() => 128 * 1024,
            _ => {
                let (codec, properties) = molt_bcj2_codec(coder)?;
                molt_bcj2_memory(codec, &properties)?
            }
        };
        total = total.checked_add(workspace)?;
    }
    molt_bcj2_budget(total).then_some(total)
}

pub(super) fn molt_parse_plain_header(
    bytes: &[u8],
    limits: &ResourceLimits,
) -> Option<ArchiveHeader> {
    let mut cursor = Cursor::new(bytes);
    let header = zesven::format::parser::HeaderParser::with_limits(limits.clone())
        .parse_header(&mut cursor)
        .ok()?;
    // A destructive rewrite may not silently discard an unparsed suffix.
    (cursor.position() == bytes.len() as u64).then_some(header)
}

/// An encrypted index is admitted only through the explicit password-bearing
/// entry point. The original KDF cost is retained when names are rewritten.
#[derive(Default)]
pub(super) struct ProtectedIndex<'a> {
    pub password: Option<&'a str>,
    pub awaiting: bool,
    pub cycles: Option<u8>,
}

/// Ensure temporary raw/decompressed header bytes are wiped on both success
/// and error. Names in the parsed layout only live in the current operation.
struct HeaderBytes(Vec<u8>);

impl Drop for HeaderBytes {
    fn drop(&mut self) {
        crate::io_util::wipe_bytes(&mut self.0);
    }
}

/// Decode a single bounded metadata stream using the same stateful codecs
/// and end-of-stream checks as the payload path. Nested descriptors and
/// encrypted metadata without a plaintext CRC are intentionally refused.
pub(super) fn molt_read_encoded_index(
    descriptor: &[u8],
    tail: &[u8],
    boundary: u64,
    next: u64,
    limits: &ResourceLimits,
    protection: &mut ProtectedIndex<'_>,
) -> Option<(ArchiveHeader, u64)> {
    use super::molt_codec::MoltSevenZDecoder;
    use zesven::format::reader::read_u8;
    use zesven::format::streams::SubStreamsInfo;
    let mut c = Cursor::new(descriptor);
    if read_u8(&mut c).ok()? != property_id::PACK_INFO {
        return None;
    }
    let packs = PackInfo::parse(&mut c, limits).ok()?;
    let [packed_len] = packs.pack_sizes.as_slice() else {
        return None;
    };
    let start = 32u64.checked_add(packs.pack_pos)?;
    if start.checked_add(*packed_len)? != next || *packed_len > limits.max_header_bytes {
        return None;
    }
    let from = usize::try_from(start.checked_sub(boundary)?).ok()?;
    let end = usize::try_from(next.checked_sub(boundary)?).ok()?;
    let packed = tail.get(from..end)?;
    if packs
        .pack_crcs
        .first()
        .copied()
        .flatten()
        .is_some_and(|crc| crc != crc32fast::hash(packed))
    {
        return None;
    }
    if read_u8(&mut c).ok()? != property_id::UNPACK_INFO {
        return None;
    }
    let streams = UnpackInfo::parse(&mut c, limits).ok()?;
    let [folder] = streams.folders.as_slice() else {
        return None;
    };
    let size = folder.final_unpack_size()?;
    if size == 0
        || size > limits.max_header_bytes
        || folder
            .unpack_sizes
            .iter()
            .any(|&n| n > limits.max_header_bytes)
    {
        return None;
    }
    let mut end_marker = read_u8(&mut c).ok()?;
    let mut sub_crc = None;
    if end_marker == property_id::SUBSTREAMS_INFO {
        let sub = SubStreamsInfo::parse(&mut c, &streams.folders, limits).ok()?;
        if sub.num_unpack_streams_in_folders != [1]
            || (!sub.unpack_sizes.is_empty() && sub.unpack_sizes != [size])
            || sub.digests.len() != 1
        {
            return None;
        }
        sub_crc = sub.digests.first().copied().flatten();
        end_marker = read_u8(&mut c).ok()?;
    }
    if end_marker != property_id::END || c.position() != descriptor.len() as u64 {
        return None;
    }
    let mut verified_cycles = None;
    let data = if matches!(folder.coders.as_slice(), [coder]
        if coder.method_id.as_slice() == zesven::codec::method::COPY && coder.num_in_streams == 1
        && coder.num_out_streams == 1 && coder.properties.as_deref().unwrap_or_default().is_empty())
        && folder.packed_streams == [0]
        && folder.bind_pairs.is_empty()
        && size == *packed_len
    {
        HeaderBytes(packed.to_vec())
    } else {
        let plan = molt_stream_plan(folder, 1, *packed_len)?;
        if plan.codec == -22 && folder.unpack_crc.is_none() && sub_crc.is_none() {
            return None; // PPMd7 folders use a CRC-bound length, not an end marker.
        }
        // Header ciphertext is bounded by the existing 1 MiB envelope
        // admission. AES is the outermost coder; compression is downstream.
        // Require a plaintext checksum, not just plausible decrypted bytes.
        let mut temporary = HeaderBytes(Vec::new());
        let mut decoded_input = packed;
        if let Some(properties) = plan.aes.as_deref() {
            let props = AesProperties::parse(properties).ok()?;
            if folder.unpack_crc.is_none() && sub_crc.is_none() {
                return None;
            }
            protection.awaiting = true;
            let password = protection
                .password
                .filter(|p| !p.is_empty() && p.len() <= 1024)?;
            let mut key_iv = super::molt_sevenz_key(properties, password)?;
            let mut aes = zesven::crypto::Aes256Decoder::with_key_iv(
                Cursor::new(packed),
                key_iv[..32].try_into().ok()?,
                key_iv[32..].try_into().ok()?,
            );
            crate::io_util::wipe_bytes(&mut key_iv);
            (&mut aes)
                .take(packed.len() as u64 + 1)
                .read_to_end(&mut temporary.0)
                .ok()?;
            if temporary.0.len() != packed.len() {
                return None;
            }
            decoded_input = temporary
                .0
                .get(..usize::try_from(plan.compressed_size).ok()?)?;
            verified_cycles = Some(props.num_cycles_power);
        }
        let cursor = BufReader::new(Cursor::new(decoded_input));
        let mut decoder = MoltSevenZDecoder::new(cursor, plan.codec, &plan.codec_properties, size)?;
        for spec in plan.filters {
            decoder = decoder.filter(spec)?;
        }
        let mut bytes = HeaderBytes(Vec::with_capacity(usize::try_from(size).ok()?));
        (&mut decoder)
            .take(size + 1)
            .read_to_end(&mut bytes.0)
            .ok()?;
        if bytes.0.len() as u64 != size
            || !decoder.input().buffer().is_empty()
            || decoder.input().get_ref().position() != decoded_input.len() as u64
        {
            return None;
        }
        decoder.verify_finished()?;
        bytes
    };
    if [folder.unpack_crc, sub_crc]
        .into_iter()
        .flatten()
        .any(|crc| crc != crc32fast::hash(&data.0))
    {
        return None;
    }
    let header = molt_parse_plain_header(&data.0, limits)?;
    protection.awaiting = false;
    protection.cycles = verified_cycles;
    Some((header, start))
}
