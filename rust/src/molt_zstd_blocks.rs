//! Read one RFC 8878 frame, feeding exactly one physical block at a time to
//! libzstd. Return candidates, never permission to cut: the caller separately
//! decodes and authenticates each proposed remainder against the original TAR.
use std::{hash::Hasher, io::Read};
use twox_hash::XxHash64;
use zstd::stream::raw::{DParameter, Decoder, Operation};

const BLOCK: usize = 128 << 10;
const MAX_STREAM: u64 = 1 << 30;
pub(super) const MAX_TARGETS: usize = 32;

pub(super) fn survey(
    mut src: impl Read,
    packed: u64,
    expected: u64,
    targets: &[i64],
) -> Option<Vec<i64>> {
    if packed > MAX_STREAM
        || expected > MAX_STREAM
        || targets.is_empty()
        || targets.len() > MAX_TARGETS
        || targets[0] <= 0
        || targets.windows(2).any(|w| w[0] >= w[1])
        || u64::try_from(*targets.last()?).ok()? >= expected
    {
        return None;
    }
    let mut header = [0; 14];
    src.read_exact(&mut header[..5]).ok()?;
    let desc = header[4];
    // No dictionary IDs, reserved/unused bits or skippable frame.
    if header[..4] != [0x28, 0xb5, 0x2f, 0xfd] || desc & 0x1b != 0 {
        return None;
    }
    let single = desc & 32 != 0;
    let fcs = [usize::from(single), 2, 4, 8][usize::from(desc >> 6)];
    let len = 5 + usize::from(!single) + fcs;
    src.read_exact(&mut header[5..len]).ok()?;
    let mut decoder = Decoder::new().ok()?;
    decoder.set_parameter(DParameter::WindowLogMax(25)).ok()?;
    let mut out = vec![0; BLOCK + 1];
    let h = decoder.run_on_buffers(&header[..len], &mut out).ok()?;
    if h.bytes_read != len || h.bytes_written != 0 || h.remaining == 0 {
        return None;
    }
    let mut input = vec![0; BLOCK + 7];
    let mut hash = XxHash64::with_seed(0);
    let mut rows = vec![0; targets.len() * 3];
    let mut target = 0;
    let mut pos = len as u64;
    let mut plain = 0u64;
    for _ in 0..65536 {
        if packed.checked_sub(pos)? < 3 {
            return None;
        }
        src.read_exact(&mut input[..3]).ok()?;
        let word = u32::from_le_bytes([input[0], input[1], input[2], 0]);
        let last = word & 1 != 0;
        let size = (word >> 3) as usize;
        let kind = (word >> 1) & 3;
        if size > BLOCK || kind == 3 {
            return None;
        }
        let n = 3 + if kind == 1 { 1 } else { size } + if last && desc & 4 != 0 { 4 } else { 0 };
        let next = pos.checked_add(n as u64)?;
        if next > packed {
            return None;
        }
        src.read_exact(&mut input[3..n]).ok()?;
        // Complete block (and checksum, if final), strictly more free output
        // capacity than any legal block. Never use buffered reader offsets.
        let s = decoder.run_on_buffers(&input[..n], &mut out).ok()?;
        if s.bytes_read != n || s.bytes_written > BLOCK || (s.remaining == 0) != last {
            return None;
        }
        let stop = plain + s.bytes_written as u64;
        if stop > expected {
            return None;
        }
        let mut used = 0;
        while target < targets.len() && targets[target] as u64 <= stop {
            let offset = (targets[target] as u64).checked_sub(plain)? as usize;
            hash.write(&out[used..offset]);
            used = offset;
            let mut seal = hash.clone();
            seal.write(&[0; 1024]);
            let row = &mut rows[target * 3..][..3];
            let (cut, raw) = if offset == s.bytes_written && !last {
                (next, stop)
            } else {
                (pos, plain)
            };
            row.copy_from_slice(&[cut as i64, raw as i64, i64::from(seal.finish() as u32)]);
            target += 1;
        }
        hash.write(&out[used..s.bytes_written]);
        pos = next;
        plain = stop;
        if last {
            return (pos == packed
                && plain == expected
                && target == targets.len()
                && src.read(&mut [0]).ok()? == 0)
                .then_some(rows);
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    const FIXTURE: &[u8] =
        include_bytes!("../../app/src/test/resources/molt/sized-checksum-blocks.tar.zst");

    #[test]
    fn checked_size_offsets_and_remainder_checksum_match_stock_decoder() {
        let plain = zstd::decode_all(FIXTURE).unwrap();
        let targets = [16_896, 33_792];
        let rows = survey(FIXTURE, FIXTURE.len() as u64, plain.len() as u64, &targets).unwrap();
        for (&target, row) in targets.iter().zip(rows.as_chunks::<3>().0) {
            assert_eq!(row[1], target);
            let stop = target as usize;
            let mut frame = FIXTURE[..row[0] as usize].to_vec();
            let size = (stop + 1024 - 256) as u16;
            frame[5..7].copy_from_slice(&size.to_le_bytes());
            frame.extend_from_slice(&[3, 32, 0, 0]);
            frame.extend_from_slice(&(row[2] as u32).to_le_bytes());
            let mut expected = plain[..stop].to_vec();
            expected.resize(stop + 1024, 0);
            assert_eq!(zstd::decode_all(frame.as_slice()).unwrap(), expected);
        }
    }

    #[test]
    fn neither_partial_frames_nor_invalid_counters_produce_evidence() {
        let len = zstd::decode_all(FIXTURE).unwrap().len() as u64;
        let packed = FIXTURE.len() as u64;
        let mut bad = FIXTURE.to_vec();
        *bad.last_mut().unwrap() ^= 1;
        assert!(survey(&bad[..], packed, len, &[16_896]).is_none());
        assert!(survey(&FIXTURE[..FIXTURE.len() - 1], packed, len, &[16_896]).is_none());
        assert!(survey(FIXTURE, packed - 1, len, &[16_896]).is_none());
        assert!(survey(FIXTURE, packed, len - 1, &[16_896]).is_none());
        assert!(survey(FIXTURE, packed, len, &[16_896, 16_896]).is_none());
        assert!(survey(FIXTURE, packed, len, &[0]).is_none());
    }
}
