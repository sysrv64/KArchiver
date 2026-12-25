//! JNI entry points.
//!
//! Every exported function is wrapped in [`std::panic::catch_unwind`] so a
//! panic in Rust (or in a dependency) becomes a thrown
//! `java.lang.RuntimeException` instead of aborting the Android process.
//! All exported JNI symbol names and signatures below are part of the Kotlin
//! `RustBridge` ABI and must not change.

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::{Path, PathBuf};

use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JByteArray, JClass, JLongArray, JObjectArray, JString};
use jni::strings::JNIString;
use jni::sys::{jboolean, jint, jlong};
use jni::{Env, EnvUnowned};
use serde::Serialize;

use crate::backend;
use crate::error::{ArchiveError, Result};
use crate::format;
use crate::io_util::{CODE_CANCELLED, CODE_OK, Limits, TaskGuard};

pub(crate) fn with_safe_env<'local, T, F>(mut env: EnvUnowned<'local>, f: F) -> T
where
    T: Default + 'local,
    F: FnOnce(&mut Env<'local>) -> T,
{
    env.with_env(|env| -> jni::errors::Result<T> { Ok(f(env)) })
        .resolve::<ThrowRuntimeExAndDefault>()
}

fn throw(env: &mut Env, msg: impl AsRef<str>) {
    let _ = env.throw_new(
        jni::jni_str!("java/lang/RuntimeException"),
        JNIString::new(msg.as_ref()),
    );
}

pub(crate) fn read_string(env: &mut Env, value: &JString) -> Result<String> {
    value
        .try_to_string(env)
        .map_err(|e| ArchiveError::backend(format!("invalid Java string: {e}")))
}

fn read_optional_string(env: &mut Env, value: &JString) -> Result<Option<String>> {
    if value.is_null() {
        return Ok(None);
    }
    let s = read_string(env, value)?;
    if s.is_empty() { Ok(None) } else { Ok(Some(s)) }
}

struct WipedBytes(Vec<u8>);

impl Drop for WipedBytes {
    fn drop(&mut self) {
        crate::io_util::wipe_bytes(&mut self.0);
    }
}

const MAX_ENTRY_EDIT_BYTES: usize = 16 * 1024 * 1024;

fn read_password(env: &mut Env, value: &JByteArray) -> Result<WipedBytes> {
    env.convert_byte_array(value)
        .map(WipedBytes)
        .map_err(|e| ArchiveError::backend(format!("invalid Java byte array: {e}")))
}

fn read_content_bytes(env: &mut Env, value: &JByteArray) -> Result<WipedBytes> {
    if value.is_null() {
        return Err(ArchiveError::invalid("content bytes cannot be null"));
    }
    let len = value
        .len(env)
        .map_err(|e| ArchiveError::backend(format!("invalid Java byte array length: {e}")))?;
    if len > MAX_ENTRY_EDIT_BYTES {
        return Err(ArchiveError::limit("content exceeds 16 MiB limit"));
    }
    env.convert_byte_array(value)
        .map(WipedBytes)
        .map_err(|e| ArchiveError::backend(format!("invalid Java byte array: {e}")))
}

fn password_str(bytes: &WipedBytes) -> Result<&str> {
    std::str::from_utf8(&bytes.0).map_err(|_| ArchiveError::invalid("password is not valid UTF-8"))
}

fn compression_options(level: jint) -> backend::CompressionOptions {
    compression_options_with_header(level, true)
}

fn compression_options_with_header(
    level: jint,
    encrypt_header: bool,
) -> backend::CompressionOptions {
    compression_options_full(level, encrypt_header, 0)
}

fn compression_options_full(
    level: jint,
    encrypt_header: bool,
    split_size_bytes: jlong,
) -> backend::CompressionOptions {
    backend::CompressionOptions {
        level: if level < 0 { None } else { Some(level) },
        encrypt_header,
        split_size_bytes: if split_size_bytes > 0 {
            Some(split_size_bytes as u64)
        } else {
            None
        },
    }
}

fn read_sources(env: &mut Env, array: &JObjectArray) -> Result<Vec<PathBuf>> {
    let len = array
        .len(env)
        .map_err(|e| ArchiveError::backend(format!("array length: {e}")))?;
    let mut out = Vec::with_capacity(len);
    for i in 0..len {
        let element = array
            .get_element(env, i)
            .map_err(|e| ArchiveError::backend(format!("array element {i}: {e}")))?;
        if element.is_null() {
            continue;
        }
        let element: JString = env
            .cast_local::<JString>(element)
            .map_err(|e| ArchiveError::backend(format!("array element {i}: {e}")))?;
        let text = read_string(env, &element);
        env.delete_local_ref(element);
        out.push(PathBuf::from(text?));
    }
    Ok(out)
}

fn classify_int_outcome(
    op: &str,
    outcome: std::thread::Result<Result<()>>,
) -> (jint, Option<String>) {
    match outcome {
        Ok(Ok(())) => (CODE_OK, None),
        Ok(Err(ArchiveError::Cancelled)) => (CODE_CANCELLED, None),
        Ok(Err(e)) => (-1, Some(format!("{op} failed: {e}"))),
        Err(_) => (-1, Some(format!("{op} failed: internal panic"))),
    }
}

fn finish_int(env: &mut Env, op: &str, outcome: std::thread::Result<Result<()>>) -> jint {
    let (code, err_msg) = classify_int_outcome(op, outcome);
    if let Some(msg) = err_msg {
        throw(env, msg);
    }
    code
}

fn read_strings(env: &mut Env, array: &JObjectArray) -> Result<Vec<String>> {
    let len = array
        .len(env)
        .map_err(|e| ArchiveError::backend(format!("array length: {e}")))?;
    let mut out = Vec::with_capacity(len);
    for i in 0..len {
        let element = array
            .get_element(env, i)
            .map_err(|e| ArchiveError::backend(format!("array element {i}: {e}")))?;
        if element.is_null() {
            continue;
        }
        let element: JString = env
            .cast_local::<JString>(element)
            .map_err(|e| ArchiveError::backend(format!("array element {i}: {e}")))?;
        let text = read_string(env, &element);
        env.delete_local_ref(element);
        out.push(text?);
    }
    Ok(out)
}

fn finish_void(env: &mut Env, op: &str, outcome: std::thread::Result<Result<()>>) {
    match outcome {
        Ok(Ok(())) => {}
        Ok(Err(ArchiveError::Cancelled)) => {
            throw(env, format!("{op} cancelled"));
        }
        Ok(Err(e)) => {
            throw(env, format!("{op} failed: {e}"));
        }
        Err(_) => {
            throw(env, format!("{op} failed: internal panic"));
        }
    }
}

/// `setLogFile(path: String)`
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_setLogFile(
    env: EnvUnowned,
    _class: JClass,
    path: JString,
) {
    with_safe_env(env, |env| {
        let _ = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let text = read_string(env, &path)?;
            crate::io_util::set_log_path(Some(PathBuf::from(text)));
            Ok(())
        }));
    })
}

