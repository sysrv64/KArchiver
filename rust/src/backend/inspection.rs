//! Bounded operations on a pinned descriptor set. The worker never receives
//! a destination path. Transactions return a manifest and anonymous bytes.

use std::io;

use super::{PreviewEntry, PreviewListing};
use crate::error::{ArchiveError, Result};
use crate::format::{self, Format};
use crate::io_util::{self, Limits, NameHintGuard};

pub const MAX_PARTS: usize = 192;
pub const MAX_ENTRIES: usize = super::ISOLATED_MAX_ENTRIES;
pub const MAX_NAME_BYTES: usize = 65_535 * 3;
pub const MAX_RESULT_BYTES: usize = 16 * 1024 * 1024;
pub const MAX_PASSWORD_BYTES: usize = 4096;
pub const MAX_HINT_BYTES: usize = 4096;
pub(crate) const MAX_METADATA_BYTES: u64 = 8 * 1024 * 1024;
// Streaming work is independent of the size of a returned member or a
// decoder dictionary. Background search deliberately has a smaller quota.
const MAX_SIFT_READ_BYTES: u64 = 256 * 1024 * 1024;
const MAX_BROWSE_READ_BYTES: u64 = 4 * 1024 * 1024 * 1024;
const MAX_BROWSE_DECODED_BYTES: u64 = 8 * 1024 * 1024 * 1024;
pub const OP_MEMBER: i32 = 1;
pub const OP_VERIFY: i32 = 2;

fn browse_limits() -> Limits {
    Limits {
        max_entries: MAX_ENTRIES,
        max_total_size: MAX_BROWSE_DECODED_BYTES,
        read_budget: MAX_BROWSE_READ_BYTES,
        ..Limits::default()
    }
}

// Keep existing verifier diagnostics useful without retaining arbitrarily long
// repeated names/reasons produced by untrusted metadata. Ordinary verification
// semantics are unchanged outside this thread-local scope.
thread_local! { static BOUNDED_DIAGNOSTICS: std::cell::Cell<bool> = const { std::cell::Cell::new(false) }; }
struct DiagnosticGuard(bool);
impl DiagnosticGuard {
    fn enter() -> Self {
        Self(BOUNDED_DIAGNOSTICS.with(|c| c.replace(true)))
    }
}
impl Drop for DiagnosticGuard {
    fn drop(&mut self) {
        BOUNDED_DIAGNOSTICS.with(|c| c.set(self.0));
    }
}
pub(crate) fn bound_diagnostic(mut value: String) -> String {
    if BOUNDED_DIAGNOSTICS.with(std::cell::Cell::get) && value.len() > 512 {
        let mut end = 509;
        while !value.is_char_boundary(end) {
            end -= 1;
        }
        value.truncate(end);
        value.push_str("...");
        value.shrink_to_fit();
    }
    value
}

const MAGIC: u32 = 0x4b414932; // KAI2
const VERSION: u8 = 2;
const HEADER_BYTES: usize = 10;
const ENTRY_BYTES: usize = 25;

pub const INVALID: i32 = -1;
pub const PASSWORD_REQUIRED: i32 = -2;
pub const WRONG_PASSWORD: i32 = -3;
pub const LIMIT: i32 = -4;
pub const UNSUPPORTED: i32 = -5;
pub const FAILED: i32 = -6;
pub const CANCELLED: i32 = -7;

pub fn status(error: &ArchiveError) -> i32 {
    match error {
        ArchiveError::Invalid(_) | ArchiveError::Security(_) => INVALID,
        ArchiveError::PasswordRequired(_) => PASSWORD_REQUIRED,
        ArchiveError::WrongPassword(_) => WRONG_PASSWORD,
        ArchiveError::LimitExceeded(_) => LIMIT,
        ArchiveError::Unsupported(_) => UNSUPPORTED,
        ArchiveError::Cancelled => CANCELLED,
        // Some backends wrap a budget violation in a dependency error.
        ArchiveError::Io(_) | ArchiveError::Backend(_) => {
            let message = error.to_string();
            if message.contains(crate::error::LIMIT_MARKER) {
                LIMIT
            } else if message.contains(crate::error::CANCEL_MARKER) {
                CANCELLED
            } else {
                FAILED
            }
        }
    }
}

