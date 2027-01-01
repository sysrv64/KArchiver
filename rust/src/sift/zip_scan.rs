//! Budget central-directory allocation before constructing a general-purpose ZIP decoder.
use super::*;
use std::io::{self, BufReader};
pub(super) const CD_LIMIT: u64 = 4 * MIB;
fn le16(b: &[u8], i: usize) -> u16 {
    u16::from_le_bytes(b[i..i + 2].try_into().unwrap())
}
fn le32(b: &[u8], i: usize) -> u32 {
    u32::from_le_bytes(b[i..i + 4].try_into().unwrap())
}
fn le64(b: &[u8], i: usize) -> u64 {
    u64::from_le_bytes(b[i..i + 8].try_into().unwrap())
}
fn preflight<R: Read + Seek>(
    file: &mut R,
    len: u64,
    strict: bool,
    max_entries: usize,
    directory_limit: u64,
) -> Result<(u64, u64, u64)> {
    // ZIP's reader searches a 64 KiB comment plus the end record (one extra
    // byte beyond the maximum legal comment). Inspect its entire window in
    // the strict worker route to exclude alternative end-record candidates.
    let tail_len = len.min(if strict { 65536 + 22 } else { 65535 + 22 }) as usize;
    let start = len - tail_len as u64;
    file.seek(SeekFrom::Start(start))?;
    let mut tail = vec![0u8; tail_len];
    file.read_exact(&mut tail)?;
    let pos = tail
        .windows(4)
        .rposition(|x| x == b"PK\x05\x06")
        .ok_or_else(|| ArchiveError::invalid("missing ZIP end"))?;
    if strict && tail[..pos].windows(4).any(|x| x == b"PK\x05\x06") {
        return Err(ArchiveError::invalid("ambiguous ZIP end records"));
    }
    let end = &tail[pos..];
    if end.len() < 22
        || 22 + usize::from(le16(end, 20)) != end.len()
        || le16(end, 4) != 0
        || le16(end, 6) != 0
        || le16(end, 8) != le16(end, 10)
    {
        return Err(ArchiveError::invalid("inconsistent or split ZIP end"));
    }
    let eocd = start + pos as u64;
    let mut locator = [0u8; 20];
    if eocd >= 20 {
        file.seek(SeekFrom::Start(eocd - 20))?;
        file.read_exact(&mut locator)?;
    }
    let (count, cd_size, offset, cd_end) = if locator[..4] == *b"PK\x06\x07" {
        let at = le64(&locator, 8);
        if le32(&locator, 4) != 0
            || le32(&locator, 16) != 1
            || at.checked_add(56) != Some(eocd - 20)
        {
            return Err(ArchiveError::Unsupported("noncanonical ZIP64 end".into()));
        }
        file.seek(SeekFrom::Start(at))?;
        let mut buf = [0; 56];
        file.read_exact(&mut buf)?;
        if buf[..4] != *b"PK\x06\x06"
            || le64(&buf, 4) != 44
            || le32(&buf, 16) != 0
            || le32(&buf, 20) != 0
            || le64(&buf, 24) != le64(&buf, 32)
        {
            return Err(ArchiveError::invalid("invalid ZIP64 end"));
        }
        (le64(&buf, 32), le64(&buf, 40), le64(&buf, 48), at)
    } else {
        (
            u64::from(le16(end, 10)),
            u64::from(le32(end, 12)),
            u64::from(le32(end, 16)),
            eocd,
        )
    };
    if strict {
        // When a ZIP64 locator exists, the classic fields must either be
        // saturated sentinels or agree with their full-width replacements.
        let count32 = u64::from(le16(end, 10));
        let size32 = u64::from(le32(end, 12));
        let offset32 = u64::from(le32(end, 16));
        if (count32 != u16::MAX as u64 && count32 != count)
            || (size32 != u32::MAX as u64 && size32 != cd_size)
            || (offset32 != u32::MAX as u64 && offset32 != offset)
        {
            return Err(ArchiveError::invalid("inconsistent ZIP64 end"));
        }
    }
    if count > max_entries as u64 || cd_size > directory_limit {
        return Err(ArchiveError::limit("ZIP directory"));
    }
    if offset.checked_add(cd_size) != Some(cd_end) || count.saturating_mul(46) > cd_size {
        return Err(ArchiveError::invalid("inconsistent ZIP directory bounds"));
    }
    Ok((count, offset, cd_end))
}