/// `compress(srcPaths: Array<String>, destPath: String, level: Int): Int`
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_compress(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    src_array: JObjectArray,
    dest_str: JString,
    level: jint,
) -> jint {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let sources = read_sources(env, &src_array)?;
            let dest = PathBuf::from(read_string(env, &dest_str)?);
            let format = format::format_for_destination(&dest)?;
            backend::compress(
                &sources,
                &dest,
                format,
                &Limits::default(),
                &compression_options(level),
            )
        }));
        finish_int(env, "compress", outcome)
    })
}

/// `extract(archivePath: String, destDir: String): Int`
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_extract(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    archive_str: JString,
    dest_str: JString,
) -> jint {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let dest = PathBuf::from(read_string(env, &dest_str)?);
            let format = format::detect(&archive)?;
            backend::extract(&archive, &dest, format, &Limits::default())
        }));
        finish_int(env, "extract", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_extractFiltered(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    archive_str: JString,
    dest_str: JString,
    names_array: JObjectArray,
) -> jint {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let dest = PathBuf::from(read_string(env, &dest_str)?);
            let names = read_strings(env, &names_array)?;
            let format = format::detect(&archive)?;
            backend::extract_filtered(&archive, format, &names, &dest)
        }));
        finish_int(env, "extractFiltered", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_extractFilteredWithPassword(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    archive_str: JString,
    dest_str: JString,
    names_array: JObjectArray,
    password_bytes: JByteArray,
) -> jint {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let dest = PathBuf::from(read_string(env, &dest_str)?);
            let names = read_strings(env, &names_array)?;
            let password = read_password(env, &password_bytes)?;
            let format = format::detect(&archive)?;
            backend::extract_filtered_with_password(&archive, format, &names, &dest, &password.0)
        }));
        finish_int(env, "extractFilteredWithPassword", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_extractFilteredWithLimits(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    archive_str: JString,
    dest_str: JString,
    names_array: JObjectArray,
    password_bytes: JByteArray,
    relax_limits: jboolean,
) -> jint {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let dest = PathBuf::from(read_string(env, &dest_str)?);
            let names = read_strings(env, &names_array)?;
            let password = if password_bytes.is_null() {
                WipedBytes(Vec::new())
            } else {
                read_password(env, &password_bytes)?
            };
            let format = format::detect(&archive)?;
            let limits = if relax_limits {
                Limits::relaxed()
            } else {
                Limits::default()
            };
            backend::extract_filtered_with_limits(
                &archive,
                format,
                &names,
                &dest,
                &limits,
                &password.0,
            )
        }));
        finish_int(env, "extractFilteredWithLimits", outcome)
    })
}

/// Wire-compatible DTOs for the JSON strings consumed by Kotlin.
/// Field names (including `isDir`, `totalSize`, `passwordRequired`) are part
/// of the Kotlin ABI and must not change.
#[derive(Serialize)]
struct PreviewEntryDto<'a> {
    name: &'a str,
    size: u64,
    #[serde(rename = "isDir")]
    is_dir: bool,
    encrypted: bool,
    modified: u64,
    mode: u32,
}

#[derive(Serialize)]
struct PreviewDto<'a> {
    encrypted: bool,
    entries: Vec<PreviewEntryDto<'a>>,
}

#[derive(Serialize)]
struct TestFailureDto<'a> {
    name: &'a str,
    reason: &'a str,
}

#[derive(Serialize)]
struct TestReportDto<'a> {
    ok: bool,
    entries: usize,
    #[serde(rename = "totalSize")]
    total_size: u64,
    failures: Vec<TestFailureDto<'a>>,
    #[serde(rename = "passwordRequired")]
    password_required: bool,
}

fn preview_to_json(listing: &crate::backend::PreviewListing) -> Result<String> {
    let dto = PreviewDto {
        encrypted: listing.encrypted,
        entries: listing
            .entries
            .iter()
            .map(|e| PreviewEntryDto {
                name: &e.name,
                size: e.size,
                is_dir: e.is_dir,
                encrypted: e.encrypted,
                modified: e.modified,
                mode: e.mode,
            })
            .collect(),
    };
    serde_json::to_string(&dto).map_err(ArchiveError::backend)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_listArchiveDetailed<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    archive_str: JString<'local>,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<String> {
            let _guard = TaskGuard::ephemeral();
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let format = format::detect(&archive)?;
            let listing = backend::list_detailed(&archive, format)?;
            preview_to_json(&listing)
        }));
        match outcome {
            Ok(Ok(json)) => match env.new_string(json) {
                Ok(s) => s,
                Err(e) => {
                    throw(env, format!("listArchiveDetailed failed: {e}"));
                    JString::default()
                }
            },
            Ok(Err(e)) => {
                throw(env, format!("listArchiveDetailed failed: {e}"));
                JString::default()
            }
            Err(_) => {
                throw(env, "listArchiveDetailed failed: internal panic");
                JString::default()
            }
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_cancelTask(
    _env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        crate::io_util::task_request_cancel(task_id);
    }));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_getTaskProgress<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
) -> JLongArray<'local> {
    with_safe_env(env, |env| {
        let (done, total) = crate::io_util::task_progress_get(task_id);
        let vals = [done as jlong, total as jlong];
        match JLongArray::new(env, 2) {
            Ok(arr) => match arr.set_region(env, 0, &vals) {
                Ok(()) => arr,
                Err(_) => JLongArray::default(),
            },
            Err(_) => JLongArray::default(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_compressWithPasswordOptions(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    src_array: JObjectArray,
    dest_str: JString,
    level: jint,
    password_bytes: JByteArray,
    encrypt_header: jboolean,
) -> jint {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let sources = read_sources(env, &src_array)?;
            let dest = PathBuf::from(read_string(env, &dest_str)?);
            let password = read_password(env, &password_bytes)?;
            let pw = password_str(&password)?;
            let format = format::format_for_destination(&dest)?;
            backend::compress_with_password(
                &sources,
                &dest,
                format,
                &Limits::default(),
                pw,
                &compression_options_with_header(level, encrypt_header),
            )
        }));
        finish_int(env, "compressWithPasswordOptions", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_extractWithPassword(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    archive_str: JString,
    dest_str: JString,
    password_bytes: JByteArray,
) -> jint {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let dest = PathBuf::from(read_string(env, &dest_str)?);
            let password = read_password(env, &password_bytes)?;
            let pw = password_str(&password)?;
            let format = format::detect(&archive)?;
            backend::extract_with_password(&archive, &dest, format, &Limits::default(), pw)
        }));
        finish_int(env, "extractWithPassword", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_listArchiveDetailedWithPassword<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    archive_str: JString<'local>,
    password_bytes: JByteArray<'local>,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<String> {
            let _guard = TaskGuard::ephemeral();
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let password = read_password(env, &password_bytes)?;
            let pw = password_str(&password)?;
            let format = format::detect(&archive)?;
            backend::list_detailed_with_password(&archive, format, pw)
                .and_then(|listing| preview_to_json(&listing))
        }));
        match outcome {
            Ok(Ok(json)) => match env.new_string(json) {
                Ok(s) => s,
                Err(e) => {
                    throw(env, format!("listArchiveDetailedWithPassword failed: {e}"));
                    JString::default()
                }
            },
            Ok(Err(e)) => {
                throw(env, format!("listArchiveDetailedWithPassword failed: {e}"));
                JString::default()
            }
            Err(_) => {
                throw(
                    env,
                    "listArchiveDetailedWithPassword failed: internal panic",
                );
                JString::default()
            }
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_testArchiveWithPassword<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
    archive_str: JString<'local>,
    password_bytes: JByteArray<'local>,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<String> {
            let _guard = TaskGuard::for_id(task_id);
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let password = read_password(env, &password_bytes)?;
            let pw = password_str(&password)?;
            let format = format::detect(&archive)?;
            match backend::test_archive_with_password(&archive, format, &Limits::default(), pw) {
                Ok(report) => test_report_to_json(&report),
                Err(ArchiveError::PasswordRequired(_)) => password_required_json(),
                Err(e) => Err(e),
            }
        }));
        match outcome {
            Ok(Ok(json)) => match env.new_string(json) {
                Ok(s) => s,
                Err(e) => {
                    throw(env, format!("testArchiveWithPassword failed: {e}"));
                    JString::default()
                }
            },
            Ok(Err(e)) => {
                throw(env, format!("testArchiveWithPassword failed: {e}"));
                JString::default()
            }
            Err(_) => {
                throw(env, "testArchiveWithPassword failed: internal panic");
                JString::default()
            }
        }
    })
}