/// A checked cumulative entry/result budget, charged before retaining a
/// converted entry. The writer checks it again against the actual mapping.
pub(crate) struct CatalogBudget {
    count: usize,
    bytes: usize,
    capacity: usize,
}

impl CatalogBudget {
    pub(crate) fn new(capacity: usize) -> Result<Self> {
        if !(HEADER_BYTES..=MAX_RESULT_BYTES).contains(&capacity) {
            return Err(ArchiveError::limit("inspection result capacity"));
        }
        Ok(Self {
            count: 0,
            bytes: HEADER_BYTES,
            capacity,
        })
    }

    pub(crate) fn check(&mut self, entry: &PreviewEntry) -> Result<()> {
        if entry.name.len() > MAX_NAME_BYTES
            || self.count == MAX_ENTRIES
            || self
                .bytes
                .checked_add(ENTRY_BYTES + entry.name.len())
                .is_none_or(|value| value > self.capacity)
        {
            return Err(ArchiveError::limit("inspection catalog"));
        }
        if entry.size > i64::MAX as u64 || entry.modified > i64::MAX as u64 {
            return Err(ArchiveError::invalid("inspection numeric metadata"));
        }
        self.count += 1;
        self.bytes += ENTRY_BYTES + entry.name.len();
        Ok(())
    }
}

mod classic_zip;
pub(crate) mod edit;
mod reader;
pub mod transaction;
pub(crate) use reader::InspectionReader;

fn valid_name_hint(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= MAX_HINT_BYTES
        && name != "."
        && name != ".."
        && !name.contains(['/', '\\', '\0'])
}

fn split_name(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    let Some((stem, suffix)) = lower.rsplit_once('.') else {
        return false;
    };
    let numeric = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit());
    (suffix.starts_with('z') || suffix.starts_with('r')) && numeric(&suffix[1..])
        || numeric(suffix) && (stem.ends_with(".zip") || stem.ends_with(".7z"))
        || matches!(suffix, "rar" | "cbr")
            && stem
                .rsplit_once('.')
                .is_some_and(|(_, part)| part.strip_prefix("part").is_some_and(numeric))
}

fn validate_compressor_magic(kind: Format, head: &[u8]) -> Result<()> {
    let expected = match kind {
        Format::TarGz | Format::Gzip => Some(Format::Gzip),
        Format::TarBz2 | Format::Bzip2 => Some(Format::Bzip2),
        Format::TarXz | Format::Xz => Some(Format::Xz),
        Format::TarZst | Format::Zstd => Some(Format::Zstd),
        Format::TarLz4 | Format::Lz4 => Some(Format::Lz4),
        _ => None,
    };
    let legacy_lz4 = expected == Some(Format::Lz4) && head.starts_with(&[2, 0x21, 0x4c, 0x18]);
    let zstd_skippable = expected == Some(Format::Zstd)
        && head.len() >= 4
        && (0x50..=0x5f).contains(&head[0])
        && head[1..4] == [0x2a, 0x4d, 0x18];
    if expected.is_some() && Format::from_magic(head) != expected && !legacy_lz4 && !zstd_skippable
    {
        return Err(ArchiveError::invalid("invalid compression signature"));
    }
    Ok(())
}

pub(crate) fn prepare_set<'a>(
    fds: &[i32],
    name_hint: &str,
    password: &'a [u8],
    budget: u64,
) -> Result<(InspectionReader, Format, Option<&'a str>)> {
    prepare_with_limits(
        fds,
        name_hint,
        password,
        budget,
        (MAX_ENTRIES, MAX_METADATA_BYTES),
    )
}

