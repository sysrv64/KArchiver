//! Host benchmark of the actual native KArchiver search calls.
//! Compile against the baseline or with --cfg sift_next for the candidate.
use karchiver_rs::{Format, Limits, backend};
use std::{
    env,
    hint::black_box,
    path::Path,
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc,
    },
    thread,
    time::{Duration, Instant},
};

const NEEDLES: [&str; 2] = ["кириллица", "amber-ray"];
const MEMBER_BYTES: u64 = 262_144;
#[cfg(sift_next)]
fn query(path: &Path, flag: &AtomicBool, index: bool, terms: &[&str]) -> Result<usize, String> {
    let request = serde_json::json!({
        "needles": if index { Vec::<&str>::new() } else { terms.to_vec() },
        "caseSensitive": false, "memberBytes": MEMBER_BYTES, "totalBytes": 16_777_216,
        "includeIndex": index
    })
    .to_string();
    let file = std::fs::File::open(path).map_err(|e| e.to_string())?;
    let s = karchiver_rs::sift::scan_json(
        file,
        &path.file_name().unwrap().to_string_lossy(),
        &request,
        flag,
    )
    .map_err(|e| e.to_string())?;
    let v: serde_json::Value = serde_json::from_str(&s).map_err(|e| e.to_string())?;
    if index {
        return Ok(v["entries"].as_array().ok_or("no entries field")?.len());
    }
    let h = v["matches"].as_array().ok_or("no matches field")?;
    Ok(h.iter()
        .filter_map(|m| m.get("term"))
        .map(|v| v.to_string())
        .collect::<std::collections::BTreeSet<_>>()
        .len())
}
#[cfg(not(sift_next))]
fn query(path: &Path, _flag: &AtomicBool, index: bool, terms: &[&str]) -> Result<usize, String> {
    let fmt = Format::from_extension(path.to_str().unwrap()).unwrap();
    if index {
        return backend::list_detailed(path, fmt)
            .map(|v| v.entries.len())
            .map_err(|e| e.to_string());
    }
    let mut found = 0;
    for n in terms {
        let hits = backend::search_content(path, fmt, n, false, None, MEMBER_BYTES)
            .map_err(|e| e.to_string())?;
        if hits.is_empty() {
            break;
        }
        found += 1;
    }
    Ok(found)
}
fn main() {
    let args: Vec<_> = env::args_os().collect();
    let mode = args[1].to_str().unwrap();
    let path = Path::new(&args[2]);
    if mode == "pack7z" {
        backend::compress(
            &[path.into()],
            Path::new(&args[3]),
            Format::SevenZ,
            &Limits::default(),
            &backend::CompressionOptions::default(),
        )
        .unwrap();
        return;
    }
    let loops: usize = args
        .get(3)
        .and_then(|v| v.to_str())
        .unwrap_or("7")
        .parse()
        .unwrap();
    for i in 0..loops {
        let flag = AtomicBool::new(false);
        if mode == "cancel" {
            let (started, entered) = mpsc::sync_channel(0);
            thread::scope(|s| {
                let f = &flag;
                let worker = s.spawn(move || {
                    started.send(()).unwrap();
                    let r = query(path, f, false, &["never-in-this-fixture"]);
                    (Instant::now(), r)
                });
                entered.recv().unwrap();
                thread::sleep(Duration::from_millis(1));
                let t = Instant::now();
                flag.store(true, Ordering::Release);
                let (end, result) = worker.join().unwrap();
                if end > t {
                    println!(
                        "{mode}\t{i}\t{}\t{}",
                        (end - t).as_micros(),
                        result.map_or_else(|e| e, |n| n.to_string())
                    );
                } else {
                    println!("{mode}\t{i}\tNA\tfinished_before_signal");
                }
            });
        } else {
            let t = Instant::now();
            let found = black_box(query(path, &flag, mode == "names", &NEEDLES));
            let us = t.elapsed().as_micros();
            println!(
                "{mode}\t{i}\t{us}\t{}",
                found.map_or_else(|e| e, |n| n.to_string())
            );
        }
    }
}