fn test_report_to_json(report: &crate::backend::TestReport) -> Result<String> {
    let dto = TestReportDto {
        ok: report.ok(),
        entries: report.entries,
        total_size: report.total_size,
        failures: report
            .failures
            .iter()
            .map(|f| TestFailureDto {
                name: &f.name,
                reason: &f.reason,
            })
            .collect(),
        password_required: report.password_required,
    };
    serde_json::to_string(&dto).map_err(ArchiveError::backend)
}

fn password_required_json() -> Result<String> {
    let dto = TestReportDto {
        ok: false,
        entries: 0,
        total_size: 0,
        failures: Vec::new(),
        password_required: true,
    };
    serde_json::to_string(&dto).map_err(ArchiveError::backend)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_testArchive<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
    archive_str: JString<'local>,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<String> {
            let _guard = TaskGuard::for_id(task_id);
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let format = format::detect(&archive)?;
            match backend::test_archive(&archive, format, &Limits::default()) {
                Ok(report) => test_report_to_json(&report),
                Err(ArchiveError::PasswordRequired(_)) => password_required_json(),
                Err(e) => Err(e),
            }
        }));
        match outcome {
            Ok(Ok(json)) => match env.new_string(json) {
                Ok(s) => s,
                Err(e) => {
                    throw(env, format!("testArchive failed: {e}"));
                    JString::default()
                }
            },
            Ok(Err(e)) => {
                throw(env, format!("testArchive failed: {e}"));
                JString::default()
            }
            Err(_) => {
                throw(env, "testArchive failed: internal panic");
                JString::default()
            }
        }
    })
}

// ---------------------------------------------------------------------------
// File-descriptor variants.
//
// Archives living in protected directories (app-private /data/data,
// Android/data) or SAF/Shizuku/Nightzuku handles cannot be re-opened by path
// or `/proc/self/fd/<N>` (SELinux/DAC EACCES). Instead, Rust duplicates the
// caller-owned raw fd via `BorrowedFd::try_clone_to_owned()` -> `File::from`
// (so Kotlin keeps ownership of its fd), seeks to 0 and passes the `File`
// directly to `Read + Seek` backends (`zip`, `tar`, `sevenz`, `single`).
// Non-seekable streams (pipes/sockets) and RAR archives are spooled into a
// size/cancel-guarded `tempfile::NamedTempFile` removed automatically on drop.
// ---------------------------------------------------------------------------

fn do_extract_fd(
    fd: jint,
    dest: &Path,
    password: Option<&str>,
    name_hint: Option<&str>,
) -> Result<()> {
    backend::extract_from_fd(fd, dest, &Limits::default(), password, name_hint)
}

fn do_preview_fd(fd: jint, password: Option<&str>, name_hint: Option<&str>) -> Result<String> {
    let listing = backend::list_detailed_from_fd(fd, password, name_hint)?;
    preview_to_json(&listing)
}

fn do_test_fd(fd: jint, password: Option<&str>, name_hint: Option<&str>) -> Result<String> {
    match backend::test_archive_from_fd(fd, &Limits::default(), password, name_hint) {
        Ok(r) => test_report_to_json(&r),
        Err(ArchiveError::PasswordRequired(_)) => password_required_json(),
        Err(e) => Err(e),
    }
}

fn do_search_fd(
    fd: jint,
    needle: &str,
    case_sensitive: bool,
    password: Option<&str>,
    max_bytes: u64,
    name_hint: Option<&str>,
) -> Result<String> {
    let matches = backend::search_content_from_fd(
        fd,
        needle,
        case_sensitive,
        password,
        max_bytes,
        name_hint,
    )?;
    search_to_json(&matches)
}

#[derive(Serialize)]
struct SearchMatchDto<'a> {
    name: &'a str,
    line: u64,
    snippet: &'a str,
}

#[derive(Serialize)]
struct SearchResultDto<'a> {
    matches: Vec<SearchMatchDto<'a>>,
}

fn search_to_json(matches: &[crate::content_search::ContentMatch]) -> Result<String> {
    let dto = SearchResultDto {
        matches: matches
            .iter()
            .map(|m| SearchMatchDto {
                name: &m.name,
                line: m.line,
                snippet: &m.snippet,
            })
            .collect(),
    };
    serde_json::to_string(&dto).map_err(ArchiveError::backend)
}

fn do_search(
    archive: &Path,
    needle: &str,
    case_sensitive: bool,
    password: Option<&str>,
    max_bytes: u64,
    name_hint: Option<&str>,
) -> Result<String> {
    let format = format::detect_with_name(archive, name_hint)?;
    let matches =
        backend::search_content(archive, format, needle, case_sensitive, password, max_bytes)?;
    search_to_json(&matches)
}

fn do_set_entry_meta(
    archive: &Path,
    name: &str,
    modified_millis: Option<u64>,
    mode: Option<u32>,
    password: Option<&str>,
) -> Result<()> {
    let format = format::detect(archive)?;
    backend::set_entry_meta(archive, format, name, modified_millis, mode, password)
}

/// Shared JNI string-result finisher so fd and path variants throw identical
/// `RuntimeException` shapes with only the `op` label differing.
pub(crate) fn finish_json_string<'local>(
    env: &mut Env<'local>,
    op: &str,
    outcome: std::thread::Result<Result<String>>,
) -> JString<'local> {
    match outcome {
        Ok(Ok(json)) => match env.new_string(json) {
            Ok(s) => s,
            Err(e) => {
                throw(env, format!("{op} failed: {e}"));
                JString::default()
            }
        },
        Ok(Err(e)) => {
            throw(env, format!("{op} failed: {e}"));
            JString::default()
        }
        Err(_) => {
            throw(env, format!("{op} failed: internal panic"));
            JString::default()
        }
    }
}

/// `extractFd(taskId: Long, fd: Int, destDir: String, nameHint: String): Int`
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_extractFd(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    fd: jint,
    dest_str: JString,
    name_hint_str: JString,
) -> jint {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let dest = PathBuf::from(read_string(env, &dest_str)?);
            let name_hint = read_optional_string(env, &name_hint_str)?;
            do_extract_fd(fd, &dest, None, name_hint.as_deref())
        }));
        finish_int(env, "extractFd", outcome)
    })
}

