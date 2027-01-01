//! PKZIP volumes use disk-relative addresses. Project their central directory
//! into a single-disk view before the usual isolated ZIP preflight. Never
//! rewrite a payload, search adjacent paths or trust a caller-supplied offset.
use super::{ArchiveError, InspectionReader, Result, io_util};
use std::io::{Read, Seek, SeekFrom};

const WORD: u64 = u16::MAX as u64;
const DWORD: u64 = u32::MAX as u64;

fn invalid() -> ArchiveError {
    ArchiveError::invalid("inconsistent split ZIP geometry")
}

// Callers bound each fixed header and each variable-length field first.
fn word(b: &[u8], at: usize) -> u64 {
    u16::from_le_bytes(b[at..at + 2].try_into().unwrap()).into()
}
fn dword(b: &[u8], at: usize) -> u64 {
    u32::from_le_bytes(b[at..at + 4].try_into().unwrap()).into()
}
fn wide(b: &[u8], at: usize) -> u64 {
    u64::from_le_bytes(b[at..at + 8].try_into().unwrap())
}
fn write(b: &mut [u8], at: usize, width: usize, value: u64) {
    b[at..at + width].copy_from_slice(&value.to_le_bytes()[..width]);
}

fn address(starts: &[u64], disk: u64, offset: u64) -> Result<u64> {
    if disk >= (starts.len() - 1) as u64 {
        return Err(invalid());
    }
    let i = disk as usize;
    if offset >= starts[i + 1] - starts[i] {
        return Err(invalid());
    }
    Ok(starts[i] + offset)
}

/// Keep size metadata, names, comments and unrelated extras intact. Only
/// replace addressing fields. The output verifier requires a zero disk field.
fn remap(record: &[u8], starts: &[u64], directory: u64, out: &mut Vec<u8>) -> Result<()> {
    let mut disk = word(record, 34);
    let mut offset = dword(record, 42);
    let size_bytes =
        8 * (usize::from(dword(record, 24) == DWORD) + usize::from(dword(record, 20) == DWORD));
    let needed = size_bytes + 8 * usize::from(offset == DWORD) + 4 * usize::from(disk == WORD);
    let first = 46 + word(record, 28) as usize;
    let end = first + word(record, 30) as usize;
    let mut pos = first;
    let mut zip64 = None;
    while pos < end {
        if end - pos < 4 {
            return Err(invalid());
        }
        let size = word(record, pos + 2) as usize;
        if size > end - pos - 4 {
            return Err(invalid());
        }
        if word(record, pos) == 1 {
            if zip64.is_some() || needed == 0 || size != needed {
                return Err(invalid());
            }
            zip64 = Some(pos);
            let slot = pos + 4 + size_bytes;
            if offset == DWORD {
                offset = wide(record, slot);
            }
            if disk == WORD {
                disk = dword(record, pos + size);
            }
        }
        pos += 4 + size;
    }
    if needed != 0 && zip64.is_none() {
        return Err(invalid());
    }
    let physical = address(starts, disk, offset)?;
    if physical < 4 || physical + 30 > directory.min(starts[disk as usize + 1]) {
        return Err(invalid());
    }
    let logical = physical - 4;
    let base = out.len();
    out.extend_from_slice(&record[..first]);
    write(out, base + 34, 2, 0);
    write(out, base + 42, 4, logical.min(DWORD));
    // Reconstruct only the ZIP64 extra in APPNOTE sentinel order. This also
    // widens a small disk-relative offset that becomes >= 4 GiB after joining.
    let extra = zip64.unwrap_or(end);
    out.extend_from_slice(&record[first..extra]);
    let width = size_bytes + 8 * usize::from(logical >= DWORD);
    if width != 0 {
        out.extend_from_slice(&1u16.to_le_bytes());
        out.extend_from_slice(&(width as u16).to_le_bytes());
        if size_bytes != 0 {
            out.extend_from_slice(&record[extra + 4..extra + 4 + size_bytes]);
        }
        if logical >= DWORD {
            let version = word(record, 6).max(45);
            write(out, base + 6, 2, version);
            out.extend_from_slice(&logical.to_le_bytes());
        }
    }
    if zip64.is_some() {
        out.extend_from_slice(&record[extra + 4 + needed..end]);
    }
    let extra_len = u16::try_from(out.len() - base - first).map_err(|_| invalid())?;
    write(out, base + 30, 2, extra_len.into());
    out.extend_from_slice(&record[end..]);
    Ok(())
}

