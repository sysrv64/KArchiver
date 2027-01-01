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
use crate::backend::sevenz::molt_codec::MoltSevenZDecoder;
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

/// One-shot worker ABI. Input descriptors remain borrowed and read-only.
/// For transactions only, scratch is the owner's unlinked, empty staging file.
#[cfg(feature = "isolated-zip-inspection")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_runArchiveWorker<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    descriptors: jni::objects::JIntArray<'local>,
    hint: JString<'local>,
    password: JByteArray<'local>,
    operation: jint,
    argument: JString<'local>,
    limit: jlong,
    scratch: jint,
    output: jni::objects::JByteBuffer<'local>,
) -> jint {
    use backend::inspection as inspect;
    with_safe_env(env, |env| {
        let result = catch_unwind(AssertUnwindSafe(|| -> Result<usize> {
            let _guard = TaskGuard::ephemeral();
            let invalid = |_| ArchiveError::invalid("invalid worker request");
            let count = descriptors.len(env).map_err(invalid)?;
            if !(1..=inspect::MAX_PARTS).contains(&count)
                || password.len(env).map_err(invalid)? > inspect::MAX_PASSWORD_BYTES
                || limit < 0
            {
                return Err(ArchiveError::limit("worker arguments"));
            }
            let mut fds = vec![0; count];
            descriptors.get_region(env, 0, &mut fds).map_err(invalid)?;
            let hint = read_string(env, &hint)?;
            let pw = read_password(env, &password)?;
            let arg = read_string(env, &argument)?;
            let capacity = env.get_direct_buffer_capacity(&output).map_err(invalid)?;
            if !(1..=inspect::MAX_RESULT_BYTES).contains(&capacity)
                || env
                    .call_method(
                        &output,
                        jni::jni_str!("isReadOnly"),
                        jni::jni_sig!("()Z"),
                        &[],
                    )
                    .and_then(|v| v.z())
                    .map_err(invalid)?
            {
                return Err(ArchiveError::invalid("invalid worker mapping"));
            }
            let addr = env.get_direct_buffer_address(&output).map_err(invalid)?;
            // SAFETY: the worker owns the direct buffer exclusively for this call.
            let out = unsafe { std::slice::from_raw_parts_mut(addr, capacity) };
            match operation {
                0 => inspect::inspect_set(&fds, &hint, &pw.0, out),
                1 | 2 => inspect::inspect_operation_set(
                    &fds,
                    &hint,
                    &pw.0,
                    operation,
                    &arg,
                    limit as u64,
                    out,
                ),
                3 if pw.0.is_empty() => crate::sift::scan_isolated_set(
                    &fds,
                    &hint,
                    &arg,
                    &std::sync::atomic::AtomicBool::new(false),
                    out,
                ),
                4 | 5 if scratch >= 0 && (1..=1_i64 << 40).contains(&limit) => {
                    #[cfg(target_os = "android")]
                    {
                        // Fixed for the lifetime of this disposable process. Even
                        // unexpected seeks/writes cannot consume the reserve.
                        let cap = libc::rlimit {
                            rlim_cur: limit as _,
                            rlim_max: limit as _,
                        };
                        // SAFETY: valid rlimit struct, this worker never serves a second request.
                        if unsafe { libc::setrlimit(libc::RLIMIT_FSIZE, &cap) } != 0 {
                            return Err(ArchiveError::Io(std::io::Error::last_os_error()));
                        }
                    }
                    let action = if operation == 4 {
                        inspect::transaction::Operation::Extract
                    } else {
                        inspect::transaction::Operation::Edit
                    };
                    inspect::transaction::run(action, &fds, &hint, &pw.0, &arg, scratch, out)
                }
                _ => Err(ArchiveError::invalid("invalid worker operation")),
            }
        }));
        if env.exception_check() {
            env.exception_clear();
        }
        match result {
            Ok(Ok(n)) => n as jint,
            Ok(Err(e)) => inspect::status(&e),
            Err(_) => inspect::FAILED,
        }
    })
}

#[cfg(feature = "isolated-zip-inspection")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_publishIsolatedExtraction<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    task_id: jlong,
    fd: jint,
    dest: JString<'local>,
    sources: JObjectArray<'local>,
    names: JObjectArray<'local>,
    fields: JLongArray<'local>,
    selected: JObjectArray<'local>,
    replace: JObjectArray<'local>,
    relaxed: jboolean,
) -> jint {
    with_safe_env(env, |env| {
        let result = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
            let _guard = TaskGuard::for_id(task_id);
            let n = fields.len(env).map_err(ArchiveError::backend)?;
            if n > backend::inspection::MAX_ENTRIES * 2 {
                return Err(ArchiveError::limit("manifest size"));
            }
            let mut values = vec![0; n];
            fields
                .get_region(env, 0, &mut values)
                .map_err(ArchiveError::backend)?;
            backend::inspection::transaction::publish(
                fd,
                Path::new(&read_string(env, &dest)?),
                &read_sources(env, &sources)?,
                read_strings(env, &names)?,
                &values,
                &read_strings(env, &selected)?,
                &read_strings(env, &replace)?,
                relaxed,
            )
        }));
        finish_int(env, "publish isolated extraction", result)
    })
}

/// Bounded binary inspection result in the isolated worker's exclusive mapping.
#[cfg(feature = "isolated-zip-inspection")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_inspectArchiveFd<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    name_hint: JString<'local>,
    password: JByteArray<'local>,
    output: jni::objects::JByteBuffer<'local>,
) -> jint {
    use backend::inspection as inspect;
    with_safe_env(env, |env| {
        let result = catch_unwind(AssertUnwindSafe(|| -> Result<usize> {
            let _guard = TaskGuard::ephemeral();
            let invalid = |_| ArchiveError::invalid("invalid inspection arguments");
            if name_hint.is_null() || password.is_null() || output.is_null() {
                return Err(ArchiveError::invalid("null inspection argument"));
            }
            let chars = env
                .call_method(
                    &name_hint,
                    jni::jni_str!("length"),
                    jni::jni_sig!("()I"),
                    &[],
                )
                .and_then(|v| v.i())
                .map_err(invalid)?;
            let password_len = password.len(env).map_err(invalid)?;
            if chars < 0
                || chars as usize > inspect::MAX_HINT_BYTES
                || password_len > inspect::MAX_PASSWORD_BYTES
            {
                return Err(ArchiveError::limit("inspection argument length"));
            }
            if env
                .call_method(
                    &output,
                    jni::jni_str!("isReadOnly"),
                    jni::jni_sig!("()Z"),
                    &[],
                )
                .and_then(|v| v.z())
                .map_err(invalid)?
            {
                return Err(ArchiveError::invalid("read-only inspection output"));
            }
            let capacity = env.get_direct_buffer_capacity(&output).map_err(invalid)?;
            if !(10..=inspect::MAX_RESULT_BYTES).contains(&capacity) {
                return Err(ArchiveError::limit("inspection output capacity"));
            }
            let addr = env.get_direct_buffer_address(&output).map_err(invalid)?;
            let name = read_string(env, &name_hint)?;
            let password = read_password(env, &password)?;
            // SAFETY: The direct mapping is kept alive and is exclusively owned
            // by the calling worker throughout this synchronous JNI operation.
            let output = unsafe { std::slice::from_raw_parts_mut(addr, capacity) };
            inspect::inspect_fd(fd, &name, &password.0, output)
        }));
        if env.exception_check() {
            env.exception_clear();
        }
        match result {
            Ok(Ok(bytes)) => bytes as jint,
            Ok(Err(e)) => inspect::status(&e),
            Err(_) => inspect::FAILED,
        }
    })
}

