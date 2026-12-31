//! Narrow filesystem primitives used by the production Android Molt engine.
//! These do not select a source, authorize a transaction, or own its journal.

use std::fs::File;
#[cfg(any(target_os = "linux", target_os = "android"))]
use std::fs::{self, OpenOptions};
#[cfg(any(target_os = "linux", target_os = "android"))]
use std::io;
use std::path::Path;

/// Move one already synced staged file without replacing an existing destination.
/// JNI ABI: 0 moved, 1 conflict, 2 unavailable, 3 other I/O/validation error.
pub(crate) fn rename_no_replace(source: &Path, target: &Path) -> i32 {
    if !source.is_absolute()
        || !target.is_absolute()
        || source.parent() != target.parent()
        || source == target
        || source.file_name().is_none()
        || target.file_name().is_none()
    {
        return 3;
    }
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::ffi::CString;
        use std::os::unix::ffi::OsStrExt;
        let (Ok(src), Ok(dst)) = (
            CString::new(source.as_os_str().as_bytes()),
            CString::new(target.as_os_str().as_bytes()),
        ) else {
            return 3;
        };
        // SAFETY: both CString buffers are valid for the duration of syscall;
        // renameat2 never overwrites an existing destination with this flag.
        let result = unsafe {
            libc::syscall(
                libc::SYS_renameat2,
                libc::AT_FDCWD,
                src.as_ptr(),
                libc::AT_FDCWD,
                dst.as_ptr(),
                libc::RENAME_NOREPLACE,
            )
        };
        if result == 0 {
            return 0;
        }
        match io::Error::last_os_error().raw_os_error() {
            Some(libc::EEXIST) => 1,
            Some(libc::ENOSYS | libc::EINVAL | libc::EOPNOTSUPP) => 2,
            _ => 3,
        }
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        2
    }
}

/// Best-effort timestamp on a newly created regular output. Apply it to the
/// reopened and identity-checked descriptor, never to an unchecked pathname.
#[cfg(any(target_os = "linux", target_os = "android"))]
pub(crate) fn set_new_file_mtime(
    path: &Path,
    device: u64,
    inode: u64,
    size: u64,
    modified_millis: i64,
) -> bool {
    use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
    use std::time::{Duration, UNIX_EPOCH};

    if !path.is_absolute() {
        return false;
    }
    let duration = Duration::from_millis(modified_millis.unsigned_abs());
    let target = if modified_millis < 0 {
        UNIX_EPOCH.checked_sub(duration)
    } else {
        UNIX_EPOCH.checked_add(duration)
    };
    let Some(target) = target else {
        return false;
    };
    let matches = |metadata: &fs::Metadata| {
        metadata.is_file()
            && metadata.dev() == device
            && metadata.ino() == inode
            && metadata.nlink() == 1
            && metadata.len() == size
    };
    if !fs::symlink_metadata(path).is_ok_and(|metadata| matches(&metadata)) {
        return false;
    }
    let Ok(file) = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK | libc::O_CLOEXEC)
        .open(path)
    else {
        return false;
    };
    let Ok(metadata) = file.metadata() else {
        return false;
    };
    matches(&metadata) && file.set_modified(target).is_ok()
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub(crate) fn set_new_file_mtime(_: &Path, _: u64, _: u64, _: u64, _: i64) -> bool {
    false
}

/// Stable internal failure classes; the experimental host engine maps these
/// onto its own public failure enum.
#[derive(Debug)]
pub(crate) enum PunchError {
    InvalidRange,
    Unsupported,
    Io,
}

/// Punch only complete blocks inside an existing descriptor's selected extent.
pub(crate) fn punch_hole_aligned(
    file: &File,
    start: u64,
    end: u64,
    blksize: u64,
) -> Result<u64, PunchError> {
    let unit = blksize.max(4096);
    // The production callers pass the selected allocation unit. Refuse an
    // arithmetic overflow rather than saturating it into a different range.
    let remainder = start % unit;
    let punch_start = if remainder == 0 {
        start
    } else {
        start
            .checked_add(unit - remainder)
            .ok_or(PunchError::InvalidRange)?
    };
    let punch_end = end - end % unit;
    if punch_end <= punch_start {
        return Ok(0);
    }
    let len = punch_end - punch_start;

    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::os::fd::AsRawFd;
        let metadata = file.metadata().map_err(|_| PunchError::Io)?;
        if !metadata.is_file() || punch_end > metadata.len() {
            return Err(PunchError::InvalidRange);
        }
        let mode = libc::FALLOC_FL_PUNCH_HOLE | libc::FALLOC_FL_KEEP_SIZE;
        #[cfg(target_os = "android")]
        let rc = {
            let offset =
                libc::off64_t::try_from(punch_start).map_err(|_| PunchError::InvalidRange)?;
            let length = libc::off64_t::try_from(len).map_err(|_| PunchError::InvalidRange)?;
            // SAFETY: the caller owns the File and the offsets are checked.
            unsafe { libc::fallocate64(file.as_raw_fd(), mode, offset, length) }
        };
        #[cfg(target_os = "linux")]
        let rc = {
            let offset =
                libc::off_t::try_from(punch_start).map_err(|_| PunchError::InvalidRange)?;
            let length = libc::off_t::try_from(len).map_err(|_| PunchError::InvalidRange)?;
            // SAFETY: the caller owns the File and the offsets are checked.
            unsafe { libc::fallocate(file.as_raw_fd(), mode, offset, length) }
        };
        if rc != 0 {
            return match io::Error::last_os_error().raw_os_error() {
                Some(libc::EOPNOTSUPP | libc::ENOSYS | libc::EINVAL | libc::EPERM) => {
                    Err(PunchError::Unsupported)
                }
                _ => Err(PunchError::Io),
            };
        }
        Ok(len)
    }

    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = (file, len);
        Err(PunchError::Unsupported)
    }
}

#[cfg(all(test, any(target_os = "linux", target_os = "android")))]
mod tests {
    use super::*;

    #[test]
    fn invalid_extent_does_not_touch_existing_file() {
        let temp = tempfile::NamedTempFile::new().unwrap();
        let content = vec![0x37; 8192];
        fs::write(temp.path(), &content).unwrap();
        let f = temp.reopen().unwrap();
        assert!(matches!(
            punch_hole_aligned(&f, 0, 16384, 4096),
            Err(PunchError::InvalidRange)
        ));
        assert_eq!(punch_hole_aligned(&f, 1, 4095, 4096).unwrap(), 0);
        assert_eq!(fs::read(temp.path()).unwrap(), content);
    }
}
