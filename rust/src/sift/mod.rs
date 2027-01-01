//! Read-only archive search. The old single-needle public API remains untouched.
//! One query shares a bounded index, a decoded-byte budget and one open container.
use crate::{ArchiveError, Format, Result};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use std::sync::atomic::{AtomicBool, Ordering};

mod complex;
mod folder_capture;
mod streams;
mod text;
mod zip_scan;
#[cfg(feature = "isolated-zip-inspection")]
pub(crate) use zip_scan::admit_inspection;

const MIB: u64 = 1024 * 1024;
const MAX_ENTRIES: usize = 16_384;
const MAX_NAMES_BYTES: usize = 1024 * 1024;
const MAX_NAME: usize = 4096;
const MAX_QUERY_BYTES: usize = 2 * 1024 * 1024;
#[cfg(feature = "isolated-zip-inspection")]
pub const MAX_ISOLATED_QUERY_BYTES: usize = 256 * 1024;
#[cfg(feature = "isolated-zip-inspection")]
pub const MAX_ISOLATED_RESULT_BYTES: usize = 16 * 1024 * 1024;
const ISOLATED_TOTAL_BYTES: u64 = 64 * MIB;
const ISOLATED_PHYSICAL_BYTES: u64 = 256 * MIB;

#[derive(Deserialize, Default)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct Request {
    needles: Vec<String>,
    case_sensitive: bool,
    member_bytes: Option<u64>,
    total_bytes: Option<u64>,
    include_index: bool,
    hide_hidden: bool,
    names: Vec<String>,
    globs: Vec<String>,
    extensions: Vec<String>,
    min_size: Option<u64>,
    max_size: Option<u64>,
    after_ms: Option<i64>,
    before_ms: Option<i64>,
    candidates: Option<HashSet<String>>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Entry {
    name: String,
    size: Option<u64>,
    mtime_ms: Option<u64>,
    is_directory: bool,
}

#[derive(Serialize)]
struct Hit {
    term: usize,
    name: String,
    line: u64,
    snippet: String,
}

#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
struct Report {
    format: String,
    entries: Vec<Entry>,
    matches: Vec<Hit>,
    skipped_encrypted: usize,
    skipped_limit: usize,
    skipped_binary: usize,
    skipped_corrupt: usize,
    truncated: bool,
    unsupported: bool,
    scanned_bytes: u64,
}

/// Legacy scans own an ordinary File. Isolated scans carry the same metered
/// cursor from format detection through the final decoder read.
enum PhysicalInput {
    Ordinary(File),
    #[cfg(feature = "isolated-zip-inspection")]
    Isolated(crate::backend::inspection::InspectionReader),
}

impl PhysicalInput {
    fn length(&self) -> io::Result<u64> {
        match self {
            Self::Ordinary(file) => Ok(file.metadata()?.len()),
            #[cfg(feature = "isolated-zip-inspection")]
            Self::Isolated(file) => Ok(file.len()),
        }
    }

    fn metadata(&self) -> io::Result<std::fs::Metadata> {
        match self {
            Self::Ordinary(file) => file.metadata(),
            #[cfg(feature = "isolated-zip-inspection")]
            Self::Isolated(file) => Ok(file.metadata().clone()),
        }
    }
}

impl Read for PhysicalInput {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        match self {
            Self::Ordinary(file) => file.read(buf),
            #[cfg(feature = "isolated-zip-inspection")]
            Self::Isolated(file) => file.read(buf),
        }
    }
}

impl Seek for PhysicalInput {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        match self {
            Self::Ordinary(file) => file.seek(pos),
            #[cfg(feature = "isolated-zip-inspection")]
            Self::Isolated(file) => file.seek(pos),
        }
    }
}

struct Context<'a> {
    globs: Vec<Glob>,
    query: Request,
    report: Report,
    cancelled: &'a AtomicBool,
    member: u64,
    remaining: u64,
    seen: usize,
    name_bytes: usize,
    found: Vec<bool>,
    isolated: bool,
}

