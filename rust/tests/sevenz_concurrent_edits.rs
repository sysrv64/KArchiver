use karchiver_rs::{backend::sevenz, io_util::Limits};
use std::{fs, sync::Barrier, thread};
use tempfile::tempdir;

#[test]
fn both_successful_updates_to_the_same_archive_must_persist() {
    let tmp = tempdir().unwrap();
    let a = tmp.path().join("a.txt");
    let b = tmp.path().join("b.txt");
    fs::write(&a, b"old A").unwrap();
    fs::write(&b, b"old B").unwrap();
    let control = tmp.path().join("control.7z");
    let raced = tmp.path().join("race.7z");
    let payload = tmp.path().join("payload.bin");
    let mut seed = 0x48c37172u32;
    let random: Vec<u8> = (0..(2 * 1024 * 1024))
        .map(|_| {
            seed ^= seed << 13;
            seed ^= seed >> 17;
            seed ^= seed << 5;
            seed as u8
        })
        .collect();
    fs::write(&payload, random).unwrap();
    sevenz::compress(
        &[a, b, payload],
        &control,
        &Limits::default(),
        &Default::default(),
    )
    .unwrap();
    let read = |archive| {
        ["a.txt", "b.txt"].map(|name| {
            let bytes = sevenz::read_entry_bytes(archive, name, None, 512).unwrap();
            String::from_utf8(bytes).unwrap()
        })
    };
    fs::copy(&control, &raced).unwrap();
    sevenz::update_entry_bytes(&control, "a.txt", b"new A", None).unwrap();
    sevenz::update_entry_bytes(&control, "b.txt", b"new B", None).unwrap();
    println!("Sequential control: {:?}", read(&control));
    assert_eq!(read(&control), ["new A", "new B"]);
    let gate = Barrier::new(2);
    let (x, y) = thread::scope(|s| {
        let x = s.spawn(|| {
            gate.wait();
            sevenz::update_entry_bytes(&raced, "a.txt", b"new A", None)
        });
        let y = s.spawn(|| {
            gate.wait();
            sevenz::update_entry_bytes(&raced, "b.txt", b"new B", None)
        });
        (x.join().unwrap(), y.join().unwrap())
    });
    let actual = read(&raced);
    println!("Concurrent: {x:?}, {y:?}; final {actual:?}");
    x.unwrap();
    y.unwrap();
    assert_eq!(actual, ["new A", "new B"]);
}
