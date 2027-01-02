//! Path-safety, resource-limit and I/O helpers shared by every backend.
//!
//! This is the single place where "is this entry allowed to be written?" is
//! decided, so all formats get the same traversal / symlink / zip-bomb rules.

use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::fs::{self, File};
use std::io::{self, BufWriter, Read, Seek, SeekFrom, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use crate::error::{ArchiveError, CANCEL_MARKER, LIMIT_MARKER, Result};

#[cfg(any(target_os = "linux", target_os = "android"))]
mod secure_output;

/// 256 KiB I/O buffer size used across archive readers, writers, and streaming
/// copies (32x larger than Rust's 8 KiB default) to reduce syscall and atomic
/// progress overhead on mobile flash storage.
pub const IO_BUF_CAP: usize = 256 * 1024;

thread_local! {
    static COPY_BUF: RefCell<Vec<u8>> = const { RefCell::new(Vec::new()) };
}

/// Borrow a reusable per-thread 256 KiB I/O buffer to avoid per-file heap
/// allocations and zero-initialisation in streaming hot loops.
pub(crate) fn with_copy_buf<T>(f: impl FnOnce(&mut [u8]) -> T) -> T {
    COPY_BUF.with(|cell| {
        if let Ok(mut guard) = cell.try_borrow_mut() {
            if guard.len() < IO_BUF_CAP {
                guard.resize(IO_BUF_CAP, 0);
            }
            f(&mut guard[..IO_BUF_CAP])
        } else {
            let mut fallback = vec![0u8; IO_BUF_CAP];
            f(&mut fallback)
        }
    })
}

/// Streaming copy with a reusable per-thread 256 KiB buffer instead of
/// `std::io::copy`'s 8 KiB loop.
pub fn fast_copy<R: Read + ?Sized, W: Write + ?Sized>(
    reader: &mut R,
    writer: &mut W,
) -> io::Result<u64> {
    with_copy_buf(|buf| {
        let mut total = 0u64;
        loop {
            let n = match reader.read(buf) {
                Ok(0) => return Ok(total),
                Ok(n) => n,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e),
            };
            writer.write_all(&buf[..n])?;
            total += n as u64;
        }
    })
}

/// Worker thread count for parallel codecs (capped to avoid oversubscribing mobile big.LITTLE cores).
pub fn worker_threads() -> u32 {
    std::thread::available_parallelism()
        .map(|n| n.get().clamp(1, 8) as u32)
        .unwrap_or(2)
}

/// Permissions applied to extracted regular files (suid/sgid/sticky stripped).
pub const FILE_MODE: u32 = 0o644;
/// Permissions applied to extracted directories (suid/sgid/sticky stripped).
pub const DIR_MODE: u32 = 0o755;

pub const CANCEL_CHECK_INTERVAL: u64 = 65536;
pub const CODE_OK: i32 = 0;
pub const CODE_CANCELLED: i32 = 2;

/// Identifier for an in-flight compress/extract task. Positive IDs are assigned
/// by Kotlin; negative IDs are allocated ephemerally for non-task operations
/// (list/test/edit/search) so concurrent calls never collide on task `0`.
pub type TaskId = i64;

static NEXT_EPHEMERAL_TASK_ID: AtomicI64 = AtomicI64::new(-1);

/// Allocate a unique negative [`TaskId`] that never collides with positive
/// Kotlin task IDs or the default task `0`.
pub fn next_ephemeral_task_id() -> TaskId {
    let id = NEXT_EPHEMERAL_TASK_ID.fetch_sub(1, Ordering::Relaxed);
    if id >= 0 {
        NEXT_EPHEMERAL_TASK_ID.store(-2, Ordering::Relaxed);
        -1
    } else {
        id
    }
}

/// How long an inactive (not yet entered or orphaned) task entry is retained
/// before TTL cleanup may evict it when the registry grows large.
const INACTIVE_TASK_TTL: Duration = Duration::from_secs(300);

type CancelHook = Box<dyn Fn() + Send + Sync>;

static NEXT_CANCEL_HOOK_ID: AtomicU64 = AtomicU64::new(1);

/// Progress and cancellation state for a single task.
pub struct TaskState {
    done: AtomicU64,
    total: AtomicU64,
    cancel: AtomicBool,
    active: AtomicBool,
    created_at: Instant,
    cancel_hooks: Mutex<Vec<(u64, CancelHook)>>,
}

impl Default for TaskState {
    fn default() -> Self {
        Self::new()
    }
}

impl TaskState {
    fn new() -> Self {
        Self::with_created_at(Instant::now())
    }

    fn with_created_at(created_at: Instant) -> Self {
        Self {
            done: AtomicU64::new(0),
            total: AtomicU64::new(0),
            cancel: AtomicBool::new(false),
            active: AtomicBool::new(false),
            created_at,
            cancel_hooks: Mutex::new(Vec::new()),
        }
    }

    fn set_active(&self, active: bool) {
        self.active.store(active, Ordering::Relaxed);
    }

    /// Whether a worker is currently executing this task inside a [`TaskGuard`].
    pub fn is_active(&self) -> bool {
        self.active.load(Ordering::Relaxed)
    }

    /// Reset progress to `0/total` (does not touch the cancel flag).
    pub fn reset(&self, total: u64) {
        self.done.store(0, Ordering::Relaxed);
        self.total.store(total, Ordering::Relaxed);
    }

    /// Set absolute `(done, total)` counters.
    pub fn set(&self, done: u64, total: u64) {
        self.done.store(done, Ordering::Relaxed);
        if total > 0 {
            self.total.store(total, Ordering::Relaxed);
        }
    }

    /// Advance the done counter, saturating instead of wrapping.
    pub fn add(&self, n: u64) {
        let _ = self
            .done
            .try_update(Ordering::Relaxed, Ordering::Relaxed, |v| {
                Some(v.saturating_add(n))
            });
    }

    /// Current `(done, total)` counters.
    pub fn get(&self) -> (u64, u64) {
        (
            self.done.load(Ordering::Relaxed),
            self.total.load(Ordering::Relaxed),
        )
    }

    /// Ask this task's worker to stop, immediately invoking any registered
    /// cancellation hooks (such as active RAR5 reader cancellation tokens).
    pub fn request_cancel(&self) {
        self.cancel.store(true, Ordering::SeqCst);
        let hooks = self.cancel_hooks.lock().unwrap_or_else(|e| e.into_inner());
        for (_, hook) in hooks.iter() {
            hook();
        }
    }

    /// Clear this task's cancellation request.
    pub fn clear_cancel(&self) {
        self.cancel.store(false, Ordering::SeqCst);
    }

    /// Whether this task has been asked to stop.
    pub fn is_cancelled(&self) -> bool {
        self.cancel.load(Ordering::Relaxed)
    }

    /// Register a lightweight callback to be invoked immediately when this task
    /// is cancelled (or right away if it is already cancelled). Dropping the
    /// returned [`CancelHookGuard`] unregisters the callback.
    pub fn register_cancel_hook(
        self: &Arc<Self>,
        hook: impl Fn() + Send + Sync + 'static,
    ) -> CancelHookGuard {
        let hook_id = NEXT_CANCEL_HOOK_ID.fetch_add(1, Ordering::Relaxed);
        let mut hook_opt = Some(hook);
        {
            let mut hooks = self.cancel_hooks.lock().unwrap_or_else(|e| e.into_inner());
            if !self.cancel.load(Ordering::SeqCst)
                && let Some(h) = hook_opt.take()
            {
                hooks.push((hook_id, Box::new(h)));
            }
        }
        if let Some(h) = hook_opt {
            h();
        }
        CancelHookGuard {
            state: Arc::clone(self),
            hook_id,
        }
    }
}

/// RAII guard that unregisters a task cancellation hook on drop.
pub struct CancelHookGuard {
    state: Arc<TaskState>,
    hook_id: u64,
}

impl Drop for CancelHookGuard {
    fn drop(&mut self) {
        let mut hooks = self
            .state
            .cancel_hooks
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        hooks.retain(|(id, _)| *id != self.hook_id);
    }
}

/// Register a cancellation hook on the calling thread's current task.
pub fn register_cancel_hook(hook: impl Fn() + Send + Sync + 'static) -> CancelHookGuard {
    task_register(current_task()).register_cancel_hook(hook)
}

static TASKS: OnceLock<Mutex<HashMap<TaskId, Arc<TaskState>>>> = OnceLock::new();

fn tasks() -> &'static Mutex<HashMap<TaskId, Arc<TaskState>>> {
    TASKS.get_or_init(|| Mutex::new(HashMap::new()))
}

/// Return the state for `id`, creating it if it does not exist yet.
pub fn task_register(id: TaskId) -> Arc<TaskState> {
    let mut map = tasks().lock().unwrap_or_else(|e| e.into_inner());
    map.entry(id)
        .or_insert_with(|| Arc::new(TaskState::new()))
        .clone()
}

/// Drop `id` from the registry. No-op if it is absent.
pub fn task_unregister(id: TaskId) {
    let mut map = tasks().lock().unwrap_or_else(|e| e.into_inner());
    if let Some(state) = map.remove(&id) {
        state.set_active(false);
    }
}

/// Look up the state for `id`, if it exists.
pub fn task_state(id: TaskId) -> Option<Arc<TaskState>> {
    tasks().lock().ok().and_then(|map| map.get(&id).cloned())
}

/// Progress for `id`, or `(0, 0)` if the task is unknown.
pub fn task_progress_get(id: TaskId) -> (u64, u64) {
    task_state(id).map(|s| s.get()).unwrap_or((0, 0))
}

fn prune_stale_tasks(map: &mut HashMap<TaskId, Arc<TaskState>>, now: Instant, ttl: Duration) {
    map.retain(|_, st| st.is_active() || now.saturating_duration_since(st.created_at) < ttl);
}

/// Request cancellation of `id`, inserting a cancelled [`TaskState`] if the
/// worker has not yet entered [`TaskGuard::new`].
pub fn task_request_cancel(id: TaskId) {
    let mut map = tasks().lock().unwrap_or_else(|e| e.into_inner());
    if map.len() > 256 {
        prune_stale_tasks(&mut map, Instant::now(), INACTIVE_TASK_TTL);
    }
    let state = map
        .entry(id)
        .or_insert_with(|| Arc::new(TaskState::new()))
        .clone();
    drop(map);
    state.request_cancel();
}

/// Reset `id`'s progress, registering the task if needed.
pub fn task_reset(id: TaskId, total: u64) {
    task_register(id).reset(total);
}

/// Advance `id`'s progress. No-op if the task is unknown.
pub fn task_add(id: TaskId, n: u64) {
    if let Some(state) = task_state(id) {
        state.add(n);
    }
}

/// Set absolute progress counters for `id`. No-op if the task is unknown.
pub fn task_set_progress(id: TaskId, done: u64, total: u64) {
    if let Some(state) = task_state(id) {
        state.set(done, total);
    }
}

thread_local! {
    static CURRENT_TASK: Cell<TaskId> = const { Cell::new(0) };
}

/// Make `id` the task the calling thread's backend code reports against.
pub fn set_current_task(id: TaskId) {
    CURRENT_TASK.with(|current| current.set(id));
}

