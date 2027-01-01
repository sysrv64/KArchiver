//! Cancellation handles are local to Sift, isolated from extraction/test tasks.
use crate::jni_bridge::{finish_json_string, read_string, with_safe_env};
use crate::{ArchiveError, Result};
use jni::{
    EnvUnowned,
    objects::{JClass, JString},
    sys::{jint, jlong},
};
use std::{
    collections::HashMap,
    fs::File,
    panic::{AssertUnwindSafe, catch_unwind},
    sync::{
        Arc, LazyLock, Mutex,
        atomic::{AtomicBool, AtomicI64, Ordering},
    },
};

static NEXT: AtomicI64 = AtomicI64::new(1);
static TASKS: LazyLock<Mutex<HashMap<i64, Arc<AtomicBool>>>> = LazyLock::new(Mutex::default);

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_search_SiftBridge_siftStart(
    _env: EnvUnowned,
    _class: JClass,
) -> jlong {
    catch_unwind(|| {
        let mut tasks = TASKS.lock().unwrap_or_else(|e| e.into_inner());
        if tasks.len() >= 128 {
            return 0;
        }
        let id = NEXT.fetch_add(1, Ordering::Relaxed);
        tasks.insert(id, Arc::new(AtomicBool::new(false)));
        id
    })
    .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_search_SiftBridge_siftCancel(
    _env: EnvUnowned,
    _class: JClass,
    id: jlong,
) {
    let _ = catch_unwind(|| {
        if let Some(token) = TASKS.lock().unwrap_or_else(|e| e.into_inner()).get(&id) {
            token.store(true, Ordering::Relaxed);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_search_SiftBridge_siftFinish(
    _env: EnvUnowned,
    _class: JClass,
    id: jlong,
) {
    let _ = catch_unwind(|| {
        if let Some(token) = TASKS.lock().unwrap_or_else(|e| e.into_inner()).remove(&id) {
            token.store(true, Ordering::Relaxed);
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_search_SiftBridge_siftScan<'local>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    fd: jint,
    request: JString<'local>,
    id: jlong,
) -> JString<'local> {
    with_safe_env(env, |env| {
        let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<String> {
            let token = TASKS
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .get(&id)
                .cloned()
                .ok_or(ArchiveError::Cancelled)?;
            if token.load(Ordering::Relaxed) {
                return Err(ArchiveError::Cancelled);
            }
            let path = read_string(env, &path)?;
            let file = if fd >= 0 {
                crate::io_util::clone_raw_fd(fd)?
            } else {
                open_direct(&path)?
            };
            crate::sift::scan_file(file, &path, &read_string(env, &request)?, &token, fd < 0)
        }));
        finish_json_string(env, "Sift", outcome)
    })
}

/// This symbol is packaged only with the isolated worker feature. Unlike the
/// ordinary scan, a missing or writable descriptor is a terminal error; the
/// basename is never an authority to access another file.
#[cfg(feature = "isolated-zip-inspection")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_kerneldroid_karchiver_data_search_SiftBridge_siftScanIsolated<
    'local,
>(
    env: EnvUnowned<'local>,
    _class: JClass<'local>,
    fd: jint,
    name_hint: JString<'local>,
    request: JString<'local>,
    output: jni::objects::JByteBuffer<'local>,
) -> jint {
    use crate::backend::inspection as inspect;
    use crate::sift::{MAX_ISOLATED_QUERY_BYTES, MAX_ISOLATED_RESULT_BYTES};
    with_safe_env(env, |env| {
        let result = catch_unwind(AssertUnwindSafe(|| -> Result<usize> {
            let invalid = |_| ArchiveError::invalid("invalid isolated Sift arguments");
            if name_hint.is_null() || request.is_null() || output.is_null() || fd < 0 {
                return Err(ArchiveError::invalid("invalid isolated Sift arguments"));
            }
            for (value, max) in [
                (&name_hint, inspect::MAX_HINT_BYTES),
                (&request, MAX_ISOLATED_QUERY_BYTES),
            ] {
                let chars = env
                    .call_method(value, jni::jni_str!("length"), jni::jni_sig!("()I"), &[])
                    .and_then(|v| v.i())
                    .map_err(invalid)?;
                if chars < 0 || chars as usize > max {
                    return Err(ArchiveError::limit("isolated Sift argument length"));
                }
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
                return Err(ArchiveError::invalid("read-only isolated Sift output"));
            }
            let capacity = env.get_direct_buffer_capacity(&output).map_err(invalid)?;
            if capacity == 0 || capacity > MAX_ISOLATED_RESULT_BYTES {
                return Err(ArchiveError::limit("isolated Sift result capacity"));
            }
            let address = env.get_direct_buffer_address(&output).map_err(invalid)?;
            let hint = read_string(env, &name_hint)?;
            let request = read_string(env, &request)?;
            // SAFETY: The worker retains and exclusively owns the writable
            // direct mapping for the lifetime of this synchronous call.
            let output = unsafe { std::slice::from_raw_parts_mut(address, capacity) };
            crate::sift::scan_isolated_fd(fd, &hint, &request, &AtomicBool::new(false), output)
        }));
        if env.exception_check() {
            env.exception_clear();
        }
        match result {
            Ok(Ok(length)) => length as jint,
            Ok(Err(error)) => inspect::status(&error),
            Err(_) => inspect::FAILED,
        }
    })
}

fn open_direct(path: &str) -> Result<File> {
    let mut opts = std::fs::OpenOptions::new();
    opts.read(true);
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        use std::os::unix::fs::OpenOptionsExt;
        // Never wait for a writer on an unexpected FIFO discovered by the directory walk.
        opts.custom_flags(libc::O_NONBLOCK | libc::O_NOFOLLOW);
    }
    Ok(opts.open(path)?)
}
