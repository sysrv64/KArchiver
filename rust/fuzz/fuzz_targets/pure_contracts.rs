#![no_main]
use karchiver_rs::{content_search, format, io_util, lowspace};
use libfuzzer_sys::fuzz_target;
use std::{io::Cursor, path::{Component, Path}};

fuzz_target!(|data: &[u8]| {
    if data.len() > 8192 { return; }
    let split = data.first().copied().unwrap_or(0) as usize % (data.len() + 1);
    let (a, b) = data.split_at(split);
    let name = String::from_utf8_lossy(a);
    let result = format::detect_from(&name, b);
    assert_eq!(result.ok(), format::detect_from(&name, b).ok());
    if io_util::is_root_dir_entry(&name) {
        assert!(io_util::sanitize_entry_name(&name).is_err());
    }
    if let Ok(clean) = io_util::sanitize_entry_name(&name) {
        assert!(!clean.is_empty());
        assert!(Path::new(&clean).components().all(|c| matches!(c, Component::Normal(_))));
        assert_eq!(io_util::sanitize_entry_name(&clean).unwrap(), clean);
    }
    let _ = io_util::normalize_lexically(Path::new(&*name));
    let target = String::from_utf8_lossy(b);
    let root = Path::new("/fuzz_root");
    let link_path = Path::new("/fuzz_root/a/link");
    if let Ok(resolved) = io_util::safe_link_target(root, link_path, &target) {
        assert!(resolved.starts_with(root));
        assert!(resolved.components().all(|c| !matches!(c, Component::ParentDir)));
    }
    // Independent byte-by-byte search oracle; avoids depending on a second engine.
    let needle = a.iter().take(64).copied().collect::<Vec<_>>();
    let expected = if needle.is_empty() { None } else { b.windows(needle.len()).position(|w| w == needle) };
    assert_eq!(content_search::find_subslice(b, &needle), expected);
    let lower = needle.iter().map(u8::to_ascii_lowercase).collect::<Vec<_>>();
    let expected = if lower.is_empty() { None } else { b.windows(lower.len()).position(|w| w.eq_ignore_ascii_case(&lower)) };
    assert_eq!(content_search::find_subslice_ascii_ignore_case(b, &lower), expected);
    let word = String::from_utf8_lossy(&needle);
    if let Some(m) = content_search::scan_reader(&mut Cursor::new(b), &word, true, 4096).unwrap() {
        assert!(m.line >= 1);
    }
    let mid = b.len() / 2;
    assert_eq!(lowspace::crc32_update(lowspace::crc32_digest(&b[..mid]), &b[mid..]), lowspace::crc32_digest(b));
});