/// The calling thread's current task, or `0` when unset.
pub fn current_task() -> TaskId {
    CURRENT_TASK.with(Cell::get)
}

/// Binds a blocking backend call to one task for the lifetime of the guard.
///
/// On creation the task is registered, made current for this thread, and its
/// progress counters are reset while preserving any cancellation flag that
/// arrived before the worker entered this guard. Dropping restores the
/// thread's current task to `0` and unregisters this task.
pub struct TaskGuard(TaskId);

impl TaskGuard {
    /// Bind the calling thread to `id`.
    pub fn new(id: TaskId) -> Self {
        let state = task_register(id);
        state.set_active(true);
        set_current_task(id);
        state.reset(0);
        Self(id)
    }

    /// Allocate a unique negative ephemeral [`TaskId`] and bind the calling
    /// thread to it for the lifetime of the guard.
    pub fn ephemeral() -> Self {
        Self::new(next_ephemeral_task_id())
    }

    /// Bind the calling thread to `id` if positive, or allocate a unique
    /// ephemeral negative ID when `id <= 0` so concurrent callers passing `0`
    /// never collide on `TASKS[0]`.
    pub fn for_id(id: TaskId) -> Self {
        if id <= 0 {
            Self::ephemeral()
        } else {
            Self::new(id)
        }
    }

    /// Return the [`TaskId`] bound by this guard.
    pub fn id(&self) -> TaskId {
        self.0
    }
}

impl Drop for TaskGuard {
    fn drop(&mut self) {
        set_current_task(0);
        task_unregister(self.0);
    }
}

thread_local! {
    static CURRENT_NAME_HINT: RefCell<Option<String>> = const { RefCell::new(None) };
}

/// Scoped filename hint for `/proc/self/fd/<N>` operations so compound
/// `.tar.*` format detection and single-stream output names use the caller's
/// original filename instead of the numeric descriptor.
pub struct NameHintGuard(Option<String>);

impl NameHintGuard {
    pub fn new(hint: Option<String>) -> Self {
        let cleaned = hint
            .filter(|s| !s.is_empty())
            .and_then(|s| {
                Path::new(&s)
                    .file_name()
                    .map(|n| n.to_string_lossy().into_owned())
            })
            .filter(|s| !s.is_empty());
        let prev = CURRENT_NAME_HINT.with(|cell| cell.replace(cleaned));
        Self(prev)
    }
}

impl Drop for NameHintGuard {
    fn drop(&mut self) {
        let prev = self.0.take();
        CURRENT_NAME_HINT.with(|cell| {
            *cell.borrow_mut() = prev;
        });
    }
}

/// Return the calling thread's active filename hint, if any.
pub fn current_name_hint() -> Option<String> {
    CURRENT_NAME_HINT.with(|cell| cell.borrow().clone())
}

pub fn progress_reset(total: u64) {
    task_register(current_task()).reset(total);
}

pub fn progress_add(n: u64) {
    task_add(current_task(), n);
}

pub fn progress_get() -> (u64, u64) {
    task_progress_get(current_task())
}

pub fn request_cancel() {
    task_register(current_task()).request_cancel();
}

pub fn clear_cancel() {
    if let Some(state) = task_state(current_task()) {
        state.clear_cancel();
    }
}

pub fn is_cancelled() -> bool {
    task_state(current_task())
        .map(|state| state.is_cancelled())
        .unwrap_or(false)
}

pub fn check_cancelled() -> Result<()> {
    if is_cancelled() {
        Err(ArchiveError::Cancelled)
    } else {
        Ok(())
    }
}

pub fn cancel_error() -> io::Error {
    io::Error::other(CANCEL_MARKER)
}

/// Maximum XZ/LZMA2 dictionary+decoder memory allowed for streaming archive
/// reads (128 MiB). Covers all standard XZ presets (0..9 use <= 65 MiB) while
/// preventing multi-gigabyte dictionary OOM bombs from untrusted headers.
pub const XZ_MAX_DECODER_KIB: u32 = 128 * 1024;

/// Wrapper around a [`Read`]er that fuses on the first non-`Interrupted` I/O
/// error so callers cannot re-enter a decoder whose internal state may be
/// poisoned (for example `lzma_rust2::Lzma2Reader` spinning after a failed
/// chunk header).
pub struct FuseErrorReader<R> {
    inner: R,
    failed: bool,
}

impl<R> FuseErrorReader<R> {
    pub fn new(inner: R) -> Self {
        Self {
            inner,
            failed: false,
        }
    }
}

impl<R: Read> Read for FuseErrorReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.failed {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "stream failed after prior read error",
            ));
        }
        match self.inner.read(buf) {
            Ok(n) => Ok(n),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => Err(e),
            Err(e) => {
                self.failed = true;
                Err(e)
            }
        }
    }
}

pub struct CancelReader<R> {
    inner: R,
    since_check: u64,
    task: Arc<TaskState>,
}

impl<R> CancelReader<R> {
    pub fn new(inner: R) -> Self {
        Self {
            inner,
            since_check: 0,
            task: task_register(current_task()),
        }
    }
}

impl<R: Read> Read for CancelReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.since_check += n as u64;
        if self.since_check >= CANCEL_CHECK_INTERVAL {
            self.since_check = 0;
            if self.task.is_cancelled() {
                return Err(cancel_error());
            }
        }
        Ok(n)
    }
}

/// How many bytes of an archive header are inspected for magic detection.
pub const HEAD_BYTES: usize = 512;

/// Resource limits applied to every extraction. These are hard anti-abuse
/// guards, not user preferences.
#[derive(Debug, Clone)]
pub struct Limits {
    /// Maximum uncompressed size of a single entry.
    pub max_entry_size: u64,
    /// Maximum total uncompressed size of the whole archive.
    pub max_total_size: u64,
    /// Maximum number of entries in an archive.
    pub max_entries: usize,
    /// Maximum uncompressed/compressed ratio before an entry is treated as a
    /// zip bomb. Only enforced above a small floor to avoid false positives.
    pub max_compression_ratio: u64,
    /// Maximum number of bytes the engine may read from the archive stream.
    pub read_budget: u64,
}

impl Default for Limits {
    fn default() -> Self {
        Self {
            max_entry_size: 8 * 1024 * 1024 * 1024,
            max_total_size: 64 * 1024 * 1024 * 1024,
            max_entries: 200_000,
            max_compression_ratio: 1000,
            read_budget: 64 * 1024 * 1024 * 1024,
        }
    }
}

impl Limits {
    /// Relaxed resource limits for user-confirmed huge legitimate archives
    /// (e.g. VM disk images, sparse backups, or high-ratio logs).
    ///
    /// Path-safety (`sanitize_entry_name`, `safe_join`) and symlink protections
    /// (`safe_link_target`, `reject_symlink_ancestors`) remain strictly enforced
    /// regardless of these limits.
    pub fn relaxed() -> Self {
        Self {
            max_entry_size: 256 * 1024 * 1024 * 1024,
            max_total_size: 1024 * 1024 * 1024 * 1024,
            max_entries: 5_000_000,
            max_compression_ratio: u64::MAX,
            read_budget: 1024 * 1024 * 1024 * 1024,
        }
    }
}

/// Mutable counters enforcing [`Limits`] across one operation.
#[derive(Debug)]
pub struct LimitState {
    limits: Limits,
    entries: usize,
    total_out: u64,
    read_remaining: u64,
}

impl LimitState {
    /// Create counters bound to the given limits.
    pub fn new(limits: &Limits) -> Self {
        Self {
            limits: limits.clone(),
            entries: 0,
            total_out: 0,
            read_remaining: limits.read_budget,
        }
    }

    /// Register a new entry and validate its declared size (if any).
    pub fn begin_entry(&mut self, name: &str, declared: Option<u64>) -> Result<()> {
        self.entries += 1;
        if self.entries > self.limits.max_entries {
            return Err(ArchiveError::limit(format!(
                "entry count {} exceeds limit {}",
                self.entries, self.limits.max_entries
            )));
        }
        if let Some(d) = declared {
            if d > self.limits.max_entry_size {
                return Err(ArchiveError::limit(format!(
                    "entry '{name}' declares {d} bytes, over per-entry limit {}",
                    self.limits.max_entry_size
                )));
            }
            if self.total_out.saturating_add(d) > self.limits.max_total_size {
                return Err(ArchiveError::limit(format!(
                    "declared output exceeds total limit {}",
                    self.limits.max_total_size
                )));
            }
        }
        Ok(())
    }

    /// Validate that an additional `size` bytes fits within both the per-entry
    /// and total output limits without incrementing the entry counter.
    pub fn check_entry_size(&self, name: &str, size: u64) -> Result<()> {
        if size > self.limits.max_entry_size {
            return Err(ArchiveError::limit(format!(
                "entry '{name}' size {size} exceeds per-entry limit {}",
                self.limits.max_entry_size
            )));
        }
        if self.total_out.saturating_add(size) > self.limits.max_total_size {
            return Err(ArchiveError::limit(format!(
                "output exceeds total limit {}",
                self.limits.max_total_size
            )));
        }
        Ok(())
    }

    /// Maximum uncompressed bytes allowed for a given `compressed` byte count
    /// before [`Self::check_ratio`] would reject the archive as a zip bomb.
    pub fn ratio_allowance(&self, compressed: u64) -> u64 {
        const FLOOR: u64 = 1024 * 1024;
        if compressed == 0 || self.limits.max_compression_ratio == u64::MAX {
            return u64::MAX;
        }
        compressed
            .saturating_mul(self.limits.max_compression_ratio)
            .saturating_add(compressed.saturating_sub(1))
            .max(FLOOR)
    }

    /// Reject obviously impossible compression ratios (zip-bomb guard).
    pub fn check_ratio(&self, name: &str, compressed: u64, uncompressed: u64) -> Result<()> {
        const FLOOR: u64 = 1024 * 1024;
        if uncompressed <= FLOOR || compressed == 0 {
            return Ok(());
        }
        let ratio = uncompressed.checked_div(compressed).unwrap_or(u64::MAX);
        if ratio > self.limits.max_compression_ratio {
            return Err(ArchiveError::limit(format!(
                "entry '{name}' compression ratio {ratio} exceeds limit {}",
                self.limits.max_compression_ratio
            )));
        }
        Ok(())
    }

    /// Streaming allowance for the next entry. When the declared size is known
    /// one extra byte is allowed so that "entry larger than declared" can be
    /// detected instead of silently truncated.
    pub fn allowance(&self, declared: Option<u64>) -> u64 {
        let base = self
            .limits
            .max_entry_size
            .min(self.limits.max_total_size.saturating_sub(self.total_out))
            .min(self.read_remaining);
        match declared {
            Some(d) => base.min(d.saturating_add(1)),
            None => base,
        }
    }

    /// Account bytes actually read/written even if the entry failed mid-stream
    /// (e.g. CRC mismatch or declared-size mismatch), preventing write-amplification
    /// DoS across repeated failing entries.
    pub fn account_bytes(&mut self, written: u64) -> Result<()> {
        self.total_out = self.total_out.saturating_add(written);
        self.read_remaining = self.read_remaining.saturating_sub(written);
        if self.total_out > self.limits.max_total_size {
            return Err(ArchiveError::limit(format!(
                "total output {} exceeds limit {}",
                self.total_out, self.limits.max_total_size
            )));
        }
        Ok(())
    }

