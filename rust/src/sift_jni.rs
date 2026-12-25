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