/// `extractWithPasswordFd(taskId: Long, fd: Int, destDir: String, password: ByteArray, nameHint: String): Int`
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_extractWithPasswordFd(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    fd: jint,
    dest_str: JString,
    password_bytes: JByteArray,
    name_hint_str: JString,
) -> jint {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let dest = PathBuf::from(read_string(env, &dest_str)?);
            let password = read_password(env, &password_bytes)?;
            let pw = password_str(&password)?;
            let name_hint = read_optional_string(env, &name_hint_str)?;
            do_extract_fd(fd, &dest, Some(pw), name_hint.as_deref())
        }));
        finish_int(env, "extractWithPasswordFd", outcome)
    })
}

/// `listArchiveDetailedFd(fd: Int, nameHint: String): String` (JSON preview)
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_listArchiveDetailedFd<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    name_hint_str: JString<'local>,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<String> {
            let _guard = TaskGuard::ephemeral();
            let name_hint = read_optional_string(env, &name_hint_str)?;
            do_preview_fd(fd, None, name_hint.as_deref())
        }));
        finish_json_string(env, "listArchiveDetailedFd", outcome)
    })
}

/// `listArchiveDetailedWithPasswordFd(fd: Int, password: ByteArray, nameHint: String): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_listArchiveDetailedWithPasswordFd<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    password_bytes: JByteArray<'local>,
    name_hint_str: JString<'local>,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<String> {
            let _guard = TaskGuard::ephemeral();
            let password = read_password(env, &password_bytes)?;
            let pw = password_str(&password)?;
            let name_hint = read_optional_string(env, &name_hint_str)?;
            do_preview_fd(fd, Some(pw), name_hint.as_deref())
        }));
        finish_json_string(env, "listArchiveDetailedWithPasswordFd", outcome)
    })
}

/// `testArchiveFd(taskId: Long, fd: Int, nameHint: String): String` (JSON report)
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_testArchiveFd<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
    fd: jint,
    name_hint_str: JString<'local>,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<String> {
            let _guard = TaskGuard::for_id(task_id);
            let name_hint = read_optional_string(env, &name_hint_str)?;
            do_test_fd(fd, None, name_hint.as_deref())
        }));
        finish_json_string(env, "testArchiveFd", outcome)
    })
}

/// `testArchiveWithPasswordFd(taskId: Long, fd: Int, password: ByteArray, nameHint: String): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_testArchiveWithPasswordFd<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
    fd: jint,
    password_bytes: JByteArray<'local>,
    name_hint_str: JString<'local>,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<String> {
            let _guard = TaskGuard::for_id(task_id);
            let password = read_password(env, &password_bytes)?;
            let pw = password_str(&password)?;
            let name_hint = read_optional_string(env, &name_hint_str)?;
            do_test_fd(fd, Some(pw), name_hint.as_deref())
        }));
        finish_json_string(env, "testArchiveWithPasswordFd", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_searchArchiveContent<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    archive_str: JString<'local>,
    needle_str: JString<'local>,
    case_sensitive: jboolean,
    max_bytes: jlong,
    password_bytes: JByteArray<'local>,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<String> {
            let _guard = TaskGuard::ephemeral();
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let needle = read_string(env, &needle_str)?;
            let password = read_password(env, &password_bytes)?;
            let pw = if password.0.is_empty() {
                None
            } else {
                Some(password_str(&password)?)
            };
            do_search(
                &archive,
                &needle,
                case_sensitive,
                pw,
                max_bytes.max(0) as u64,
                None,
            )
        }));
        finish_json_string(env, "searchArchiveContent", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_searchArchiveContentFd<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    needle_str: JString<'local>,
    case_sensitive: jboolean,
    max_bytes: jlong,
    password_bytes: JByteArray<'local>,
    name_hint_str: JString<'local>,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<String> {
            let _guard = TaskGuard::ephemeral();
            let needle = read_string(env, &needle_str)?;
            let password = read_password(env, &password_bytes)?;
            let pw = if password.0.is_empty() {
                None
            } else {
                Some(password_str(&password)?)
            };
            let name_hint = read_optional_string(env, &name_hint_str)?;
            do_search_fd(
                fd,
                &needle,
                case_sensitive,
                pw,
                max_bytes.max(0) as u64,
                name_hint.as_deref(),
            )
        }));
        finish_json_string(env, "searchArchiveContentFd", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_deleteArchiveEntries(
    env: EnvUnowned,
    _class: JClass,
    archive_str: JString,
    names_array: JObjectArray,
) {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::ephemeral();
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let names = read_strings(env, &names_array)?;
            let format = format::detect(&archive)?;
            backend::delete_entries(&archive, format, &names)
        }));
        finish_void(env, "deleteArchiveEntries", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_deleteArchiveEntriesWithPassword(
    env: EnvUnowned,
    _class: JClass,
    archive_str: JString,
    names_array: JObjectArray,
    password_bytes: JByteArray,
) {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::ephemeral();
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let names = read_strings(env, &names_array)?;
            let password = read_password(env, &password_bytes)?;
            let format = format::detect(&archive)?;
            backend::delete_entries_with_password(&archive, format, &names, &password.0)
        }));
        finish_void(env, "deleteArchiveEntriesWithPassword", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_renameArchiveEntry(
    env: EnvUnowned,
    _class: JClass,
    archive_str: JString,
    from_str: JString,
    to_str: JString,
) {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::ephemeral();
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let from = read_string(env, &from_str)?;
            let to = read_string(env, &to_str)?;
            let format = format::detect(&archive)?;
            backend::rename_entry(&archive, format, &from, &to)
        }));
        finish_void(env, "renameArchiveEntry", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_renameArchiveEntryWithPassword(
    env: EnvUnowned,
    _class: JClass,
    archive_str: JString,
    from_str: JString,
    to_str: JString,
    password_bytes: JByteArray,
) {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::ephemeral();
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let from = read_string(env, &from_str)?;
            let to = read_string(env, &to_str)?;
            let password = read_password(env, &password_bytes)?;
            let format = format::detect(&archive)?;
            backend::rename_entry_with_password(&archive, format, &from, &to, &password.0)
        }));
        finish_void(env, "renameArchiveEntryWithPassword", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_addFilesToArchive(
    env: EnvUnowned,
    _class: JClass,
    archive_str: JString,
    src_array: JObjectArray,
    dest_str: JString,
) {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::ephemeral();
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let sources = read_sources(env, &src_array)?;
            let dest_dir = read_string(env, &dest_str)?;
            let format = format::detect(&archive)?;
            backend::add_files(&archive, format, &sources, &dest_dir)
        }));
        finish_void(env, "addFilesToArchive", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_addFilesToArchiveWithPassword(
    env: EnvUnowned,
    _class: JClass,
    archive_str: JString,
    src_array: JObjectArray,
    dest_str: JString,
    password_bytes: JByteArray,
) {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::ephemeral();
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let sources = read_sources(env, &src_array)?;
            let dest_dir = read_string(env, &dest_str)?;
            let password = read_password(env, &password_bytes)?;
            let format = format::detect(&archive)?;
            backend::add_files_with_password(&archive, format, &sources, &dest_dir, &password.0)
        }));
        finish_void(env, "addFilesToArchiveWithPassword", outcome)
    })
}