pub(super) fn normalize(
    mut file: InspectionReader,
    (max_count, max_size): (usize, u64),
) -> Result<InspectionReader> {
    let mut starts = vec![0];
    for part in file.volumes() {
        starts.push(starts.last().unwrap() + part.len());
    }
    let last = starts.len() - 2;
    let last_start = starts[last];
    if starts[1] < 4 {
        return Err(invalid());
    }
    let n = (file.len() - last_start).min(65535 + 22 + 76) as usize;
    let start = file.len() - n as u64;
    file.seek(SeekFrom::Start(start))?;
    let mut tail = vec![0; n];
    file.read_exact(&mut tail)?;
    let mut ends = tail.windows(4).enumerate().filter(|(i, s)| {
        *s == b"PK\x05\x06" && i + 22 <= n && i + 22 + word(&tail, i + 20) as usize == n
    });
    let (e, _) = ends.next().ok_or_else(invalid)?;
    if ends.next().is_some() {
        return Err(invalid());
    }
    let classic = [
        word(&tail, e + 4),
        word(&tail, e + 6),
        word(&tail, e + 8),
        word(&tail, e + 10),
        dword(&tail, e + 12),
        dword(&tail, e + 16),
    ];
    let zip64 = e >= 20 && &tail[e - 20..e - 16] == b"PK\x06\x07";
    let mut end = start + e as u64;
    let [disk, cd_disk, on_disk, count, size, offset] = if zip64 {
        let r = e.checked_sub(76).ok_or_else(invalid)?;
        end -= 76;
        if &tail[r..r + 4] != b"PK\x06\x06"
            || wide(&tail, r + 4) != 44
            || dword(&tail, e - 16) != last as u64
            || wide(&tail, e - 12) != end - last_start
            || dword(&tail, e - 4) != last as u64 + 1
        {
            return Err(invalid());
        }
        let fields = [
            dword(&tail, r + 16),
            dword(&tail, r + 20),
            wide(&tail, r + 24),
            wide(&tail, r + 32),
            wide(&tail, r + 40),
            wide(&tail, r + 48),
        ];
        for (i, field) in classic.iter().enumerate() {
            if *field != fields[i] && *field != if i < 4 { WORD } else { DWORD } {
                return Err(invalid());
            }
        }
        fields
    } else {
        classic
    };
    if count > max_count as u64 || size > max_size {
        return Err(ArchiveError::limit("split ZIP directory"));
    }
    let directory = address(&starts, cd_disk, offset)?;
    if disk != last as u64
        || directory < 4
        || directory.checked_add(size) != Some(end)
        || on_disk > count
        || count * 46 > size
    {
        return Err(invalid());
    }
    let mut raw = vec![0; size as usize];
    file.seek(SeekFrom::Start(directory))?;
    file.read_exact(&mut raw)?;
    let mut out = Vec::with_capacity(raw.len());
    let mut at = 0;
    let mut final_records = 0;
    let mut info_zip = !zip64 || word(&tail, e - 76 + 12) == 0x031e;
    for _ in 0..count {
        io_util::check_cancelled()?;
        let r = &raw[at..];
        if r.len() < 46 || !r.starts_with(b"PK\x01\x02") {
            return Err(invalid());
        }
        let len = 46 + (word(r, 28) + word(r, 30) + word(r, 32)) as usize;
        let physical = directory + at as u64;
        let next = starts.partition_point(|&p| p <= physical);
        if len > r.len() || len as u64 > starts[next] - physical {
            return Err(invalid());
        }
        if physical >= last_start {
            final_records += 1;
        }
        info_zip &= word(r, 4) == 0x031e;
        remap(&r[..len], &starts, directory, &mut out)?;
        if out.len() as u64 > max_size {
            return Err(ArchiveError::limit("normalized ZIP directory"));
        }
        at += len;
    }
    // Unix Info-ZIP 3.0 can omit one final-disk record from this count
    // only when the central directory spans disks. The total is still exact.
    if at != raw.len()
        || (on_disk != final_records
            && !(info_zip && cd_disk < disk && on_disk + 1 == final_records))
    {
        return Err(invalid());
    }
    let logical = directory - 4;
    let length = out.len() as u64;
    if zip64 || logical >= DWORD || count >= WORD {
        let r = out.len();
        out.resize(r + 76, 0);
        out[r..r + 4].copy_from_slice(b"PK\x06\x06");
        write(&mut out, r + 4, 8, 44);
        write(&mut out, r + 12, 2, 45);
        write(&mut out, r + 14, 2, 45);
        write(&mut out, r + 24, 8, count);
        write(&mut out, r + 32, 8, count);
        write(&mut out, r + 40, 8, length);
        write(&mut out, r + 48, 8, logical);
        out[r + 56..r + 60].copy_from_slice(b"PK\x06\x07");
        write(&mut out, r + 64, 8, logical + length);
        write(&mut out, r + 72, 4, 1);
    }
    let pos = out.len();
    out.extend_from_slice(&tail[e..]);
    write(&mut out, pos + 4, 4, 0);
    write(&mut out, pos + 8, 2, count.min(WORD));
    write(&mut out, pos + 10, 2, count.min(WORD));
    write(&mut out, pos + 12, 4, length);
    write(&mut out, pos + 16, 4, logical.min(DWORD));
    Ok(file.with_zip_directory(directory, out))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn joining_large_disks_widens_local_offsets_without_overwriting_other_extras() {
        let mut record = vec![0; 46];
        write(&mut record, 34, 2, 1);
        write(&mut record, 30, 2, 5);
        write(&mut record, 32, 2, 3);
        record.extend_from_slice(b"UT\x01\x00Zend");
        let mut out = Vec::new();
        let starts = [0, DWORD + 4, DWORD + 128];
        remap(&record, &starts, DWORD + 64, &mut out).unwrap();
        assert_eq!(word(&out, 34), 0);
        assert_eq!(dword(&out, 42), DWORD);
        assert_eq!(word(&out, 30), 17);
        assert_eq!(&out[46..51], &record[46..51]);
        assert_eq!(wide(&out, 55), DWORD);
        assert_eq!(&out[63..], b"end");
    }

    #[test]
    fn mixed_width_address_slots_are_consumed_once_and_only_in_sentinel_order() {
        let mut record = vec![0; 46];
        write(&mut record, 34, 2, WORD);
        write(&mut record, 42, 4, DWORD);
        write(&mut record, 30, 2, 16);
        record.extend_from_slice(&[1, 0, 12, 0]);
        record.extend_from_slice(&3u64.to_le_bytes());
        record.extend_from_slice(&1u32.to_le_bytes());
        let mut out = Vec::new();
        remap(&record, &[0, 80, 160], 140, &mut out).unwrap();
        assert_eq!(out.len(), 46);
        assert_eq!(dword(&out, 42), 79);
        assert_eq!(word(&out, 34), 0);
        assert_eq!(word(&out, 30), 0);
        record.extend_from_within(46..);
        write(&mut record, 30, 2, 32);
        assert!(remap(&record, &[0, 80, 160], 140, &mut Vec::new()).is_err());
    }
}
