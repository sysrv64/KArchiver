//! The decoder can append bytes only to an anonymous scratch file. No destination
//! paths or directory descriptors are passed into the parser. The parent validates
//! a bounded manifest against the final extent after observing worker death.
use super::*;
use crate::backend::{filter_matches, normalize_filter_names, rar, sevenz, single, tar, zip};
use crate::io_util::{LimitState, LimitedReader, sanitize_entry_name};
use std::fs::File;
use std::io::{Read, Write};

pub(crate) struct Spool {
    pub(crate) file: File,
    entries: Vec<PreviewEntry>,
    budget: CatalogBudget,
    filters: Vec<String>,
    state: LimitState,
    compressed: u64,
}

impl Spool {
    pub(crate) fn selected(&self, name: &str) -> bool {
        self.filters.is_empty() || filter_matches(name, &self.filters)
    }

    pub(crate) fn record(
        &mut self,
        name: &str,
        size: u64,
        modified: u64,
        directory: bool,
    ) -> Result<()> {
        io_util::check_cancelled()?;
        if directory && io_util::is_root_dir_entry(name) {
            return Ok(());
        }
        let entry = PreviewEntry {
            name: sanitize_entry_name(name)?,
            size,
            modified,
            is_dir: directory,
            encrypted: false,
            mode: 0,
        };
        self.budget.check(&entry)?;
        self.entries.push(entry);
        Ok(())
    }

    // Solid archives and TAR may have to decode skipped entries. Charge them
    // against the same limits, and never include their bytes in the manifest.
    pub(crate) fn copy(
        &mut self,
        name: &str,
        modified: u64,
        declared: Option<u64>,
        packed: u64,
        input: &mut dyn Read,
        crc: Option<u32>,
    ) -> Result<()> {
        self.state.begin_entry(name, declared)?;
        let selected = self.selected(name);
        if selected {
            sanitize_entry_name(name)?;
        }
        let allowed = self
            .state
            .allowance(declared)
            .min(
                self.state
                    .ratio_allowance(self.compressed)
                    .saturating_sub(self.state.total_out()),
            )
            .min(self.state.ratio_allowance(packed));
        let mut limited = LimitedReader::new(input, allowed);
        let mut hash = crc32fast::Hasher::new();
        io_util::with_copy_buf(|buf| -> Result<()> {
            loop {
                io_util::check_cancelled()?;
                let n = limited.read(buf).map_err(crate::error::classify_io)?;
                if n == 0 {
                    break;
                }
                if crc.is_some() {
                    hash.update(&buf[..n]);
                }
                if selected {
                    self.file.write_all(&buf[..n])?;
                }
            }
            Ok(())
        })?;
        if crc.is_some_and(|expected| hash.finalize() != expected) {
            return Err(ArchiveError::invalid("member CRC mismatch"));
        }
        let size = limited.count();
        self.state.finish_entry(name, declared, size)?;
        if selected {
            self.record(name, size, modified, false)?;
        }
        Ok(())
    }
}

fn anonymous_file(fd: i32) -> Result<File> {
    let file = io_util::clone_raw_fd(fd)?;
    let md = file.metadata()?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if md.nlink() != 0 {
            return Err(ArchiveError::security("named worker output"));
        }
    }
    if !md.is_file() {
        return Err(ArchiveError::security("invalid worker output"));
    }
    Ok(file)
}

pub(super) fn scratch(fd: i32) -> Result<File> {
    let file = anonymous_file(fd)?;
    if file.metadata()?.len() != 0 {
        return Err(ArchiveError::security("nonempty worker output"));
    }
    Ok(file)
}

#[derive(serde::Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum Request {
    Extract {
        names: Vec<String>,
        relaxed: bool,
    },
    Delete {
        names: Vec<String>,
    },
    Rename {
        from: String,
        to: String,
    },
    Update {
        name: String,
    },
    Add {
        names: Vec<String>,
    },
    Meta {
        name: String,
        modified: i64,
        mode: i32,
    },
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Operation {
    Extract,
    Edit,
}