fn meta_args(
    modified_millis: jlong,
    mode: jint,
    password: &str,
) -> (Option<u64>, Option<u32>, Option<&str>) {
    let modified = if modified_millis < 0 {
        None
    } else {
        Some(modified_millis as u64)
    };
    let mode = if mode < 0 { None } else { Some(mode as u32) };
    let pw = if password.is_empty() {
        None
    } else {
        Some(password)
    };
    (modified, mode, pw)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_setArchiveEntryMeta(
    env: EnvUnowned,
    _class: JClass,
    archive_str: JString,
    name_str: JString,
    modified_millis: jlong,
    mode: jint,
    password_bytes: JByteArray,
) {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::ephemeral();
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let name = read_string(env, &name_str)?;
            let password = read_password(env, &password_bytes)?;
            let pw_str = password_str(&password)?;
            let (modified, mode, pw) = meta_args(modified_millis, mode, pw_str);
            do_set_entry_meta(&archive, &name, modified, mode, pw)
        }));
        finish_void(env, "setArchiveEntryMeta", outcome)
    })
}

/// `compressWithFullOptions(taskId: Long, srcPaths: Array<String>, destPath: String, level: Int, password: ByteArray, encryptHeader: Boolean, splitSizeBytes: Long): Int`
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_compressWithFullOptions(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    src_array: JObjectArray,
    dest_str: JString,
    level: jint,
    password_bytes: JByteArray,
    encrypt_header: jboolean,
    split_size_bytes: jlong,
) -> jint {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let sources = read_sources(env, &src_array)?;
            let dest = PathBuf::from(read_string(env, &dest_str)?);
            let password = if password_bytes.is_null() {
                WipedBytes(Vec::new())
            } else {
                read_password(env, &password_bytes)?
            };
            let pw = password_str(&password)?;
            let format = format::format_for_destination(&dest)?;
            let opts = compression_options_full(level, encrypt_header, split_size_bytes);
            backend::compress_with_password(&sources, &dest, format, &Limits::default(), pw, &opts)
        }));
        finish_int(env, "compressWithFullOptions", outcome)
    })
}

/// `extractWithLimits(archivePath: String, destDir: String, password: ByteArray, taskId: Long, relaxLimits: Boolean): Int`
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_extractWithLimits(
    env: EnvUnowned,
    _class: JClass,
    archive_str: JString,
    dest_str: JString,
    password_bytes: JByteArray,
    task_id: jlong,
    relax_limits: jboolean,
) -> jint {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let dest = PathBuf::from(read_string(env, &dest_str)?);
            let password = if password_bytes.is_null() {
                WipedBytes(Vec::new())
            } else {
                read_password(env, &password_bytes)?
            };
            let pw = password_str(&password)?;
            let format = format::detect(&archive)?;
            let limits = if relax_limits {
                Limits::relaxed()
            } else {
                Limits::default()
            };
            backend::extract_with_password(&archive, &dest, format, &limits, pw)
        }));
        finish_int(env, "extractWithLimits", outcome)
    })
}

fn do_delete_entries(archive: &Path, names: &[String], password: &[u8]) -> Result<()> {
    let format = format::detect(archive)?;
    if password.is_empty() {
        backend::delete_entries(archive, format, names)
    } else {
        backend::delete_entries_with_password(archive, format, names, password)
    }
}

fn do_rename_entry(archive: &Path, from: &str, to: &str, password: &[u8]) -> Result<()> {
    let format = format::detect(archive)?;
    if password.is_empty() {
        backend::rename_entry(archive, format, from, to)
    } else {
        backend::rename_entry_with_password(archive, format, from, to, password)
    }
}

fn do_add_files(
    archive: &Path,
    sources: &[PathBuf],
    dest_dir: &str,
    password: &[u8],
) -> Result<()> {
    let format = format::detect(archive)?;
    if password.is_empty() {
        backend::add_files(archive, format, sources, dest_dir)
    } else {
        backend::add_files_with_password(archive, format, sources, dest_dir, password)
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_deleteArchiveEntriesWithTask(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    archive_str: JString,
    names_array: JObjectArray,
    password_bytes: JByteArray,
) {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let names = read_strings(env, &names_array)?;
            let password = if password_bytes.is_null() {
                WipedBytes(Vec::new())
            } else {
                read_password(env, &password_bytes)?
            };
            do_delete_entries(&archive, &names, &password.0)
        }));
        finish_void(env, "deleteArchiveEntriesWithTask", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_renameArchiveEntryWithTask(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    archive_str: JString,
    from_str: JString,
    to_str: JString,
    password_bytes: JByteArray,
) {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let from = read_string(env, &from_str)?;
            let to = read_string(env, &to_str)?;
            let password = if password_bytes.is_null() {
                WipedBytes(Vec::new())
            } else {
                read_password(env, &password_bytes)?
            };
            do_rename_entry(&archive, &from, &to, &password.0)
        }));
        finish_void(env, "renameArchiveEntryWithTask", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_addFilesToArchiveWithTask(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    archive_str: JString,
    src_array: JObjectArray,
    dest_str: JString,
    password_bytes: JByteArray,
) {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let sources = read_sources(env, &src_array)?;
            let dest_dir = read_string(env, &dest_str)?;
            let password = if password_bytes.is_null() {
                WipedBytes(Vec::new())
            } else {
                read_password(env, &password_bytes)?
            };
            do_add_files(&archive, &sources, &dest_dir, &password.0)
        }));
        finish_void(env, "addFilesToArchiveWithTask", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_setArchiveEntryMetaWithTask(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    archive_str: JString,
    name_str: JString,
    modified_millis: jlong,
    mode: jint,
    password_bytes: JByteArray,
) {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let name = read_string(env, &name_str)?;
            let password = if password_bytes.is_null() {
                WipedBytes(Vec::new())
            } else {
                read_password(env, &password_bytes)?
            };
            let pw_str = password_str(&password)?;
            let (modified, mode, pw) = meta_args(modified_millis, mode, pw_str);
            do_set_entry_meta(&archive, &name, modified, mode, pw)
        }));
        finish_void(env, "setArchiveEntryMetaWithTask", outcome)
    })
}