/// Read one member or verify an archive in the isolated worker, with bounded
/// raw/JSON output. Zero is a successful empty member, not an error.
#[cfg(feature = "isolated-zip-inspection")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_inspectArchiveOperationFd<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    name_hint: JString<'local>,
    password: JByteArray<'local>,
    operation: jint,
    entry_name: JString<'local>,
    max_bytes: jlong,
    output: jni::objects::JByteBuffer<'local>,
) -> jint {
    use backend::inspection as inspect;
    with_safe_env(env, |env| {
        let result = catch_unwind(AssertUnwindSafe(|| -> Result<usize> {
            let _guard = TaskGuard::ephemeral();
            let invalid = |_| ArchiveError::invalid("invalid inspection arguments");
            if name_hint.is_null() || password.is_null() || entry_name.is_null() || output.is_null()
            {
                return Err(ArchiveError::invalid("null inspection argument"));
            }
            if max_bytes < 0 || max_bytes > inspect::MAX_RESULT_BYTES as jlong {
                return Err(ArchiveError::limit("inspection result length"));
            }
            let chars = env
                .call_method(
                    &name_hint,
                    jni::jni_str!("length"),
                    jni::jni_sig!("()I"),
                    &[],
                )
                .and_then(|v| v.i())
                .map_err(invalid)?;
            let entry_chars = env
                .call_method(
                    &entry_name,
                    jni::jni_str!("length"),
                    jni::jni_sig!("()I"),
                    &[],
                )
                .and_then(|v| v.i())
                .map_err(invalid)?;
            let password_len = password.len(env).map_err(invalid)?;
            if chars < 0
                || chars as usize > inspect::MAX_HINT_BYTES
                || entry_chars < 0
                || entry_chars as usize > inspect::MAX_NAME_BYTES
                || password_len > inspect::MAX_PASSWORD_BYTES
            {
                return Err(ArchiveError::limit("inspection argument length"));
            }
            if env
                .call_method(
                    &output,
                    jni::jni_str!("isReadOnly"),
                    jni::jni_sig!("()Z"),
                    &[],
                )
                .and_then(|v| v.z())
                .map_err(invalid)?
            {
                return Err(ArchiveError::invalid("read-only inspection output"));
            }
            let capacity = env.get_direct_buffer_capacity(&output).map_err(invalid)?;
            if capacity == 0
                || capacity > inspect::MAX_RESULT_BYTES
                || max_bytes as usize > capacity
            {
                return Err(ArchiveError::limit("inspection output capacity"));
            }
            let addr = env.get_direct_buffer_address(&output).map_err(invalid)?;
            let name = read_string(env, &name_hint)?;
            let entry = read_string(env, &entry_name)?;
            let password = read_password(env, &password)?;
            // SAFETY: As with the catalog JNI, the caller exclusively owns the
            // live direct mapping throughout this synchronous operation.
            let output = unsafe { std::slice::from_raw_parts_mut(addr, capacity) };
            inspect::inspect_operation_fd(
                fd,
                &name,
                &password.0,
                operation,
                &entry,
                max_bytes as u64,
                output,
            )
        }));
        if env.exception_check() {
            env.exception_clear();
        }
        match result {
            Ok(Ok(bytes)) => bytes as jint,
            Ok(Err(e)) => inspect::status(&e),
            Err(_) => inspect::FAILED,
        }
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

/// Bounded binary metadata only. No archive handle or write operation is
/// exposed by these projection helpers.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceXzIndexSize<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    footer: JByteArray<'local>,
) -> jint {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            if footer.len(env).ok()? != 12 {
                return None;
            }
            let footer = env.convert_byte_array(&footer).ok()?;
            crate::molt_xz_index::index_size(&footer).and_then(|n| jint::try_from(n).ok())
        }))
        .ok()
        .flatten()
        .unwrap_or(-1)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceXzReadIndex<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    index: JByteArray<'local>,
    footer: JByteArray<'local>,
) -> JLongArray<'local> {
    use crate::molt_xz_index::{self, MAX_INDEX};
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            if !(8..=MAX_INDEX).contains(&index.len(env).ok()?) || footer.len(env).ok()? != 12 {
                return None;
            }
            let index = env.convert_byte_array(&index).ok()?;
            let footer = env.convert_byte_array(&footer).ok()?;
            let (id, records) = molt_xz_index::read_index(&index, &footer)?;
            let mut result = Vec::with_capacity(1 + 2 * records.len());
            result.push(jlong::from(id));
            for record in records {
                result.push(jlong::try_from(record.size).ok()?);
                result.push(jlong::try_from(record.output).ok()?);
            }
            let array = JLongArray::new(env, result.len()).ok()?;
            array.set_region(env, 0, &result).ok()?;
            Some(array)
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceXzEncodeIndex<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    records: JLongArray<'local>,
    check: jint,
) -> JByteArray<'local> {
    use crate::molt_xz_index::{self, MAX_BLOCKS, Record};
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let len = records.len(env).ok()?;
            if !(2..=2 * MAX_BLOCKS).contains(&len) || len % 2 != 0 {
                return None;
            }
            let mut pairs = vec![0; len];
            records.get_region(env, 0, &mut pairs).ok()?;
            let records: Vec<Record> = pairs
                .as_chunks::<2>()
                .0
                .iter()
                .map(|pair| {
                    Some(Record {
                        size: u64::try_from(pair[0]).ok()?,
                        output: u64::try_from(pair[1]).ok()?,
                    })
                })
                .collect::<Option<_>>()?;
            let output = molt_xz_index::encode_index(&records, u8::try_from(check).ok()?)?;
            env.byte_array_from_slice(&output).ok()
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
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

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceSevenZLayoutBudgeted<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    start: JByteArray<'local>,
    tail: JByteArray<'local>,
    offset: jlong,
    header_budget: jint,
    entry_budget: jint,
) -> JString<'local> {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let start = read_content_bytes(env, &start).ok()?;
            let tail = read_content_bytes(env, &tail).ok()?;
            let layout = backend::sevenz::molt_sevenz_layout_budgeted(
                &start.0,
                &tail.0,
                offset.try_into().ok()?,
                header_budget.try_into().ok()?,
                entry_budget.try_into().ok()?,
            )?;
            env.new_string(layout).ok()
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceSevenZLayoutPassword<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    start: JByteArray<'local>,
    tail: JByteArray<'local>,
    offset: jlong,
    header_budget: jint,
    entry_budget: jint,
    password: JByteArray<'local>,
) -> JString<'local> {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let start = read_content_bytes(env, &start).ok()?;
            let tail = read_content_bytes(env, &tail).ok()?;
            let password = read_password(env, &password).ok()?;
            let layout = backend::sevenz::molt_sevenz_layout_password(
                &start.0,
                &tail.0,
                offset.try_into().ok()?,
                header_budget.try_into().ok()?,
                entry_budget.try_into().ok()?,
                password_str(&password).ok()?,
            )?;
            env.new_string(layout).ok()
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    })
}

const MOLT_CHUNK: usize = 64 * 1024;

/// ppmd-rust treats UnexpectedEof as successful decoder termination. ZIP
/// requires a valid range-coder end marker: an attempted non-empty read at
/// source EOF is corruption, not a permitted way to finish a Molt member.
struct MoltRequiredMarker<R>(R);
impl<R: std::io::Read> std::io::Read for MoltRequiredMarker<R> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        let count = self.0.read(buf).map_err(|error| {
            if error.kind() == std::io::ErrorKind::UnexpectedEof {
                std::io::ErrorKind::InvalidData.into()
            } else {
                error
            }
        })?;
        if count == 0 && !buf.is_empty() {
            return Err(std::io::ErrorKind::InvalidData.into());
        }
        Ok(count)
    }
}

struct MoltInput<'env, 'local> {
    env: &'env mut Env<'local>,
    source: jni::objects::JObject<'local>,
    array: JByteArray<'local>,
    scratch: Vec<i8>,
}