pub fn run(
    operation: Operation,
    fds: &[i32],
    hint: &str,
    password: &[u8],
    request: &str,
    out_fd: i32,
    output: &mut [u8],
) -> Result<usize> {
    if request.len() > 192 * 1024 || fds.is_empty() || fds.len() > MAX_PARTS {
        return Err(ArchiveError::limit("transaction request"));
    }
    let request: Request =
        serde_json::from_str(request).map_err(|_| ArchiveError::invalid("transaction request"))?;
    if matches!(request, Request::Extract { .. }) != (operation == Operation::Extract) {
        return Err(ArchiveError::invalid("transaction operation mismatch"));
    }
    let mut limits = if matches!(request, Request::Extract { relaxed: true, .. }) {
        Limits::relaxed()
    } else {
        Limits::default()
    };
    limits.max_entries = MAX_ENTRIES;
    let scratch = scratch(out_fd)?;
    let _hint = NameHintGuard::new(Some(hint.to_owned()));
    let Request::Extract { names, .. } = request else {
        return super::edit::run(fds, hint, password, request, scratch, output);
    };
    if names.len() > MAX_ENTRIES {
        return Err(ArchiveError::limit("selection count"));
    }
    let (file, format, pw) = prepare_set(fds, hint, password, limits.read_budget)?;
    let mut spool = Spool {
        file: scratch,
        entries: Vec::new(),
        budget: CatalogBudget::new(output.len())?,
        filters: normalize_filter_names(&names)?,
        state: LimitState::new(&limits),
        compressed: file.len(),
    };
    file.run(|file| match format {
        Format::Zip => zip::extract_isolated(file, pw.map(str::as_bytes), &limits, &mut spool),
        Format::SevenZ => sevenz::extract_isolated(file, pw, &limits, &mut spool),
        Format::Rar => rar::extract_isolated(file, pw.map(str::as_bytes), &limits, &mut spool),
        f if f.is_tar() && pw.is_none() => tar::extract_isolated(file, f, &limits, &mut spool),
        f if f.is_single_stream() && pw.is_none() => single::extract_isolated(file, f, &mut spool),
        _ => Err(ArchiveError::Unsupported("unsupported extraction".into())),
    })?;
    let extent = spool
        .entries
        .iter()
        .try_fold(0u64, |n, e| n.checked_add(e.size));
    if extent != Some(spool.file.metadata()?.len())
        || extent.unwrap_or(u64::MAX) > limits.max_total_size
    {
        return Err(ArchiveError::invalid("extraction extent mismatch"));
    }
    // PreviewListing::new sorts names, which would invalidate the byte order.
    write_listing(
        &PreviewListing {
            entries: spool.entries,
            encrypted: false,
        },
        output,
    )
}

