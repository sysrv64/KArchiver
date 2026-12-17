//! Name planning for selections that span several search-result folders.
use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};

use super::{ArchiveError, Result, check_cancelled, sanitize_entry_name};

fn root_name(src: &Path) -> Result<String> {
    let base = src
        .file_name()
        .ok_or_else(|| ArchiveError::invalid("source has no file name"))?;
    sanitize_entry_name(&base.to_string_lossy())
}

pub(super) struct SourceNames {
    reserved: HashSet<String>,
    next: HashMap<String, usize>,
}

impl SourceNames {
    pub(super) fn new(sources: &[PathBuf]) -> Result<Self> {
        let mut reserved = HashSet::new();
        for src in sources {
            check_cancelled()?;
            reserved.insert(root_name(src)?.to_lowercase());
        }
        Ok(Self {
            reserved,
            next: HashMap::new(),
        })
    }

    // Never use a generated suffix which belongs to another selected input.
    // Keep directory names intact and fit individual leaves into 255 UTF-8 bytes.
    pub(super) fn assign(&mut self, src: &Path, directory: bool) -> Result<String> {
        let name = root_name(src)?;
        let counter = self.next.entry(name.to_lowercase()).or_insert(0);
        if *counter == 0 {
            *counter = 1;
            return Ok(name);
        }
        let dot = if directory {
            None
        } else {
            name.rfind('.').filter(|at| *at != 0)
        };
        let (stem, extension) = name.split_at(dot.unwrap_or(name.len()));
        loop {
            check_cancelled()?;
            let suffix = format!(" ({counter})");
            *counter += 1;
            let room = 255 - suffix.len();
            let ext = &extension[..extension.floor_char_boundary(room - 4)];
            let start = &stem[..stem.floor_char_boundary(room - ext.len())];
            let candidate = format!("{start}{suffix}{ext}");
            if self.reserved.insert(candidate.to_lowercase()) {
                return Ok(candidate);
            }
        }
    }
}

// Adding to an existing archive is different: a generated suffix could silently
// replace an unrelated existing entry. Reject ambiguous batches before rewriting.
pub(super) fn check_edit_roots(sources: &[PathBuf]) -> Result<()> {
    let mut used = HashSet::new();
    for src in sources {
        check_cancelled()?;
        if !used.insert(root_name(src)?.to_lowercase()) {
            return Err(ArchiveError::invalid(
                "cannot add two sources with the same name",
            ));
        }
    }
    Ok(())
}