impl std::io::Read for MoltInput<'_, '_> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        use jni::{JValue, jni_sig, jni_str};
        if self.env.exception_check() {
            return Err(std::io::Error::other("pending JNI exception"));
        }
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
                -4 => pump_filtered(reader, |d| d, sink, size, filter),
                -3 => {
                    let mut decoder = zstd::stream::read::Decoder::with_buffer(reader)
                        .ok()?
                        .single_frame();
                    decoder.window_log_max(25).ok()?;
                    pump_filtered(decoder, |d| d.get_mut(), sink, size, filter)
                }
                -12 | -11 if filter == 0 => {
                    use std::io::Read;
                    let mut reader = reader;
                    // ZIP method 14: two SDK version bytes, a little-endian
                    // property length (five), LZMA1 properties and raw payload.
                    let mut header = [0u8; 9];
                    reader.read_exact(&mut header).ok()?;
                    if u16::from_le_bytes([header[2], header[3]]) != 5 {
                        return None;
                    }
                    let props = header[4];
                    let dict = u32::from_le_bytes(header[5..9].try_into().ok()?);
                    if dict > 32 * 1024 * 1024
                        || lzma_rust2::lzma_get_memory_usage_by_props(dict, props).ok()? > 40 * 1024
                    {
                        return None;
                    }
                    let declared = if codec == -12 { u64::MAX } else { size as u64 };
                    let mut decoder =
                        lzma_rust2::LzmaReader::new_with_props(reader, declared, props, dict, None)
                            .ok()?;
                    decoder.set_relaxed_end_condition(false);
                    let decoder = pump_decoder_checked(decoder, |d| d.inner_mut(), sink, size)?;
                    // The LZMA decoder performs its own read-ahead. Require no
                    // unused compressed bytes in either layer, not just the outer reader.
                    let (reader, unused) = decoder.into_parts();
                    (unused.is_empty() && reader.buffer().is_empty()).then_some(())
                }
                -13 if filter == 0 => pump_decoder(
                    lzma_rust2::XzReader::new_mem_limit(reader, false, 40 * 1024),
                    |d| d.inner_mut(),
                    sink,
                    size,
                ),
                -14 if filter == 0 => {
                    use std::io::Read;
                    let mut reader = reader;
                    let mut properties = [0u8; 2];
                    reader.read_exact(&mut properties).ok()?;
                    let properties = u16::from_le_bytes(properties);
                    let order = u32::from(properties & 0xf) + 1;
                    let memory_mib = u32::from((properties >> 4) & 0xff) + 1;
                    let restore = u32::from(properties >> 12);
                    if !(2..=16).contains(&order) || memory_mib > 32 || restore > 1 {
                        return None;
                    }
                    let decoder = ppmd_rust::Ppmd8Decoder::new(
                        MoltRequiredMarker(reader),
                        order,
                        memory_mib * 1024 * 1024,
                        restore.into(),
                    )
                    .ok()?;
                    pump_decoder(decoder, |d| &mut d.get_mut().0, sink, size)
                }

                -15 if filter == 0 => pump_decoder(
                    crate::strict_deflate64::StrictDeflate64::new(reader),
                    |d| d.inner_mut(),
                    sink,
                    size,
                ),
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

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceStreamSevenZCodec<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    source: jni::objects::JObject<'local>,
    sink: jni::objects::JObject<'local>,
    codec: jint,
    properties: JByteArray<'local>,
    filters: JLongArray<'local>,
    size: jlong,
) -> jboolean {
    use MoltSevenZDecoder as Decoder;
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            if size < 0 || properties.len(env).ok()? > 5 || filters.len(env).ok()? > 16 {
                return None;
            }
            let properties = env.convert_byte_array(&properties).ok()?;
            let mut chain = vec![0i64; filters.len(env).ok()?];
            filters.get_region(env, 0, &mut chain).ok()?;
            if !matches!(codec, -20 | -22 | -23) && !properties.is_empty() {
                return None;
            }
            let input = MoltInput {
                array: env.new_byte_array(MOLT_CHUNK).ok()?,
                source,
                env,
                scratch: vec![0; MOLT_CHUNK],
            };
            let reader = std::io::BufReader::with_capacity(MOLT_CHUNK, input);
            let mut decoder = Decoder::new(reader, codec, &properties, size as u64)?;
            for spec in chain {
                decoder = decoder.filter(spec)?;
            }
            pump_decoder_checked(decoder, Decoder::input, sink, size)?.verify_finished()
        }))
        .ok()
        .flatten()
        .is_some()
    })
}

// BCJ2 requests four independent packed extents in an interleaved order.
// The single JNI environment is shared only on this thread; every branch has
// its own read position, bounded input extent and decoder state.
type SharedMoltIo<'env, 'local> = std::rc::Rc<std::cell::RefCell<MoltInput<'env, 'local>>>;
struct MoltExtent<'env, 'local> {
    io: SharedMoltIo<'env, 'local>,
    position: u64,
    end: u64,
}

impl std::io::Read for MoltExtent<'_, '_> {
    fn read(&mut self, out: &mut [u8]) -> std::io::Result<usize> {
        use jni::{JValue, jni_sig, jni_str};
        let count = out
            .len()
            .min(MOLT_CHUNK)
            .min((self.end - self.position).min(usize::MAX as u64) as usize);
        if count == 0 {
            return Ok(0);
        }
        let mut io = self.io.borrow_mut();
        let MoltInput {
            env,
            source,
            array,
            scratch,
        } = &mut *io;
        if env.exception_check() {
            return Err(std::io::Error::other("pending JNI exception"));
        }
        let read = env
            .call_method(
                source,
                jni_str!("readAt"),
                jni_sig!("(J[BII)I"),
                &[
                    JValue::Long(self.position as i64),
                    JValue::Object(array),
                    JValue::Int(0),
                    JValue::Int(count as i32),
                ],
            )
            .and_then(|value| value.i())
            .map_err(std::io::Error::other)?;
        if read <= 0 || read as usize > count {
            return Err(std::io::ErrorKind::UnexpectedEof.into());
        }
        array
            .get_region(env, 0, &mut scratch[..read as usize])
            .map_err(std::io::Error::other)?;
        for (dst, src) in out.iter_mut().zip(&scratch[..read as usize]) {
            *dst = *src as u8;
        }
        self.position += read as u64;
        Ok(read as usize)
    }
}

struct MoltBcj2Branch<'env, 'local> {
    decoder: MoltSevenZDecoder<MoltExtent<'env, 'local>>,
    remaining: u64,
}

impl std::io::Read for MoltBcj2Branch<'_, '_> {
    fn read(&mut self, out: &mut [u8]) -> std::io::Result<usize> {
        if out.is_empty() {
            return Ok(0);
        }
        if self.remaining == 0 {
            return if self.decoder.read(&mut [0])? == 0 {
                Ok(0)
            } else {
                Err(std::io::ErrorKind::InvalidData.into())
            };
        }
        let n = out
            .len()
            .min(self.remaining.min(usize::MAX as u64) as usize);
        let got = self.decoder.read(&mut out[..n])?;
        if got == 0 {
            return Err(std::io::ErrorKind::UnexpectedEof.into());
        }
        self.remaining -= got as u64;
        Ok(got)
    }
}