fn fold(text: &str, sensitive: bool) -> std::borrow::Cow<'_, str> {
    if sensitive {
        text.into()
    } else {
        text.to_lowercase().into()
    }
}

/// Bit-parallel wildcard automaton: constant-time state update per Unicode scalar,
/// never recursion/backtracking. Equivalent to the 62-atom Kotlin glob grammar.
struct Glob {
    literal: HashMap<char, u64>,
    any: u64,
    stars: u64,
    end: u64,
    path: bool,
}
impl Glob {
    fn compile(s: &str) -> Result<Self> {
        let mut p = Self {
            literal: HashMap::new(),
            any: 0,
            stars: 0,
            end: 1,
            path: s.contains('/'),
        };
        let mut prev_star = false;
        for c in s.chars() {
            if c == '*' && prev_star {
                continue;
            }
            if p.end == 1u64 << 62 {
                return Err(ArchiveError::limit("Sift glob states"));
            }
            match c {
                '*' => p.stars |= p.end,
                '?' => p.any |= p.end,
                c => *p.literal.entry(c).or_insert(0) |= p.end,
            }
            prev_star = c == '*';
            p.end <<= 1;
        }
        Ok(p)
    }
    fn matches(&self, text: &str) -> bool {
        let closure = |states: u64| states | ((states & self.stars) << 1);
        let mut states = closure(1);
        for c in text.chars() {
            let advance = self.any | self.literal.get(&c).copied().unwrap_or(0);
            states = closure((states & self.stars) | ((states & advance) << 1));
            if states == 0 {
                return false;
            }
        }
        states & self.end != 0
    }
}

fn binary_name(name: &str) -> bool {
    let ext = name
        .rsplit('/')
        .next()
        .unwrap_or(name)
        .rsplit_once('.')
        .map(|(_, s)| s);
    matches!(
        ext.map(str::to_ascii_lowercase).as_deref(),
        Some(
            "png"
                | "jpg"
                | "jpeg"
                | "gif"
                | "webp"
                | "ico"
                | "bmp"
                | "heic"
                | "avif"
                | "mp4"
                | "mkv"
                | "mov"
                | "webm"
                | "mp3"
                | "aac"
                | "flac"
                | "wav"
                | "ogg"
                | "pdf"
                | "zip"
                | "jar"
                | "apk"
                | "7z"
                | "rar"
                | "gz"
                | "bz2"
                | "xz"
                | "zst"
                | "lz4"
                | "so"
                | "dll"
                | "exe"
                | "dex"
                | "class"
                | "ttf"
                | "woff"
                | "woff2"
                | "bin"
        )
    )
}