pub(crate) fn prepare_sift(
    fds: &[i32],
    name_hint: &str,
    directory_limits: (usize, u64),
) -> Result<(InspectionReader, Format)> {
    let (file, format, _) =
        prepare_with_limits(fds, name_hint, &[], MAX_SIFT_READ_BYTES, directory_limits)?;
    Ok((file, format))
}

fn prepare_with_limits<'a>(
    fds: &[i32],
    name_hint: &str,
    password: &'a [u8],
    budget: u64,
    directory_limits: (usize, u64),
) -> Result<(InspectionReader, Format, Option<&'a str>)> {
    if fds.is_empty() || fds.len() > MAX_PARTS {
        return Err(ArchiveError::limit("volume count"));
    }
    if !valid_name_hint(name_hint) {
        return Err(ArchiveError::invalid("invalid inspection name hint"));
    }
    if password.len() > MAX_PASSWORD_BYTES {
        return Err(ArchiveError::limit("inspection password length"));
    }
    let pw = std::str::from_utf8(password)
        .map_err(|_| ArchiveError::invalid("invalid UTF-8 password"))?;
    if fds.len() == 1 && split_name(name_hint) {
        return Err(ArchiveError::Unsupported(
            "multipart descriptor inspection".into(),
        ));
    }
    let parts = fds
        .iter()
        .map(|&fd| read_only_file(fd))
        .collect::<Result<Vec<_>>>()?;
    let file = InspectionReader::from_parts(parts, budget)?;
    let (file, format) = file.run(|mut source| {
        let head = io_util::read_head_from_reader(&mut source.clone())?;

        let format = format::detect_from_head(&head, Some(name_hint))?;
        validate_compressor_magic(format, &head)?;
        if fds.len() > 1 && !matches!(format, Format::Zip | Format::SevenZ | Format::Rar) {
            return Err(ArchiveError::Unsupported("volume format".into()));
        }
        if fds.len() > 1 && format == Format::Zip && head.starts_with(b"PK\x07\x08") {
            source = classic_zip::normalize(source, directory_limits)?;
        }
        Ok((source, format))
    })?;
    Ok((file, format, (!pw.is_empty()).then_some(pw)))
}

/// Single-file descriptor only. The caller retains ownership of its FD.
pub fn inspect_fd(fd: i32, name_hint: &str, password: &[u8], output: &mut [u8]) -> Result<usize> {
    inspect_set(&[fd], name_hint, password, output)
}

pub fn inspect_set(
    fds: &[i32],
    name_hint: &str,
    password: &[u8],
    output: &mut [u8],
) -> Result<usize> {
    let mut budget = CatalogBudget::new(output.len())?;
    let (file, format, password) = prepare_set(fds, name_hint, password, MAX_BROWSE_READ_BYTES)?;
    let _hint = NameHintGuard::new(Some(name_hint.to_owned()));
    let listing = file.run(|file| match format {
        Format::Zip => {
            super::zip::inspect_from_file(file, password.map(str::as_bytes), &mut budget)
        }
        Format::SevenZ => super::sevenz::inspect_from_file(file, password, &mut budget),
        Format::Rar => {
            super::rar::inspect_from_file(file, password.map(str::as_bytes), &mut budget)
        }
        f if f.is_tar() && password.is_none() => {
            super::tar::inspect_from_file(file, f, &browse_limits(), &mut budget)
        }
        f if f.is_single_stream() && password.is_none() => {
            let listing =
                super::single::list_detailed_from_metadata(Some(file.metadata().clone()))?;
            for entry in &listing.entries {
                budget.check(entry)?;
            }
            Ok(listing)
        }
        _ => Err(ArchiveError::Unsupported(
            "password is not supported by this format".into(),
        )),
    })?;
    write_listing(&listing, output)
}

/// Selected member bytes or a full bounded integrity report. No partial
/// content/report is copied into the shared mapping on any failure.
pub fn inspect_operation_fd(
    fd: i32,
    name_hint: &str,
    password: &[u8],
    operation: i32,
    entry_name: &str,
    max_bytes: u64,
    output: &mut [u8],
) -> Result<usize> {
    inspect_operation_set(
        &[fd],
        name_hint,
        password,
        operation,
        entry_name,
        max_bytes,
        output,
    )
}

