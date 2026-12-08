use std::fs;
use std::path::Path;
use std::time::Instant;

use karchiver_rs::backend;
use karchiver_rs::backend::CompressionOptions;
use karchiver_rs::format::Format;
use karchiver_rs::io_util::Limits;
use tempfile::tempdir;

fn build_realistic_dataset(root: &Path) -> u64 {
    fs::create_dir_all(root.join("logs")).unwrap();
    fs::create_dir_all(root.join("assets")).unwrap();
    let mut total = 0u64;

    // 1. Repetitive text / JSON-like logs (~12 MB)
    let mut text_chunk = String::with_capacity(64 * 1024);
    for i in 0..1200 {
        text_chunk.push_str(&format!(
            "{{\"ts\":1765000{i:04},\"level\":\"INFO\",\"module\":\"karchiver::core\",\"msg\":\"processed archive entry chunk_{i}\",\"bytes\":{}}}\n",
            i * 4096
        ));
    }
    let text_bytes = text_chunk.as_bytes();
    for f in 0..4 {
        let mut buf = Vec::with_capacity(text_bytes.len() * 24);
        for _ in 0..24 {
            buf.extend_from_slice(text_bytes);
        }
        total += buf.len() as u64;
        fs::write(root.join(format!("logs/app_{f}.jsonl")), &buf).unwrap();
    }

    // 2. Pseudo-random binary + structured blocks (~8 MB)
    let mut state = 0x1234_5678_9abc_def0u64;
    let mut bin = vec![0u8; 4 * 1024 * 1024];
    for (idx, b) in bin.iter_mut().enumerate() {
        if idx % 3 == 0 {
            *b = (idx & 0xFF) as u8;
        } else {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            *b = (state & 0xFF) as u8;
        }
    }
    for f in 0..2 {
        total += bin.len() as u64;
        fs::write(root.join(format!("assets/blob_{f}.bin")), &bin).unwrap();
    }

    total
}

fn bench_format(name: &str, format: Format, ext: &str, src: &Path, total_bytes: u64) {
    let dir = tempdir().unwrap();
    let archive = dir.path().join(format!("bench.{ext}"));
    let out = dir.path().join("out");

    let t0 = Instant::now();
    backend::compress(
        std::slice::from_ref(&src.to_path_buf()),
        &archive,
        format,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    let compress_ms = t0.elapsed().as_secs_f64() * 1000.0;
    let archive_bytes = fs::metadata(&archive).unwrap().len();

    let t1 = Instant::now();
    backend::extract(&archive, &out, format, &Limits::default()).unwrap();
    let extract_ms = t1.elapsed().as_secs_f64() * 1000.0;

    let mb = total_bytes as f64 / (1024.0 * 1024.0);
    let c_mbs = mb / (compress_ms / 1000.0);
    let x_mbs = mb / (extract_ms / 1000.0);
    let ratio = (archive_bytes as f64 / total_bytes as f64) * 100.0;

    println!(
        "{name:8} | in={mb:5.1} MB -> out={:5.2} MB ({ratio:4.1}%) | compress={compress_ms:7.1} ms ({c_mbs:6.1} MB/s) | extract={extract_ms:7.1} ms ({x_mbs:6.1} MB/s)",
        archive_bytes as f64 / (1024.0 * 1024.0)
    );
}

#[test]
#[ignore = "heavy benchmark; run with -- --ignored"]
fn benchmark_all_core_formats() {
    let dir = tempdir().unwrap();
    let src = dir.path().join("dataset");
    let total = build_realistic_dataset(&src);
    println!("\n=== KArchiver Rust Benchmark ({:.1} MB mixed dataset) ===", total as f64 / (1024.0 * 1024.0));
    bench_format("ZIP", Format::Zip, "zip", &src, total);
    bench_format("TAR.GZ", Format::TarGz, "tar.gz", &src, total);
    bench_format("TAR.ZST", Format::TarZst, "tar.zst", &src, total);
    bench_format("TAR", Format::Tar, "tar", &src, total);
    bench_format("7Z", Format::SevenZ, "7z", &src, total);
    bench_format("RAR", Format::Rar, "rar", &src, total);
}