impl Context<'_> {
    fn check(&self) -> Result<()> {
        if self.cancelled.load(Ordering::Relaxed) {
            Err(ArchiveError::Cancelled)
        } else {
            Ok(())
        }
    }
    fn charge(&mut self, bytes: u64) -> Result<()> {
        self.check()?;
        self.remaining = self
            .remaining
            .checked_sub(bytes)
            .ok_or_else(|| ArchiveError::limit("Sift decoded byte budget"))?;
        self.report.scanned_bytes += bytes;
        Ok(())
    }
    fn total_left(&self) -> u64 {
        self.remaining
    }
    fn member_limit(&self) -> u64 {
        self.member
    }
    fn done(&self) -> bool {
        !self.query.include_index && self.found.iter().all(|v| *v)
    }
    fn unsupported(&mut self) {
        self.report.unsupported = true;
    }
    fn limit(&mut self) {
        self.report.skipped_limit += 1;
    }
    fn encrypted(&mut self) {
        self.report.skipped_encrypted += 1;
    }

    fn record(
        &mut self,
        name: &str,
        size: Option<u64>,
        mtime_ms: Option<u64>,
        is_dir: bool,
        encrypted: bool,
    ) -> Result<bool> {
        self.check()?;
        self.seen += 1;
        if self.seen > MAX_ENTRIES {
            return Err(ArchiveError::limit("Sift entry count"));
        }
        if name.len() > MAX_NAME || name.contains('\0') {
            self.report.truncated = true;
            self.limit();
            return Ok(false);
        }
        // Apply the same visibility policy before collecting metadata or reading payloads.
        // A conventional TAR "./" prefix is not a hidden directory.
        if name.split(['/', '\\']).any(|part| {
            part == ".karchiver-trash"
                || part == ".."
                || (self.query.hide_hidden && part != "." && part.starts_with('.'))
        }) {
            return Ok(false);
        }
        if encrypted {
            self.encrypted();
            return Ok(false);
        }
        // The Android advisory report uses signed Long metadata. Refuse values
        // outside that domain instead of allowing ambiguous numeric conversion.
        if self.isolated
            && [size, mtime_ms]
                .into_iter()
                .flatten()
                .any(|v| v > i64::MAX as u64)
        {
            return Err(ArchiveError::invalid("Sift isolated numeric metadata"));
        }
        if self.query.include_index {
            if self.name_bytes.saturating_add(name.len()) > MAX_NAMES_BYTES {
                self.report.truncated = true;
            } else {
                self.name_bytes += name.len();
                self.report.entries.push(Entry {
                    name: name.to_string(),
                    size,
                    mtime_ms,
                    is_directory: is_dir,
                });
            }
        }
        if is_dir || self.found.iter().all(|v| *v) {
            return Ok(false);
        }
        let q = &self.query;
        if q.min_size.is_some_and(|v| size.is_none_or(|s| s < v))
            || q.max_size.is_some_and(|v| size.is_none_or(|s| s > v))
            || q.after_ms
                .is_some_and(|v| mtime_ms.is_none_or(|t| i128::from(t) < i128::from(v)))
            || q.before_ms
                .is_some_and(|v| mtime_ms.is_none_or(|t| i128::from(t) > i128::from(v)))
            || q.candidates.as_ref().is_some_and(|c| !c.contains(name))
        {
            return Ok(false);
        }
        if !(q.names.is_empty() && q.globs.is_empty() && q.extensions.is_empty()) {
            let text = fold(name, q.case_sensitive);
            let leaf = text.rsplit('/').next().unwrap_or(&text);
            let ext = leaf.rsplit_once('.').map(|(_, s)| s).unwrap_or("");
            if !q.names.iter().all(|p| text.contains(p))
                || !self
                    .globs
                    .iter()
                    .all(|g| g.matches(if g.path { &text } else { leaf }))
                || (!q.extensions.is_empty()
                    && !q.extensions.iter().any(|e| e.eq_ignore_ascii_case(ext)))
            {
                return Ok(false);
            }
        }
        if binary_name(name) {
            self.report.skipped_binary += 1;
            return Ok(false);
        }
        if self.remaining == 0
            || self.member == 0
            || size.is_some_and(|s| s > self.member.min(self.remaining))
        {
            self.limit();
            return Ok(false);
        }
        Ok(true)
    }

    /// Retain hits only after EOF: later invalid UTF-8, length mismatch or a decoder
    /// checksum failure must not turn a provisional match into an accepted result.
    fn consume<R: Read + ?Sized>(
        &mut self,
        name: &str,
        reader: &mut R,
        size: Option<u64>,
    ) -> Result<()> {
        let ceiling = self
            .member
            .min(self.remaining)
            .min(size.unwrap_or(u64::MAX));
        let mut scanned = 0u64;
        let mut matcher =
            text::Matcher::new(&self.query.needles, self.query.case_sensitive, &self.found);
        let mut block = [0u8; 16384 + 3];
        let mut pending = 0;
        loop {
            self.check()?;
            // A single-byte lookahead distinguishes exact-limit EOF from oversize.
            let ask = (ceiling.saturating_sub(scanned).saturating_add(1) as usize).min(16384);
            let n = reader.read(&mut block[pending..pending + ask])?;
            if n == 0 {
                break;
            }
            self.remaining = self.remaining.saturating_sub(n as u64);
            self.report.scanned_bytes += n as u64;
            scanned += n as u64;
            if scanned > ceiling {
                if size == Some(ceiling) {
                    self.report.skipped_corrupt += 1;
                } else {
                    self.limit();
                }
                return Ok(());
            }
            let len = pending + n;
            let valid = match std::str::from_utf8(&block[..len]) {
                Ok(s) => s,
                Err(e) if e.error_len().is_none() => {
                    std::str::from_utf8(&block[..e.valid_up_to()]).expect("validated UTF-8 prefix")
                }
                Err(_) => {
                    self.report.skipped_binary += 1;
                    return Ok(());
                }
            };
            if valid.as_bytes().contains(&0) {
                self.report.skipped_binary += 1;
                return Ok(());
            }
            matcher.feed(valid);
            let valid = valid.len();
            block.copy_within(valid..len, 0);
            pending = len - valid;
        }
        if pending != 0 {
            self.report.skipped_binary += 1;
            return Ok(());
        }
        if size.is_some_and(|expected| scanned != expected) {
            self.report.skipped_corrupt += 1;
            return Ok(());
        }
        for (term, line, snippet) in matcher.finish() {
            self.found[term] = true;
            self.report.matches.push(Hit {
                term,
                name: name.to_owned(),
                line,
                snippet,
            });
        }
        Ok(())
    }
}

