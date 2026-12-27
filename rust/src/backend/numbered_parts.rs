//! Filesystem discovery for `*.7z.N` / `*.N` and `*.partN.rar`.

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

use crate::error::{ArchiveError, Result};
use crate::io_util::check_cancelled;

pub(super) fn index(digits: &[u8]) -> Option<u32> {
    if digits.is_empty() || !digits.iter().all(u8::is_ascii_digit) {
        return None;
    }
    std::str::from_utf8(digits).ok()?.parse().ok()
}

/// Keep only matching paths. Padding and ASCII case do not distinguish part
/// numbers, so two files claiming the same number are ambiguous, not replacements.
pub(super) fn discover(
    path: &Path,
    prefix: &[u8],
    suffix: &[u8],
    width: usize,
    kind: &str,
) -> Result<Option<Vec<PathBuf>>> {
    let dir = path
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    let part_name = |n: u64| {
        dir.join(format!(
            "{}{n:0width$}{}",
            String::from_utf8_lossy(prefix),
            String::from_utf8_lossy(suffix)
        ))
    };
    let mut parts = BTreeMap::new();
    for (i, entry) in std::fs::read_dir(dir)?.enumerate() {
        if i % 256 == 0 {
            check_cancelled()?;
        }
        let entry = entry?;
        let name = entry.file_name();
        let bytes = name.as_encoded_bytes();
        if bytes.len() <= prefix.len() + suffix.len() {
            continue;
        }
        let (base, rest) = bytes.split_at(prefix.len());
        let (digits, ext) = rest.split_at(rest.len() - suffix.len());
        if !base.eq_ignore_ascii_case(prefix) || !ext.eq_ignore_ascii_case(suffix) {
            continue;
        }
        let Some(n) = index(digits) else {
            continue;
        };
        if let Some(previous) = parts.insert(n, entry.path()) {
            let mut names = [previous, entry.path()];
            names.sort_unstable();
            return Err(ArchiveError::invalid(format!(
                "ambiguous {kind} {n}: {} and {}",
                names[0].display(),
                names[1].display()
            )));
        }
    }
    if parts.is_empty() {
        return Ok(None);
    }
    for (want, &actual) in (1u64..).zip(parts.keys()) {
        if want != u64::from(actual) {
            return Err(ArchiveError::invalid(format!(
                "missing {kind}: {}",
                part_name(want).display()
            )));
        }
    }
    Ok(Some(parts.into_values().collect()))
}
