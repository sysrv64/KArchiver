//! Read-only, bounded device/inode/length checks for partial-frame allocation.
//! Evidence is advisory, not permission to truncate; the caller's existing
//! destination free-space checks, lock, checked replay and WAL remain mandatory.

use std::fs::{self, File, Metadata, OpenOptions};
use std::os::fd::AsRawFd;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::Path;

fn exact_file(meta: &Metadata, device: u64, inode: u64) -> bool {
    meta.is_file() && meta.nlink() == 1 && meta.dev() == device && meta.ino() == inode
}

fn unchanged(before: &Metadata, after: &Metadata) -> bool {
    exact_file(after, before.dev(), before.ino())
        && after.len() == before.len()
        && after.blocks() == before.blocks()
        && after.mtime() == before.mtime()
        && after.mtime_nsec() == before.mtime_nsec()
        && after.ctime() == before.ctime()
        && after.ctime_nsec() == before.ctime_nsec()
}

/// Open only an existing, canonical, regular, single-name file, verify the
/// selected identity on the descriptor and preserve the file's contents.
fn open_exact(path: &Path, device: u64, inode: u64) -> Option<(File, Metadata)> {
    if !path.is_absolute() || path.canonicalize().ok()? != path {
        return None;
    }
    let named = fs::symlink_metadata(path).ok()?;
    if !exact_file(&named, device, inode) {
        return None;
    }
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK | libc::O_CLOEXEC)
        .open(path)
        .ok()?;
    let metadata = file.metadata().ok()?;
    unchanged(&named, &metadata).then_some((file, metadata))
}

fn still_named(path: &Path, file: &File, before: &Metadata) -> Option<()> {
    if path.canonicalize().ok()? != path
        || !unchanged(before, &file.metadata().ok()?)
        || !unchanged(before, &fs::symlink_metadata(path).ok()?)
    {
        return None;
    }
    Some(())
}

pub(crate) fn allocated_bytes(path: &Path, device: u64, inode: u64) -> Option<u64> {
    let (file, metadata) = open_exact(path, device, inode)?;
    let bytes = metadata.blocks().checked_mul(512)?;
    still_named(path, &file, &metadata)?;
    Some(bytes)
}

/// Requires identical selected length, at least that many allocated bytes,
/// and SEEK_HOLE reporting no interior sparse segment. Never treat an
/// unsupported syscall or ambiguous identity as positive evidence.
pub(crate) fn dense_source(path: &Path, device: u64, inode: u64, length: u64) -> Option<()> {
    let (file, metadata) = open_exact(path, device, inode)?;
    if length == 0 || metadata.len() != length || metadata.blocks().checked_mul(512)? < length {
        return None;
    }
    let target = libc::off64_t::try_from(length).ok()?;
    // SAFETY: the descriptor is locally owned and opened read-only. This
    // changes only its local seek offset, not the original caller's handle.
    let hole = unsafe { libc::lseek64(file.as_raw_fd(), 0, libc::SEEK_HOLE) };
    if hole != target {
        return None;
    }
    still_named(path, &file, &metadata)
}

/// Larger reported transfer/fundamental unit, within the caller's original
/// conservative supported range. This does not inspect file contents.
pub(crate) fn directory_unit(path: &Path) -> Option<u64> {
    let directory = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(path)
        .ok()?;
    let mut stat = std::mem::MaybeUninit::<libc::statvfs>::uninit();
    // SAFETY: fstatvfs writes into the provided stat buffer on success.
    if unsafe { libc::fstatvfs(directory.as_raw_fd(), stat.as_mut_ptr()) } != 0 {
        return None;
    }
    let stat = unsafe { stat.assume_init() };
    #[allow(clippy::unnecessary_cast)]
    let unit = (stat.f_frsize as u64).max(stat.f_bsize as u64).max(4096);
    (unit <= 1024 * 1024 && unit.is_power_of_two()).then_some(unit)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    #[test]
    fn exact_metadata_probe_is_read_only_and_reports_real_allocation() {
        let root = tempfile::tempdir().unwrap();
        let path = root.path().canonicalize().unwrap().join("fixture");
        let mut file = File::create(&path).unwrap();
        let bytes = vec![0x37; 16 * 1024];
        file.write_all(&bytes).unwrap();
        file.sync_all().unwrap();
        drop(file);
        let metadata = fs::symlink_metadata(&path).unwrap();
        assert_eq!(
            allocated_bytes(&path, metadata.dev(), metadata.ino()),
            Some(metadata.blocks() * 512)
        );
        assert!(allocated_bytes(&path, metadata.dev(), metadata.ino().wrapping_add(1)).is_none());
        assert!(dense_source(&path, metadata.dev(), metadata.ino(), 1).is_none());
        let link = path.with_extension("link");
        std::os::unix::fs::symlink(&path, &link).unwrap();
        assert!(allocated_bytes(&link, metadata.dev(), metadata.ino()).is_none());
        let hard = path.with_extension("hard");
        fs::hard_link(&path, &hard).unwrap();
        assert!(allocated_bytes(&path, metadata.dev(), metadata.ino()).is_none());
        fs::remove_file(hard).unwrap();
        assert_eq!(fs::read(path).unwrap(), bytes);
        assert!(directory_unit(root.path()).is_some_and(|unit| unit >= 4096));
    }

    #[test]
    fn sparse_or_missing_sources_do_not_produce_dense_evidence() {
        let root = tempfile::tempdir().unwrap();
        let path = root.path().canonicalize().unwrap().join("sparse");
        let file = File::create(&path).unwrap();
        file.set_len(4 * 1024 * 1024).unwrap();
        file.sync_all().unwrap();
        let meta = file.metadata().unwrap();
        if meta.blocks() * 512 < meta.len() {
            assert!(dense_source(&path, meta.dev(), meta.ino(), meta.len()).is_none());
        }
        assert!(allocated_bytes(&path.with_extension("missing"), meta.dev(), meta.ino()).is_none());
        assert!(directory_unit(&path).is_none());
    }
}
