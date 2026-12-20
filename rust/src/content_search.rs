use std::cell::RefCell;
use std::io::{self, Read};

pub const SCAN_BUF_CAP: usize = 64 * 1024;

thread_local! {
    static SCAN_BUF: RefCell<Vec<u8>> = const { RefCell::new(Vec::new()) };
}

/// Borrow a reusable per-thread 64 KiB scan buffer to avoid per-entry heap
/// allocations during archive content search.
pub fn with_scan_buf<T>(f: impl FnOnce(&mut [u8]) -> T) -> T {
    SCAN_BUF.with(|cell| {
        if let Ok(mut guard) = cell.try_borrow_mut() {
            if guard.len() < SCAN_BUF_CAP {
                guard.resize(SCAN_BUF_CAP, 0);
            }
            f(&mut guard[..SCAN_BUF_CAP])
        } else {
            let mut fallback = vec![0u8; SCAN_BUF_CAP];
            f(&mut fallback)
        }
    })
}

pub const DEFAULT_MAX_BYTES: u64 = 32 * 1024 * 1024;
pub const MAX_SEARCH_MATCHES: usize = 1000;
const BINARY_PROBE: usize = 8192;
const MAX_LINE: usize = 256 * 1024;
const SNIPPET_MAX: usize = 160;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ContentMatch {
    pub name: String,
    pub line: u64,
    pub snippet: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LineMatch {
    pub line: u64,
    pub snippet: String,
}

pub struct Scanner {
    needle: Vec<u8>,
    needle_lower: String,
    needle_is_ascii: bool,
    case_sensitive: bool,
    max_bytes: u64,
    consumed: u64,
    line: u64,
    buf: Vec<u8>,
    start: usize,
    probe_len: usize,
    binary: bool,
    result: Option<LineMatch>,
    done: bool,
}

impl Scanner {
    pub fn new(needle: &str, case_sensitive: bool, max_bytes: u64) -> Option<Self> {
        if needle.is_empty() || max_bytes == 0 {
            return None;
        }
        let needle_is_ascii = needle.is_ascii();
        let needle_lower = if case_sensitive || needle_is_ascii {
            String::new()
        } else {
            needle.to_lowercase()
        };
        let needle_bytes = if case_sensitive {
            needle.as_bytes().to_vec()
        } else if needle_is_ascii {
            needle.bytes().map(|b| b.to_ascii_lowercase()).collect()
        } else {
            needle_lower.as_bytes().to_vec()
        };
        Some(Self {
            needle: needle_bytes,
            needle_lower,
            needle_is_ascii,
            case_sensitive,
            max_bytes,
            consumed: 0,
            line: 1,
            buf: Vec::new(),
            start: 0,
            probe_len: 0,
            binary: false,
            result: None,
            done: false,
        })
    }

    fn remaining_chunk(&self, capacity: usize) -> usize {
        self.max_bytes
            .saturating_sub(self.consumed)
            .min(capacity as u64) as usize
    }

    /// Never ask a pull-based decoder for data beyond the requested search prefix.
    pub(crate) fn read_chunk<R: Read + ?Sized>(
        &self,
        reader: &mut R,
        buf: &mut [u8],
    ) -> io::Result<usize> {
        let len = self.remaining_chunk(buf.len());
        reader.read(&mut buf[..len])
    }

    pub fn feed(&mut self, data: &[u8]) {
        if self.done || data.is_empty() {
            return;
        }
        // A push decoder (RAR) can supply a longer slice than requested. Probe
        // only the prefix that is actually eligible for scanning.
        let data = &data[..self.remaining_chunk(data.len())];
        if self.probe_len < BINARY_PROBE {
            let take = (BINARY_PROBE - self.probe_len).min(data.len());
            if data[..take].contains(&0) {
                self.binary = true;
                self.done = true;
                return;
            }
            self.probe_len += take;
        }
        self.consumed += data.len() as u64;
        self.buf.extend_from_slice(data);
        let at_end = self.consumed == self.max_bytes;
        // Draining twice could replace the first match with a later one.
        self.drain_lines(at_end);
        self.done = at_end || self.result.is_some();
    }

    pub fn is_done(&self) -> bool {
        self.done
    }

    pub fn finish(&mut self) -> Option<LineMatch> {
        if self.result.is_none() && !self.binary && !self.done {
            self.drain_lines(true);
        }
        self.result.take()
    }

    fn drain_lines(&mut self, at_end: bool) {
        while let Some(rel) = self.buf[self.start..].iter().position(|b| *b == b'\n') {
            let end = self.start + rel;
            let line_num = self.line;
            let matched = self.match_slice(self.start, end, line_num);
            self.start = end + 1;
            if matched {
                return;
            }
            self.line += 1;
        }
        if at_end {
            if self.start < self.buf.len() {
                let line_num = self.line;
                let end = self.buf.len();
                self.match_slice(self.start, end, line_num);
            }
            self.buf.clear();
            self.start = 0;
            return;
        }
        if self.buf.len() - self.start > MAX_LINE {
            let line_num = self.line;
            let end = self.buf.len();
            let matched = self.match_slice(self.start, end, line_num);
            if matched {
                return;
            }
            let keep = self.needle.len().saturating_sub(1).saturating_add(4);
            if keep == 0 {
                self.buf.clear();
            } else {
                let mut keep_from = self.buf.len().saturating_sub(keep);
                // Avoid splitting a multi-byte UTF-8 sequence when keeping overlap.
                while keep_from < self.buf.len() && (self.buf[keep_from] & 0xC0) == 0x80 {
                    keep_from += 1;
                }
                self.buf.copy_within(keep_from.., 0);
                self.buf.truncate(self.buf.len() - keep_from);
            }
            self.start = 0;
            return;
        }
        if self.start > 0 {
            self.buf.drain(..self.start);
            self.start = 0;
        }
    }

    fn match_slice(&mut self, from: usize, to: usize, line_num: u64) -> bool {
        let line = &self.buf[from..to];
        let preview = if self.case_sensitive || self.needle_is_ascii {
            let at = if self.case_sensitive {
                find_subslice(line, &self.needle)
            } else {
                find_subslice_ascii_ignore_case(line, &self.needle)
            };
            at.map(|offset| snippet(line, offset))
        } else {
            let text = String::from_utf8_lossy(line);
            let lower = text.to_lowercase();
            lower.find(&self.needle_lower).map(|lower_idx| {
                // Lowercasing a scalar can emit several scalars (e.g. İ).
                // Map the lowercased *byte* offset back into the displayed text.
                let mut offset = 0;
                let mut original = 0;
                for (idx, ch) in text.char_indices() {
                    original = idx;
                    offset += ch.to_lowercase().map(char::len_utf8).sum::<usize>();
                    if offset > lower_idx {
                        break;
                    }
                }
                snippet_text(&text, original)
            })
        };
        if let Some(snippet) = preview {
            self.result = Some(LineMatch {
                line: line_num,
                snippet,
            });
            true
        } else {
            false
        }
    }
}

pub fn find_subslice(hay: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || hay.len() < needle.len() {
        return None;
    }
    let limit = hay.len() - needle.len();
    for i in 0..=limit {
        if &hay[i..i + needle.len()] == needle {
            return Some(i);
        }
    }
    None
}

/// Zero-allocation ASCII case-insensitive byte search. `needle_lower` must be
/// ASCII-lowercased.
pub fn find_subslice_ascii_ignore_case(hay: &[u8], needle_lower: &[u8]) -> Option<usize> {
    if needle_lower.is_empty() || hay.len() < needle_lower.len() {
        return None;
    }
    let first = needle_lower[0];
    let nlen = needle_lower.len();
    let limit = hay.len() - nlen;
    for i in 0..=limit {
        if hay[i].to_ascii_lowercase() == first
            && hay[i..i + nlen].eq_ignore_ascii_case(needle_lower)
        {
            return Some(i);
        }
    }
    None
}

pub fn snippet(line: &[u8], at: usize) -> String {
    let text = String::from_utf8_lossy(line);
    let offset = if matches!(text, std::borrow::Cow::Owned(_)) {
        String::from_utf8_lossy(&line[..at.min(line.len())]).len()
    } else {
        at
    };
    snippet_text(&text, offset)
}

fn snippet_text(text: &str, at: usize) -> String {
    let len = text.len();
    let at = text.floor_char_boundary(at.min(len));
    let mut start = text.floor_char_boundary(at.saturating_sub(SNIPPET_MAX / 3));
    let mut end = text.floor_char_boundary((start + SNIPPET_MAX).min(len));
    if end - start < SNIPPET_MAX {
        start = text.ceil_char_boundary(end.saturating_sub(SNIPPET_MAX));
        end = text.floor_char_boundary((start + SNIPPET_MAX).min(len));
    }
    if end <= start && start < len {
        end = text.ceil_char_boundary((start + 1).min(len));
    }
    let prefix = if start > 0 { "…" } else { "" };
    let suffix = if end < len { "…" } else { "" };
    format!("{prefix}{}{suffix}", text[start..end].trim())
}

pub fn scan_reader<R: Read>(
    reader: &mut R,
    needle: &str,
    case_sensitive: bool,
    max_bytes: u64,
) -> io::Result<Option<LineMatch>> {
    let Some(mut scanner) = Scanner::new(needle, case_sensitive, max_bytes) else {
        return Ok(None);
    };
    with_scan_buf(|buf| -> io::Result<()> {
        while !scanner.is_done() {
            let n = scanner.read_chunk(reader, buf)?;
            if n == 0 {
                break;
            }
            scanner.feed(&buf[..n]);
        }
        Ok(())
    })?;
    Ok(scanner.finish())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn scan_text(text: &str, needle: &str, case_sensitive: bool) -> Option<LineMatch> {
        let mut cursor = io::Cursor::new(text.as_bytes().to_vec());
        scan_reader(&mut cursor, needle, case_sensitive, DEFAULT_MAX_BYTES).unwrap()
    }

    #[test]
    fn finds_needle_on_first_line() {
        let m = scan_text("hello world\nsecond", "world", false).unwrap();
        assert_eq!(m.line, 1);
        assert_eq!(m.snippet, "hello world");
    }

    #[test]
    fn reports_one_based_line_number() {
        let m = scan_text("alpha\nbeta\ngamma needle", "needle", false).unwrap();
        assert_eq!(m.line, 3);
    }

    #[test]
    fn case_insensitive_by_default() {
        assert!(scan_text("Hello World", "hello", false).is_some());
        assert!(scan_text("Hello World", "HELLO", true).is_none());
        assert!(scan_text("Hello World", "Hello", true).is_some());
    }

    #[test]
    fn binary_is_skipped() {
        let mut data = vec![b'a', 0, b'b'];
        data.extend_from_slice(b"needle");
        let mut cursor = io::Cursor::new(data);
        let found = scan_reader(&mut cursor, "needle", false, DEFAULT_MAX_BYTES).unwrap();
        assert!(found.is_none());
    }

    #[test]
    fn size_cap_stops_scanning() {
        let text = format!("{}needle", "x".repeat(4096));
        let mut cursor = io::Cursor::new(text.into_bytes());
        let found = scan_reader(&mut cursor, "needle", false, 64).unwrap();
        assert!(found.is_none());
    }

    #[test]
    fn byte_cap_precedes_the_binary_probe() {
        let mut scanner = Scanner::new("needle", true, 6).unwrap();
        scanner.feed(b"needle\0rest");
        assert_eq!(scanner.finish().unwrap().snippet, "needle");
    }

    #[test]
    fn byte_cap_stops_the_reader_without_a_second_read() {
        let mut cursor = io::Cursor::new(vec![b'm'; SCAN_BUF_CAP * 2]);
        assert!(scan_reader(&mut cursor, "no", true, 8).unwrap().is_none());
        assert_eq!(cursor.position(), 8);
        let mut scanner = Scanner::new("no", true, 8).unwrap();
        scanner.feed(b"abcdefgh");
        assert!(scanner.is_done());
    }

    #[test]
    fn byte_cap_keeps_the_first_match() {
        let mut scanner = Scanner::new("a", true, 5).unwrap();
        scanner.feed(b"a1\na2");
        let found = scanner.finish().unwrap();
        assert_eq!((found.line, found.snippet.as_str()), (1, "a1"));
    }

    #[test]
    fn expanding_lowercase_preserves_the_match_in_the_snippet() {
        let text = format!("{}зима{}", "İ".repeat(128), "x".repeat(300));
        let matched = scan_text(&text, "ЗИМА", false).unwrap();
        assert!(matched.snippet.contains("зима"));
    }

    #[test]
    fn ascii_match_offsets_survive_lossy_preview() {
        let mut data = vec![0xff; 100];
        data.extend_from_slice(b"needle");
        let mut cursor = io::Cursor::new(data);
        let found = scan_reader(&mut cursor, "NEEDLE", false, DEFAULT_MAX_BYTES).unwrap();
        assert!(found.unwrap().snippet.contains("needle"));
    }

    #[test]
    fn matches_across_small_reads() {
        struct Tiny<R> {
            inner: R,
        }
        impl<R: Read> Read for Tiny<R> {
            fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
                if buf.is_empty() {
                    return Ok(0);
                }
                self.inner.read(&mut buf[..1])
            }
        }
        let mut reader = Tiny {
            inner: io::Cursor::new(b"the complete needle is here".to_vec()),
        };
        let found = scan_reader(&mut reader, "complete needle", false, DEFAULT_MAX_BYTES).unwrap();
        assert!(found.is_some());
        assert_eq!(found.unwrap().line, 1);
    }

    #[test]
    fn snippet_is_trimmed_and_capped() {
        let long = format!("   {}   ", "a".repeat(400));
        let m = scan_text(&long, "aaa", false).unwrap();
        assert!(m.snippet.contains("aaa"));
        assert!(m.snippet.len() <= SNIPPET_MAX + 2);
        assert!(!m.snippet.starts_with(' '));
        assert!(!m.snippet.ends_with(' '));
    }

    #[test]
    fn empty_needle_is_ignored() {
        assert!(scan_text("anything", "", false).is_none());
    }

    #[test]
    fn scanner_detects_binary_flag() {
        let mut scanner = Scanner::new("x", false, DEFAULT_MAX_BYTES).unwrap();
        scanner.feed(&[0u8, 1, 2]);
        assert!(scanner.is_done());
        assert!(scanner.finish().is_none());
    }

    #[test]
    fn newline_dense_input_still_matches() {
        let mut data = vec![b'\n'; 200_000];
        data.extend_from_slice(b"needle");
        let mut scanner = Scanner::new("needle", false, u64::MAX).unwrap();
        scanner.feed(&data);
        let m = scanner.finish().unwrap();
        assert_eq!(m.line, 200_001);
    }

    #[test]
    fn long_single_line_without_newline_is_capped() {
        let data = vec![b'x'; MAX_LINE * 3];
        let mut cursor = io::Cursor::new(data);
        let found = scan_reader(&mut cursor, "needle", false, DEFAULT_MAX_BYTES).unwrap();
        assert!(found.is_none());
    }

    #[test]
    fn scan_buf_is_reused_and_reentrant_safe() {
        let ptr1 = with_scan_buf(|b| b.as_ptr() as usize);
        let ptr2 = with_scan_buf(|b| b.as_ptr() as usize);
        assert_eq!(ptr1, ptr2, "thread-local scan buffer must be reused");
        let nested_ok = with_scan_buf(|outer| {
            with_scan_buf(|inner| outer.as_ptr() != inner.as_ptr() && inner.len() == SCAN_BUF_CAP)
        });
        assert!(nested_ok, "re-entrant with_scan_buf must fall back safely");
    }
}
