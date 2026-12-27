//! Normal compression source collection: avoid re-resolving every leaf without
//! losing archive exclusion through aliases/hard links.
#[cfg(unix)]
#[test]
fn normal_compression_keeps_unrelated_names_and_excludes_all_output_aliases() {
    use karchiver_rs::backend::{self, CompressionOptions};
    use karchiver_rs::format::Format;
    use karchiver_rs::io_util::Limits;
    use std::fs;
    use std::os::unix::fs::symlink;
    use tempfile::tempdir;

    let tmp = tempdir().unwrap();
    let parent = tmp.path().join("real");
    let tree = parent.join("selected");
    fs::create_dir_all(tree.join("nested")).unwrap();
    let dest = tree.join("old.zip");
    fs::write(&dest, b"previous archive").unwrap();
    fs::hard_link(&dest, tree.join("other-name.keep-out")).unwrap();
    fs::write(tree.join("nested/old.zip"), b"unrelated same-name file").unwrap();
    fs::write(tree.join("Keep.txt"), b"ordinary data").unwrap();
    symlink(&dest, tree.join("archive-link")).unwrap();
    let alias = tmp.path().join("parent-alias");
    symlink(&parent, &alias).unwrap();
    let aliased_tree = alias.join("selected");

    let entries = backend::collect_sources(
        std::slice::from_ref(&aliased_tree),
        &[dest.as_path()],
        &Limits::default(),
    )
    .unwrap();
    let names: Vec<_> = entries.iter().map(|entry| entry.name.as_str()).collect();
    assert_eq!(
        names,
        [
            "selected",
            "selected/Keep.txt",
            "selected/nested",
            "selected/nested/old.zip"
        ]
    );
    backend::compress(
        &[aliased_tree],
        &dest,
        Format::Zip,
        &Limits::default(),
        &CompressionOptions::default(),
    )
    .unwrap();
    let restored = tmp.path().join("restored");
    backend::extract(&dest, &restored, Format::Zip, &Limits::default()).unwrap();
    assert_eq!(
        fs::read(restored.join("selected/Keep.txt")).unwrap(),
        b"ordinary data"
    );
    assert_eq!(
        fs::read(restored.join("selected/nested/old.zip")).unwrap(),
        b"unrelated same-name file"
    );
    assert!(!restored.join("selected/old.zip").exists());
    assert!(!restored.join("selected/other-name.keep-out").exists());
    assert!(!restored.join("selected/archive-link").exists());
    assert_eq!(
        fs::read(tree.join("other-name.keep-out")).unwrap(),
        b"previous archive"
    );
}

#[cfg(unix)]
#[test]
fn normal_source_walk_excludes_missing_and_existing_targets_without_excluding_same_basename_elsewhere()
 {
    use karchiver_rs::backend::collect_sources;
    use karchiver_rs::io_util::Limits;
    use std::fs;
    use tempfile::tempdir;

    let tmp = tempdir().unwrap();
    let root = tmp.path().join("source");
    fs::create_dir_all(root.join("sub")).unwrap();
    let missing = root.join("new.tar");
    fs::write(root.join("sub/new.tar"), b"keep me").unwrap();
    let entries =
        collect_sources(std::slice::from_ref(&root), &[&missing], &Limits::default()).unwrap();
    assert!(entries.iter().any(|e| e.path.ends_with("sub/new.tar")));
    assert!(!missing.exists());
    fs::write(&missing, b"old archive").unwrap();
    let entries = collect_sources(&[root], &[&missing], &Limits::default()).unwrap();
    assert!(!entries.iter().any(|e| e.path == missing));
    assert!(entries.iter().any(|e| e.path.ends_with("sub/new.tar")));
}
