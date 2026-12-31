//! Pure, bounded XZ Index/Footer projection (XZ file format, §§2.2, 2.5).
//! No filesystem access, decoder state, or transaction authority lives here.
//! The Molt caller still proves each candidate with a full checked decode and
//! independently compares the retained original TAR prefix before a cut.

pub(crate) const MAX_INDEX: usize = 8 * 1024;
pub(crate) const MAX_BLOCKS: usize = 256;
const MAX_SOURCE: u64 = 256 << 20;
const MAX_OUTPUT: u64 = 1 << 30;
const FOOTER: usize = 12;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Record {
    pub(crate) size: u64,
    pub(crate) output: u64,
}

fn supported_id(id: u8) -> bool {
    matches!(id, 1 | 4 | 10) // CRC32, CRC64, SHA-256; never unchecked.
}

fn valid_record(record: Record) -> bool {
    (5..=MAX_SOURCE).contains(&record.size) && (1..=MAX_OUTPUT).contains(&record.output)
}

fn u32_at(bytes: &[u8], at: usize) -> Option<u32> {
    Some(u32::from_le_bytes(
        bytes.get(at..at.checked_add(4)?)?.try_into().ok()?,
    ))
}

/// Validates the footer itself and returns the exact bounded Index length.
pub(crate) fn index_size(footer: &[u8]) -> Option<usize> {
    if footer.len() != FOOTER
        || footer[10..] != [0x59, 0x5a]
        || footer[8] != 0
        || !supported_id(footer[9])
        || u32_at(footer, 0)? != crc32fast::hash(&footer[4..10])
    {
        return None;
    }
    let length = (u64::from(u32_at(footer, 4)?) + 1) * 4;
    let length = usize::try_from(length).ok()?;
    (8..=MAX_INDEX).contains(&length).then_some(length)
}

fn read_vli(bytes: &[u8], at: &mut usize) -> Option<u64> {
    let mut value = 0;
    for index in 0..9 {
        let byte = *bytes.get(*at)?;
        *at += 1;
        value |= u64::from(byte & 127) << (index * 7);
        if byte < 128 {
            // Reject overlong encodings, including a final zero byte.
            return (index == 0 || byte != 0).then_some(value);
        }
    }
    None
}

/// Parse a canonical, CRC-protected index associated with exactly this footer.
pub(crate) fn read_index(index: &[u8], footer: &[u8]) -> Option<(u8, Vec<Record>)> {
    if index_size(footer)? != index.len() || index.first().copied()? != 0 {
        return None;
    }
    let payload = index.get(..index.len().checked_sub(4)?)?;
    if u32_at(index, payload.len())? != crc32fast::hash(payload) {
        return None;
    }
    let mut at = 1;
    let count = usize::try_from(read_vli(payload, &mut at)?).ok()?;
    if !(1..=MAX_BLOCKS).contains(&count) {
        return None;
    }
    let mut records = Vec::with_capacity(count);
    for _ in 0..count {
        let record = Record {
            size: read_vli(payload, &mut at)?,
            output: read_vli(payload, &mut at)?,
        };
        if !valid_record(record) {
            return None;
        }
        records.push(record);
    }
    let padding = payload.get(at..)?;
    if padding.len() > 3 || padding.iter().any(|&byte| byte != 0) {
        return None;
    }
    Some((footer[9], records))
}

fn write_vli(bytes: &mut Vec<u8>, mut value: u64) {
    while value >= 128 {
        bytes.push(((value as u8) & 127) | 128);
        value >>= 7;
    }
    bytes.push(value as u8);
}

