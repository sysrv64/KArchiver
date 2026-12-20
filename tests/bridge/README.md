# Bridge (Low-space ZIP extract): host checks

From the repository root with Python 3.9+ and JDK 17+ on PATH:

    python3 tests/bridge/restart.py
    python3 tests/bridge/interoperability.py
    bash tests/bridge/ui.sh

These scripts compile the production `Bits`, `ZipIndex`, `DownloadJob`,
`DownloadUiSession`, and `PendingGrantReleases` classes shipped in normal debug
and release builds (gated off by default behind Settings → Archive settings →
Beta). The host adapter uses real temporary files, inode identity, and file and
directory fsync; it does not use Android's SAF.

The restart suite interrupts separate JVM processes while writing output or
replacing a ZIP trailer, before/after truncation and before the source sync. It
also models a later trailer slice becoming visible before the first one, and
refusal of unrelated bytes in that same region. It checks rejection of changed
data, retries after a failed fsync or journal save, the preservation of earlier
outputs, and independently reads every residual ZIP.

The interoperability suite uses Python's standard ZIP writer and reader across
12 combinations (seekable or pipe-style writer, original or permuted central
order, classic ZIP / local ZIP64 sizes / full ZIP64 directory) plus 128- and
129-file tests under the relaxed 4,096-entry limit.

These are host functional tests of the low-space ZIP profile. They do not
establish physical power-loss durability on Android hardware, provider-specific
persistence, exclusive access, or support for encrypted, split, or nested
archives. Close apps that could change input or outputs.