fn finish_byte_array<'local>(
    env: &mut Env<'local>,
    op: &str,
    outcome: std::thread::Result<Result<WipedBytes>>,
) -> JByteArray<'local> {
    match outcome {
        Ok(Ok(bytes)) => match env.byte_array_from_slice(&bytes.0) {
            Ok(arr) => arr,
            Err(e) => {
                throw(env, format!("{op} failed: {e}"));
                JByteArray::default()
            }
        },
        Ok(Err(e)) => {
            throw(env, format!("{op} failed: {e}"));
            JByteArray::default()
        }
        Err(_) => {
            throw(env, format!("{op} failed: internal panic"));
            JByteArray::default()
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_readArchiveEntryBytes<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
    archive_str: JString<'local>,
    entry_str: JString<'local>,
    password_bytes: JByteArray<'local>,
    max_bytes: jlong,
) -> JByteArray<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<WipedBytes> {
            let _guard = TaskGuard::for_id(task_id);
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let entry_name = read_string(env, &entry_str)?;
            let password = if password_bytes.is_null() {
                WipedBytes(Vec::new())
            } else {
                read_password(env, &password_bytes)?
            };
            let format = format::detect(&archive)?;
            let cap = if max_bytes <= 0 {
                16 * 1024 * 1024
            } else {
                max_bytes as u64
            };
            let bytes = backend::read_entry_bytes(&archive, format, &entry_name, &password.0, cap)?;
            Ok(WipedBytes(bytes))
        }));
        finish_byte_array(env, "readArchiveEntryBytes", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_readArchiveEntryBytesFd<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
    fd: jint,
    entry_str: JString<'local>,
    password_bytes: JByteArray<'local>,
    max_bytes: jlong,
    name_hint: JString<'local>,
) -> JByteArray<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<WipedBytes> {
            let _guard = TaskGuard::for_id(task_id);
            let entry_name = read_string(env, &entry_str)?;
            let password = if password_bytes.is_null() {
                WipedBytes(Vec::new())
            } else {
                read_password(env, &password_bytes)?
            };
            let hint = read_optional_string(env, &name_hint)?;
            let cap = if max_bytes <= 0 {
                16 * 1024 * 1024
            } else {
                max_bytes as u64
            };
            let bytes = backend::read_entry_bytes_from_fd(
                fd,
                &entry_name,
                &password.0,
                cap,
                hint.as_deref(),
            )?;
            Ok(WipedBytes(bytes))
        }));
        finish_byte_array(env, "readArchiveEntryBytesFd", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_updateArchiveEntryBytes(
    env: EnvUnowned,
    _class: JClass,
    task_id: jlong,
    archive_str: JString,
    entry_str: JString,
    content_bytes: JByteArray,
    password_bytes: JByteArray,
) {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let archive = PathBuf::from(read_string(env, &archive_str)?);
            let entry_name = read_string(env, &entry_str)?;
            let content = read_content_bytes(env, &content_bytes)?;
            let password = if password_bytes.is_null() {
                WipedBytes(Vec::new())
            } else {
                read_password(env, &password_bytes)?
            };
            let format = format::detect(&archive)?;
            backend::update_entry_bytes_with_password(
                &archive,
                format,
                &entry_name,
                &content.0,
                &password.0,
            )
        }));
        finish_void(env, "updateArchiveEntryBytes", outcome)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_takeLastArchiveEditNotice<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(backend::sevenz::take_last_kdf_notice));
        match outcome {
            Ok(Some(notice)) => env.new_string(notice).unwrap_or_default(),
            _ => JString::default(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_takeArchiveEditNoticeForTask<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| {
            backend::sevenz::take_kdf_notice_for_task(task_id)
        }));
        match outcome {
            Ok(Some(notice)) => env.new_string(notice).unwrap_or_default(),
            _ => JString::default(),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceInspectJson<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    archive_path: JString<'local>,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let path = match read_string(env, &archive_path) {
            Ok(p) => p,
            Err(e) => {
                throw(env, e.to_string());
                return JString::default();
            }
        };
        let outcome = catch_unwind(AssertUnwindSafe(|| {
            let plan = crate::lowspace::inspect_lowspace(
                Path::new(&path),
                &crate::lowspace::LowSpaceLimits::default(),
            );
            serde_json::to_string(&plan).unwrap_or_else(|_| "{}".into())
        }));
        match outcome {
            Ok(json) => env.new_string(json).unwrap_or_default(),
            Err(_) => {
                throw(env, "lowspaceInspectJson failed: internal panic");
                JString::default()
            }
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceExtractJson<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    archive_path: JString<'local>,
    dest_dir: JString<'local>,
    journal_dir: JString<'local>,
    password: JByteArray<'local>,
    delete_after: jboolean,
    require_punch_hole: jboolean,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let archive = match read_string(env, &archive_path) {
            Ok(p) => p,
            Err(e) => {
                throw(env, e.to_string());
                return JString::default();
            }
        };
        let dest = match read_string(env, &dest_dir) {
            Ok(p) => p,
            Err(e) => {
                throw(env, e.to_string());
                return JString::default();
            }
        };
        let jdir = match read_optional_string(env, &journal_dir) {
            Ok(value) => value,
            Err(e) => {
                throw(env, e.to_string());
                return JString::default();
            }
        };
        let pw_bytes = if password.is_null() {
            None
        } else {
            match read_password(env, &password) {
                Ok(value) => Some(value),
                Err(e) => {
                    throw(env, e.to_string());
                    return JString::default();
                }
            }
        };
        let limits = crate::lowspace::LowSpaceLimits {
            require_punch_hole,
            ..Default::default()
        };
        let outcome = catch_unwind(AssertUnwindSafe(|| {
            let res = crate::lowspace::extract_lowspace_auto(
                Path::new(&archive),
                Path::new(&dest),
                jdir.as_deref().map(Path::new),
                pw_bytes
                    .as_ref()
                    .map(|p| p.0.as_slice())
                    .filter(|p| !p.is_empty()),
                delete_after,
                &limits,
            );
            match res {
                Ok(summary) => serde_json::json!({ "ok": true, "summary": summary }).to_string(),
                Err(fail) => {
                    serde_json::json!({ "ok": false, "failure": fail, "message": fail.to_string() })
                        .to_string()
                }
            }
        }));
        match outcome {
            Ok(json) => env.new_string(json).unwrap_or_default(),
            Err(_) => {
                throw(env, "lowspaceExtractJson failed: internal panic");
                JString::default()
            }
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceSevenZLayout<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    start: JByteArray<'local>,
    tail: JByteArray<'local>,
    offset: jlong,
) -> JString<'local> {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let start = read_content_bytes(env, &start).ok()?;
            let tail = read_content_bytes(env, &tail).ok()?;
            let layout = crate::backend::sevenz::molt_sevenz_layout(
                &start.0,
                &tail.0,
                offset.try_into().ok()?,
            )?;
            env.new_string(layout).ok()
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    })
}

const MOLT_CHUNK: usize = 64 * 1024;

struct MoltInput<'env, 'local> {
    env: &'env mut Env<'local>,
    source: jni::objects::JObject<'local>,
    array: JByteArray<'local>,
    scratch: Vec<i8>,
}

impl std::io::Read for MoltInput<'_, '_> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        use jni::{JValue, jni_sig, jni_str};
        let len = buf.len().min(MOLT_CHUNK);
        let count = self
            .env
            .call_method(
                &self.source,
                jni_str!("read"),
                jni_sig!("([BII)I"),
                &[
                    JValue::Object(&self.array),
                    JValue::Int(0),
                    JValue::Int(len as i32),
                ],
            )
            .and_then(|value| value.i())
            .map_err(std::io::Error::other)?;
        if count == -1 {
            return Ok(0);
        }
        if count <= 0 || count as usize > len {
            return Err(std::io::ErrorKind::InvalidData.into());
        }
        let bytes = &mut self.scratch[..count as usize];
        self.array
            .get_region(self.env, 0, bytes)
            .map_err(std::io::Error::other)?;
        for (dst, src) in buf.iter_mut().zip(bytes) {
            *dst = *src as u8;
        }
        Ok(count as usize)
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceStreamLzma2<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    source: jni::objects::JObject<'local>,
    sink: jni::objects::JObject<'local>,
    dictionary: jint,
    size: jlong,
) -> jboolean {
    if !(4096..=32 * 1024 * 1024).contains(&dictionary) {
        return false;
    }
    stream_codec(env, source, sink, dictionary, 0, size)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceStreamCodec<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    source: jni::objects::JObject<'local>,
    sink: jni::objects::JObject<'local>,
    codec: jint,
    size: jlong,
) -> jboolean {
    stream_codec(env, source, sink, codec, 0, size)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceStreamFilteredCodec<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    source: jni::objects::JObject<'local>,
    sink: jni::objects::JObject<'local>,
    codec: jint,
    filter: jint,
    size: jlong,
) -> jboolean {
    stream_codec(env, source, sink, codec, filter, size)
}