    /// Record the bytes actually produced by an entry.
    pub fn finish_entry(&mut self, name: &str, declared: Option<u64>, written: u64) -> Result<()> {
        self.account_bytes(written)?;
        if let Some(d) = declared
            && written != d
        {
            return Err(ArchiveError::invalid(format!(
                "entry '{name}' produced {written} bytes but declared {d}"
            )));
        }
        Ok(())
    }

    /// Bytes written so far.
    pub fn total_out(&self) -> u64 {
        self.total_out
    }
}

pub(crate) fn limit_error() -> io::Error {
    io::Error::other(format!("{LIMIT_MARKER}: read budget exhausted"))
}

/// A `Read` adapter that refuses to yield more than `limit` bytes.
///
/// Unlike `Read::take`, hitting the limit is an error rather than a silent
/// EOF, and the produced byte count is tracked.
pub struct LimitedReader<R> {
    inner: R,
    remaining: u64,
    count: u64,
    hit: bool,
    track_progress: bool,
    task: Arc<TaskState>,
}

impl<R: Read> LimitedReader<R> {
    /// Wrap `inner` with a byte allowance.
    pub fn new(inner: R, limit: u64) -> Self {
        Self {
            inner,
            remaining: limit,
            count: 0,
            hit: false,
            track_progress: true,
            task: task_register(current_task()),
        }
    }

    /// Wrap `inner` with a byte allowance without adding read bytes to task
    /// progress (used for outer stream guards and skipped-entry drains).
    pub fn without_progress(inner: R, limit: u64) -> Self {
        Self {
            inner,
            remaining: limit,
            count: 0,
            hit: false,
            track_progress: false,
            task: task_register(current_task()),
        }
    }

    /// Bytes successfully read through this adapter.
    pub fn count(&self) -> u64 {
        self.count
    }

    /// True if the read budget was exhausted.
    pub fn limit_hit(&self) -> bool {
        self.hit
    }
}

impl<R: Read> Read for LimitedReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        if self.task.is_cancelled() {
            return Err(cancel_error());
        }
        if self.remaining == 0 {
            let mut probe = [0u8; 1];
            return match self.inner.read(&mut probe) {
                Ok(0) => Ok(0),
                Ok(_) => {
                    self.hit = true;
                    Err(limit_error())
                }
                Err(e) => Err(e),
            };
        }
        let cap = (buf.len() as u64).min(self.remaining) as usize;
        let n = self.inner.read(&mut buf[..cap])?;
        self.remaining -= n as u64;
        self.count += n as u64;
        if self.track_progress {
            self.task.add(n as u64);
        }
        Ok(n)
    }
}

/// Normalise and validate an untrusted archive entry name.
///
/// Rejects NUL bytes, Windows drive letters / colons, absolute paths, `..`
/// components and any non-`Normal` component. Backslashes are normalised to
/// `/` so Windows-style archives cannot smuggle traversal on Unix.
fn has_windows_drive_prefix(value: &str) -> bool {
    let bytes = value.as_bytes();
    bytes.len() >= 2 && bytes[0].is_ascii_alphabetic() && bytes[1] == b':'
}

/// True when `raw` is a harmless current-directory entry such as `"."` or `"./"`.
/// Rejects empty strings, NUL bytes, Windows drive prefixes, absolute paths, and `".."`.
pub fn is_root_dir_entry(raw: &str) -> bool {
    if raw.is_empty() {
        return false;
    }
    let normalized = raw.replace('\\', "/");
    if normalized.as_bytes().contains(&0) || has_windows_drive_prefix(&normalized) {
        return false;
    }
    let mut saw_cur = false;
    for component in Path::new(&normalized).components() {
        match component {
            Component::CurDir => saw_cur = true,
            _ => return false,
        }
    }
    saw_cur
}

pub fn sanitize_entry_name(raw: &str) -> Result<String> {
    if raw.is_empty() {
        return Err(ArchiveError::invalid("empty entry name"));
    }
    let normalized = raw.replace('\\', "/");
    if normalized.as_bytes().contains(&0) {
        return Err(ArchiveError::security("NUL byte in entry name"));
    }
    if has_windows_drive_prefix(&normalized) {
        return Err(ArchiveError::security("drive letter in entry name"));
    }
    let mut clean = PathBuf::new();
    for component in Path::new(&normalized).components() {
        match component {
            Component::Normal(part) => clean.push(part),
            Component::CurDir => {}
            Component::ParentDir => {
                return Err(ArchiveError::security(
                    "parent directory '..' in entry name",
                ));
            }
            Component::RootDir => {
                return Err(ArchiveError::security("absolute path in entry name"));
            }
            Component::Prefix(_) => {
                return Err(ArchiveError::security("path prefix in entry name"));
            }
        }
    }
    if clean.as_os_str().is_empty() {
        return Err(ArchiveError::invalid("entry name resolves to nothing"));
    }
    let clean_str = clean.to_string_lossy().into_owned();
    if has_windows_drive_prefix(&clean_str) {
        return Err(ArchiveError::security("drive letter in entry name"));
    }
    Ok(clean_str)
}

/// Join a validated entry name onto the destination root.
pub fn safe_join(root: &Path, entry_name: &str) -> Result<PathBuf> {
    let clean = sanitize_entry_name(entry_name)?;
    let joined = root.join(clean);
    if !joined.starts_with(root) {
        return Err(ArchiveError::security("entry escapes destination root"));
    }
    Ok(joined)
}

/// Resolve `.` and `..` purely lexically (no filesystem access).
pub fn normalize_lexically(path: &Path) -> PathBuf {
    let mut out = PathBuf::new();
    for component in path.components() {
        match component {
            Component::CurDir => {}
            Component::ParentDir => {
                out.pop();
            }
            other => out.push(other.as_os_str()),
        }
    }
    out
}

/// Validate a symlink target against the destination root.
///
/// Only relative targets that resolve strictly inside `root` without
/// traversing any existing symlink (or collapsing `..` across a non-directory
/// component that could later become a symlink) are accepted.
pub fn safe_link_target(root: &Path, link_path: &Path, target: &str) -> Result<PathBuf> {
    safe_link_target_inner(root, link_path, target, true)
}

fn safe_link_target_inner(
    root: &Path,
    link_path: &Path,
    target: &str,
    check_leaf: bool,
) -> Result<PathBuf> {
    if target.is_empty() {
        return Err(ArchiveError::security("empty symlink target"));
    }
    if target.as_bytes().contains(&0) {
        return Err(ArchiveError::security("NUL byte in symlink target"));
    }
    let normalized = target.replace('\\', "/");
    if has_windows_drive_prefix(&normalized) {
        return Err(ArchiveError::security(format!(
            "drive letter in symlink target: {target:?}"
        )));
    }
    let raw = Path::new(&normalized);
    if raw.is_absolute() {
        return Err(ArchiveError::security(format!(
            "absolute symlink target: {target:?}"
        )));
    }
    if !link_path.starts_with(root) {
        return Err(ArchiveError::security(
            "symlink path escapes destination root",
        ));
    }
    let base = link_path
        .parent()
        .ok_or_else(|| ArchiveError::security("symlink has no parent directory"))?;
    if !base.starts_with(root) {
        return Err(ArchiveError::security(
            "symlink parent escapes destination root",
        ));
    }
    if check_leaf {
        reject_symlink_ancestors(root, link_path)?;
    } else {
        reject_symlink_ancestors(root, base)?;
    }

    let mut cur = base.to_path_buf();
    let mut saw_non_dir_normal = false;
    let mut saw_any_normal = false;
    for component in raw.components() {
        match component {
            Component::CurDir => {}
            Component::RootDir | Component::Prefix(_) => {
                return Err(ArchiveError::security(format!(
                    "absolute symlink target: {target:?}"
                )));
            }
            Component::ParentDir => {
                saw_any_normal = true;
                if cur == root || !cur.starts_with(root) {
                    return Err(ArchiveError::security(format!(
                        "symlink target escapes destination: {target:?}"
                    )));
                }
                if saw_non_dir_normal {
                    return Err(ArchiveError::security(format!(
                        "symlink target uses '..' across non-directory component: {target:?}"
                    )));
                }
                if let Ok(md) = fs::symlink_metadata(&cur)
                    && md.file_type().is_symlink()
                {
                    return Err(ArchiveError::security(format!(
                        "symlink target traverses existing symlink: {}",
                        cur.display()
                    )));
                }
                cur.pop();
                if !cur.starts_with(root) {
                    return Err(ArchiveError::security(format!(
                        "symlink target escapes destination: {target:?}"
                    )));
                }
            }
            Component::Normal(part) => {
                if !saw_any_normal && has_windows_drive_prefix(&part.to_string_lossy()) {
                    return Err(ArchiveError::security(format!(
                        "drive letter in symlink target: {target:?}"
                    )));
                }
                saw_any_normal = true;
                cur.push(part);
                match fs::symlink_metadata(&cur) {
                    Ok(md) if md.file_type().is_symlink() => {
                        return Err(ArchiveError::security(format!(
                            "symlink target traverses existing symlink: {}",
                            cur.display()
                        )));
                    }
                    Ok(md) if md.is_dir() => {}
                    _ => {
                        saw_non_dir_normal = true;
                    }
                }
            }
        }
    }
    if !cur.starts_with(root) {
        return Err(ArchiveError::security(format!(
            "symlink target escapes destination: {target:?}"
        )));
    }
    reject_symlink_ancestors(root, &cur)?;
    Ok(cur)
}

/// Refuse to create or traverse any component (leaf included) that is already
/// a symlink. This blocks the "extract symlink, then write through it" escape.
pub fn reject_symlink_ancestors(root: &Path, target: &Path) -> Result<()> {
    let rel = target
        .strip_prefix(root)
        .map_err(|_| ArchiveError::security("path escapes destination root"))?;
    let mut cur = root.to_path_buf();
    for component in rel.components() {
        if let Component::Normal(part) = component {
            cur.push(part);
        } else {
            continue;
        }
        if let Ok(md) = fs::symlink_metadata(&cur)
            && md.file_type().is_symlink()
        {
            return Err(ArchiveError::security(format!(
                "refusing to write through symlink: {}",
                cur.display()
            )));
        }
    }
    Ok(())
}

/// Create a directory hierarchy inside `root`, refusing to pass through
/// symlinks. New directories get `0o755`; existing permissions are preserved.
pub fn create_dir_all_checked(root: &Path, dir: &Path) -> Result<()> {
    create_checked_dirs(root, dir, false)
}

/// One root handle shared by all entries in an extraction. On Linux/Android
/// descendant operations use this pinned directory instead of reopening an
/// absolute path supplied by the archive.
pub(crate) struct ExtractionRoot {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    handle: secure_output::Root,
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    path: PathBuf,
}

impl std::ops::Deref for ExtractionRoot {
    type Target = Path;
    fn deref(&self) -> &Path {
        #[cfg(any(target_os = "linux", target_os = "android"))]
        {
            self.handle.path()
        }
        #[cfg(not(any(target_os = "linux", target_os = "android")))]
        {
            &self.path
        }
    }
}