impl MoltBcj2Branch<'_, '_> {
    fn verify_finished(mut self) -> Option<()> {
        let reader = self.decoder.input();
        if self.remaining != 0
            || !reader.buffer().is_empty()
            || reader.get_ref().position != reader.get_ref().end
        {
            return None;
        }
        self.decoder.verify_finished()
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceStreamSevenZBcj2<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    source: jni::objects::JObject<'local>,
    sink: jni::objects::JObject<'local>,
    plan: JLongArray<'local>,
    packed_length: jlong,
    size: jlong,
) -> jboolean {
    use jni::{JValue, jni_sig, jni_str};
    use std::io::Read;
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            if size < 0 || packed_length < 0 || plan.len(env).ok()? != 20 {
                return None;
            }
            let mut descriptors = [0i64; 20];
            plan.get_region(env, 0, &mut descriptors).ok()?;
            let mut memory = 0u64;
            let mut extents = Vec::with_capacity(4);
            let mut sizes = Vec::with_capacity(4);
            for branch in descriptors.as_chunks::<5>().0 {
                let offset = u64::try_from(branch[0]).ok()?;
                let packed = u64::try_from(branch[1]).ok()?;
                let decoded = u64::try_from(branch[2]).ok()?;
                let codec = i32::try_from(branch[3]).ok()?;
                let props = branch[4].to_le_bytes();
                let props = if codec == -20 && props[5..] == [0; 3] {
                    &props[..5]
                } else if branch[4] == 0 {
                    &[]
                } else {
                    return None;
                };
                memory = memory.checked_add(backend::sevenz::molt_bcj2_memory(codec, props)?)?;
                extents.push((offset, packed));
                sizes.push(decoded);
            }
            if !backend::sevenz::molt_bcj2_budget(memory)
                || sizes[0].checked_add(sizes[1])?.checked_add(sizes[2])? != size as u64
                || !sizes[1].is_multiple_of(4)
                || !sizes[2].is_multiple_of(4)
                || !(5..=size as u64 + 64).contains(&sizes[3])
            {
                return None;
            }
            extents.sort_unstable();
            let mut end = 0u64;
            for (offset, n) in extents {
                if offset != end {
                    return None;
                }
                end = end.checked_add(n)?;
            }
            if end != packed_length as u64 {
                return None;
            }
            let io = std::rc::Rc::new(std::cell::RefCell::new(MoltInput {
                array: env.new_byte_array(MOLT_CHUNK).ok()?,
                source,
                env,
                scratch: vec![0; MOLT_CHUNK],
            }));
            let mut inputs = Vec::with_capacity(4);
            for branch in descriptors.as_chunks::<5>().0 {
                let codec = branch[3] as i32;
                let props = branch[4].to_le_bytes();
                let props = if codec == -20 { &props[..5] } else { &[] };
                let extent = MoltExtent {
                    io: io.clone(),
                    position: branch[0] as u64,
                    end: (branch[0] as u64).checked_add(branch[1] as u64)?,
                };
                let remaining = branch[2] as u64;
                let decoder = MoltSevenZDecoder::new(
                    std::io::BufReader::with_capacity(MOLT_CHUNK, extent),
                    codec,
                    props,
                    remaining,
                )?;
                inputs.push(MoltBcj2Branch { decoder, remaining });
            }
            let mut decoder =
                lzma_rust2::filter::bcj2::Bcj2Reader::try_new(inputs, size as u64).ok()?;
            let mut produced = 0u64;
            let mut output = WipedBytes(vec![0; MOLT_CHUNK]);
            loop {
                let count = decoder.read(&mut output.0).ok()?;
                if count == 0 {
                    break;
                }
                produced = produced.checked_add(count as u64)?;
                if produced > size as u64 {
                    return None;
                }
                let mut io = io.borrow_mut();
                let MoltInput {
                    env,
                    array,
                    scratch,
                    ..
                } = &mut *io;
                for (dst, src) in scratch[..count].iter_mut().zip(&output.0) {
                    *dst = *src as i8;
                }
                array.set_region(env, 0, &scratch[..count]).ok()?;
                env.call_method(
                    &sink,
                    jni_str!("write"),
                    jni_sig!("([BII)V"),
                    &[
                        JValue::Object(array),
                        JValue::Int(0),
                        JValue::Int(count as i32),
                    ],
                )
                .ok()?;
            }
            if produced != size as u64 {
                return None;
            }
            for input in decoder.finish().ok()? {
                input.verify_finished()?;
            }
            Some(())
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
        -8..=-1 => {
            let filtered = match filter {
                -1 => BcjReader::new_x86(decoder, 0),
                -2 => BcjReader::new_arm(decoder, 0),
                -3 => BcjReader::new_arm_thumb(decoder, 0),
                -4 => BcjReader::new_arm64(decoder, 0),
                -5 => BcjReader::new_ppc(decoder, 0),
                -6 => BcjReader::new_sparc(decoder, 0),
                -7 => BcjReader::new_ia64(decoder, 0),
                _ => BcjReader::new_riscv(decoder, 0),
            };
            pump_decoder(filtered, |d| reader(d.inner_mut()), sink, size)
        }
        _ => None,
    }
}

fn pump_decoder<'env, 'local: 'env, D: std::io::Read>(
    decoder: D,
    reader: impl Fn(&mut D) -> &mut std::io::BufReader<MoltInput<'env, 'local>>,
    sink: jni::objects::JObject<'local>,
    remaining: i64,
) -> Option<()> {
    pump_decoder_checked(decoder, reader, sink, remaining).map(|_| ())
}

fn pump_decoder_checked<'env, 'local: 'env, D: std::io::Read>(
    mut decoder: D,
    reader: impl Fn(&mut D) -> &mut std::io::BufReader<MoltInput<'env, 'local>>,
    sink: jni::objects::JObject<'local>,
    mut remaining: i64,
) -> Option<D> {
    use jni::{JValue, jni_sig, jni_str};
    let mut output = WipedBytes(vec![0; MOLT_CHUNK]);
    loop {
        let count = decoder.read(&mut output.0).ok()?;
        if count == 0 {
            return (remaining == 0 && reader(&mut decoder).buffer().is_empty()).then_some(decoder);
        }
        remaining -= count as i64;
        if remaining < 0 {
            return None;
        }
        let io = reader(&mut decoder).get_mut();
        if io.env.exception_check() {
            return None;
        }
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
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceSevenZAesDescriptor<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    properties: JByteArray<'local>,
) -> JByteArray<'local> {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let properties = read_content_bytes(env, &properties).ok()?;
            let descriptor = backend::sevenz::molt_sevenz_key_descriptor(&properties.0)?;
            env.byte_array_from_slice(&descriptor).ok()
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceSevenZAesKey<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    properties: JByteArray<'local>,
    password: JByteArray<'local>,
) -> JByteArray<'local> {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let properties = read_content_bytes(env, &properties).ok()?;
            let password = read_password(env, &password).ok()?;
            let mut key =
                backend::sevenz::molt_sevenz_key(&properties.0, password_str(&password).ok()?)?;
            let result = env.byte_array_from_slice(&key).ok();
            crate::io_util::wipe_bytes(&mut key);
            result
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    })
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

// Actual decoded offsets and the low 32 bits of XXH64(prefix + TAR EOF)
// after a successful, bounded single-frame pass.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceZstdBlocks<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    source: jni::objects::JObject<'local>,
    packed: jlong,
    decoded: jlong,
    targets: JLongArray<'local>,
    results: JLongArray<'local>,
) -> jboolean {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let count = targets.len(env).ok()?;
            if !(1..=crate::molt_zstd_blocks::MAX_TARGETS).contains(&count)
                || results.len(env).ok()? != count * 3
            {
                return None;
            }
            let mut offsets = vec![0; count];
            targets.get_region(env, 0, &mut offsets).ok()?;
            let input = MoltInput {
                array: env.new_byte_array(MOLT_CHUNK).ok()?,
                source,
                env,
                scratch: vec![0; MOLT_CHUNK],
            };
            let result = crate::molt_zstd_blocks::survey(
                std::io::BufReader::with_capacity(MOLT_CHUNK, input),
                packed.try_into().ok()?,
                decoded.try_into().ok()?,
                &offsets,
            )?;
            results.set_region(env, 0, &result).ok()?;
            Some(())
        }))
        .ok()
        .flatten()
        .is_some()
    })
}

// The next magic may straddle a chunk boundary. Keep the residual bytes
// while ensuring a complete signature to distinguish data and metadata frames.
struct FrameBuffered<'env, 'local> {
    input: MoltInput<'env, 'local>,
    buf: Vec<u8>,
    start: usize,
    end: usize,
    consumed: u64,
}