fn stream_codec<'local>(
    env: EnvUnowned<'local>,
    source: jni::objects::JObject<'local>,
    sink: jni::objects::JObject<'local>,
    codec: jint,
    filter: jint,
    size: jlong,
) -> jboolean {
    use std::io::BufReader;
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            if size < 0 {
                return None;
            }
            let input = MoltInput {
                array: env.new_byte_array(MOLT_CHUNK).ok()?,
                source,
                env,
                scratch: vec![0; MOLT_CHUNK],
            };
            let reader = BufReader::with_capacity(MOLT_CHUNK, input);
            match codec {
                -1 => pump_filtered(
                    flate2::bufread::DeflateDecoder::new(reader),
                    |d| d.get_mut(),
                    sink,
                    size,
                    filter,
                ),
                -2 => pump_filtered(
                    bzip2::bufread::BzDecoder::new(reader),
                    |d| d.get_mut(),
                    sink,
                    size,
                    filter,
                ),
                -3 => {
                    let mut decoder = zstd::stream::read::Decoder::with_buffer(reader)
                        .ok()?
                        .single_frame();
                    decoder.window_log_max(25).ok()?;
                    pump_filtered(decoder, |d| d.get_mut(), sink, size, filter)
                }
                4096..=33_554_432 => pump_filtered(
                    lzma_rust2::Lzma2Reader::new(reader, codec as u32, None),
                    |d| d.inner_mut(),
                    sink,
                    size,
                    filter,
                ),
                _ => None,
            }
        }))
        .ok()
        .flatten()
        .is_some()
    })
}

fn pump_filtered<'env, 'local: 'env, D: std::io::Read>(
    decoder: D,
    reader: impl Fn(&mut D) -> &mut std::io::BufReader<MoltInput<'env, 'local>>,
    sink: jni::objects::JObject<'local>,
    size: i64,
    filter: i32,
) -> Option<()> {
    use lzma_rust2::filter::{bcj::BcjReader, delta::DeltaReader};
    match filter {
        0 => pump_decoder(decoder, reader, sink, size),
        1..=256 => pump_decoder(
            DeltaReader::new(decoder, filter as usize),
            |d| reader(d.inner_mut()),
            sink,
            size,
        ),
        -4..=-1 => {
            let filtered = match filter {
                -1 => BcjReader::new_x86(decoder, 0),
                -2 => BcjReader::new_arm(decoder, 0),
                -3 => BcjReader::new_arm_thumb(decoder, 0),
                _ => BcjReader::new_arm64(decoder, 0),
            };
            pump_decoder(filtered, |d| reader(d.inner_mut()), sink, size)
        }
        _ => None,
    }
}

fn pump_decoder<'env, 'local: 'env, D: std::io::Read>(
    mut decoder: D,
    reader: impl Fn(&mut D) -> &mut std::io::BufReader<MoltInput<'env, 'local>>,
    sink: jni::objects::JObject<'local>,
    mut remaining: i64,
) -> Option<()> {
    use jni::{JValue, jni_sig, jni_str};
    let mut output = WipedBytes(vec![0; MOLT_CHUNK]);
    loop {
        let count = decoder.read(&mut output.0).ok()?;
        if count == 0 {
            return (remaining == 0 && reader(&mut decoder).buffer().is_empty()).then_some(());
        }
        remaining -= count as i64;
        if remaining < 0 {
            return None;
        }
        let io = reader(&mut decoder).get_mut();
        let bytes = &mut io.scratch[..count];
        for (dst, src) in bytes.iter_mut().zip(&output.0) {
            *dst = *src as i8;
        }
        io.array.set_region(io.env, 0, bytes).ok()?;
        io.env
            .call_method(
                &sink,
                jni_str!("write"),
                jni_sig!("([BII)V"),
                &[
                    JValue::Object(&io.array),
                    JValue::Int(0),
                    JValue::Int(count as i32),
                ],
            )
            .ok()?;
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceDecodeSevenZ<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    frame: JByteArray<'local>,
    size: jint,
    password: JByteArray<'local>,
) -> JByteArray<'local> {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let frame = read_content_bytes(env, &frame).ok()?;
            let password = read_password(env, &password).ok()?;
            let decoded = WipedBytes(crate::backend::sevenz::decode_molt_sevenz(
                frame.0.clone(),
                size.try_into().ok()?,
                password_str(&password).ok()?,
            )?);
            env.byte_array_from_slice(&decoded.0).ok()
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceDecodeTar<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    block: JByteArray<'local>,
    codec: jint,
) -> JByteArray<'local> {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let input = read_content_bytes(env, &block).ok()?;
            let output = WipedBytes(backend::tar::decode_molt_tar(&input.0, codec)?);
            env.byte_array_from_slice(&output.0).ok()
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceStreamRar<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    block: JByteArray<'local>,
    size: jlong,
    legacy: jboolean,
    sink: jni::objects::JObject<'local>,
) -> jboolean {
    use jni::{JValue, jni_sig, jni_str};
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let size = u64::try_from(size).ok()?;
            let input = read_content_bytes(env, &block).ok()?;
            let array = env.new_byte_array(MOLT_CHUNK).ok()?;
            let mut scratch = vec![0i8; MOLT_CHUNK];
            crate::backend::rar::stream_molt_rar(&input.0, size, legacy, |bytes| {
                let chunk = scratch.get_mut(..bytes.len())?;
                for (out, b) in chunk.iter_mut().zip(bytes) {
                    *out = *b as i8;
                }
                array.set_region(env, 0, chunk).ok()?;
                env.call_method(
                    &sink,
                    jni_str!("write"),
                    jni_sig!("([BII)V"),
                    &[
                        JValue::Object(&array),
                        JValue::Int(0),
                        JValue::Int(chunk.len() as i32),
                    ],
                )
                .ok()?;
                Some(())
            })
        }))
        .ok()
        .flatten()
        .is_some()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceDecodeRar5<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    block: JByteArray<'local>,
    size: jint,
    password: JByteArray<'local>,
) -> JByteArray<'local> {
    decode_rar_block(env, block, size, password, false)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceDecodeRar4<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    block: JByteArray<'local>,
    size: jint,
    password: JByteArray<'local>,
) -> JByteArray<'local> {
    decode_rar_block(env, block, size, password, true)
}