pub fn inspect_operation_set(
    fds: &[i32],
    name_hint: &str,
    password: &[u8],
    operation: i32,
    entry_name: &str,
    max_bytes: u64,
    output: &mut [u8],
) -> Result<usize> {
    if output.len() > MAX_RESULT_BYTES || max_bytes > output.len() as u64 {
        return Err(ArchiveError::limit("inspection operation output capacity"));
    }
    match operation {
        OP_MEMBER if !entry_name.is_empty() && entry_name.len() <= MAX_NAME_BYTES => {
            io_util::sanitize_entry_name(entry_name)?;
        }
        OP_VERIFY if entry_name.is_empty() && max_bytes > 0 => {}
        _ => return Err(ArchiveError::invalid("invalid inspection operation")),
    }
    let limits = if operation == OP_VERIFY {
        Limits {
            max_entries: MAX_ENTRIES,
            ..Limits::default()
        }
    } else {
        browse_limits()
    };
    let (file, format, password) = prepare_set(fds, name_hint, password, limits.read_budget)?;
    let _hint = NameHintGuard::new(Some(name_hint.to_owned()));
    let data = file.run(|file| match operation {
        OP_MEMBER => match format {
            Format::Zip => super::zip::inspect_read_from_file(
                file,
                entry_name,
                password.map(str::as_bytes),
                max_bytes,
                &limits,
            ),
            Format::SevenZ => super::sevenz::inspect_read_from_file(
                file, entry_name, password, max_bytes, &limits,
            ),
            Format::Rar => super::rar::inspect_read_from_file(
                file,
                entry_name,
                password.map(str::as_bytes),
                max_bytes,
                &limits,
            ),
            f if f.is_tar() && password.is_none() => {
                super::tar::inspect_read_from_file(file, f, entry_name, max_bytes, &limits)
            }
            f if f.is_single_stream() && password.is_none() => {
                super::single::inspect_read_from_file(file, f, entry_name, max_bytes, &limits)
            }
            _ => Err(ArchiveError::Unsupported(
                "password is not supported by this format".into(),
            )),
        },
        OP_VERIFY => {
            let _diagnostics = DiagnosticGuard::enter();
            let report = match format {
                Format::Zip => {
                    super::zip::inspect_test_from_file(file, password.map(str::as_bytes), &limits)
                }
                Format::SevenZ => super::sevenz::inspect_test_from_file(file, password, &limits),
                Format::Rar => {
                    super::rar::inspect_test_from_file(file, password.map(str::as_bytes), &limits)
                }
                f if f.is_tar() && password.is_none() => {
                    super::tar::inspect_test_from_file(file, f, &limits)
                }
                f if f.is_single_stream() && password.is_none() => {
                    super::single::inspect_test_from_file(file, f, &limits)
                }
                _ => Err(ArchiveError::Unsupported(
                    "password is not supported by this format".into(),
                )),
            }?;
            encode_report(report, max_bytes as usize, limits.max_total_size)
        }
        _ => unreachable!("operation validated"),
    })?;
    io_util::check_cancelled()?;
    if data.len() as u64 > max_bytes {
        return Err(ArchiveError::limit("inspection operation result"));
    }
    output[..data.len()].copy_from_slice(&data);
    Ok(data.len())
}