impl ExtractionRoot {
    pub(crate) fn create_dirs(&self, dir: &Path) -> Result<()> {
        #[cfg(any(target_os = "linux", target_os = "android"))]
        {
            self.handle.directory(dir, true)?;
            Ok(())
        }
        #[cfg(not(any(target_os = "linux", target_os = "android")))]
        {
            create_checked_dirs(self, dir, false)
        }
    }

    pub(crate) fn verify(&self) -> Result<()> {
        #[cfg(any(target_os = "linux", target_os = "android"))]
        {
            self.handle.verify_visible()
        }
        #[cfg(not(any(target_os = "linux", target_os = "android")))]
        {
            Ok(())
        }
    }

    pub(crate) fn restore_dir_mtimes(&self, entries: Vec<(PathBuf, u64)>) -> Result<()> {
        apply_dir_mtimes_inner(entries, |path, millis| {
            #[cfg(any(target_os = "linux", target_os = "android"))]
            {
                self.handle
                    .open_directory_for_metadata(path)
                    .map_err(io::Error::other)?
                    .set_modified(UNIX_EPOCH + Duration::from_millis(millis))
            }
            #[cfg(not(any(target_os = "linux", target_os = "android")))]
            {
                set_file_mtime(path, millis)
            }
        });
        self.verify()
    }
}

/// Establish the user-selected output root before interpreting any entry names.
pub(crate) fn prepare_extraction_root(dest: &Path) -> Result<ExtractionRoot> {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        Ok(ExtractionRoot {
            handle: secure_output::prepare_root(dest)?,
        })
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        fs::create_dir_all(dest)?;
        Ok(ExtractionRoot {
            path: fs::canonicalize(dest)?,
        })
    }
}

/// A worker-supplied path must never relax permissions on an existing directory.
#[cfg(any(target_os = "linux", target_os = "android"))]
pub(crate) fn create_checked_dirs(root: &Path, dir: &Path, reset_existing: bool) -> Result<()> {
    secure_output::checked_dirs(root, dir, reset_existing)
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub(crate) fn create_checked_dirs(root: &Path, dir: &Path, reset_existing: bool) -> Result<()> {
    if !dir.starts_with(root) {
        return Err(ArchiveError::security("path escapes destination root"));
    }
    fs::create_dir_all(root)?;
    if reset_existing {
        set_dir_mode(root)?;
    }
    let rel = dir
        .strip_prefix(root)
        .map_err(|_| ArchiveError::security("path escapes destination root"))?;
    let mut cur = root.to_path_buf();
    for component in rel.components() {
        let Component::Normal(part) = component else {
            continue;
        };
        cur.push(part);
        match fs::symlink_metadata(&cur) {
            Ok(md) if md.file_type().is_symlink() => {
                return Err(ArchiveError::security(format!(
                    "refusing to traverse symlink: {}",
                    cur.display()
                )));
            }
            Ok(md) if md.is_dir() => {
                if reset_existing {
                    set_dir_mode(&cur)?;
                }
            }
            Ok(_) => {
                return Err(ArchiveError::invalid(format!(
                    "path exists and is not a directory: {}",
                    cur.display()
                )));
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                fs::create_dir(&cur)?;
                set_dir_mode(&cur)?;
            }
            Err(e) => return Err(e.into()),
        }
    }
    Ok(())
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn validate_output_path(path: &Path) -> Result<()> {
    match fs::symlink_metadata(path) {
        Ok(md) if md.file_type().is_symlink() => {
            return Err(ArchiveError::security(format!(
                "refusing to overwrite symlink: {}",
                path.display()
            )));
        }
        Ok(md) if !md.is_file() => {
            return Err(ArchiveError::invalid(format!(
                "path is not a regular file: {}",
                path.display()
            )));
        }
        Ok(_) => {}
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Err(e) => return Err(e.into()),
    }
    Ok(())
}

/// Create (or truncate) an output file, refusing non-regular files.
pub fn create_output_file(path: &Path) -> Result<File> {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        secure_output::create_file(path)
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        validate_output_path(path)?;
        Ok(File::create(path)?)
    }
}

/// Keep an extracted entry separate from its destination until its data has
/// been decoded, flushed and validated. Dropping it removes only the temporary
/// file, preserving any existing destination on failure.
pub(crate) struct PendingOutput {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    temp: secure_output::Stage,
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    temp: tempfile::TempPath,
    dest: PathBuf,
    initial: Option<OutputStamp>,
}

impl PendingOutput {
    #[cfg(test)]
    pub(crate) fn new(dest: &Path) -> Result<(Self, File)> {
        Self::new_inner(dest, None)
    }

    pub(crate) fn new_under(root: &ExtractionRoot, dest: &Path) -> Result<(Self, File)> {
        Self::new_inner(dest, Some(root))
    }

    fn new_inner(dest: &Path, root: Option<&ExtractionRoot>) -> Result<(Self, File)> {
        #[cfg(any(target_os = "linux", target_os = "android"))]
        {
            let (temp, file, initial) =
                secure_output::Stage::new(dest, root.map(|root| &root.handle))?;
            Ok((
                Self {
                    temp,
                    dest: dest.to_path_buf(),
                    initial,
                },
                file,
            ))
        }
        #[cfg(not(any(target_os = "linux", target_os = "android")))]
        {
            let _ = root;
            validate_output_path(dest)?;
            let parent = dest
                .parent()
                .ok_or_else(|| ArchiveError::invalid("entry has no parent"))?;
            let (file, temp) = tempfile::Builder::new()
                .prefix(".karchiver-entry-")
                .tempfile_in(parent)?
                .into_parts();
            Ok((
                Self {
                    temp,
                    dest: dest.to_path_buf(),
                    initial: OutputStamp::read(dest)?,
                },
                file,
            ))
        }
    }

    pub(crate) fn set_metadata(&self, file: &File, millis: u64) -> Result<()> {
        #[cfg(any(target_os = "linux", target_os = "android"))]
        {
            self.temp.set_metadata(file, millis)
        }
        #[cfg(not(any(target_os = "linux", target_os = "android")))]
        {
            let _ = file;
            set_file_mode(&self.temp)?;
            let _ = set_file_mtime(&self.temp, millis);
            Ok(())
        }
    }

    pub(crate) fn dest(&self) -> &Path {
        &self.dest
    }

    pub(crate) fn commit(self) -> Result<()> {
        let _ = self.commit_stamped()?;
        Ok(())
    }

    pub(crate) fn commit_stamped(self) -> Result<Option<OutputStamp>> {
        check_cancelled()?;
        #[cfg(any(target_os = "linux", target_os = "android"))]
        {
            self.temp.publish(&self.dest, self.initial.as_ref())
        }
        #[cfg(not(any(target_os = "linux", target_os = "android")))]
        {
            validate_output_path(&self.dest)?;
            OutputStamp::verify(&self.dest, self.initial.as_ref())?;
            let dest = self.dest.clone();
            self.temp.persist(&dest).map_err(|e| e.error)?;
            OutputStamp::read(&dest)
        }
    }

    pub(crate) fn set_initial(&mut self, stamp: Option<OutputStamp>) {
        self.initial = stamp;
    }
}

/// Guards extraction against overwriting the source archive or any of its split
/// segments (which would destroy the input mid-extraction).
pub(crate) struct ArchiveSourceGuard {
    paths: std::collections::HashSet<PathBuf>,
    #[cfg(unix)]
    inodes: std::collections::HashSet<(u64, u64)>,
}

impl ArchiveSourceGuard {
    pub(crate) fn empty() -> Self {
        Self {
            paths: std::collections::HashSet::new(),
            #[cfg(unix)]
            inodes: std::collections::HashSet::new(),
        }
    }

    pub(crate) fn from_paths(sources: &[PathBuf]) -> Self {
        let mut guard = Self::empty();
        for p in sources {
            guard.add(p);
        }
        guard
    }

    pub(crate) fn from_path(source: &Path) -> Self {
        let mut guard = Self::empty();
        guard.add(source);
        guard
    }

    pub(crate) fn from_file(file: &File) -> Self {
        let mut guard = Self::empty();
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            if let Ok(meta) = file.metadata() {
                guard.inodes.insert((meta.dev(), meta.ino()));
            }
        }
        let _ = file;
        guard
    }

    pub(crate) fn add(&mut self, p: &Path) {
        self.paths.insert(p.to_path_buf());
        if let Ok(canon) = fs::canonicalize(p) {
            self.paths.insert(canon);
        } else if let (Some(parent), Some(file_name)) = (p.parent(), p.file_name())
            && let Ok(canon_parent) = fs::canonicalize(parent)
        {
            self.paths.insert(canon_parent.join(file_name));
        }
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            if let Ok(meta) = fs::symlink_metadata(p) {
                self.inodes.insert((meta.dev(), meta.ino()));
            }
            if let Ok(meta) = fs::metadata(p) {
                self.inodes.insert((meta.dev(), meta.ino()));
            }
        }
    }

    pub(crate) fn matches(&self, out: &Path) -> bool {
        #[cfg(unix)]
        let has_inodes = !self.inodes.is_empty();
        #[cfg(not(unix))]
        let has_inodes = false;
        if self.paths.is_empty() && !has_inodes {
            return false;
        }
        if self.paths.contains(out) {
            return true;
        }
        if let Ok(canon) = fs::canonicalize(out)
            && self.paths.contains(&canon)
        {
            return true;
        }
        if let (Some(parent), Some(file_name)) = (out.parent(), out.file_name())
            && let Ok(canon_parent) = fs::canonicalize(parent)
            && self.paths.contains(&canon_parent.join(file_name))
        {
            return true;
        }
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            if let Ok(meta) = fs::symlink_metadata(out)
                && self.inodes.contains(&(meta.dev(), meta.ino()))
            {
                return true;
            }
        }
        false
    }

    pub(crate) fn reject_overwrite(&self, out: &Path) -> Result<()> {
        if self.matches(out) {
            return Err(ArchiveError::security(
                "refusing to overwrite source archive during extraction",
            ));
        }
        Ok(())
    }
}

/// Safely create or atomically replace a symlink leaf inside `root`.
/// Ancestors of `out` are checked against symlinks, existing directories are
/// refused, and existing file/symlink leaves are replaced atomically via a
/// temporary symlink + `rename(2)`.
#[cfg(any(target_os = "linux", target_os = "android"))]
pub(crate) fn create_or_replace_symlink(
    root: &ExtractionRoot,
    out: &Path,
    target: &str,
) -> Result<()> {
    safe_link_target_inner(root, out, target, false)?;
    match secure_output::symlink_leaf(&root.handle, out, target) {
        Err(ArchiveError::Io(e)) if is_nonfatal_symlink_error(&e) => {
            log_warn(format!(
                "skipping symlink {} -> {}: {e}",
                out.display(),
                target
            ));
            Ok(())
        }
        result => result,
    }
}