impl FrameBuffered<'_, '_> {
    fn prefix(&mut self) -> std::io::Result<&[u8]> {
        use std::io::Read;
        if self.end - self.start < 4 {
            self.buf.copy_within(self.start..self.end, 0);
            self.end -= self.start;
            self.start = 0;
            while self.end < 4 {
                let count = self.input.read(&mut self.buf[self.end..])?;
                if count == 0 {
                    break;
                }
                self.end += count;
            }
        }
        Ok(&self.buf[self.start..self.end])
    }
}

impl std::io::BufRead for FrameBuffered<'_, '_> {
    fn fill_buf(&mut self) -> std::io::Result<&[u8]> {
        self.prefix()
    }
    fn consume(&mut self, amount: usize) {
        let count = amount.min(self.end - self.start);
        self.start += count;
        self.consumed += count as u64;
    }
}

impl std::io::Read for FrameBuffered<'_, '_> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        use std::io::BufRead;
        if buf.is_empty() {
            return Ok(0);
        }
        let data = self.fill_buf()?;
        let count = buf.len().min(data.len());
        buf[..count].copy_from_slice(&data[..count]);
        self.consume(count);
        Ok(count)
    }
}

// Bounded transfer for whole streams whose decompressed length is not declared.
// The sink enforces the project's byte/ratio limits and receives only provisional
// output; true is returned only after stream validation and complete consumption.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceStreamFrame<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    source: jni::objects::JObject<'local>,
    sink: jni::objects::JObject<'local>,
    codec: jint,
) -> jboolean {
    lowspace_stream_frame(env, source, sink, codec, None)
}

/// Return exact packed/decoded offsets at validated gzip, bzip2, XZ, Zstd
/// or LZ4 frame boundaries. The fixed-capacity Java array uses [count, packed, decoded, ...].
/// Overflow disables the optional restart profile, not ordinary decoding.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceStreamFrameRestarts<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    source: jni::objects::JObject<'local>,
    sink: jni::objects::JObject<'local>,
    codec: jint,
    restarts: JLongArray<'local>,
) -> jboolean {
    lowspace_stream_frame(env, source, sink, codec, Some(restarts))
}

fn lowspace_stream_frame<'local>(
    env: EnvUnowned<'local>,
    source: jni::objects::JObject<'local>,
    sink: jni::objects::JObject<'local>,
    codec: jint,
    restarts: Option<JLongArray<'local>>,
) -> jboolean {
    use std::io::{self, Read};

    // LZ4's reader can report EOF at an incomplete block boundary. Track
    // framing in parallel with decompression and require an actual end marker.
    struct CompleteFrame<R> {
        inner: R,
        header: [u8; 5],
        header_read: usize,
        remaining: usize,
        flags: u8,
        word: [u8; 4],
        word_read: usize,
        terminal: bool,
    }
    impl<R> CompleteFrame<R> {
        fn new(inner: R) -> Self {
            Self {
                inner,
                header: [0; 5],
                header_read: 0,
                remaining: 0,
                flags: 0,
                word: [0; 4],
                word_read: 0,
                terminal: false,
            }
        }
        fn ended(&self) -> bool {
            self.terminal && self.remaining == 0
        }
        fn observe(&mut self, mut bytes: &[u8]) -> io::Result<()> {
            while !bytes.is_empty() {
                if self.header_read < 5 {
                    let n = (5 - self.header_read).min(bytes.len());
                    self.header[self.header_read..self.header_read + n]
                        .copy_from_slice(&bytes[..n]);
                    self.header_read += n;
                    bytes = &bytes[n..];
                    if self.header_read == 5 {
                        self.flags = self.header[4];
                        self.remaining = 2
                            + if self.flags & 8 != 0 { 8 } else { 0 }
                            + if self.flags & 1 != 0 { 4 } else { 0 };
                    }
                } else if self.remaining > 0 {
                    let n = self.remaining.min(bytes.len());
                    self.remaining -= n;
                    bytes = &bytes[n..];
                } else if self.terminal {
                    return Err(io::ErrorKind::InvalidData.into());
                } else {
                    let n = (4 - self.word_read).min(bytes.len());
                    self.word[self.word_read..self.word_read + n].copy_from_slice(&bytes[..n]);
                    self.word_read += n;
                    bytes = &bytes[n..];
                    if self.word_read == 4 {
                        self.word_read = 0;
                        let word = u32::from_le_bytes(self.word);
                        if word == 0 {
                            self.terminal = true;
                            self.remaining = if self.flags & 4 != 0 { 4 } else { 0 };
                        } else {
                            let size = (word & 0x7fff_ffff) as usize;
                            if size == 0 {
                                return Err(io::ErrorKind::InvalidData.into());
                            }
                            self.remaining = size + if self.flags & 16 != 0 { 4 } else { 0 };
                        }
                    }
                }
            }
            Ok(())
        }
    }
    impl<R: Read> Read for CompleteFrame<R> {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            let count = self.inner.read(buf)?;
            if count == 0 && !buf.is_empty() {
                return Err(io::ErrorKind::InvalidData.into());
            }
            self.observe(&buf[..count])?;
            Ok(count)
        }
    }

    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let input = MoltInput {
                array: env.new_byte_array(MOLT_CHUNK).ok()?,
                source,
                env,
                scratch: vec![0; MOLT_CHUNK],
            };
            let mut reader = FrameBuffered {
                input,
                buf: vec![0; MOLT_CHUNK],
                start: 0,
                end: 0,
                consumed: 0,
            };
            const MAX_RESTARTS: usize = 4096;
            let mut restart_index = vec![0i64];
            let mut restart_overflow = false;
            let mut decoded = 0u64;
            loop {
                // A decoder never receives unverified trailing bytes as another
                // format. GZIP/BZIP2/XZ support concatenated data streams; Zstd
                // and LZ4 use an explicit frame loop to reject skippable frames.
                let before = reader.consumed;
                let head = reader.prefix().ok()?;
                if head.is_empty() {
                    break;
                }
                if restarts.is_some() && !restart_overflow {
                    if restart_index.len() == 1 + 2 * MAX_RESTARTS {
                        restart_overflow = true;
                        restart_index.truncate(1);
                    } else {
                        restart_index.push(i64::try_from(before).ok()?);
                        restart_index.push(i64::try_from(decoded).ok()?);
                    }
                }
                match codec {
                    1 => {
                        pump_frame(
                            flate2::bufread::GzDecoder::new(&mut reader),
                            |d| d.get_mut(),
                            &sink,
                            &mut decoded,
                        )?;
                    }
                    2 => {
                        pump_frame(
                            bzip2::bufread::BzDecoder::new(&mut reader),
                            |d| d.get_mut(),
                            &sink,
                            &mut decoded,
                        )?;
                    }
                    3 => {
                        pump_frame(
                            lzma_rust2::XzReader::new_mem_limit(
                                &mut reader,
                                restarts.is_none(),
                                32 * 1024,
                            ),
                            |d| d.inner_mut(),
                            &sink,
                            &mut decoded,
                        )?;
                        if restarts.is_some() {
                            // The single-stream reader ends at its verified footer.
                            // Stream padding belongs to the retained prefix. The
                            // next iteration validates the next complete XZ header.
                            use std::io::BufRead;
                            let padding_start = reader.consumed;
                            loop {
                                let zeros = reader
                                    .fill_buf()
                                    .ok()?
                                    .iter()
                                    .take_while(|&&b| b == 0)
                                    .count();
                                if zeros == 0 {
                                    break;
                                }
                                reader.consume(zeros);
                            }
                            if !(reader.consumed - padding_start).is_multiple_of(4) {
                                return None;
                            }
                        }
                    }
                    4 if head.starts_with(&[0x28, 0xb5, 0x2f, 0xfd]) => {
                        let mut decoder = zstd::stream::read::Decoder::with_buffer(&mut reader)
                            .ok()?
                            .single_frame();
                        decoder.window_log_max(25).ok()?;
                        pump_frame(decoder, |d| d.get_mut(), &sink, &mut decoded)?;
                    }
                    5 if head.starts_with(&[4, 34, 77, 24]) => {
                        let decoder = pump_frame(
                            lz4_flex::frame::FrameDecoder::new(CompleteFrame::new(&mut reader)),
                            |d| &mut *d.get_mut().inner,
                            &sink,
                            &mut decoded,
                        )?;
                        if !decoder.get_ref().ended() {
                            return None;
                        }
                    }
                    _ => return None,
                }
                if reader.consumed <= before {
                    return None;
                }
            }
            if let Some(index) = restarts {
                if reader.input.env.exception_check() {
                    return None;
                }
                if index.len(reader.input.env).ok()? < restart_index.len() {
                    return None;
                }
                restart_index[0] = i64::try_from((restart_index.len() - 1) / 2).ok()?;
                index.set_region(reader.input.env, 0, &restart_index).ok()?;
            }
            Some(())
        }))
        .ok()
        .flatten()
        .is_some()
    })
}