/// Runs only in the owner. This code consumes flat byte ranges, never a codec.
/// Validate every name, selection and extent before touching a destination.
#[allow(clippy::too_many_arguments)]
pub fn publish(
    fd: i32,
    root: &std::path::Path,
    sources: &[std::path::PathBuf],
    names: Vec<String>,
    data: &[i64],
    selection: &[String],
    replace: &[String],
    relaxed: bool,
) -> Result<()> {
    use io_util::{
        ArchiveSourceGuard, PendingOutput, create_checked_dirs, reject_symlink_ancestors, safe_join,
    };
    use std::io::{Seek, SeekFrom};
    let file = anonymous_file(fd)?;
    let extent = file.metadata()?.len();
    if names.len() > MAX_ENTRIES
        || data.len() != names.len() * 2
        || sources.is_empty()
        || sources.len() > MAX_PARTS
    {
        return Err(ArchiveError::invalid("invalid publication manifest"));
    }
    let limits = if relaxed {
        Limits::relaxed()
    } else {
        Limits::default()
    };
    let mut state = LimitState::new(&limits);
    let filters = normalize_filter_names(selection)?;
    let guard = ArchiveSourceGuard::from_paths(sources);
    let approved: std::collections::HashSet<_> = replace.iter().map(|s| s.as_str()).collect();
    let mut seen = std::collections::HashMap::new();
    let mut entries = Vec::new();
    for (name, pair) in names.into_iter().zip(data.as_chunks::<2>().0) {
        io_util::check_cancelled()?;
        let directory = pair[0] == -1;
        let size = if directory {
            0
        } else {
            u64::try_from(pair[0]).map_err(|_| ArchiveError::invalid("negative size"))?
        };
        if pair[1] < 0
            || name.len() > 4096
            || sanitize_entry_name(&name)? != name
            || name.split('/').count() > 256
            || seen.insert(name.clone(), directory).is_some()
            || (!filters.is_empty() && !filter_matches(&name, &filters))
        {
            return Err(ArchiveError::security("invalid isolated output name"));
        }
        state.begin_entry(&name, Some(size))?;
        state.finish_entry(&name, Some(size), size)?;
        let may_replace = approved.contains(name.split('/').next().unwrap_or_default());
        entries.push((name, directory, size, pair[1] as u64, may_replace));
    }
    if state.total_out() != extent {
        return Err(ArchiveError::invalid("isolated output extent"));
    }
    for (name, ..) in &entries {
        for (pos, _) in name.match_indices('/') {
            if seen.get(&name[..pos]) == Some(&false) {
                return Err(ArchiveError::invalid("file is also an ancestor"));
            }
        }
    }
    if std::fs::symlink_metadata(root).is_ok_and(|md| md.file_type().is_symlink()) {
        return Err(ArchiveError::security("symlink extraction root"));
    }
    std::fs::create_dir_all(root)?;
    let root = std::fs::canonicalize(root)?;
    let mut new_dirs = std::collections::HashSet::new();
    for (name, directory, _, _, may_replace) in &entries {
        io_util::check_cancelled()?;
        let dest = safe_join(&root, name)?;
        guard.reject_overwrite(&dest)?;
        reject_symlink_ancestors(&root, &dest)?;
        match std::fs::symlink_metadata(&dest) {
            Ok(md)
                if (*directory && md.is_dir()) || (!directory && *may_replace && md.is_file()) => {}
            Ok(_) => return Err(ArchiveError::security("unapproved extraction conflict")),
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                if *directory {
                    new_dirs.insert(dest);
                }
            }
            Err(e) => return Err(e.into()),
        }
    }
    io_util::progress_reset(extent);
    // Consume the anonymous payload from its tail, after the entire manifest
    // and every destination have passed preflight. Only this expendable copy
    // is shortened. At most one extra window of payload overlaps on disk.
    let mut file = file;
    let mut end = extent;
    let mut dirs = Vec::new();
    for (name, directory, size, modified, may_replace) in entries.into_iter().rev() {
        io_util::check_cancelled()?;
        let dest = safe_join(&root, &name)?;
        if directory {
            create_checked_dirs(&root, &dest, false)?;
            if modified > 0 && (may_replace || new_dirs.contains(&dest)) {
                dirs.push((dest, modified));
            }
            continue;
        }
        create_checked_dirs(
            &root,
            dest.parent()
                .ok_or_else(|| ArchiveError::invalid("no output parent"))?,
            false,
        )?;
        reject_symlink_ancestors(&root, &dest)?;
        guard.reject_overwrite(&dest)?;
        let (mut pending, mut out) = PendingOutput::new(&dest)?;
        if !may_replace {
            pending.set_initial(None);
        }
        let start = end
            .checked_sub(size)
            .ok_or_else(|| ArchiveError::invalid("isolated output range"))?;
        io_util::with_copy_buf(|buf| -> Result<()> {
            while end > start {
                let offset = end.saturating_sub(4 * 1024 * 1024).max(start);
                file.seek(SeekFrom::Start(offset))?;
                out.seek(SeekFrom::Start(offset - start))?;
                let mut left = end - offset;
                while left != 0 {
                    io_util::check_cancelled()?;
                    let n = buf.len().min(left as usize);
                    file.read_exact(&mut buf[..n])?;
                    out.write_all(&buf[..n])?;
                    io_util::progress_add(n as u64);
                    left -= n as u64;
                }
                file.set_len(offset)?;
                end = offset;
            }
            Ok(())
        })?;
        if out.metadata()?.len() != size {
            return Err(ArchiveError::invalid("isolated output length"));
        }
        out.sync_all()?;
        drop(out);
        io_util::set_file_mode(pending.path())?;
        if modified > 0 {
            let _ = io_util::set_file_mtime(pending.path(), modified);
        }
        reject_symlink_ancestors(&root, &dest)?;
        guard.reject_overwrite(&dest)?;
        pending.commit()?;
    }
    io_util::apply_dir_mtimes_bottom_up(dirs);
    Ok(())
}
