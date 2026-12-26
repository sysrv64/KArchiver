//! Read-only, conservative allocation evidence for mixed-device Molt plans.
//!
//! A FIEMAP estimate is never a space reservation: live destination free
//! space remains authoritative at every physical cut. We only admit a dense,
//! exclusively allocated, aligned extent map. In particular, neither file
//! length nor st_blocks alone proves that a suffix can fund the destination.

use std::fs::File;
use std::os::fd::AsRawFd;
use std::os::unix::fs::MetadataExt;

const FIEMAP_SYNC: u32 = 1;
const EXTENT_LAST: u32 = 1;
const BATCH: usize = 128;
const MAX_EXTENTS: usize = 4096;
// Linux UAPI FS_IOC_FIEMAP = _IOWR('f', 11, struct fiemap).
const FS_IOC_FIEMAP: u32 = 0xc020_660b;

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct Extent {
    logical: u64,
    physical: u64,
    length: u64,
    reserved64: [u64; 2],
    flags: u32,
    reserved: [u32; 3],
}

#[repr(C)]
struct Fiemap {
    start: u64,
    length: u64,
    flags: u32,
    mapped: u32,
    count: u32,
    reserved: u32,
    extents: [Extent; BATCH],
}

const _: () = assert!(std::mem::size_of::<Extent>() == 56);
const _: () = assert!(std::mem::offset_of!(Fiemap, extents) == 32);

/// Returns a conservative allocation unit, or None when the descriptor does
/// not prove a fully dense map. Only whole blocks within the original logical
/// file will be credited by the caller. SYNC is required so delayed data
/// allocation is not mistaken for reclaimable physical storage.
pub(crate) fn dense_allocation_unit(
    file: &File,
    expected_dev: u64,
    expected_ino: u64,
    expected_len: u64,
) -> Option<u64> {
    // These Linux/Android architectures use the generic ioctl encoding
    // above. Never issue a guessed request number on another architecture.
    if !cfg!(any(
        target_arch = "x86",
        target_arch = "x86_64",
        target_arch = "arm",
        target_arch = "aarch64",
        target_arch = "riscv64"
    )) {
        return None;
    }
    let before = file.metadata().ok()?;
    if !before.is_file()
        || before.nlink() != 1
        || before.dev() != expected_dev
        || before.ino() != expected_ino
        || before.len() != expected_len
        || expected_len == 0
    {
        return None;
    }
    let fd = file.as_raw_fd();
    let mut stat = std::mem::MaybeUninit::<libc::statvfs>::uninit();
    // SAFETY: fstatvfs only writes the caller-owned stat buffer.
    if unsafe { libc::fstatvfs(fd, stat.as_mut_ptr()) } != 0 {
        return None;
    }
    let stat = unsafe { stat.assume_init() };
    // The larger reported allocation/transfer unit is conservative.
    #[allow(clippy::unnecessary_cast)]
    let unit = (stat.f_frsize as u64).max(stat.f_bsize as u64).max(4096);
    if !unit.is_power_of_two() || unit > 1024 * 1024 {
        return None;
    }
    let rounded = expected_len.checked_add(unit - 1)? / unit * unit;
    let mut at = 0;
    let mut seen = 0usize;
    while at < rounded {
        let mut map = Fiemap {
            start: at,
            length: rounded - at,
            flags: FIEMAP_SYNC,
            mapped: 0,
            count: BATCH as u32,
            reserved: 0,
            extents: [Extent::default(); BATCH],
        };
        // SAFETY: Linux expects a fiemap header followed by count extents.
        // Our repr(C) buffer has precisely those initialized fields. The
        // request is read-only metadata, with FIEMAP_FLAG_SYNC.
        if unsafe { libc::ioctl(fd, FS_IOC_FIEMAP as _, &mut map) } != 0 {
            return None;
        }
        let mapped = usize::try_from(map.mapped).ok()?;
        if mapped == 0
            || mapped > BATCH
            || seen.checked_add(mapped)? > MAX_EXTENTS
            || map.flags & !FIEMAP_SYNC != 0
            || map.reserved != 0
        {
            return None;
        }
        seen += mapped;
        for (index, extent) in map.extents[..mapped].iter().enumerate() {
            // Reject any gap, shared/unwritten/delalloc/encoded/inline/
            // not-aligned/unknown extent or non-canonical ordering.
            if extent.logical != at
                || extent.logical % unit != 0
                || extent.physical == 0
                || extent.physical % unit != 0
                || extent.length == 0
                || extent.length % unit != 0
                || extent.flags & !EXTENT_LAST != 0
                || extent.reserved64 != [0; 2]
                || extent.reserved != [0; 3]
                || (extent.flags & EXTENT_LAST != 0 && index + 1 != mapped)
            {
                return None;
            }
            at = at.checked_add(extent.length)?;
            if extent.flags & EXTENT_LAST != 0 && at < rounded {
                return None;
            }
            if at >= rounded && index + 1 != mapped {
                return None;
            }
        }
    }
    let after = file.metadata().ok()?;
    // Recheck ID, single-link admission, EOF, and evidence that the allocated
    // storage is at least the claimed dense logical span (st_blocks alone
    // would be insufficient). Exclude concurrent observable edits.
    if !after.is_file()
        || after.nlink() != 1
        || after.dev() != expected_dev
        || after.ino() != expected_ino
        || after.len() != expected_len
        || after.mtime() != before.mtime()
        || after.mtime_nsec() != before.mtime_nsec()
        || after.ctime() != before.ctime()
        || after.ctime_nsec() != before.ctime_nsec()
        || after.blocks().checked_mul(512)? < rounded
    {
        return None;
    }
    Some(unit)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Seek, SeekFrom, Write};

    #[test]
    fn dense_proof_refuses_wrong_identity_and_sparse_holes() {
        let owned_dense = tempfile::NamedTempFile::new().unwrap();
        let mut dense = owned_dense.reopen().unwrap();
        dense.write_all(&vec![0x37; 1024 * 1024]).unwrap();
        dense.sync_all().unwrap();
        let m = dense.metadata().unwrap();
        let got = dense_allocation_unit(&dense, m.dev(), m.ino(), m.len());
        if std::env::var_os("MOLT_REQUIRE_DENSE_FIEMAP").is_some() {
            assert!(
                got.is_some(),
                "expected this test filesystem to prove dense allocation"
            );
        }
        if let Some(unit) = got {
            assert!(unit >= 4096 && unit.is_power_of_two());
        }
        assert_eq!(
            dense_allocation_unit(&dense, m.dev(), m.ino() ^ 1, m.len()),
            None
        );
        assert_eq!(
            dense_allocation_unit(&dense, m.dev(), m.ino(), m.len() + 1),
            None
        );

        let owned_sparse = tempfile::NamedTempFile::new().unwrap();
        let mut sparse = owned_sparse.reopen().unwrap();
        sparse.seek(SeekFrom::Start(2 * 1024 * 1024)).unwrap();
        sparse.write_all(&[1; 4096]).unwrap();
        sparse.sync_all().unwrap();
        let m = sparse.metadata().unwrap();
        if m.blocks() * 512 < m.len() {
            assert_eq!(
                dense_allocation_unit(&sparse, m.dev(), m.ino(), m.len()),
                None
            );
        }
    }
}