struct Gated<'a> {
    file: PhysicalInput,
    left: u64,
    cancelled: &'a AtomicBool,
}
impl Read for Gated<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.cancelled.load(Ordering::Relaxed) {
            return Err(io::Error::other("Sift cancelled"));
        }
        if !buf.is_empty() && self.left == 0 {
            return Err(crate::io_util::limit_error());
        }
        let want = buf.len().min(self.left.min(usize::MAX as u64) as usize);
        let n = self.file.read(&mut buf[..want])?;
        self.left -= n as u64;
        Ok(n)
    }
}
impl Seek for Gated<'_> {
    fn seek(&mut self, p: SeekFrom) -> io::Result<u64> {
        if self.cancelled.load(Ordering::Relaxed) {
            return Err(io::Error::other("Sift cancelled"));
        }
        self.file.seek(p)
    }
}

/// Seek-preserving single-window reader so repeated `SeekFrom::Start` calls
/// across small ZIP entries do not discard buffered bytes and amplify reads
/// against `Gated::left` or `InspectionReader`'s physical byte ledger.
struct WindowReader<R> {
    inner: R,
    buf: Vec<u8>,
    window_start: u64,
    valid: usize,
    pos: u64,
    inner_pos: u64,
}

impl<R: Seek> WindowReader<R> {
    fn new(mut inner: R, capacity: usize) -> io::Result<Self> {
        let pos = inner.stream_position()?;
        Ok(Self {
            inner,
            buf: vec![0u8; capacity],
            window_start: pos,
            valid: 0,
            pos,
            inner_pos: pos,
        })
    }

    fn get_ref(&self) -> &R {
        &self.inner
    }
}

impl<R: Read + Seek> Read for WindowReader<R> {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        if out.is_empty() {
            return Ok(0);
        }
        let window_end = self.window_start.saturating_add(self.valid as u64);
        if self.pos >= self.window_start && self.pos < window_end {
            let offset = (self.pos - self.window_start) as usize;
            let available = &self.buf[offset..self.valid];
            let n = out.len().min(available.len());
            out[..n].copy_from_slice(&available[..n]);
            self.pos += n as u64;
            return Ok(n);
        }
        if self.inner_pos != self.pos {
            self.inner_pos = self.inner.seek(SeekFrom::Start(self.pos))?;
            self.pos = self.inner_pos;
        }
        self.valid = 0;
        if out.len() >= self.buf.len() {
            let n = self.inner.read(out)?;
            self.inner_pos += n as u64;
            self.pos += n as u64;
            return Ok(n);
        }
        let n = self.inner.read(&mut self.buf)?;
        self.window_start = self.pos;
        self.valid = n;
        self.inner_pos += n as u64;
        if n == 0 {
            return Ok(0);
        }
        let copy = out.len().min(n);
        out[..copy].copy_from_slice(&self.buf[..copy]);
        self.pos += copy as u64;
        Ok(copy)
    }
}

impl<R: Seek> Seek for WindowReader<R> {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        match pos {
            SeekFrom::Start(target) => {
                self.pos = target;
                Ok(target)
            }
            SeekFrom::Current(delta) => {
                let next = self
                    .pos
                    .checked_add_signed(delta)
                    .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "invalid seek"))?;
                self.pos = next;
                Ok(next)
            }
            SeekFrom::End(delta) => {
                let next = self.inner.seek(SeekFrom::End(delta))?;
                self.inner_pos = next;
                self.pos = next;
                Ok(next)
            }
        }
    }
}