fn pump_frame<'env, 'local: 'env, D: std::io::Read>(
    mut decoder: D,
    reader: impl Fn(&mut D) -> &mut FrameBuffered<'env, 'local>,
    sink: &jni::objects::JObject<'local>,
    decoded: &mut u64,
) -> Option<D> {
    use jni::{JValue, jni_sig, jni_str};
    let mut output = WipedBytes(vec![0; MOLT_CHUNK]);
    loop {
        let count = decoder.read(&mut output.0).ok()?;
        if count == 0 {
            return Some(decoder);
        }
        *decoded = decoded.checked_add(count as u64)?;
        let io = &mut reader(&mut decoder).input;
        if io.env.exception_check() {
            return None;
        }
        let bytes = &mut io.scratch[..count];
        for (dst, src) in bytes.iter_mut().zip(&output.0) {
            *dst = *src as i8;
        }
        io.array.set_region(io.env, 0, bytes).ok()?;
        io.env
            .call_method(
                sink,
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

/// Encode only the bounded bytes between a verified BZIP2 block and a TAR
/// member boundary, followed by the mandatory two zero TAR end records.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceBzipCarry<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    carry: JByteArray<'local>,
) -> JByteArray<'local> {
    use std::io::Write;
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let len = carry.len(env).ok()?;
            if !(1..=717_952).contains(&len) {
                return None;
            }
            // RLE1 can expand groups of four identical bytes to five.
            // Use a level guaranteed to fit all input in one block.
            let level = u32::try_from((len + 2048).div_ceil(80_000)).ok()?;
            let carry = WipedBytes(env.convert_byte_array(&carry).ok()?);
            let mut encoder =
                bzip2::write::BzEncoder::new(Vec::new(), bzip2::Compression::new(level));
            encoder.write_all(&carry.0).ok()?;
            encoder.write_all(&[0; 1024]).ok()?;
            env.byte_array_from_slice(&encoder.finish().ok()?).ok()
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

/// Positional, bounded JNI input for rars' seekable-reader API. The worker owns
/// global refs; no local JNI handles or Rust stack borrows cross threads.
struct MoltRarSource {
    vm: jni::JavaVM,
    source: jni::refs::Global<jni::objects::JObject<'static>>,
    array: jni::refs::Global<JByteArray<'static>>,
    length: u64,
    position: u64,
    java_position: u64,
    scratch: Vec<i8>,
}

impl std::io::Seek for MoltRarSource {
    fn seek(&mut self, from: std::io::SeekFrom) -> std::io::Result<u64> {
        use std::io::{ErrorKind, SeekFrom};
        let position = match from {
            SeekFrom::Start(n) => Some(n),
            SeekFrom::Current(n) => self.position.checked_add_signed(n),
            SeekFrom::End(n) => self.length.checked_add_signed(n),
        }
        .ok_or(ErrorKind::InvalidInput)?;
        if position > self.length {
            return Err(ErrorKind::InvalidInput.into());
        }
        self.position = position;
        Ok(position)
    }
}

impl std::io::Read for MoltRarSource {
    fn read(&mut self, output: &mut [u8]) -> std::io::Result<usize> {
        use jni::{JValue, jni_sig, jni_str};
        let len = output
            .len()
            .min(MOLT_CHUNK)
            .min((self.length - self.position).min(MOLT_CHUNK as u64) as usize);
        if len == 0 {
            return Ok(0);
        }
        let count = self
            .vm
            .attach_current_thread(|env| -> jni::errors::Result<i32> {
                if env.exception_check() {
                    return Ok(-1);
                }
                if self.position != self.java_position {
                    env.call_method(
                        self.source.as_ref(),
                        jni_str!("reset"),
                        jni_sig!("()V"),
                        &[],
                    )?;
                    let skipped = env
                        .call_method(
                            self.source.as_ref(),
                            jni_str!("skip"),
                            jni_sig!("(J)J"),
                            &[JValue::Long(self.position as i64)],
                        )?
                        .j()?;
                    if skipped != self.position as i64 {
                        return Ok(-1);
                    }
                    self.java_position = self.position;
                }
                let count = env
                    .call_method(
                        self.source.as_ref(),
                        jni_str!("read"),
                        jni_sig!("([BII)I"),
                        &[
                            JValue::Object(self.array.as_ref()),
                            JValue::Int(0),
                            JValue::Int(len as i32),
                        ],
                    )?
                    .i()?;
                if count > 0 && count as usize <= len {
                    let array: &JByteArray<'static> = self.array.as_ref();
                    array.get_region(env, 0, &mut self.scratch[..count as usize])?;
                }
                Ok(count)
            })
            .map_err(std::io::Error::other)?;
        if count <= 0 || count as usize > len {
            return Err(std::io::ErrorKind::UnexpectedEof.into());
        }
        self.position += count as u64;
        self.java_position += count as u64;
        for (dst, &src) in output.iter_mut().zip(&self.scratch[..count as usize]) {
            *dst = src as u8;
        }
        Ok(count as usize)
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceStreamRarSource<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    source: jni::objects::JObject<'local>,
    legacy: jboolean,
    frame_len: jlong,
    header: jlong,
    index: jint,
    replay_bytes: jlong,
    size: jlong,
    password: JByteArray<'local>,
    sink: jni::objects::JObject<'local>,
) -> jboolean {
    stream_rar_source(
        env,
        source,
        legacy,
        frame_len,
        header,
        index,
        replay_bytes,
        size,
        password,
        sink,
        if legacy { 7 } else { 8 },
    )
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceStreamRarProtectedSource<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    source: jni::objects::JObject<'local>,
    legacy: jboolean,
    frame_len: jlong,
    header: jlong,
    index: jint,
    replay_bytes: jlong,
    size: jlong,
    password: JByteArray<'local>,
    sink: jni::objects::JObject<'local>,
) -> jboolean {
    // Encrypted ENDARC adds an 8-byte RAR3 salt or 16-byte RAR5 IV
    // before one complete ciphertext block. No arbitrary frame tail.
    stream_rar_source(
        env,
        source,
        legacy,
        frame_len,
        header,
        index,
        replay_bytes,
        size,
        password,
        sink,
        if legacy { 24 } else { 32 },
    )
}

#[allow(clippy::too_many_arguments)]
fn stream_rar_source<'local>(
    env: EnvUnowned<'local>,
    source: jni::objects::JObject<'local>,
    legacy: jboolean,
    frame_len: jlong,
    header: jlong,
    index: jint,
    replay_bytes: jlong,
    size: jlong,
    password: JByteArray<'local>,
    sink: jni::objects::JObject<'local>,
    trailer_size: u64,
) -> jboolean {
    use jni::{JValue, jni_sig, jni_str};
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let frame_len = u64::try_from(frame_len).ok()?;
            let header = u64::try_from(header).ok()?;
            let index = usize::try_from(index).ok()?;
            let replay_bytes = u64::try_from(replay_bytes).ok()?;
            let size = u64::try_from(size).ok()?;
            let password = read_password(env, &password).ok()?;
            let read_array = env.new_byte_array(MOLT_CHUNK).ok()?;
            let source = MoltRarSource {
                vm: env.get_java_vm().ok()?,
                source: env.new_global_ref(&source).ok()?,
                array: env.new_global_ref(&read_array).ok()?,
                position: 0,
                java_position: 0,
                length: frame_len
                    .checked_add(trailer_size)
                    .filter(|n| *n <= i64::MAX as u64)?,
                scratch: vec![0; MOLT_CHUNK],
            };
            let array = env.new_byte_array(MOLT_CHUNK).ok()?;
            struct WipedI8(Vec<i8>);
            impl Drop for WipedI8 {
                fn drop(&mut self) {
                    self.0.iter_mut().for_each(|b| unsafe {
                        std::ptr::write_volatile(b, 0);
                    });
                    std::sync::atomic::compiler_fence(std::sync::atomic::Ordering::SeqCst);
                }
            }
            let mut scratch = WipedI8(vec![0i8; MOLT_CHUNK]);
            backend::rar::stream_molt_rar_source(
                source,
                backend::rar::MoltRarRecord {
                    legacy,
                    span: (header, frame_len),
                    index,
                    replay_bytes,
                    size,
                },
                &password.0,
                |bytes| {
                    if env.exception_check() {
                        return None;
                    }
                    let chunk = scratch.0.get_mut(..bytes.len())?;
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
                },
            )
        }))
        .ok()
        .flatten()
        .is_some()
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
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceRar5RecoverySize<
    'local,
