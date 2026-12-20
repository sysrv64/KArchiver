# Downloads Bridge Lab 19: host checks

From the repository root with Python 3.9+ and JDK 21 on PATH:

    python3 tests/downloads-lab/restart.py
    python3 tests/downloads-lab/interoperability.py

Both scripts compile the production Bits, ZipIndex, and DownloadJob used by
the opt-in Android screen. The host adapter uses real temporary files, inode
identity, and file and directory fsync; it does not use Android's SAF.

The restart suite interrupts separate JVM processes while writing output or
replacing a ZIP trailer, before/after truncation and before the source sync. It also models a later
trailer slice becoming visible before the first one, and refusal of unrelated
bytes in that same region.
It checks rejection of changed data, retries after a failed fsync or journal
save, the preservation of earlier outputs, and independently reads every
residual ZIP. A byte-read marker on these fixtures checks redundant decoding;
it is not a wall-clock benchmark.

The interoperability suite uses Python's standard ZIP writer and reader.
Its 12 combinations cover a seekable writer or a pipe-style writer, original
or permuted central order, and classic ZIP, local ZIP64 sizes, or a full ZIP64
directory. Inputs include empty files, UTF-8, STORE, DEFLATE, and allow-listed
timestamp/UID metadata. No multi-GiB allocation is needed. Separate cases
exercise the 128-file limit with ordinary documents and reject 129 unchanged.

These are host functional tests of a limited, opt-in low-space ZIP profile.
They do not establish physical power-loss durability on Android hardware,
provider-specific persistence, exclusive access, or support for encrypted,
split or nested archives. Close apps that could change input or outputs.