fn parse_index(
    mut file: PhysicalInput,
    len: u64,
    cx: &Context<'_>,
) -> Result<(
    PhysicalInput,
    std::sync::Arc<zip::read::ZipArchiveMetadata>,
    usize,
)> {
    let (count, offset, end) = preflight(&mut file, len, cx.isolated, MAX_ENTRIES, CD_LIMIT)?;
    let verifier = verify_catalog(file, count, offset, end, cx.isolated, || cx.check())?;
    let input = BufReader::with_capacity(
        32 * 1024,
        Gated {
            file: verifier.into_inner(),
            left: if cx.isolated {
                16 * MIB
            } else {
                16 * MIB + cx.total_left().saturating_mul(4)
            },
            cancelled: cx.cancelled,
        },
    );
    let config = zip::read::Config {
        archive_offset: zip::read::ArchiveOffset::Known(0),
    };
    let zip = zip::ZipArchive::with_config(config, input).map_err(ArchiveError::backend)?;
    let md = zip.metadata();
    if md.has_duplicate_names() || md.len() as u64 != count {
        return Err(ArchiveError::invalid("ambiguous ZIP directory"));
    }
    let weight = count as usize * 1200 + (end - offset) as usize * 3 + 8192;
    Ok((zip.into_inner().into_inner().file, md, weight))
}

/// Bounds central-directory metadata before the existing ZIP decoder can
/// allocate based on record counts. It is shared with the isolated worker.
fn verify_catalog<R: Read + Seek>(
    mut file: R,
    count: u64,
    offset: u64,
    end: u64,
    strict: bool,
    mut check: impl FnMut() -> Result<()>,
) -> Result<BufReader<R>> {
    file.seek(SeekFrom::Start(offset))?;
    let mut verifier = BufReader::with_capacity(32 * 1024, file);
    let mut cursor = offset;
    for _ in 0..count {
        check()?;
        let mut header = [0; 46];
        verifier.read_exact(&mut header)?;
        if header[..4] != *b"PK\x01\x02" {
            return Err(ArchiveError::invalid("bad central directory entry"));
        }
        if strict && le16(&header, 34) != 0 {
            return Err(ArchiveError::Unsupported("multipart ZIP metadata".into()));
        }
        let skip = u64::from(le16(&header, 28))
            + u64::from(le16(&header, 30))
            + u64::from(le16(&header, 32));
        cursor = cursor
            .checked_add(46 + skip)
            .filter(|v| *v <= end)
            .ok_or_else(|| ArchiveError::invalid("ZIP directory overrun"))?;
        verifier.seek_relative(skip as i64)?;
    }
    if cursor != end {
        return Err(ArchiveError::invalid(
            "unexpected trailing ZIP directory metadata",
        ));
    }
    Ok(verifier)
}

#[cfg(feature = "isolated-zip-inspection")]
pub(crate) fn admit_inspection(
    mut file: crate::backend::inspection::InspectionReader,
) -> Result<(crate::backend::inspection::InspectionReader, u64, u64)> {
    let length = file.len();
    use crate::backend::inspection;
    let (count, offset, end) = preflight(
        &mut file,
        length,
        true,
        inspection::MAX_ENTRIES,
        inspection::MAX_METADATA_BYTES,
    )?;
    let verifier = verify_catalog(
        file,
        count,
        offset,
        end,
        true,
        crate::io_util::check_cancelled,
    )?;
    Ok((verifier.into_inner(), count, offset))
}

// No decoder or descriptor is retained. Per-grant FD scans never share this cache.
type Meta = std::sync::Arc<zip::read::ZipArchiveMetadata>;
#[derive(Clone, PartialEq, Eq)]
struct Stamp {
    hint: String,
    len: u64,
    inode: u64,
    device: u64,
    mtime: (i64, i64),
    ctime: (i64, i64),
}
impl Stamp {
    fn read(file: &PhysicalInput, hint: &str) -> Option<Self> {
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            let m = file.metadata().ok()?;
            Some(Self {
                hint: hint.to_string(),
                len: m.len(),
                inode: m.ino(),
                device: m.dev(),
                mtime: (m.mtime(), m.mtime_nsec()),
                ctime: (m.ctime(), m.ctime_nsec()),
            })
        }
        #[cfg(not(unix))]
        {
            let _ = (file, hint);
            None
        }
    }
}
const CACHE_BYTES: usize = 8 * 1024 * 1024;
type Slots = std::collections::VecDeque<(Stamp, Meta, usize)>;
static CACHE: std::sync::LazyLock<std::sync::Mutex<Slots>> =
    std::sync::LazyLock::new(Default::default);