fn encode_report(report: super::TestReport, max: usize, decoded_limit: u64) -> Result<Vec<u8>> {
    #[derive(serde::Serialize)]
    #[serde(rename_all = "camelCase")]
    struct Dto<'a> {
        ok: bool,
        entries: usize,
        total_size: u64,
        failures: Vec<Failure<'a>>,
        password_required: bool,
    }
    #[derive(serde::Serialize)]
    struct Failure<'a> {
        name: &'a str,
        reason: &'a str,
    }
    struct BoundedWriter {
        bytes: Vec<u8>,
        max: usize,
    }
    impl io::Write for BoundedWriter {
        fn write(&mut self, data: &[u8]) -> io::Result<usize> {
            if data.len() > self.max.saturating_sub(self.bytes.len()) {
                return Err(io_util::limit_error());
            }
            self.bytes.extend_from_slice(data);
            Ok(data.len())
        }
        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }
    if report.password_required {
        return Err(ArchiveError::password_required(
            "archive requires a password",
        ));
    }
    if report.entries > MAX_ENTRIES || report.total_size > decoded_limit {
        return Err(ArchiveError::limit("inspection verification report budget"));
    }
    let dto = Dto {
        ok: report.ok(),
        entries: report.entries,
        total_size: report.total_size,
        failures: report
            .failures
            .iter()
            .take(128)
            .map(|f| Failure {
                name: &f.name,
                reason: &f.reason,
            })
            .chain((report.failures.len() > 128).then_some(Failure {
                name: "",
                reason: "Additional failure diagnostics omitted.",
            }))
            .collect(),
        password_required: false,
    };
    let mut output = BoundedWriter {
        bytes: Vec::new(),
        max: max.min(1024 * 1024),
    };
    serde_json::to_writer(&mut output, &dto).map_err(|e| {
        if e.to_string().contains(crate::error::LIMIT_MARKER) {
            ArchiveError::limit("inspection verification result")
        } else {
            ArchiveError::backend(e)
        }
    })?;
    Ok(output.bytes)
}

fn read_only_file(fd: i32) -> Result<(std::fs::File, std::fs::Metadata)> {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        if fd < 0 {
            return Err(ArchiveError::invalid("invalid inspection descriptor"));
        }
        use std::os::fd::AsRawFd;
        let file = io_util::clone_raw_fd(fd)?;
        // Validate the owned descriptor, not the integer supplied by JNI.
        // SAFETY: F_GETFL does not mutate the open file description.
        let flags = unsafe { libc::fcntl(file.as_raw_fd(), libc::F_GETFL) };
        if flags < 0
            || flags & libc::O_ACCMODE != libc::O_RDONLY
            || flags & (libc::O_APPEND | libc::O_PATH) != 0
        {
            return Err(ArchiveError::security(
                "inspection descriptor must be read-only",
            ));
        }
        let metadata = file.metadata()?;
        if !metadata.is_file() {
            return Err(ArchiveError::security(
                "inspection descriptor must name a regular file",
            ));
        }
        Ok((file, metadata))
    }
    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    {
        let _ = fd;
        Err(ArchiveError::Unsupported(
            "descriptor inspection platform".into(),
        ))
    }
}

/// Binary version 2 frame. Validate the complete catalog before touching the
/// mapping, so any error returns a status and never exposes a partial listing.
fn write_listing(listing: &PreviewListing, out: &mut [u8]) -> Result<usize> {
    let mut budget = CatalogBudget::new(out.len())?;
    for entry in &listing.entries {
        io_util::check_cancelled()?;
        budget.check(entry)?;
    }
    if listing.encrypted != listing.entries.iter().any(|e| e.encrypted) {
        return Err(ArchiveError::invalid(
            "inconsistent inspection encryption flag",
        ));
    }
    let mut cursor = 0;
    let mut put = |bytes: &[u8]| {
        out[cursor..cursor + bytes.len()].copy_from_slice(bytes);
        cursor += bytes.len();
    };
    put(&MAGIC.to_be_bytes());
    put(&[VERSION, u8::from(listing.encrypted)]);
    put(&(listing.entries.len() as i32).to_be_bytes());
    for entry in &listing.entries {
        put(&(entry.name.len() as i32).to_be_bytes());
        put(entry.name.as_bytes());
        put(&(entry.size as i64).to_be_bytes());
        put(&(entry.modified as i64).to_be_bytes());
        put(&(entry.mode as i32 & 0x1ff).to_be_bytes());
        put(&[u8::from(entry.is_dir) | (u8::from(entry.encrypted) << 1)]);
    }
    debug_assert_eq!(cursor, budget.bytes);
    Ok(cursor)
}