#[cfg(all(unix, not(any(target_os = "linux", target_os = "android"))))]
pub(crate) fn create_or_replace_symlink(
    root: &ExtractionRoot,
    out: &Path,
    target: &str,
) -> Result<()> {
    let parent = out
        .parent()
        .ok_or_else(|| ArchiveError::invalid("symlink has no parent"))?;
    reject_symlink_ancestors(root, parent)?;
    safe_link_target_inner(root, out, target, false)?;
    match fs::symlink_metadata(out) {
        Ok(md) if md.is_dir() && !md.file_type().is_symlink() => Err(ArchiveError::invalid(
            format!("path exists and is a directory: {}", out.display()),
        )),
        Ok(_) => {
            let pid = std::process::id();
            let seq = NEXT_EPHEMERAL_TASK_ID
                .fetch_sub(1, Ordering::Relaxed)
                .unsigned_abs();
            let temp = parent.join(format!(".karchiver-sym-{pid}-{seq}"));
            if let Err(e) = std::os::unix::fs::symlink(target, &temp) {
                if is_nonfatal_symlink_error(&e) {
                    log_warn(format!(
                        "skipping symlink {} -> {}: {e}",
                        out.display(),
                        target
                    ));
                    return Ok(());
                }
                return Err(e.into());
            }
            if let Err(e) = fs::rename(&temp, out) {
                let _ = fs::remove_file(&temp);
                if is_nonfatal_symlink_error(&e) {
                    log_warn(format!(
                        "skipping symlink {} -> {}: {e}",
                        out.display(),
                        target
                    ));
                    return Ok(());
                }
                return Err(e.into());
            }
            Ok(())
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            if let Err(e) = std::os::unix::fs::symlink(target, out) {
                if is_nonfatal_symlink_error(&e) {
                    log_warn(format!(
                        "skipping symlink {} -> {}: {e}",
                        out.display(),
                        target
                    ));
                    return Ok(());
                }
                return Err(e.into());
            }
            Ok(())
        }
        Err(e) => Err(e.into()),
    }
}

pub(crate) fn create_checked_hardlink(
    root: &ExtractionRoot,
    target: &Path,
    out: &Path,
    expected: &fs::Metadata,
) -> Result<()> {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        secure_output::hardlink_leaf(&root.handle, target, out, expected)
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = (root, expected);
        Ok(fs::hard_link(target, out)?)
    }
}

pub(crate) fn open_checked_hardlink_source(root: &ExtractionRoot, path: &Path) -> Result<File> {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        root.handle.open_metadata(path)
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = root;
        Ok(File::open(path)?)
    }
}

/// True when `chmod(2)` failed only because the underlying filesystem does not
/// allow or support Unix permission changes (e.g. Android FUSE/sdcardfs, exFAT,
/// vFAT, ChromeOS shared storage, or read-only mounts).
#[cfg(unix)]
pub(crate) fn is_nonfatal_mode_error(err: &io::Error) -> bool {
    if matches!(
        err.kind(),
        io::ErrorKind::PermissionDenied
            | io::ErrorKind::Unsupported
            | io::ErrorKind::ReadOnlyFilesystem
    ) {
        return true;
    }
    const EPERM: i32 = 1;
    const EROFS: i32 = 30;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const EOPNOTSUPP: i32 = 95;
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    const EOPNOTSUPP: i32 = 45;
    matches!(err.raw_os_error(), Some(EPERM | EOPNOTSUPP | EROFS))
}

/// True when `symlink(2)` failed because the underlying filesystem denies or
/// does not support symbolic links (e.g. Android shared storage / FUSE / FAT).
#[cfg(unix)]
pub(crate) fn is_nonfatal_symlink_error(err: &io::Error) -> bool {
    if matches!(
        err.kind(),
        io::ErrorKind::PermissionDenied | io::ErrorKind::Unsupported
    ) {
        return true;
    }
    const EPERM: i32 = 1;
    const EACCES: i32 = 13;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const EOPNOTSUPP: i32 = 95;
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    const EOPNOTSUPP: i32 = 45;
    matches!(err.raw_os_error(), Some(EPERM | EACCES | EOPNOTSUPP))
}

/// Set a Unix mode, always masking off suid/sgid/sticky bits.
///
/// Treats `PermissionDenied`, `Unsupported`, and `EPERM`/`EOPNOTSUPP`/`EROFS`
/// as non-fatal so extraction succeeds on Android FUSE/sdcardfs/exFAT/vFAT.
#[cfg(any(target_os = "linux", target_os = "android"))]
pub fn set_mode(path: &Path, mode: u32) -> Result<()> {
    secure_output::path_mode(path, mode)
}

#[cfg(all(unix, not(any(target_os = "linux", target_os = "android"))))]
pub fn set_mode(path: &Path, mode: u32) -> Result<()> {
    use std::os::unix::fs::PermissionsExt;
    if let Err(e) = fs::set_permissions(path, fs::Permissions::from_mode(mode & 0o777))
        && !is_nonfatal_mode_error(&e)
    {
        return Err(e.into());
    }
    Ok(())
}

/// No-op on non-Unix platforms.
#[cfg(not(unix))]
pub fn set_mode(_path: &Path, _mode: u32) -> Result<()> {
    Ok(())
}

/// Force `0o644` on a file.
pub fn set_file_mode(path: &Path) -> Result<()> {
    set_mode(path, FILE_MODE)
}

/// Force `0o755` on a directory.
pub fn set_dir_mode(path: &Path) -> Result<()> {
    set_mode(path, DIR_MODE)
}

/// Set the modification time (Unix epoch milliseconds) on a file or directory.
/// Zero timestamps are treated as "unspecified" and ignored.
pub fn set_file_mtime(path: &Path, modified_millis: u64) -> io::Result<()> {
    if modified_millis == 0 {
        return Ok(());
    }
    let target = UNIX_EPOCH + Duration::from_millis(modified_millis);
    #[cfg(any(target_os = "linux", target_os = "android"))]
    let file = secure_output::open_regular_or_dir(path).map_err(io::Error::other)?;
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    let file = File::open(path)?;
    file.set_modified(target)
}

/// Restore directory modification times bottom-up (deepest paths first) so that
/// writing child files or subdirectories during extraction does not clobber
/// parent directory mtimes.
pub fn apply_dir_mtimes_bottom_up(entries: Vec<(PathBuf, u64)>) {
    apply_dir_mtimes_inner(entries, set_file_mtime);
}

fn apply_dir_mtimes_inner(
    mut entries: Vec<(PathBuf, u64)>,
    set_mtime: impl Fn(&Path, u64) -> io::Result<()>,
) {
    entries.sort_by(|a, b| {
        b.0.components()
            .count()
            .cmp(&a.0.components().count())
            .then_with(|| b.0.cmp(&a.0))
    });
    for (path, mtime_millis) in entries {
        if mtime_millis == 0 {
            continue;
        }
        if let Err(e) = set_mtime(&path, mtime_millis) {
            log_warn(format!(
                "failed to restore directory mtime for {}: {e}",
                path.display()
            ));
        }
    }
}

/// Virtual concatenated `Read + Seek` view across ordered multi-volume segment
/// files (used by split ZIP `.z01`/`.zip.001` and multi-volume 7z `.7z.001`).
///
/// Keeps at most one segment [`File`] open at a time so archives split into
/// hundreds or thousands of volumes never exhaust the per-process FD limit
/// (`EMFILE`) on Android.
pub struct ConcatReader {
    paths: Vec<PathBuf>,
    sizes: Vec<u64>,
    offsets: Vec<u64>,
    current: Option<(usize, File)>,
    pos: u64,
    total: u64,
}

impl ConcatReader {
    /// Open an ordered list of segment files as one contiguous seekable stream.
    pub fn open(paths: &[PathBuf]) -> io::Result<Self> {
        let mut stored_paths = Vec::with_capacity(paths.len());
        let mut sizes = Vec::with_capacity(paths.len());
        let mut offsets = Vec::with_capacity(paths.len());
        let mut total = 0u64;
        for p in paths {
            let len = fs::metadata(p)?.len();
            offsets.push(total);
            total = total.saturating_add(len);
            stored_paths.push(p.clone());
            sizes.push(len);
        }
        Ok(Self {
            paths: stored_paths,
            sizes,
            offsets,
            current: None,
            pos: 0,
            total,
        })
    }

    fn locate(&self) -> (usize, u64) {
        if self.paths.is_empty() {
            return (0, 0);
        }
        let idx = self
            .offsets
            .partition_point(|&off| off <= self.pos)
            .saturating_sub(1);
        (idx, self.pos.saturating_sub(self.offsets[idx]))
    }

    fn file_for(&mut self, idx: usize) -> io::Result<&mut File> {
        if !matches!(self.current, Some((cur_idx, _)) if cur_idx == idx) {
            // Drop the previous handle before opening the next so peak open FDs == 1.
            self.current = None;
            let file = File::open(&self.paths[idx])?;
            self.current = Some((idx, file));
        }
        let current = self
            .current
            .as_mut()
            .ok_or_else(|| io::Error::other("current segment not opened"))?;
        Ok(&mut current.1)
    }
}

impl Read for ConcatReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() || self.pos >= self.total || self.paths.is_empty() {
            return Ok(0);
        }
        let mut done = 0usize;
        while done < buf.len() && self.pos < self.total {
            let (idx, off) = self.locate();
            let end = self.sizes[idx];
            if off >= end {
                break;
            }
            let room = buf.len() - done;
            let cap = (end - off).min(room as u64) as usize;
            let file = self.file_for(idx)?;
            file.seek(SeekFrom::Start(off))?;
            let n = file.read(&mut buf[done..done + cap])?;
            if n == 0 {
                break;
            }
            done += n;
            self.pos = self.pos.saturating_add(n as u64);
        }
        Ok(done)
    }
}

impl Seek for ConcatReader {
    fn seek(&mut self, style: SeekFrom) -> io::Result<u64> {
        let target: i128 = match style {
            SeekFrom::Start(n) => n as i128,
            SeekFrom::End(n) => self.total as i128 + n as i128,
            SeekFrom::Current(n) => self.pos as i128 + n as i128,
        };
        if target < 0 || target > self.total as i128 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "seek outside split archive",
            ));
        }
        self.pos = target as u64;
        Ok(self.pos)
    }
}

static TEMP_COUNTER: AtomicU64 = AtomicU64::new(0);

/// Best-effort check for another editor or file manager finishing first.
/// This is not a filesystem lock: equal-length, same-time in-place changes
/// and a writer racing the final rename cannot always be detected.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct OutputStamp {
    len: u64,
    modified: Option<SystemTime>,
    #[cfg(unix)]
    file_id: (u64, u64),
}

impl OutputStamp {
    pub(crate) fn read(path: &Path) -> Result<Option<Self>> {
        let md = match fs::symlink_metadata(path) {
            Ok(md) if md.is_file() => md,
            Ok(_) => {
                return Err(ArchiveError::invalid(
                    "archive output is not a regular file",
                ));
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
            Err(e) => return Err(e.into()),
        };
        Ok(Some(Self::from_metadata(&md)))
    }

    fn from_metadata(md: &fs::Metadata) -> Self {
        #[cfg(unix)]
        use std::os::unix::fs::MetadataExt;
        Self {
            len: md.len(),
            modified: md.modified().ok(),
            #[cfg(unix)]
            file_id: (md.dev(), md.ino()),
        }
    }

    pub(crate) fn verify(path: &Path, expected: Option<&Self>) -> Result<()> {
        if Self::read(path)?.as_ref() != expected {
            return Err(ArchiveError::invalid(
                "archive destination changed during write",
            ));
        }
        Ok(())
    }
}

/// A temporary file next to the destination that is renamed into place on
/// [`AtomicFile::commit`]. Dropping without committing removes the temp file.
#[derive(Debug)]
pub struct AtomicFile {
    tmp: PathBuf,
    dest: PathBuf,
    initial: Option<OutputStamp>,
    committed: bool,
}

impl AtomicFile {
    /// Create a unique temporary path in the destination directory.
    pub fn new(dest: &Path) -> Result<Self> {
        let parent = dest
            .parent()
            .filter(|p| !p.as_os_str().is_empty())
            .unwrap_or_else(|| Path::new("."));
        fs::create_dir_all(parent)?;
        dest.file_name()
            .ok_or_else(|| ArchiveError::invalid("destination has no file name"))?;
        let seq = TEMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        // The destination itself can already use every byte of NAME_MAX.
        let tmp = parent.join(format!(
            ".karchiver-tmp.{}.{}.{}",
            std::process::id(),
            nanos,
            seq
        ));
        Ok(Self {
            tmp,
            dest: dest.to_path_buf(),
            initial: OutputStamp::read(dest)?,
            committed: false,
        })
    }