fn lookup(key: &Stamp) -> Option<Meta> {
    let mut cache = CACHE.lock().unwrap_or_else(|p| p.into_inner());
    let i = cache.iter().position(|s| s.0 == *key)?;
    let slot = cache.remove(i)?;
    let result = slot.1.clone();
    cache.push_back(slot);
    Some(result)
}
fn insert(key: Stamp, metadata: Meta, weight: usize) {
    if weight > CACHE_BYTES {
        return;
    }
    let mut cache = CACHE.lock().unwrap_or_else(|p| p.into_inner());
    cache.retain(|(k, _, _)| k.hint != key.hint);
    while cache.len() >= 16 || cache.iter().map(|s| s.2).sum::<usize>() + weight > CACHE_BYTES {
        cache.pop_front();
    }
    cache.push_back((key, metadata, weight));
}
pub(super) fn scan(
    file: PhysicalInput,
    len: u64,
    hint: Option<&str>,
    cx: &mut Context<'_>,
) -> Result<()> {
    let stamp = hint.and_then(|h| Stamp::read(&file, h));
    let (file, md) = if let Some(hit) = stamp.as_ref().and_then(lookup) {
        (file, hit)
    } else {
        let (file, md, weight) = parse_index(file, len, cx)?;
        if let Some(k) = &stamp
            && Stamp::read(&file, &k.hint).as_ref() == Some(k)
        {
            insert(k.clone(), md.clone(), weight);
        }
        (file, md)
    };
    let mut input = WindowReader::new(
        Gated {
            file,
            left: (8 * MIB + cx.total_left().saturating_mul(4)).min(if cx.isolated {
                // Leave headroom for metadata validation and construction above.
                ISOLATED_PHYSICAL_BYTES - 24 * MIB
            } else {
                u64::MAX
            }),
            cancelled: cx.cancelled,
        },
        32 * 1024,
    )?;
    for i in 0..md.len() {
        if cx.done() {
            break;
        }
        let e = md.entry(i).map_err(ArchiveError::backend)?;
        let name = e
            .name()
            .unwrap_or_else(|_| String::from_utf8_lossy(e.name_raw()))
            .into_owned();
        let size = e.size();
        let modified = e.last_modified().map(|d| {
            let days = crate::time_util::days_from_civil(
                i64::from(d.year()),
                u32::from(d.month()),
                u32::from(d.day()),
            );
            (days.max(0) as u64 * 86400
                + u64::from(d.hour()) * 3600
                + u64::from(d.minute()) * 60
                + u64::from(d.second()))
                * 1000
        });
        if !cx.record(&name, Some(size), modified, e.is_dir(), e.encrypted())? || e.is_symlink() {
            continue;
        }
        // Other codecs expose no safe dictionary cap via ZipFile.
        if !matches!(
            e.compression(),
            zip::CompressionMethod::Stored
                | zip::CompressionMethod::Deflated
                | zip::CompressionMethod::Bzip2
        ) {
            cx.unsupported();
            continue;
        }
        if size
            > e.compressed_size()
                .saturating_mul(512)
                .saturating_add(128 * 1024)
        {
            cx.limit();
            continue;
        }
        let mut open_failed = false;
        let hit_limit = match e.with_reader(&mut input, zip::ZipReadOptions::new()) {
            Ok(mut entry) => {
                if let Err(e) = cx.consume(&name, &mut entry, Some(size)) {
                    cx.check()?;
                    match e {
                        ArchiveError::LimitExceeded(_) => {
                            cx.limit();
                            true
                        }
                        ArchiveError::Io(error) => match crate::error::classify_io(error) {
                            ArchiveError::LimitExceeded(_) => {
                                cx.limit();
                                true
                            }
                            ArchiveError::Cancelled => return Err(ArchiveError::Cancelled),
                            _ => {
                                cx.report.skipped_corrupt += 1;
                                false
                            }
                        },
                        _ => return Err(e),
                    }
                } else {
                    false
                }
            }
            Err(_) => {
                open_failed = true;
                true
            }
        };
        if input.get_ref().left == 0 && (hit_limit || cx.isolated) {
            if !cx.report.truncated {
                cx.limit();
            }
            cx.report.truncated = true;
            break;
        }
        if open_failed {
            cx.report.skipped_corrupt += 1;
        }
    }
    if let Some(k) = stamp
        && Stamp::read(&input.get_ref().file, &k.hint).as_ref() != Some(&k)
    {
        return Err(ArchiveError::invalid("Sift ZIP changed during search"));
    }
    Ok(())
}