/// Encode the bounded records and footer. Reject values outside the same
/// reader contract, so a projected marker can always be parsed on reopen.
pub(crate) fn encode_index(records: &[Record], id: u8) -> Option<Vec<u8>> {
    if !supported_id(id)
        || !(1..=MAX_BLOCKS).contains(&records.len())
        || records.iter().copied().any(|record| !valid_record(record))
    {
        return None;
    }
    let mut bytes = Vec::with_capacity(16 + records.len() * 10);
    bytes.push(0);
    write_vli(&mut bytes, records.len() as u64);
    for record in records {
        write_vli(&mut bytes, record.size);
        write_vli(&mut bytes, record.output);
    }
    while bytes.len() % 4 != 0 {
        bytes.push(0);
    }
    bytes.extend_from_slice(&crc32fast::hash(&bytes).to_le_bytes());
    if bytes.len() > MAX_INDEX {
        return None;
    }
    let mut back = [0u8; 6];
    back[..4].copy_from_slice(&u32::try_from(bytes.len() / 4 - 1).ok()?.to_le_bytes());
    back[5] = id;
    bytes.extend_from_slice(&crc32fast::hash(&back).to_le_bytes());
    bytes.extend_from_slice(&back);
    bytes.extend_from_slice(b"YZ");
    Some(bytes)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_all_supported_checks_and_boundaries() {
        for id in [1, 4, 10] {
            for count in [1, MAX_BLOCKS] {
                let records = vec![
                    Record {
                        size: MAX_SOURCE,
                        output: MAX_OUTPUT
                    };
                    count
                ];
                let bytes = encode_index(&records, id).unwrap();
                let (index, footer) = bytes.split_at(bytes.len() - FOOTER);
                assert_eq!(index_size(footer), Some(index.len()));
                assert_eq!(read_index(index, footer), Some((id, records)));
            }
        }
    }

    #[test]
    fn known_independent_xz_index_footer() {
        // Stock XZ data from the project's fixed, independently decoded frame
        // fixture. The unpadded block is 145 bytes; its payload is 10240 bytes.
        let bytes = [
            0x00, 0x01, 0x91, 0x01, 0x80, 0x50, 0x00, 0x00, 0x00, 0xa0, 0xea, 0xa9, 0xb1, 0xc4,
            0x67, 0xfb, 0x02, 0x00, 0x00, 0x00, 0x00, 0x04, 0x59, 0x5a,
        ];
        let expected = Record {
            size: 145,
            output: 10240,
        };
        assert_eq!(
            read_index(&bytes[..12], &bytes[12..]),
            Some((4, vec![expected]))
        );
        assert_eq!(encode_index(&[expected], 4).unwrap(), bytes);
    }

    #[test]
    fn rejects_invalid_or_noncanonical_records_and_footer() {
        let base = [Record {
            size: 64,
            output: 4096,
        }];
        let bytes = encode_index(&base, 1).unwrap();
        let (index, footer) = bytes.split_at(bytes.len() - FOOTER);
        assert!(encode_index(&base, 0).is_none());
        assert!(encode_index(&[], 10).is_none());
        assert!(encode_index(&vec![base[0]; MAX_BLOCKS + 1], 10).is_none());
        assert!(
            encode_index(
                &[Record {
                    size: 4,
                    output: 10
                }],
                10
            )
            .is_none()
        );
        assert!(encode_index(&[Record { size: 5, output: 0 }], 10).is_none());
        assert!(read_index(&index[..index.len() - 1], footer).is_none());
        let mut unsupported = footer.to_vec();
        unsupported[9] = 0;
        let crc = crc32fast::hash(&unsupported[4..10]).to_le_bytes();
        unsupported[..4].copy_from_slice(&crc);
        assert!(index_size(&unsupported).is_none());
        let mut bad = index.to_vec();
        bad[2] ^= 1;
        assert!(read_index(&bad, footer).is_none());

        // Canonical CRC, but overlong VLI for the count. The index size is
        // the same as in the original encoding; CRC alone is not enough.
        let mut overlong = index.to_vec();
        overlong[..6].copy_from_slice(&[0, 0x81, 0, 64, 0x80, 0x20]);
        let hash_at = overlong.len() - 4;
        let crc = crc32fast::hash(&overlong[..hash_at]).to_le_bytes();
        overlong[hash_at..].copy_from_slice(&crc);
        assert!(read_index(&overlong, footer).is_none());
    }
}