fn decode_rar_block<'local>(
    env: EnvUnowned<'local>,
    block: JByteArray<'local>,
    size: jint,
    password: JByteArray<'local>,
    legacy: bool,
) -> JByteArray<'local> {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let input = read_content_bytes(env, &block).ok()?;
            let password = read_password(env, &password).ok()?;
            let output = WipedBytes(crate::backend::rar::decode_molt_rar(
                &input.0,
                size.try_into().ok()?,
                &password.0,
                legacy,
            )?);
            env.byte_array_from_slice(&output.0).ok()
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceDecodeRar29<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    packed: JByteArray<'local>,
    size: jint,
    crc: jlong,
) -> JByteArray<'local> {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let input = read_content_bytes(env, &packed).ok()?;
            let output = crate::backend::rar::decode_molt_member(
                &input.0,
                size.try_into().ok()?,
                crc.try_into().ok()?,
            )?;
            env.byte_array_from_slice(&output).ok()
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceRenameNoReplace<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    source_path: JString<'local>,
    output_path: JString<'local>,
) -> jint {
    with_safe_env(env, |env| {
        let (Ok(source), Ok(output)) = (
            read_string(env, &source_path),
            read_string(env, &output_path),
        ) else {
            return 3;
        };
        catch_unwind(AssertUnwindSafe(|| {
            crate::lowspace::rename_no_replace(Path::new(&source), Path::new(&output))
        }))
        .unwrap_or(3)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceRestoreZipJson<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    truncated_path: JString<'local>,
    tail_path: JString<'local>,
    output_path: JString<'local>,
    expected_tail_sha256: JString<'local>,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let truncated = match read_string(env, &truncated_path) {
            Ok(p) => p,
            Err(e) => {
                throw(env, e.to_string());
                return JString::default();
            }
        };
        let tail = match read_string(env, &tail_path) {
            Ok(p) => p,
            Err(e) => {
                throw(env, e.to_string());
                return JString::default();
            }
        };
        let output = match read_string(env, &output_path) {
            Ok(p) => p,
            Err(e) => {
                throw(env, e.to_string());
                return JString::default();
            }
        };
        let sha = read_optional_string(env, &expected_tail_sha256).unwrap_or(None);
        let outcome = catch_unwind(AssertUnwindSafe(|| {
            let res = crate::lowspace::restore_zip_from_tail(
                Path::new(&truncated),
                Path::new(&tail),
                Path::new(&output),
                sha.as_deref(),
            );
            match res {
                Ok(summary) => serde_json::json!({ "ok": true, "summary": summary }).to_string(),
                Err(fail) => {
                    serde_json::json!({ "ok": false, "failure": fail, "message": fail.to_string() })
                        .to_string()
                }
            }
        }));
        match outcome {
            Ok(json) => env.new_string(json).unwrap_or_default(),
            Err(_) => {
                throw(env, "lowspaceRestoreZipJson failed: internal panic");
                JString::default()
            }
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceSupportsPunchHole<
    'local,
>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    dir_path: JString<'local>,
) -> jboolean {
    let outcome = catch_unwind(AssertUnwindSafe(|| {
        env.with_env(|env| -> std::result::Result<jboolean, jni::errors::Error> {
            let dir = match read_string(env, &dir_path) {
                Ok(p) => p,
                Err(_) => return Ok(false),
            };
            Ok(crate::lowspace::supports_punch_hole(Path::new(&dir)))
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
    }));
    outcome.unwrap_or(false)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspacePunchHoleFd<
    'local,
>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    start: jlong,
    end: jlong,
    blksize: jlong,
) -> jlong {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::os::unix::io::FromRawFd;
        if fd < 0 || start < 0 || end <= start {
            return -1;
        }
        let outcome = catch_unwind(AssertUnwindSafe(|| {
            // SAFETY: dup creates an owned descriptor so the caller's ParcelFileDescriptor stays open.
            let duped = unsafe { libc::dup(fd) };
            if duped < 0 {
                return -1;
            }
            let file = unsafe { std::fs::File::from_raw_fd(duped) };
            let eff_blk = if blksize > 0 { blksize as u64 } else { 4096 };
            match crate::lowspace::punch_hole_aligned(&file, start as u64, end as u64, eff_blk) {
                Ok(punched) => i64::try_from(punched).unwrap_or(i64::MAX),
                Err(_) => -1,
            }
        }));
        outcome.unwrap_or(-1)
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = (fd, start, end, blksize);
        -1
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs::File;
    use std::io::Write;
    use tempfile::tempdir;
    use zip::write::SimpleFileOptions;
    use zip::{CompressionMethod, ZipWriter};

    #[test]
    fn classify_int_outcome_returns_code_cancelled_without_exception() {
        assert_eq!(classify_int_outcome("extract", Ok(Ok(()))), (CODE_OK, None));
        assert_eq!(
            classify_int_outcome("extract", Ok(Err(ArchiveError::Cancelled))),
            (CODE_CANCELLED, None)
        );
        let (code, msg) = classify_int_outcome("extract", Ok(Err(ArchiveError::invalid("bad"))));
        assert_eq!(code, -1);
        assert!(msg.as_deref().unwrap_or("").contains("extract failed"));
        let (panic_code, panic_msg) = classify_int_outcome("extract", Err(Box::new("boom")));
        assert_eq!(panic_code, -1);
        assert_eq!(panic_msg.as_deref(), Some("extract failed: internal panic"));
    }

    #[test]
    fn edit_ops_with_task_guard_observe_precancellation() {
        let dir = tempdir().unwrap();
        let archive = dir.path().join("sample.zip");
        {
            let f = File::create(&archive).unwrap();
            let mut w = ZipWriter::new(f);
            w.start_file(
                "a.txt",
                SimpleFileOptions::default().compression_method(CompressionMethod::Stored),
            )
            .unwrap();
            w.write_all(b"hello").unwrap();
            w.finish().unwrap();
        }
        let extra = dir.path().join("extra.txt");
        std::fs::write(&extra, b"world").unwrap();

        let tid_del = 920_001;
        crate::io_util::task_request_cancel(tid_del);
        {
            let _guard = TaskGuard::for_id(tid_del);
            let err = do_delete_entries(&archive, &["a.txt".to_string()], &[]).unwrap_err();
            assert!(matches!(err, ArchiveError::Cancelled));
        }

        let tid_ren = 920_002;
        crate::io_util::task_request_cancel(tid_ren);
        {
            let _guard = TaskGuard::for_id(tid_ren);
            let err = do_rename_entry(&archive, "a.txt", "b.txt", &[]).unwrap_err();
            assert!(matches!(err, ArchiveError::Cancelled));
        }

        let tid_add = 920_003;
        crate::io_util::task_request_cancel(tid_add);
        {
            let _guard = TaskGuard::for_id(tid_add);
            let err = do_add_files(&archive, std::slice::from_ref(&extra), "", &[]).unwrap_err();
            assert!(matches!(err, ArchiveError::Cancelled));
        }

        let tid_meta = 920_004;
        crate::io_util::task_request_cancel(tid_meta);
        {
            let _guard = TaskGuard::for_id(tid_meta);
            let err = do_set_entry_meta(
                &archive,
                "a.txt",
                Some(1_700_000_000_000),
                Some(0o644),
                None,
            )
            .unwrap_err();
            assert!(matches!(err, ArchiveError::Cancelled));
        }
    }
}