/// Shared JNI and host/benchmark entry point. No scratch files, passwords or network IO.
/// File descriptor ownership remains with this call. The caller owns the cancellation flag.
pub fn scan_json(
    file: File,
    name_hint: &str,
    request: &str,
    cancelled: &AtomicBool,
) -> Result<String> {
    scan_file(file, name_hint, request, cancelled, true)
}

pub(crate) fn scan_file(
    file: File,
    name_hint: &str,
    request: &str,
    cancelled: &AtomicBool,
    may_cache: bool,
) -> Result<String> {
    let report = scan_report(
        PhysicalInput::Ordinary(file),
        name_hint,
        request,
        cancelled,
        may_cache,
        None,
    )?;
    serde_json::to_string(&report).map_err(ArchiveError::backend)
}

/// Isolated worker entry point: source validation is shared with every other
/// isolated archive operation. No pathname is opened, no process-wide metadata
/// cache is consulted, and the complete JSON response must fit the caller's
/// exclusive output buffer. Cancellation is also enforced by worker lifetime.
#[cfg(feature = "isolated-zip-inspection")]
pub fn scan_isolated_fd(
    fd: i32,
    name_hint: &str,
    request: &str,
    cancelled: &AtomicBool,
    output: &mut [u8],
) -> Result<usize> {
    scan_isolated_set(&[fd], name_hint, request, cancelled, output)
}

#[cfg(feature = "isolated-zip-inspection")]
pub fn scan_isolated_set(
    fds: &[i32],
    name_hint: &str,
    request: &str,
    cancelled: &AtomicBool,
    output: &mut [u8],
) -> Result<usize> {
    if request.len() > MAX_ISOLATED_QUERY_BYTES
        || output.is_empty()
        || output.len() > MAX_ISOLATED_RESULT_BYTES
    {
        return Err(ArchiveError::limit("Sift isolated request/result size"));
    }
    let (file, format, _) = crate::backend::inspection::prepare_set(
        fds,
        name_hint,
        &[],
        crate::backend::inspection::MAX_SIFT_READ_BYTES,
    )?;
    let report = file.run(|file| {
        scan_report(
            PhysicalInput::Isolated(file),
            name_hint,
            request,
            cancelled,
            false,
            Some(format),
        )
    })?;
    // serde_json writes directly to the exclusively owned mapping. No second
    // result-sized String or Vec is allocated. The caller sees only success,
    // never the partial JSON accumulated on an undersized output buffer.
    let mut writer = std::io::Cursor::new(&mut *output);
    let result = serde_json::to_writer(&mut writer, &report);
    let written = writer.position() as usize;
    match result {
        Ok(()) if cancelled.load(Ordering::Relaxed) => {
            writer.get_mut()[..written].fill(0);
            Err(ArchiveError::Cancelled)
        }
        Ok(()) => Ok(written),
        Err(error) => {
            writer.get_mut()[..written].fill(0);
            if error.io_error_kind() == Some(std::io::ErrorKind::WriteZero) {
                Err(ArchiveError::limit("Sift isolated result size"))
            } else {
                Err(ArchiveError::backend(error))
            }
        }
    }
}