>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    length: jlong,
    percent: jint,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let size = crate::backend::rar::molt_rar5_recovery_size(
            length.try_into().ok()?,
            percent.try_into().ok()?,
        )?;
        size.try_into().ok()
    }))
    .ok()
    .flatten()
    .unwrap_or(-1)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceBuildRar5Recovery<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    prefix: JByteArray<'local>,
    percent: jint,
) -> JByteArray<'local> {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let percent = percent.try_into().ok()?;
            let prefix_len = prefix.len(env).ok()?;
            crate::backend::rar::molt_rar5_recovery_size(prefix_len, percent)?;
            let prefix = WipedBytes(env.convert_byte_array(&prefix).ok()?);
            let data = crate::backend::rar::build_molt_rar5_recovery(&prefix.0, percent)?;
            env.byte_array_from_slice(&data).ok()
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceVerifyRar5Recovery<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    prefix: JByteArray<'local>,
    payload: JByteArray<'local>,
    percent: jint,
) -> jboolean {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let percent = percent.try_into().ok()?;
            let prefix_len = prefix.len(env).ok()?;
            if !crate::backend::rar::molt_rar5_recovery_accepts_size(
                prefix_len,
                percent,
                payload.len(env).ok()?,
            ) {
                return None;
            }
            let prefix = WipedBytes(env.convert_byte_array(&prefix).ok()?);
            let payload = WipedBytes(env.convert_byte_array(&payload).ok()?);
            Some(crate::backend::rar::verify_molt_rar5_recovery(
                &prefix.0, &payload.0, percent,
            ))
        }))
        .ok()
        .flatten()
        .unwrap_or(false)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceScanRar4Headers<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    source: jni::objects::JObject<'local>,
    length: jlong,
    metadata_budget: jint,
    password: JByteArray<'local>,
) -> JByteArray<'local> {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            let length = u64::try_from(length).ok()?;
            let metadata_budget = usize::try_from(metadata_budget).ok()?;
            let password = read_password(env, &password).ok()?;
            let read_array = env.new_byte_array(MOLT_CHUNK).ok()?;
            let reader = MoltRarSource {
                vm: env.get_java_vm().ok()?,
                source: env.new_global_ref(&source).ok()?,
                array: env.new_global_ref(&read_array).ok()?,
                position: 0,
                java_position: 0,
                length,
                scratch: vec![0i8; MOLT_CHUNK],
            };
            let output = WipedBytes(
                match backend::rar::molt_rar4_scan_headers(
                    reader,
                    length,
                    &password.0,
                    metadata_budget,
                ) {
                    Ok(bytes) => bytes,
                    Err(code) => vec![code],
                },
            );
            env.byte_array_from_slice(&output.0).ok()
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceRar4PlainHeader<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    window: JByteArray<'local>,
    password: JByteArray<'local>,
) -> JByteArray<'local> {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            if !(24..=65_544).contains(&window.len(env).ok()?) {
                return None;
            }
            let window = read_content_bytes(env, &window).ok()?;
            let password = read_password(env, &password).ok()?;
            let plain = WipedBytes(backend::rar::molt_rar4_plain_header(
                &window.0,
                &password.0,
            )?);
            env.byte_array_from_slice(&plain.0).ok()
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceRar4EncryptedEnd<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    salt: JByteArray<'local>,
    password: JByteArray<'local>,
) -> JByteArray<'local> {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            if salt.len(env).ok()? != 8 {
                return None;
            }
            let salt = read_content_bytes(env, &salt).ok()?;
            let password = read_password(env, &password).ok()?;
            let bytes = backend::rar::molt_rar4_encrypted_end(&salt.0, &password.0)?;
            env.byte_array_from_slice(&bytes).ok()
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceRar5HeaderKey<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    salt: JByteArray<'local>,
    check: JByteArray<'local>,
    cycles: jint,
    password: JByteArray<'local>,
) -> JByteArray<'local> {
    with_safe_env(env, |env| {
        catch_unwind(AssertUnwindSafe(|| {
            if salt.len(env).ok()? != 16 || check.len(env).ok()? != 12 {
                return None;
            }
            let salt = read_content_bytes(env, &salt).ok()?;
            let check = read_content_bytes(env, &check).ok()?;
            let password = read_password(env, &password).ok()?;
            let mut key = backend::rar::molt_rar5_header_key(
                &salt.0,
                &check.0,
                cycles.try_into().ok()?,
                &password.0,
            )?;
            let result = env.byte_array_from_slice(&key).ok();
            crate::io_util::wipe_bytes(&mut key);
            result
        }))
        .ok()
        .flatten()
        .unwrap_or_default()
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
            crate::molt_primitives::rename_no_replace(Path::new(&source), Path::new(&output))
        }))
        .unwrap_or(3)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceSetNewFileMtime<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    device: jlong,
    inode: jlong,
    size: jlong,
    modified_millis: jlong,
) -> jboolean {
    with_safe_env(env, |env| {
        let (Ok(path), Ok(size)) = (read_string(env, &path), u64::try_from(size)) else {
            return false;
        };
        catch_unwind(AssertUnwindSafe(|| {
            crate::molt_primitives::set_new_file_mtime(
                Path::new(&path),
                device as u64,
                inode as u64,
                size,
                modified_millis,
            )
        }))
        .unwrap_or(false)
    })
}

