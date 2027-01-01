use super::{transaction::Request, *};
use crate::backend::{SourceEntry, edit_target::EditTarget, sevenz, tar, zip};
use crate::io_util::sanitize_entry_name;
use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::Read;

pub(crate) struct Files {
    pub(crate) input: InspectionReader,
    pub(crate) output: File,
    pub(crate) additions: HashMap<String, File>,
    pub(crate) sources: Vec<SourceEntry>,
}

pub(crate) enum Change<'a> {
    Delete(Vec<String>),
    Rename(String, String),
    Update(String, &'a [u8]),
    Add,
    Meta(String, Option<u64>, Option<u32>),
}

pub(super) fn run(
    fds: &[i32],
    hint: &str,
    password: &[u8],
    request: Request,
    output: File,
    result: &mut [u8],
) -> Result<usize> {
    let (input, format, pw) =
        prepare_set(&fds[..1], hint, password, Limits::default().read_budget)?;
    let mut files = Files {
        input: input.clone(),
        output,
        additions: HashMap::new(),
        sources: Vec::new(),
    };
    let mut extras = fds[1..].iter();
    let mut next = || {
        read_only_file(
            *extras
                .next()
                .ok_or_else(|| ArchiveError::invalid("missing input"))?,
        )
    };
    struct Text(Vec<u8>);
    impl Drop for Text {
        fn drop(&mut self) {
            io_util::wipe_bytes(&mut self.0);
        }
    }
    let mut content = Text(Vec::new());
    let change = match request {
        Request::Delete { names } if !names.is_empty() && names.len() <= MAX_ENTRIES => {
            Change::Delete(crate::backend::normalize_filter_names(&names)?)
        }
        Request::Rename { from, to } => {
            let from = sanitize_entry_name(&from)?;
            let to = sanitize_entry_name(&to)?;
            if from == to || to.starts_with(&format!("{from}/")) {
                return Err(ArchiveError::invalid("invalid rename"));
            }
            Change::Rename(from, to)
        }
        Request::Meta {
            name,
            modified,
            mode,
        } if modified >= 0 || mode >= 0 => Change::Meta(
            sanitize_entry_name(&name)?,
            modified.try_into().ok(),
            mode.try_into().ok(),
        ),
        Request::Update { name } => {
            let (file, md) = next()?;
            const MAX_TEXT: u64 = 2 * 1024 * 1024;
            if md.len() > MAX_TEXT {
                return Err(ArchiveError::limit("text size"));
            }
            file.take(MAX_TEXT + 1).read_to_end(&mut content.0)?;
            if content.0.len() as u64 != md.len() {
                return Err(ArchiveError::invalid("text length"));
            }
            Change::Update(sanitize_entry_name(&name)?, &content.0)
        }
        Request::Add { names } if !names.is_empty() && names.len() <= MAX_ENTRIES => {
            let mut unique = HashSet::new();
            for raw in names {
                let is_dir = raw.ends_with('/');
                let name = sanitize_entry_name(&raw)?;
                if !unique.insert(name.clone()) {
                    return Err(ArchiveError::invalid("duplicate addition"));
                }
                let size = if is_dir {
                    0
                } else {
                    let (file, md) = next()?;
                    files.additions.insert(name.clone(), file);
                    md.len()
                };
                files.sources.push(SourceEntry {
                    path: Default::default(),
                    name,
                    is_dir,
                    size,
                });
            }
            Change::Add
        }
        _ => return Err(ArchiveError::invalid("invalid edit")),
    };
    if extras.next().is_some() {
        return Err(ArchiveError::invalid("unexpected input"));
    }
    let target = EditTarget::Worker(&files);
    let rewrite = input.run(|_| match format {
        Format::Zip => zip::edit_isolated(target, change, pw.map(str::as_bytes)),
        Format::SevenZ => sevenz::edit_isolated(&files, change, pw),
        f if f.is_tar() && pw.is_none() => tar::edit_isolated(&files, f, change),
        _ => Err(ArchiveError::Unsupported("isolated edit format".into())),
    });
    drop(content);
    rewrite?;
    let size = files.output.metadata()?.len();
    if size == 0 || size > Limits::default().max_total_size {
        return Err(ArchiveError::invalid("empty or excessive rewrite"));
    }
    let notice = sevenz::take_last_kdf_notice().unwrap_or_default();
    if result.len() < 8 + notice.len() {
        return Err(ArchiveError::limit("edit response"));
    }
    result[..8].copy_from_slice(&size.to_be_bytes());
    result[8..8 + notice.len()].copy_from_slice(notice.as_bytes());
    Ok(8 + notice.len())
}