    /// Path writers should target.
    pub fn path(&self) -> &Path {
        &self.tmp
    }

    /// A validated split-volume transaction just moved this destination
    /// into its backup directory. Publishing now requires an empty slot.
    pub(crate) fn acknowledge_backup(&mut self) {
        self.initial = None;
    }

    /// Atomically move the temp file over the destination.
    pub fn commit(self) -> Result<()> {
        self.commit_stamped().map(|_| ())
    }

    pub(crate) fn commit_stamped(mut self) -> Result<OutputStamp> {
        File::options().write(true).open(&self.tmp)?.sync_all()?;
        let stamp = OutputStamp::read(&self.tmp)?
            .ok_or_else(|| ArchiveError::invalid("temporary archive disappeared"))?;
        OutputStamp::verify(&self.dest, self.initial.as_ref())?;
        fs::rename(&self.tmp, &self.dest)?;
        self.committed = true;
        Ok(stamp)
    }
}

impl Drop for AtomicFile {
    fn drop(&mut self) {
        if !self.committed {
            let _ = fs::remove_file(&self.tmp);
        }
    }
}

/// Flush and unwrap a `BufWriter<File>`, returning the underlying file.
pub fn finish_bufwriter(mut writer: BufWriter<File>) -> Result<File> {
    writer.flush()?;
    writer
        .into_inner()
        .map_err(|e| ArchiveError::Io(e.into_error()))
}

/// Read at most [`HEAD_BYTES`] from `reader` (bounded).
pub fn read_head_from_reader<R: Read>(reader: &mut R) -> Result<Vec<u8>> {
    let mut head = Vec::with_capacity(HEAD_BYTES);
    reader.take(HEAD_BYTES as u64).read_to_end(&mut head)?;
    Ok(head)
}

/// Read at most [`HEAD_BYTES`] from the start of a file (bounded).
pub fn read_head(path: &Path) -> Result<Vec<u8>> {
    let mut file = File::open(path)?;
    read_head_from_reader(&mut file)
}

/// Duplicate a caller-owned raw Unix file descriptor into an independent owned
/// [`File`] via `BorrowedFd::try_clone_to_owned` (no `/proc/self/fd` re-open
/// and no `libc` dependency). The caller retains ownership of `fd`.
#[cfg(unix)]
pub fn clone_raw_fd(fd: i32) -> Result<File> {
    use std::os::fd::BorrowedFd;
    if fd < 0 {
        return Err(ArchiveError::Io(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("invalid file descriptor: {fd}"),
        )));
    }
    // SAFETY: Caller passes an OS file descriptor received across JNI/FFI.
    // `fd >= 0` is checked above; if the fd is closed or invalid, `fcntl`
    // inside `try_clone_to_owned` returns `EBADF` as an `io::Error`.
    let borrowed = unsafe { BorrowedFd::borrow_raw(fd) };
    let owned = borrowed.try_clone_to_owned()?;
    Ok(File::from(owned))
}

#[cfg(not(unix))]
pub fn clone_raw_fd(_fd: i32) -> Result<File> {
    Err(ArchiveError::Unsupported(
        "raw file descriptors are only supported on Unix platforms".to_string(),
    ))
}

/// Stream `prefix` followed by `reader` into a [`tempfile::NamedTempFile`]
/// while enforcing `limits.read_budget` and task cancellation. The temp file is
/// removed automatically when dropped.
pub fn spool_to_tempfile<R: Read>(
    reader: &mut R,
    prefix: &[u8],
    limits: &Limits,
) -> Result<tempfile::NamedTempFile> {
    check_cancelled()?;
    if prefix.len() as u64 > limits.read_budget {
        return Err(ArchiveError::limit(format!(
            "streamed input exceeds read budget {}",
            limits.read_budget
        )));
    }
    let dir = temp_dir();
    let mut tmp =
        tempfile::NamedTempFile::new_in(&dir).or_else(|_| tempfile::NamedTempFile::new())?;
    {
        let mut writer = BufWriter::with_capacity(IO_BUF_CAP, tmp.as_file_mut());
        if !prefix.is_empty() {
            writer.write_all(prefix)?;
        }
        let budget = limits.read_budget.saturating_sub(prefix.len() as u64);
        let mut limited = LimitedReader::without_progress(reader, budget);
        fast_copy(&mut limited, &mut writer).map_err(crate::error::classify_io)?;
        writer.flush()?;
    }
    Ok(tmp)
}

static LOG_PATH: Mutex<Option<PathBuf>> = Mutex::new(None);
static LOG_WRITE_LOCK: Mutex<()> = Mutex::new(());

/// Maximum size (1 MiB) of `karchiver-rust.log` before rotating to `.1`.
pub const MAX_LOG_BYTES: u64 = 1024 * 1024;

/// Returns the app-configured cache/temp directory (the parent of `LOG_PATH`
/// when available) or falls back to `std::env::temp_dir()`.
///
/// On Android 8-12 (API 26-32), `std::env::temp_dir()` falls back to
/// `/data/local/tmp` when `TMPDIR` is unset, which fails with `EACCES`.
pub(crate) fn temp_dir() -> PathBuf {
    if let Ok(guard) = LOG_PATH.lock()
        && let Some(dir) = guard.as_ref().and_then(|p| p.parent())
        && dir.is_dir()
    {
        return dir.to_path_buf();
    }
    std::env::temp_dir()
}

/// Route warnings to an append-only file in addition to stderr.
pub fn set_log_path(path: Option<PathBuf>) {
    if let Ok(mut guard) = LOG_PATH.lock() {
        *guard = path;
    }
}

fn now_millis() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
}

fn rotate_log_if_needed(path: &Path, max_bytes: u64) {
    if let Ok(md) = fs::metadata(path)
        && md.len() >= max_bytes
    {
        let mut rotated_os = path.as_os_str().to_os_string();
        rotated_os.push(".1");
        let rotated = PathBuf::from(rotated_os);
        if fs::rename(path, &rotated).is_err() {
            let _ = fs::OpenOptions::new().write(true).truncate(true).open(path);
        }
    }
}

/// Print a non-fatal warning (visible in logcat via stderr and in the log file).
pub fn log_warn(msg: impl std::fmt::Display) {
    let line = format!("[karchiver] {msg}");
    eprintln!("{line}");
    let path = LOG_PATH.lock().ok().and_then(|guard| guard.clone());
    if let Some(path) = path {
        let _write_guard = LOG_WRITE_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        rotate_log_if_needed(&path, MAX_LOG_BYTES);
        if let Ok(mut file) = fs::OpenOptions::new().create(true).append(true).open(&path) {
            let _ = writeln!(file, "{} W karchiver: {line}", now_millis());
        }
    }
}

pub fn wipe_bytes(buf: &mut [u8]) {
    for i in 0..buf.len() {
        unsafe {
            std::ptr::write_volatile(buf.as_mut_ptr().add(i), 0);
        }
    }
    std::hint::black_box(buf.as_ptr());
}

#[cfg(test)]
mod tests {
    use super::*;

    static PROGRESS_TEST_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

    fn root() -> PathBuf {
        PathBuf::from("/tmp/karchiver-dest")
    }