/// Host and Android use the same native, read-only allocation evidence.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspacePartialAllocatedBytes<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    dev: jlong,
    ino: jlong,
) -> jlong {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        with_safe_env(env, |env| {
            catch_unwind(AssertUnwindSafe(|| {
                let path = read_string(env, &path).ok()?;
                let bytes = crate::molt_allocation::allocated_bytes(
                    Path::new(&path),
                    dev as u64,
                    ino as u64,
                )?;
                jlong::try_from(bytes).ok()
            }))
            .ok()
            .flatten()
            .unwrap_or(-1)
        })
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = (env, path, dev, ino);
        -1
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspacePartialDenseSource<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    dev: jlong,
    ino: jlong,
    length: jlong,
) -> jboolean {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        with_safe_env(env, |env| {
            catch_unwind(AssertUnwindSafe(|| {
                let path = read_string(env, &path).ok()?;
                crate::molt_allocation::dense_source(
                    Path::new(&path),
                    dev as u64,
                    ino as u64,
                    u64::try_from(length).ok()?,
                )
            }))
            .ok()
            .flatten()
            .is_some()
        })
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = (env, path, dev, ino, length);
        false
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspacePartialDirectoryUnit<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jlong {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        with_safe_env(env, |env| {
            catch_unwind(AssertUnwindSafe(|| {
                let path = read_string(env, &path).ok()?;
                crate::molt_allocation::directory_unit(Path::new(&path))
                    .and_then(|unit| jlong::try_from(unit).ok())
            }))
            .ok()
            .flatten()
            .unwrap_or(0)
        })
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = (env, path);
        0
    }
}

/// Acquire a cooperative nonblocking lock on an already authorized regular
/// descriptor. flock is tied to the open file description, so closing an
/// unrelated descriptor for the same inode cannot silently release it.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn molt_try_lock_fd(fd: jint) -> jint {
    if fd < 0 {
        return 2;
    }
    loop {
        // SAFETY: flock reads no memory through caller-supplied pointers.
        // The JVM owns and keeps the descriptor alive until the source closes.
        if unsafe { libc::flock(fd, libc::LOCK_EX | libc::LOCK_NB) } == 0 {
            return 0;
        }
        match std::io::Error::last_os_error().raw_os_error() {
            Some(libc::EINTR) => continue,
            // On Linux/Android EWOULDBLOCK aliases EAGAIN.
            Some(libc::EAGAIN) | Some(libc::EACCES) => return 1,
            _ => return 2,
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceTryLockFd<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
) -> jint {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        molt_try_lock_fd(fd)
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = fd;
        2
    }
}

#[cfg(all(test, any(target_os = "linux", target_os = "android")))]
mod molt_split_lock_tests {
    use super::molt_try_lock_fd;
    use std::{fs::OpenOptions, os::fd::AsRawFd};

    #[test]
    fn lock_is_nonblocking_and_lifetime_follows_open_description() {
        let temp = tempfile::NamedTempFile::new().unwrap();
        let open = || {
            OpenOptions::new()
                .read(true)
                .write(true)
                .open(temp.path())
                .unwrap()
        };
        let first = open();
        let duplicate = first.try_clone().unwrap();
        let rival = open();
        assert_eq!(molt_try_lock_fd(first.as_raw_fd()), 0);
        assert_eq!(molt_try_lock_fd(rival.as_raw_fd()), 1);
        drop(first);
        assert_eq!(molt_try_lock_fd(rival.as_raw_fd()), 1);
        drop(open()); // unrelated close cannot release the duplicate's lock
        assert_eq!(molt_try_lock_fd(rival.as_raw_fd()), 1);
        drop(duplicate);
        assert_eq!(molt_try_lock_fd(rival.as_raw_fd()), 0);
        assert_eq!(molt_try_lock_fd(-1), 2);
    }
}

/// Read the status flags of an already-owned descriptor. Android only
/// exposed Os.fcntlInt in API 30; the native F_GETFL query retains the
/// same fail-closed mode check on API 28/29 and never opens a pathname.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn molt_descriptor_status_flags(fd: jint) -> jint {
    if fd < 0 {
        return -1;
    }
    loop {
        // SAFETY: F_GETFL accepts a scalar descriptor, reads no caller memory,
        // and does not change descriptor flags or filesystem state.
        let flags = unsafe { libc::fcntl(fd, libc::F_GETFL) };
        if flags >= 0 {
            return flags;
        }
        if std::io::Error::last_os_error().raw_os_error() != Some(libc::EINTR) {
            return -1;
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceDescriptorStatusFlags<
    'local,
>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
) -> jint {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        molt_descriptor_status_flags(fd)
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = fd;
        -1
    }
}

#[cfg(all(test, any(target_os = "linux", target_os = "android")))]
mod molt_descriptor_flag_tests {
    use super::molt_descriptor_status_flags;
    use std::{fs::OpenOptions, os::fd::AsRawFd};

    #[test]
    fn reports_real_read_write_and_append_modes_without_mutation() {
        let temp = tempfile::NamedTempFile::new().unwrap();
        std::fs::write(temp.path(), b"original archive bytes").unwrap();
        for (read, write, append, mode) in [
            (true, false, false, libc::O_RDONLY),
            (false, true, false, libc::O_WRONLY),
            (true, true, false, libc::O_RDWR),
            (true, false, true, libc::O_RDWR),
        ] {
            let file = OpenOptions::new()
                .read(read)
                .write(write)
                .append(append)
                .open(temp.path())
                .unwrap();
            let before = molt_descriptor_status_flags(file.as_raw_fd());
            assert!(before >= 0);
            assert_eq!(before & libc::O_ACCMODE, mode);
            assert_eq!(before & libc::O_APPEND != 0, append);
            assert_eq!(molt_descriptor_status_flags(file.as_raw_fd()), before);
        }
        assert_eq!(molt_descriptor_status_flags(-1), -1);
        assert_eq!(
            std::fs::read(temp.path()).unwrap(),
            b"original archive bytes"
        );
    }
}

/// Read-only FIEMAP of an already pinned exact descriptor. A missing,
/// unsupported, sparse, or ambiguous map returns zero additional credit.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceDenseAllocationFd<
    'local,
>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    dev: jlong,
    ino: jlong,
    length: jlong,
) -> jlong {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::os::fd::FromRawFd;
        if fd < 0 || length <= 0 {
            return 0;
        }
        catch_unwind(AssertUnwindSafe(|| {
            // SAFETY: dup owns a separate handle to the already pinned file.
            let copy = unsafe { libc::dup(fd) };
            if copy < 0 {
                return 0;
            }
            let file = unsafe { std::fs::File::from_raw_fd(copy) };
            crate::molt_reclaim::dense_allocation_unit(&file, dev as u64, ino as u64, length as u64)
                .map_or(0, |unit| unit as jlong)
        }))
        .unwrap_or(0)
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = (fd, dev, ino, length);
        0
    }
}

/// Host Java channels cannot expose their FD without reflection. Open only
/// the exact regular named source, no-follow/no-create/read-only, and verify
/// its dev/ino/EOF on the native descriptor before FIEMAP.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_RustBridge_lowspaceDenseAllocationPath<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    dev: jlong,
    ino: jlong,
    length: jlong,
) -> jlong {
    #[cfg(target_os = "linux")]
    {
        use std::os::unix::fs::OpenOptionsExt;
        if length <= 0 {
            return 0;
        }
        with_safe_env(env, |env| {
            catch_unwind(AssertUnwindSafe(|| {
                let Ok(name) = read_string(env, &path) else {
                    return 0;
                };
                let Ok(file) = std::fs::OpenOptions::new()
                    .read(true)
                    .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK | libc::O_CLOEXEC)
                    .open(name)
                else {
                    return 0;
                };
                crate::molt_reclaim::dense_allocation_unit(
                    &file,
                    dev as u64,
                    ino as u64,
                    length as u64,
                )
                .map_or(0, |unit| unit as jlong)
            }))
            .unwrap_or(0)
        })
    }
    #[cfg(not(target_os = "linux"))]
    {
        let _ = (env, path, dev, ino, length);
        0
    }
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
            // SAFETY: duplicate with close-on-exec; the caller keeps its own descriptor.
            let duped = unsafe { libc::fcntl(fd, libc::F_DUPFD_CLOEXEC, 0) };
            if duped < 0 {
                return -1;
            }
            let file = unsafe { std::fs::File::from_raw_fd(duped) };
            let eff_blk = if blksize > 0 { blksize as u64 } else { 4096 };
            match crate::molt_primitives::punch_hole_aligned(
                &file,
                start as u64,
                end as u64,
                eff_blk,
            ) {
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
