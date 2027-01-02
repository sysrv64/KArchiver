//! Linux/Android output operations use descriptor-relative names. Never use a
//! pathname to reopen an intermediate directory or to mutate a staged file.
use std::cell::RefCell;
use std::ffi::{CString, OsStr};
use std::fs::{File, Metadata};
use std::io;
use std::os::fd::{AsRawFd, FromRawFd};
use std::os::unix::{ffi::OsStrExt, fs::MetadataExt};
use std::path::{Component, Path};
use std::sync::{Arc, atomic::Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use super::{DIR_MODE, FILE_MODE, OutputStamp, TEMP_COUNTER, is_nonfatal_mode_error};
use crate::error::{ArchiveError, Result};

// Descriptor-relative descent must not accidentally remove the effective
// PATH_MAX bound of the old pathname-based writer.
fn check_path_length(path: &Path) -> Result<()> {
    if path.as_os_str().as_bytes().len() >= libc::PATH_MAX as usize {
        return Err(ArchiveError::limit(
            "extraction output path exceeds platform limit",
        ));
    }
    Ok(())
}

fn name(part: &OsStr) -> io::Result<CString> {
    CString::new(part.as_bytes())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "NUL in path"))
}

fn open_at(
    parent: &File,
    part: &OsStr,
    flags: libc::c_int,
    mode: libc::mode_t,
) -> io::Result<File> {
    let part = name(part)?;
    // SAFETY: parent remains alive; part is nul-terminated; owned fd on success.
    let fd = unsafe {
        libc::openat(
            parent.as_raw_fd(),
            part.as_ptr(),
            flags | libc::O_CLOEXEC,
            mode,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(unsafe { File::from_raw_fd(fd) })
}

fn directory_error(err: io::Error) -> ArchiveError {
    if matches!(err.raw_os_error(), Some(libc::ELOOP | libc::ENOTDIR)) {
        ArchiveError::security("output path is not a non-symlink directory")
    } else {
        err.into()
    }
}

fn set_fd_mode(file: &File, mode: u32) -> Result<()> {
    // SAFETY: file is a live descriptor and the mode is masked.
    if unsafe { libc::fchmod(file.as_raw_fd(), (mode & 0o777) as libc::mode_t) } < 0 {
        let err = io::Error::last_os_error();
        if !is_nonfatal_mode_error(&err) {
            return Err(err.into());
        }
    }
    Ok(())
}

fn set_directory_mode(dir: &File) -> Result<()> {
    // Ancestors can be search-only directories; the traversal uses O_PATH.
    // Open the pinned directory itself only when permission changes are needed.
    match open_at(
        dir,
        OsStr::new("."),
        libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW,
        0,
    ) {
        Ok(opened) => set_fd_mode(&opened, DIR_MODE),
        Err(err) if is_nonfatal_mode_error(&err) => Ok(()),
        Err(err) => Err(err.into()),
    }
}

pub(super) fn prepare_root(path: &Path) -> Result<Root> {
    let path = if path.is_absolute() {
        path.to_path_buf()
    } else {
        std::env::current_dir()?.join(path)
    };
    if path
        .components()
        .any(|c| matches!(c, Component::ParentDir | Component::Prefix(_)))
    {
        return Err(ArchiveError::security("invalid destination root component"));
    }
    // Android's system-owned storage aliases may be symlinks even when the
    // chosen archive directory is legitimate. Resolve only these fixed
    // platform aliases, never an archive-controlled descendant.
    #[cfg(target_os = "android")]
    let path = {
        let mut resolved = None;
        for alias in [
            "/storage/self/primary",
            "/storage/emulated/legacy",
            "/storage/emulated/0",
            "/sdcard",
            "/mnt/sdcard",
            "/data/user/0",
            "/data/user_de/0",
            "/data/data",
        ] {
            let alias = Path::new(alias);
            if let Ok(suffix) = path.strip_prefix(alias) {
                resolved = Some(std::fs::canonicalize(alias)?.join(suffix));
                break;
            }
        }
        resolved.unwrap_or(path)
    };
    let path = super::normalize_lexically(&path);
    let dir = walk_dirs(&path, true, None)?;
    Ok(Root {
        path: Arc::new(path),
        dir: Arc::new(dir),
    })
}

#[derive(Clone)]
pub(super) struct Root {
    path: Arc<std::path::PathBuf>,
    dir: Arc<File>,
}

impl Root {
    pub(super) fn path(&self) -> &Path {
        &self.path
    }

    pub(super) fn verify_visible(&self) -> Result<()> {
        let current = walk_dirs(self.path(), false, None)?;
        if file_id(&current.metadata()?) != file_id(&self.dir.metadata()?) {
            return Err(ArchiveError::security("extraction root changed"));
        }
        Ok(())
    }

    pub(super) fn directory(&self, path: &Path, create: bool) -> Result<File> {
        self.verify_visible()?;
        self.walk_relative(path, create)
    }

    fn walk_relative(&self, path: &Path, create: bool) -> Result<File> {
        check_path_length(path)?;
        let relative = path
            .strip_prefix(self.path())
            .map_err(|_| ArchiveError::security("path escapes pinned extraction root"))?;
        if relative
            .components()
            .any(|c| !matches!(c, Component::Normal(_) | Component::CurDir))
        {
            return Err(ArchiveError::security("invalid extraction subdirectory"));
        }
        walk_from(self.dir.try_clone()?, relative, create, None)
    }

    pub(super) fn open_directory_for_metadata(&self, path: &Path) -> Result<File> {
        let dir = self.directory(path, false)?;
        Ok(open_at(
            &dir,
            OsStr::new("."),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW,
            0,
        )?)
    }

    pub(super) fn open_metadata(&self, path: &Path) -> Result<File> {
        if path == self.path() {
            let dir = self.directory(path, false)?;
            return Ok(open_at(
                &dir,
                OsStr::new("."),
                libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW,
                0,
            )?);
        }
        open_regular_or_dir_under(path, Some(self))
    }
}

/// Walk a path using at most two directory handles at a time. Only fixed,
/// system-managed Android aliases are resolved by root admission.
fn walk_dirs(path: &Path, create: bool, reset_from: Option<&Path>) -> Result<File> {
    check_path_length(path)?;
    let start = if path.is_absolute() { c"/" } else { c"." };
    // SAFETY: start has static lifetime; successful open returns an owned fd.
    let fd = unsafe {
        libc::open(
            start.as_ptr(),
            libc::O_PATH | libc::O_DIRECTORY | libc::O_CLOEXEC,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error().into());
    }
    let dir = unsafe { File::from_raw_fd(fd) };
    walk_from(dir, path, create, reset_from)
}

fn walk_from(mut dir: File, path: &Path, create: bool, reset_from: Option<&Path>) -> Result<File> {
    let mut traversed = std::path::PathBuf::new();
    if path.is_absolute() {
        traversed.push("/");
    }
    for component in path.components() {
        let part = match component {
            Component::Normal(part) => part,
            Component::RootDir | Component::CurDir => continue,
            _ => return Err(ArchiveError::security("invalid output directory component")),
        };
        traversed.push(part);
        let flags = libc::O_PATH | libc::O_DIRECTORY | libc::O_NOFOLLOW;
        dir = match open_at(&dir, part, flags, 0) {
            Ok(child) => child,
            Err(err) if create && err.kind() == io::ErrorKind::NotFound => {
                let part_name = name(part)?;
                // SAFETY: dir and part_name live for this call.
                let rc = unsafe {
                    libc::mkdirat(
                        dir.as_raw_fd(),
                        part_name.as_ptr(),
                        DIR_MODE as libc::mode_t,
                    )
                };
                if rc < 0 {
                    let err = io::Error::last_os_error();
                    if err.kind() != io::ErrorKind::AlreadyExists {
                        return Err(directory_error(err));
                    }
                }
                let child = open_at(&dir, part, flags, 0).map_err(directory_error)?;
                // Do not chmod a directory we did not create unless the caller
                // explicitly requested normalization of existing directories.
                if rc == 0 {
                    set_directory_mode(&child)?;
                }
                child
            }
            Err(err) => return Err(directory_error(err)),
        };
        if reset_from.is_some_and(|root| traversed.starts_with(root)) {
            set_directory_mode(&dir)?;
        }
    }
    Ok(dir)
}

pub(super) fn checked_dirs(root: &Path, dir: &Path, reset: bool) -> Result<()> {
    if !dir.starts_with(root) {
        return Err(ArchiveError::security("path escapes destination root"));
    }
    // Validate all components before any mutation, including root.
    if dir
        .components()
        .any(|component| matches!(component, Component::ParentDir | Component::Prefix(_)))
    {
        return Err(ArchiveError::security("invalid output directory component"));
    }
    walk_dirs(dir, true, reset.then_some(root))?;
    Ok(())
}

fn file_id(md: &Metadata) -> (u64, u64) {
    (md.dev(), md.ino())
}

fn parent_and_name(path: &Path) -> Result<(File, &OsStr)> {
    parent_and_name_under(path, None)
}

fn parent_and_name_under<'a>(path: &'a Path, root: Option<&Root>) -> Result<(File, &'a OsStr)> {
    check_path_length(path)?;
    let parent = path
        .parent()
        .ok_or_else(|| ArchiveError::invalid("entry has no parent"))?;
    let part = path
        .file_name()
        .ok_or_else(|| ArchiveError::invalid("entry has no name"))?;
    let dir = if let Some(root) = root {
        root.directory(parent, false)?
    } else {
        walk_dirs(parent, false, None)?
    };
    Ok((dir, part))
}

fn stat_at(parent: &File, part: &OsStr) -> io::Result<Option<Metadata>> {
    // O_PATH does not open device nodes or wait on FIFO writers, and with
    // O_NOFOLLOW the resulting descriptor identifies a link itself.
    match open_at(parent, part, libc::O_PATH | libc::O_NOFOLLOW, 0) {
        Ok(file) => file.metadata().map(Some),
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(err) => Err(err),
    }
}

fn stamp_at(parent: &File, part: &OsStr) -> Result<Option<OutputStamp>> {
    let Some(md) = stat_at(parent, part)? else {
        return Ok(None);
    };
    if md.file_type().is_symlink() {
        return Err(ArchiveError::security("refusing to overwrite symlink"));
    }
    if !md.is_file() {
        return Err(ArchiveError::invalid("output is not a regular file"));
    }
    Ok(Some(OutputStamp::from_metadata(&md)))
}

/// Descriptor-backed entry staging. Store only identities (not one descriptor
/// per pending RAR entry); reopen the exact parent and stage without following
/// any link before metadata updates, publication or cleanup.
pub(super) struct Stage {
    parent_id: (u64, u64),
    file_id: (u64, u64),
    temp_name: std::ffi::OsString,
    parent_path: std::path::PathBuf,
    published: bool,
    root: Option<Root>,
    sealed: RefCell<Option<OutputStamp>>,
    pending_mtime_ms: std::cell::Cell<u64>,
}

impl Stage {
    pub(super) fn new(
        dest: &Path,
        root: Option<&Root>,
    ) -> Result<(Self, File, Option<OutputStamp>)> {
        let (parent, leaf) = parent_and_name_under(dest, root)?;
        let initial = stamp_at(&parent, leaf)?;
        let parent_id = file_id(&parent.metadata()?);
        for _ in 0..32 {
            let seq = TEMP_COUNTER.fetch_add(1, Ordering::Relaxed);
            let now = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map_or(0, |d| d.as_nanos());
            let temp_name = std::ffi::OsString::from(format!(
                ".karchiver-entry-{}-{now}-{seq}",
                std::process::id()
            ));
            match open_at(
                &parent,
                &temp_name,
                libc::O_CREAT | libc::O_EXCL | libc::O_RDWR | libc::O_NOFOLLOW,
                0o600,
            ) {
                Ok(file) => {
                    let file_id = file_id(&file.metadata()?);
                    let stage = Self {
                        parent_id,
                        file_id,
                        temp_name,
                        parent_path: dest.parent().unwrap().into(),
                        published: false,
                        root: root.cloned(),
                        sealed: RefCell::new(None),
                        pending_mtime_ms: std::cell::Cell::new(0),
                    };
                    return Ok((stage, file, initial));
                }
                Err(err) if err.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(err) => return Err(err.into()),
            }
        }
        Err(ArchiveError::invalid(
            "could not reserve unique extraction stage",
        ))
    }

    fn parent(&self) -> Result<File> {
        let parent = if let Some(root) = &self.root {
            root.directory(&self.parent_path, false)?
        } else {
            walk_dirs(&self.parent_path, false, None)?
        };
        if file_id(&parent.metadata()?) != self.parent_id {
            return Err(ArchiveError::security(
                "output parent changed during extraction",
            ));
        }
        Ok(parent)
    }

    fn check_stage_metadata(&self, md: &Metadata) -> Result<()> {
        if !md.is_file() || file_id(md) != self.file_id {
            return Err(ArchiveError::security("extraction stage changed"));
        }
        Ok(())
    }

    pub(super) fn set_metadata(&self, file: &File, millis: u64) -> Result<()> {
        self.check_stage_metadata(&file.metadata()?)?;
        // Android's emulated storage may flush dirty data when the writer is
        // closed, or disagree between an open writer fd's fstat and a later
        // O_PATH stat after futimens. Flush before sealing and defer restoring
        // any archived mtime until after the sealed stage stamp is verified in
        // publish().
        #[cfg(target_os = "android")]
        file.sync_all()?;
        set_fd_mode(file, FILE_MODE)?;
        self.pending_mtime_ms.set(millis);
        let _ = self
            .sealed
            .replace(Some(OutputStamp::from_metadata(&file.metadata()?)));
        Ok(())
    }

    pub(super) fn publish(
        mut self,
        dest: &Path,
        expected: Option<&OutputStamp>,
    ) -> Result<Option<OutputStamp>> {
        let parent = self.parent()?;
        let md = stat_at(&parent, &self.temp_name)?
            .ok_or_else(|| ArchiveError::security("extraction stage disappeared"))?;
        self.check_stage_metadata(&md)?;
        let mut stamp = OutputStamp::from_metadata(&md);
        let sealed = self.sealed.borrow();
        if sealed.as_ref().is_some_and(|expected| *expected != stamp)
            || (self.root.is_some() && sealed.is_none())
        {
            // Distinguish a missing seal, length mismatch, and timestamp mismatch
            // without changing the comparison or logging paths or file contents.
            let detail = match sealed.as_ref() {
                None => "missing seal",
                Some(expected) if expected.len != stamp.len => "size mismatch",
                Some(expected) if expected.modified != stamp.modified => "mtime mismatch",
                Some(_) => "identity mismatch",
            };
            return Err(ArchiveError::security(format!(
                "extraction stage changed after writing ({detail})"
            )));
        }
        drop(sealed);
        let mtime_ms = self.pending_mtime_ms.get();
        if mtime_ms != 0
            && let Ok(opened) = open_at(
                &parent,
                &self.temp_name,
                libc::O_RDONLY | libc::O_NOFOLLOW,
                0,
            )
            && self.check_stage_metadata(&opened.metadata()?).is_ok()
        {
            // Preserve existing best-effort timestamp behavior.
            let _ =
                opened.set_modified(UNIX_EPOCH + std::time::Duration::from_millis(mtime_ms));
            drop(opened);
            if let Some(updated) = stat_at(&parent, &self.temp_name)? {
                self.check_stage_metadata(&updated)?;
                stamp = OutputStamp::from_metadata(&updated);
            }
        }
        let leaf = dest
            .file_name()
            .ok_or_else(|| ArchiveError::invalid("entry has no name"))?;
        if stamp_at(&parent, leaf)?.as_ref() != expected {
            return Err(ArchiveError::invalid(
                "archive destination changed during write",
            ));
        }
        let temp = name(&self.temp_name)?;
        let leaf_name = name(leaf)?;
        // No-overwrite publication must stay exclusive even after the preflight.
        // On filesystems without renameat2 support, fail closed instead of
        // replacing a newly created destination.
        let rc = if expected.is_none() {
            // SAFETY: live fd, valid C strings and a kernel-defined flag.
            unsafe {
                libc::syscall(
                    libc::SYS_renameat2,
                    parent.as_raw_fd(),
                    temp.as_ptr(),
                    parent.as_raw_fd(),
                    leaf_name.as_ptr(),
                    libc::RENAME_NOREPLACE,
                )
            }
        } else {
            // SAFETY: live fd and valid C strings. renameat never follows a leaf link.
            unsafe {
                libc::renameat(
                    parent.as_raw_fd(),
                    temp.as_ptr(),
                    parent.as_raw_fd(),
                    leaf_name.as_ptr(),
                ) as libc::c_long
            }
        };
        if rc < 0 {
            let err = io::Error::last_os_error();
            if expected.is_none()
                && matches!(
                    err.raw_os_error(),
                    Some(libc::ENOSYS | libc::EINVAL | libc::EOPNOTSUPP)
                )
            {
                // Preserve exclusive creation on older filesystems supporting
                // hardlinks but not RENAME_NOREPLACE. If both are unavailable
                // (e.g. some shared-storage providers), refuse publication.
                if unsafe {
                    libc::linkat(
                        parent.as_raw_fd(),
                        temp.as_ptr(),
                        parent.as_raw_fd(),
                        leaf_name.as_ptr(),
                        0,
                    )
                } < 0
                {
                    return Err(io::Error::last_os_error().into());
                }
                if stamp_at(&parent, leaf)?.as_ref() != Some(&stamp) {
                    return Err(ArchiveError::security(
                        "extraction publication identity changed",
                    ));
                }
                // Drop removes the original stage link after confirming its identity.
                return Ok(Some(stamp));
            }
            return Err(err.into());
        }
        self.published = true;
        if stamp_at(&parent, leaf)?.as_ref() != Some(&stamp) {
            return Err(ArchiveError::security(
                "extraction publication identity changed",
            ));
        }
        Ok(Some(stamp))
    }
}

impl Drop for Stage {
    fn drop(&mut self) {
        if self.published {
            return;
        }
        // Never remove a substituted path. If the original directory moved, the
        // stage may remain there; following a changed path would be unsafe.
        let parent = if let Some(root) = &self.root {
            root.walk_relative(&self.parent_path, false)
        } else {
            walk_dirs(&self.parent_path, false, None)
        };
        let Ok(parent) = parent else { return };
        let Ok(parent_md) = parent.metadata() else {
            return;
        };
        if file_id(&parent_md) != self.parent_id {
            return;
        }
        let Ok(Some(md)) = stat_at(&parent, &self.temp_name) else {
            return;
        };
        if !md.is_file() || file_id(&md) != self.file_id {
            return;
        }
        let Ok(temp) = name(&self.temp_name) else {
            return;
        };
        // SAFETY: live directory descriptor, valid name; unlinkat never follows leaf links.
        unsafe {
            libc::unlinkat(parent.as_raw_fd(), temp.as_ptr(), 0);
        }
    }
}

pub(super) fn create_file(path: &Path) -> Result<File> {
    let (parent, leaf) = parent_and_name(path)?;
    if let Some(md) = stat_at(&parent, leaf)?
        && (!md.is_file() || md.nlink() != 1)
    {
        return Err(ArchiveError::security(
            "output is not an exclusive regular file",
        ));
    }
    let file = open_at(
        &parent,
        leaf,
        libc::O_WRONLY | libc::O_CREAT | libc::O_NOFOLLOW | libc::O_NONBLOCK,
        FILE_MODE as libc::mode_t,
    )
    .map_err(directory_error)?;
    let md = file.metadata()?;
    if !md.is_file() || md.nlink() != 1 {
        return Err(ArchiveError::security(
            "output is not an exclusive regular file",
        ));
    }
    // Truncate only after the opened descriptor has been validated.
    file.set_len(0)?;
    Ok(file)
}

pub(super) fn open_regular_or_dir(path: &Path) -> Result<File> {
    open_regular_or_dir_under(path, None)
}

fn open_regular_or_dir_under(path: &Path, root: Option<&Root>) -> Result<File> {
    if path.file_name().is_none() {
        let dir = walk_dirs(path, false, None)?;
        return Ok(open_at(
            &dir,
            OsStr::new("."),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW,
            0,
        )?);
    }
    let (parent, leaf) = parent_and_name_under(path, root)?;
    let initial =
        stat_at(&parent, leaf)?.ok_or_else(|| io::Error::from(io::ErrorKind::NotFound))?;
    if !initial.is_file() && !initial.is_dir() {
        return Err(ArchiveError::security(
            "metadata target is not a regular file or directory",
        ));
    }
    let file = open_at(
        &parent,
        leaf,
        libc::O_RDONLY | libc::O_NOFOLLOW | libc::O_NONBLOCK,
        0,
    )?;
    let md = file.metadata()?;
    if file_id(&md) != file_id(&initial) || (!md.is_file() && !md.is_dir()) {
        return Err(ArchiveError::security("output metadata target changed"));
    }
    Ok(file)
}

pub(super) fn path_mode(path: &Path, mode: u32) -> Result<()> {
    set_fd_mode(&open_regular_or_dir(path)?, mode)
}

/// Create an already-validated symbolic link using only the pinned parent.
/// Renaming the leaf does not dereference it.
pub(super) fn symlink_leaf(root: &Root, out: &Path, target: &str) -> Result<()> {
    let (parent, leaf) = parent_and_name_under(out, Some(root))?;
    let leaf = name(leaf)?;
    let target = name(OsStr::new(target))?;
    let existing = stat_at(&parent, OsStr::from_bytes(leaf.as_bytes()))?;
    if existing.as_ref().is_some_and(Metadata::is_dir) {
        return Err(ArchiveError::invalid(
            "cannot replace directory with a symlink",
        ));
    }
    if existing.is_none() {
        // SAFETY: live parent descriptor and valid names.
        if unsafe { libc::symlinkat(target.as_ptr(), parent.as_raw_fd(), leaf.as_ptr()) } < 0 {
            return Err(io::Error::last_os_error().into());
        }
        return Ok(());
    }
    let seq = TEMP_COUNTER.fetch_add(1, Ordering::Relaxed);
    let temp = name(OsStr::new(&format!(
        ".karchiver-sym-{}-{seq}",
        std::process::id()
    )))?;
    // SAFETY: live fd and valid names, no destination traversal.
    if unsafe { libc::symlinkat(target.as_ptr(), parent.as_raw_fd(), temp.as_ptr()) } < 0 {
        return Err(io::Error::last_os_error().into());
    }
    let rc = unsafe {
        libc::renameat(
            parent.as_raw_fd(),
            temp.as_ptr(),
            parent.as_raw_fd(),
            leaf.as_ptr(),
        )
    };
    if rc < 0 {
        let err = io::Error::last_os_error();
        unsafe {
            libc::unlinkat(parent.as_raw_fd(), temp.as_ptr(), 0);
        }
        return Err(err.into());
    }
    Ok(())
}

/// Create a hardlink by descriptor-relative source/destination names, never by
/// following the source leaf. The caller falls back to a checked copy when the
/// filesystem does not permit hardlinks.
pub(super) fn hardlink_leaf(
    root: &Root,
    target: &Path,
    out: &Path,
    expected: &Metadata,
) -> Result<()> {
    let (source_parent, source_leaf) = parent_and_name_under(target, Some(root))?;
    let (dest_parent, dest_leaf) = parent_and_name_under(out, Some(root))?;
    let md = stat_at(&source_parent, source_leaf)?
        .ok_or_else(|| ArchiveError::invalid("hardlink source disappeared"))?;
    if !md.is_file() || file_id(&md) != file_id(expected) {
        return Err(ArchiveError::security("hardlink source changed"));
    }
    let source = name(source_leaf)?;
    let dest = name(dest_leaf)?;
    // SAFETY: both parent descriptors remain live; flags=0 forbids following a symlink source.
    if unsafe {
        libc::linkat(
            source_parent.as_raw_fd(),
            source.as_ptr(),
            dest_parent.as_raw_fd(),
            dest.as_ptr(),
            0,
        )
    } < 0
    {
        return Err(io::Error::last_os_error().into());
    }
    let linked = stat_at(&dest_parent, dest_leaf)?
        .ok_or_else(|| ArchiveError::security("hardlink publication disappeared"))?;
    if !linked.is_file() || file_id(&linked) != file_id(expected) {
        return Err(ArchiveError::security(
            "hardlink publication identity changed",
        ));
    }
    Ok(())
}