    #[test]
    fn pending_output_preserves_an_edit_completed_during_extraction() {
        let dir = tempfile::tempdir().unwrap();
        let dest = dir.path().join("notes.txt");
        fs::write(&dest, "old").unwrap();
        let (pending, mut writer) = PendingOutput::new(&dest).unwrap();
        writer.write_all(b"extracted").unwrap();
        drop(writer);
        fs::write(&dest, "later edit").unwrap();
        assert!(pending.commit().is_err());
        assert_eq!(fs::read_to_string(&dest).unwrap(), "later edit");
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn checked_output_rejects_existing_symlink_root_and_descendants() {
        use std::os::unix::fs::symlink;
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join("output");
        let target = dir.path().join("other");
        fs::create_dir_all(&root).unwrap();
        fs::create_dir_all(&target).unwrap();
        symlink(&target, root.join("alias")).unwrap();
        assert!(prepare_extraction_root(&root.join("alias/child")).is_err());
        assert!(create_checked_dirs(&root, &root.join("alias/child"), false).is_err());
        assert!(create_output_file(&root.join("alias/note")).is_err());
        assert!(PendingOutput::new(&root.join("alias/note")).is_err());
        assert_eq!(fs::read_dir(&target).unwrap().count(), 0);
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn checked_output_preserves_existing_directory_mode_and_file_contents() {
        use std::os::unix::fs::PermissionsExt;
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join("output");
        fs::create_dir(&root).unwrap();
        fs::set_permissions(&root, fs::Permissions::from_mode(0o700)).unwrap();
        create_checked_dirs(&root, &root.join("child"), false).unwrap();
        assert_eq!(
            fs::metadata(&root).unwrap().permissions().mode() & 0o777,
            0o700
        );
        let dest = root.join("child/note");
        let (pending, mut writer) = PendingOutput::new(&dest).unwrap();
        writer.write_all(b"first").unwrap();
        pending.set_metadata(&writer, 1_700_000_000_000).unwrap();
        drop(writer);
        pending.commit().unwrap();
        assert_eq!(fs::read(&dest).unwrap(), b"first");
        assert_eq!(
            fs::metadata(&dest).unwrap().permissions().mode() & 0o777,
            FILE_MODE
        );
        let (pending, mut writer) = PendingOutput::new(&dest).unwrap();
        writer.write_all(b"second").unwrap();
        drop(writer);
        pending.commit().unwrap();
        assert_eq!(fs::read(&dest).unwrap(), b"second");
        assert_eq!(fs::read_dir(dest.parent().unwrap()).unwrap().count(), 1);
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn pending_exclusive_output_never_replaces_unapproved_file() {
        let dir = tempfile::tempdir().unwrap();
        let dest = dir.path().join("notes");
        let (pending, mut writer) = PendingOutput::new(&dest).unwrap();
        writer.write_all(b"new copy").unwrap();
        drop(writer);
        fs::write(&dest, b"existing copy").unwrap();
        assert!(pending.commit().is_err());
        assert_eq!(fs::read(&dest).unwrap(), b"existing copy");
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn pinned_root_detects_directory_replacement_and_retires_own_stage() {
        let base = tempfile::tempdir().unwrap();
        let dest = base.path().join("output");
        let root = prepare_extraction_root(&dest).unwrap();
        let file = dest.join("notes");
        let (pending, mut writer) = PendingOutput::new_under(&root, &file).unwrap();
        writer.write_all(b"notes").unwrap();
        pending.set_metadata(&writer, 0).unwrap();
        drop(writer);
        let old = base.path().join("retired");
        fs::rename(&dest, &old).unwrap();
        fs::create_dir(&dest).unwrap();
        assert!(root.create_dirs(&dest.join("new")).is_err());
        assert!(pending.commit().is_err());
        assert_eq!(fs::read_dir(&dest).unwrap().count(), 0);
        assert_eq!(fs::read_dir(&old).unwrap().count(), 0);
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn pinned_stage_requires_final_writer_stamp() {
        let base = tempfile::tempdir().unwrap();
        let root = prepare_extraction_root(base.path()).unwrap();
        let dest = base.path().join("notes");
        let (pending, mut writer) = PendingOutput::new_under(&root, &dest).unwrap();
        writer.write_all(b"complete").unwrap();
        pending.set_metadata(&writer, 0).unwrap();
        writer.write_all(b"extra").unwrap();
        drop(writer);
        assert!(pending.commit().is_err());
        assert_eq!(fs::read_dir(base.path()).unwrap().count(), 0);

        let (pending, mut writer) = PendingOutput::new_under(&root, &dest).unwrap();
        writer.write_all(b"complete").unwrap();
        pending.set_metadata(&writer, 0).unwrap();
        drop(writer);
        pending.commit().unwrap();
        assert_eq!(fs::read(dest).unwrap(), b"complete");
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn pinned_stage_preserves_archived_mtime_after_writer_close() {
        let base = tempfile::tempdir().unwrap();
        let root = prepare_extraction_root(base.path()).unwrap();
        let dest = base.path().join("timestamped");
        let bytes = vec![0x5a; IO_BUF_CAP * 2 + 17];
        let millis = 1_700_000_000_000;
        let (pending, mut writer) = PendingOutput::new_under(&root, &dest).unwrap();
        writer.write_all(&bytes).unwrap();
        pending.set_metadata(&writer, millis).unwrap();
        drop(writer);
        pending.commit().unwrap();
        assert_eq!(fs::read(&dest).unwrap(), bytes);
        assert_eq!(
            fs::metadata(&dest).unwrap().modified().unwrap(),
            UNIX_EPOCH + std::time::Duration::from_millis(millis)
        );
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn checked_descent_keeps_platform_path_limit() {
        let base = tempfile::tempdir().unwrap();
        let root = prepare_extraction_root(base.path()).unwrap();
        let long_path = base.path().join("long-dir/".repeat(1024));
        assert!(matches!(
            root.create_dirs(&long_path),
            Err(ArchiveError::LimitExceeded(_))
        ));
        assert_eq!(fs::read_dir(base.path()).unwrap().count(), 0);
    }

    #[test]
    fn safe_join_accepts_plain_names() {
        let out = safe_join(&root(), "dir/file.txt").unwrap();
        assert_eq!(out, root().join("dir/file.txt"));
    }

    #[test]
    fn safe_join_normalises_backslashes() {
        let out = safe_join(&root(), "dir\\file.txt").unwrap();
        assert_eq!(out, root().join("dir/file.txt"));
    }

    #[test]
    fn safe_join_rejects_parent_dir() {
        assert!(matches!(
            safe_join(&root(), "../evil"),
            Err(ArchiveError::Security(_))
        ));
        assert!(matches!(
            safe_join(&root(), "a/../../evil"),
            Err(ArchiveError::Security(_))
        ));
        assert!(matches!(
            safe_join(&root(), "a\\..\\evil"),
            Err(ArchiveError::Security(_))
        ));
    }

    #[test]
    fn safe_join_rejects_absolute() {
        assert!(matches!(
            safe_join(&root(), "/etc/passwd"),
            Err(ArchiveError::Security(_))
        ));
    }

    #[test]
    fn safe_join_rejects_windows_paths() {
        assert!(matches!(
            safe_join(&root(), "C:\\Windows\\system32"),
            Err(ArchiveError::Security(_))
        ));
        assert!(matches!(
            safe_join(&root(), "\\\\?\\C:\\Windows"),
            Err(ArchiveError::Security(_))
        ));
    }

    #[test]
    fn safe_join_rejects_leading_drive_only() {
        assert!(matches!(
            safe_join(&root(), "c:relative"),
            Err(ArchiveError::Security(_))
        ));
        assert!(matches!(
            safe_join(&root(), "\\\\server\\share"),
            Err(ArchiveError::Security(_))
        ));
    }

    #[test]
    fn safe_join_accepts_colons_in_names() {
        assert_eq!(
            safe_join(&root(), "notes:2024.txt").unwrap(),
            root().join("notes:2024.txt")
        );
        assert_eq!(
            safe_join(&root(), "dir/a:b:c").unwrap(),
            root().join("dir/a:b:c")
        );
    }

    #[test]
    fn check_ratio_ignores_unknown_compressed_size() {
        let state = LimitState::new(&Limits::default());
        state
            .check_ratio("solid-continuation", 0, u64::MAX)
            .expect("zero compressed size must not look like a zip bomb");
    }

    #[test]
    fn safe_join_rejects_nul() {
        assert!(matches!(
            safe_join(&root(), "a\u{0}b"),
            Err(ArchiveError::Security(_))
        ));
        assert!(matches!(
            safe_join(&root(), ""),
            Err(ArchiveError::Invalid(_))
        ));
    }

    #[test]
    fn limited_reader_enforces_budget() {
        let _guard = PROGRESS_TEST_LOCK.lock().unwrap();
        let data = [0u8; 64];
        let mut r = LimitedReader::new(&data[..], 32);
        let mut out = Vec::new();
        let err = io::copy(&mut r, &mut out).unwrap_err();
        assert!(crate::error::classify_io(err).is_fatal());
        assert_eq!(r.count(), 32);
        assert!(r.limit_hit());
    }

    #[test]
    fn limited_reader_allows_exact_budget() {
        let _guard = PROGRESS_TEST_LOCK.lock().unwrap();
        let data = [0u8; 32];
        let mut r = LimitedReader::new(&data[..], 32);
        let mut out = Vec::new();
        io::copy(&mut r, &mut out).unwrap();
        assert_eq!(out.len(), 32);
        assert!(!r.limit_hit());
    }

    #[test]
    fn progress_reset_add_get_saturates() {
        let _guard = PROGRESS_TEST_LOCK.lock().unwrap();
        let _task = TaskGuard::ephemeral();
        progress_reset(100);
        assert_eq!(progress_get(), (0, 100));
        progress_add(30);
        assert_eq!(progress_get(), (30, 100));
        progress_add(u64::MAX);
        assert_eq!(progress_get(), (u64::MAX, 100));
        progress_reset(0);
        assert_eq!(progress_get(), (0, 0));
    }

    #[test]
    fn limited_reader_advances_progress() {
        let _guard = PROGRESS_TEST_LOCK.lock().unwrap();
        let _task = TaskGuard::ephemeral();
        progress_reset(1000);
        let data = [7u8; 64];
        let mut r = LimitedReader::new(std::io::Cursor::new(&data[..]), 64);
        let mut out = Vec::new();
        io::copy(&mut r, &mut out).unwrap();
        assert_eq!(out.len(), 64);
        assert_eq!(r.count(), 64);
        assert_eq!(progress_get(), (64, 1000));
        progress_reset(0);
    }

    #[test]
    fn task_progress_is_isolated_per_task() {
        let _guard = PROGRESS_TEST_LOCK.lock().unwrap();
        let a: TaskId = 0x00A1;
        let b: TaskId = 0x00B2;

        set_current_task(a);
        progress_reset(100);
        progress_add(30);

        set_current_task(b);
        progress_reset(200);
        progress_add(5);

        assert_eq!(task_progress_get(a), (30, 100));
        assert_eq!(task_progress_get(b), (5, 200));

        set_current_task(0);
        task_unregister(a);
        task_unregister(b);
    }

    #[test]
    fn task_cancel_is_isolated_and_guard_resets_current() {
        let _guard = PROGRESS_TEST_LOCK.lock().unwrap();
        let a: TaskId = 0x00A3;
        let b: TaskId = 0x00B4;

        set_current_task(a);
        task_register(a);
        set_current_task(b);
        task_register(b);

        set_current_task(b);
        task_request_cancel(a);
        assert!(!is_cancelled(), "cancelling task A must not cancel task B");

        set_current_task(a);
        assert!(is_cancelled(), "task A itself must be cancelled");
        set_current_task(0);

        assert_eq!(current_task(), 0);
        {
            let _task = TaskGuard::new(a);
            assert_eq!(current_task(), a);
            assert!(
                is_cancelled(),
                "guard must preserve pre-existing cancel flag"
            );
            assert_eq!(progress_get(), (0, 0));
        }
        assert_eq!(current_task(), 0);

        task_unregister(b);
    }

    #[test]
    fn ephemeral_task_guards_allocate_negative_ids_and_isolate_cancel() {
        let _guard = PROGRESS_TEST_LOCK.lock().unwrap();
        let id1: TaskId;
        let id2: TaskId;
        {
            let g1 = TaskGuard::ephemeral();
            id1 = g1.id();
            assert!(id1 < 0, "ephemeral id must be negative, got {id1}");
            assert_eq!(current_task(), id1);

            let handle = std::thread::spawn(move || {
                let g2 = TaskGuard::ephemeral();
                let tid = g2.id();
                assert!(tid < 0 && tid != id1);
                task_request_cancel(id1);
                assert!(!is_cancelled(), "cancelling task 1 must not cancel task 2");
                tid
            });
            id2 = handle.join().unwrap();
            assert!(is_cancelled(), "task 1 must observe its own cancel");
        }
        assert_eq!(current_task(), 0);
        assert!(task_state(id1).is_none());
        assert!(task_state(id2).is_none());
    }

    #[test]
    fn apply_dir_mtimes_bottom_up_preserves_parent_and_child_mtimes() {
        let dir = tempfile::tempdir().unwrap();
        let parent = dir.path().join("a");
        let child = parent.join("b");
        let leaf = child.join("c");
        fs::create_dir_all(&leaf).unwrap();
        fs::write(leaf.join("file.txt"), b"hello").unwrap();

        let t_parent = 1_600_000_000_000u64;
        let t_child = 1_650_000_000_000u64;
        let t_leaf = 1_700_000_000_000u64;

        // Pass in top-down order intentionally to verify bottom-up sorting.
        apply_dir_mtimes_bottom_up(vec![
            (parent.clone(), t_parent),
            (child.clone(), t_child),
            (leaf.clone(), t_leaf),
        ]);

        let mtime_ms = |p: &Path| {
            fs::metadata(p)
                .unwrap()
                .modified()
                .unwrap()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_millis() as u64
        };
        assert_eq!(mtime_ms(&parent), t_parent);
        assert_eq!(mtime_ms(&child), t_child);
        assert_eq!(mtime_ms(&leaf), t_leaf);
    }

    #[test]
    fn relaxed_limits_raises_quotas_but_keeps_path_safety_strict() {
        let def = Limits::default();
        let rel = Limits::relaxed();
        assert!(rel.max_compression_ratio > def.max_compression_ratio);
        assert!(rel.max_total_size > def.max_total_size);
        assert!(rel.max_entries > def.max_entries);

        let state = LimitState::new(&rel);
        state
            .check_ratio("huge-zeroes.img", 1024, 100 * 1024 * 1024)
            .expect("relaxed limits must allow high compression ratio");
        assert!(matches!(
            safe_join(&root(), "../escape.txt"),
            Err(ArchiveError::Security(_))
        ));
    }

    #[test]
    fn cancel_before_task_guard_is_preserved() {
        let _guard = PROGRESS_TEST_LOCK.lock().unwrap();
        let tid: TaskId = 0x7701;
        task_request_cancel(tid);
        {
            let _task = TaskGuard::new(tid);
            assert!(
                is_cancelled(),
                "pre-arrival cancel must survive TaskGuard::new"
            );
            assert!(matches!(check_cancelled(), Err(ArchiveError::Cancelled)));
        }
        assert!(task_state(tid).is_none());
    }

    #[test]
    fn finish_entry_accounts_bytes_even_on_declared_mismatch() {
        let limits = Limits {
            max_entry_size: 1024,
            max_total_size: 100,
            max_entries: 10,
            max_compression_ratio: 1000,
            read_budget: 100,
        };
        let mut state = LimitState::new(&limits);
        state.begin_entry("a", Some(10)).unwrap();
        let err = state.finish_entry("a", Some(10), 60).unwrap_err();
        assert!(matches!(err, ArchiveError::Invalid(_)));
        assert_eq!(state.total_out(), 60);
        // Allowance for the next entry must reflect the 60 bytes already consumed.
        assert_eq!(state.allowance(None), 40);
        // Exceeding max_total_size returns fatal LimitExceeded even if declared was smaller.
        let err2 = state.finish_entry("b", Some(10), 50).unwrap_err();
        assert!(matches!(err2, ArchiveError::LimitExceeded(_)));
    }

    #[test]
    fn finish_entry_rejects_short_output_and_accounts_it() {
        let mut state = LimitState::new(&Limits::default());
        state.begin_entry("short", Some(10)).unwrap();
        assert!(matches!(
            state.finish_entry("short", Some(10), 4),
            Err(ArchiveError::Invalid(_))
        ));
        assert_eq!(state.total_out(), 4);
    }

    #[test]
    fn empty_read_does_not_consume_over_budget_probe() {
        let mut reader = LimitedReader::without_progress(&b"x"[..], 0);
        assert_eq!(reader.read(&mut []).unwrap(), 0);
        assert!(!reader.limit_hit());
        assert!(reader.read(&mut [0]).is_err());
        assert!(reader.limit_hit());
    }

    #[test]
    fn fast_copy_reuses_thread_local_buffer_and_handles_reentrancy() {
        let ptr1 = with_copy_buf(|b| b.as_ptr() as usize);
        let ptr2 = with_copy_buf(|b| b.as_ptr() as usize);
        assert_eq!(ptr1, ptr2, "thread-local copy buffer must be reused");
        let nested_ok = with_copy_buf(|outer| {
            with_copy_buf(|inner| outer.as_ptr() != inner.as_ptr() && inner.len() == IO_BUF_CAP)
        });
        assert!(nested_ok, "re-entrant with_copy_buf must fall back safely");
    }

    #[test]
    fn limited_and_cancel_readers_use_cached_task_state() {
        let _guard = PROGRESS_TEST_LOCK.lock().unwrap();
        let tid: TaskId = 0x7702;
        let _task = TaskGuard::new(tid);
        let data = vec![0x5Au8; 128 * 1024];
        let mut limited = LimitedReader::new(io::Cursor::new(data.clone()), 256 * 1024);
        let mut sink = io::sink();
        fast_copy(&mut limited, &mut sink).unwrap();
        assert_eq!(task_progress_get(tid).0, data.len() as u64);

        task_request_cancel(tid);
        let mut limited2 = LimitedReader::new(io::Cursor::new(data.clone()), 256 * 1024);
        let mut buf = [0u8; 64];
        let err = limited2.read(&mut buf).unwrap_err();
        assert!(err.to_string().contains(CANCEL_MARKER));

        let mut cancel_reader = CancelReader::new(io::Cursor::new(data));
        let mut big = vec![0u8; 128 * 1024];
        let err2 = cancel_reader.read(&mut big).unwrap_err();
        assert!(err2.to_string().contains(CANCEL_MARKER));
    }

    #[cfg(unix)]
    #[test]
    fn nonfatal_mode_and_symlink_error_classifiers() {
        assert!(is_nonfatal_mode_error(&io::Error::new(
            io::ErrorKind::PermissionDenied,
            "denied"
        )));
        assert!(is_nonfatal_mode_error(&io::Error::new(
            io::ErrorKind::Unsupported,
            "unsupported"
        )));
        assert!(is_nonfatal_mode_error(&io::Error::from_raw_os_error(1))); // EPERM
        assert!(is_nonfatal_mode_error(&io::Error::from_raw_os_error(30))); // EROFS
        #[cfg(any(target_os = "linux", target_os = "android"))]
        assert!(is_nonfatal_mode_error(&io::Error::from_raw_os_error(95))); // EOPNOTSUPP
        assert!(!is_nonfatal_mode_error(&io::Error::new(
            io::ErrorKind::NotFound,
            "missing"
        )));

        // Non-existent path must still error out from set_mode.
        let missing = Path::new("/nonexistent-karchiver-set-mode-test");
        assert!(matches!(set_mode(missing, 0o644), Err(ArchiveError::Io(_))));

        assert!(is_nonfatal_symlink_error(&io::Error::new(
            io::ErrorKind::PermissionDenied,
            "denied"
        )));
        assert!(is_nonfatal_symlink_error(&io::Error::new(
            io::ErrorKind::Unsupported,
            "unsupported"
        )));
        assert!(is_nonfatal_symlink_error(&io::Error::from_raw_os_error(1))); // EPERM
        assert!(is_nonfatal_symlink_error(&io::Error::from_raw_os_error(13))); // EACCES
        #[cfg(any(target_os = "linux", target_os = "android"))]
        assert!(is_nonfatal_symlink_error(&io::Error::from_raw_os_error(95))); // EOPNOTSUPP
        assert!(!is_nonfatal_symlink_error(&io::Error::new(
            io::ErrorKind::AlreadyExists,
            "exists"
        )));
    }

    #[test]
    fn concat_reader_uses_single_open_file_across_many_segments() {
        let dir = tempfile::tempdir().unwrap();
        let mut paths = Vec::new();
        let mut expected = Vec::new();
        for i in 0..120u8 {
            let seg = dir.path().join(format!("part.{i:03}"));
            let data = if i % 10 == 0 {
                Vec::new() // exercise zero-length segments
            } else {
                vec![i; (i as usize % 7) + 1]
            };
            fs::write(&seg, &data).unwrap();
            expected.extend_from_slice(&data);
            paths.push(seg);
        }

        let mut reader = ConcatReader::open(&paths).unwrap();
        assert!(
            reader.current.is_none(),
            "open() must not hold segment file descriptors open"
        );
        let mut actual = Vec::new();
        reader.read_to_end(&mut actual).unwrap();
        assert_eq!(actual, expected);
        assert!(reader.current.is_some());

        // Seek backwards across segments and verify exact slice reads.
        let mid = (expected.len() / 2) as u64;
        assert_eq!(reader.seek(SeekFrom::Start(mid)).unwrap(), mid);
        let mut slice = vec![0u8; 32];
        reader.read_exact(&mut slice).unwrap();
        assert_eq!(&slice[..], &expected[mid as usize..mid as usize + 32]);

        // Seek from end and verify bounds check.
        assert_eq!(
            reader.seek(SeekFrom::End(-4)).unwrap(),
            (expected.len() - 4) as u64
        );
        let mut tail = [0u8; 4];
        reader.read_exact(&mut tail).unwrap();
        assert_eq!(&tail[..], &expected[expected.len() - 4..]);
        assert!(reader.seek(SeekFrom::End(1)).is_err());
    }

    #[test]
    fn prune_stale_tasks_keeps_active_and_fresh_precancelled_entries() {
        let now = Instant::now();
        let ttl = Duration::from_secs(60);
        let expired = now.checked_sub(Duration::from_secs(120)).unwrap_or(now);

        let mut map: HashMap<TaskId, Arc<TaskState>> = HashMap::new();

        // Active task older than TTL, cancelled with (0, 0) progress -> MUST be kept.
        let active_old = Arc::new(TaskState::with_created_at(expired));
        active_old.set_active(true);
        active_old.request_cancel();
        map.insert(1, active_old);

        // Fresh inactive pre-cancelled task -> MUST be kept.
        let fresh_precancel = Arc::new(TaskState::with_created_at(now));
        fresh_precancel.request_cancel();
        map.insert(2, fresh_precancel);

        // Expired inactive task -> MUST be evicted (if clock allowed subtraction).
        if expired < now {
            let stale_inactive = Arc::new(TaskState::with_created_at(expired));
            stale_inactive.request_cancel();
            map.insert(3, stale_inactive);
        }

        prune_stale_tasks(&mut map, now, ttl);
        assert!(map.contains_key(&1), "active task must never be evicted");
        assert!(
            map.contains_key(&2),
            "fresh pre-cancelled task must not be evicted before TaskGuard::new"
        );
        if expired < now {
            assert!(
                !map.contains_key(&3),
                "expired inactive task must be evicted"
            );
        }
    }

    #[test]
    fn task_request_cancel_preserves_fresh_precancel_when_registry_exceeds_256() {
        let _guard = PROGRESS_TEST_LOCK.lock().unwrap();
        let base: TaskId = 0x55_0000;
        let ids: Vec<TaskId> = (0..270).map(|i| base + i).collect();
        for &id in &ids {
            task_request_cancel(id);
        }
        // The very first fresh pre-cancelled task must still be cancelled when TaskGuard starts.
        {
            let _task = TaskGuard::new(ids[0]);
            assert!(
                is_cancelled(),
                "fresh pre-cancelled task must survive >256 registry cleanup"
            );
        }
        for &id in &ids[1..] {
            task_unregister(id);
        }
    }

    #[test]
    fn cancel_hook_fires_cross_thread_and_unregisters_on_drop() {
        let _guard = PROGRESS_TEST_LOCK.lock().unwrap();
        let task = TaskGuard::ephemeral();
        let tid = task.id();

        let fired_active = Arc::new(AtomicBool::new(false));
        let fired_dropped = Arc::new(AtomicBool::new(false));

        let active_flag = Arc::clone(&fired_active);
        let _active_guard = register_cancel_hook(move || {
            active_flag.store(true, Ordering::SeqCst);
        });

        let dropped_flag = Arc::clone(&fired_dropped);
        let dropped_guard = register_cancel_hook(move || {
            dropped_flag.store(true, Ordering::SeqCst);
        });
        drop(dropped_guard);

        let handle = std::thread::spawn(move || {
            task_request_cancel(tid);
        });
        handle.join().unwrap();

        assert!(fired_active.load(Ordering::SeqCst));
        assert!(!fired_dropped.load(Ordering::SeqCst));
    }
}