fn scan_report(
    mut file: PhysicalInput,
    name_hint: &str,
    request: &str,
    cancelled: &AtomicBool,
    may_cache: bool,
    isolated_format: Option<Format>,
) -> Result<Report> {
    if request.len() > MAX_QUERY_BYTES {
        return Err(ArchiveError::limit("Sift query size"));
    }
    let mut q: Request = serde_json::from_str(request).map_err(ArchiveError::invalid)?;
    for values in [&q.needles, &q.names, &q.globs, &q.extensions] {
        if values.len() > 16 || values.iter().any(|s| s.is_empty() || s.len() > 256) {
            return Err(ArchiveError::limit("Sift terms"));
        }
    }
    if let Some(ref values) = q.candidates
        && (values.len() > MAX_ENTRIES || values.iter().any(|s| s.len() > MAX_NAME))
    {
        return Err(ArchiveError::limit("Sift candidates"));
    }
    if !q.case_sensitive {
        for values in [
            &mut q.needles,
            &mut q.names,
            &mut q.globs,
            &mut q.extensions,
        ] {
            for s in values {
                *s = s.to_lowercase();
            }
        }
    }
    let attrs = file.metadata()?;
    let len = file.length()?;
    if !attrs.is_file() {
        return Err(ArchiveError::invalid(
            "Sift requires a regular seekable file",
        ));
    }
    file.seek(SeekFrom::Start(0))?;
    let fmt = match isolated_format {
        Some(format) => format,
        None => {
            let mut head = [0u8; 512];
            file.read_exact(&mut head[..len.min(512) as usize])?;
            file.seek(SeekFrom::Start(0))?;
            crate::format::detect_from(name_hint, &head[..len.min(512) as usize])?
        }
    };
    let globs = q
        .globs
        .iter()
        .map(|g| Glob::compile(g))
        .collect::<Result<_>>()?;
    let mut cx = Context {
        globs,
        found: vec![false; q.needles.len()],
        member: q.member_bytes.unwrap_or(5 * MIB).min(32 * MIB),
        remaining: q
            .total_bytes
            .unwrap_or(32 * MIB)
            .min(if isolated_format.is_some() {
                ISOLATED_TOTAL_BYTES
            } else {
                128 * MIB
            }),
        query: q,
        report: Report {
            format: fmt.label().into(),
            ..Default::default()
        },
        cancelled,
        seen: 0,
        name_bytes: 0,
        isolated: isolated_format.is_some(),
    };
    cx.check()?;
    let scanned = match fmt {
        Format::Zip => zip_scan::scan(file, len, may_cache.then_some(name_hint), &mut cx),
        Format::SevenZ | Format::Rar => complex::scan(file, fmt, &mut cx),
        _ => streams::scan(file, fmt, name_hint, &mut cx),
    };
    cx.check()?;
    match scanned {
        Ok(()) => {}
        Err(ArchiveError::LimitExceeded(_)) => {
            cx.limit();
            cx.report.truncated = true;
        }
        Err(ArchiveError::Unsupported(_)) => {
            cx.unsupported();
            cx.report.truncated = true;
        }
        Err(ArchiveError::PasswordRequired(_)) => {
            cx.encrypted();
            cx.report.truncated = true;
        }
        Err(e) => return Err(e),
    }
    cx.report.matches.sort_by_key(|h| h.term);
    Ok(cx.report)
}
