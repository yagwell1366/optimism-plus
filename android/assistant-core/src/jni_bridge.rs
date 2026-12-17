//! Panic-safe JNI boundary for `com.ayaf.personalassistant.memory.NativeAssistantBridge`.
//!
//! Every entry point catches Rust panics before crossing FFI and translates `CoreError`
//! into typed Java exceptions without leaking request bodies or secrets.

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::PathBuf;
use std::sync::{Arc, OnceLock};

use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_TRUE};
use jni::JNIEnv;
use serde_json::Value;

use crate::error::{CoreError, Result};
use crate::runtime::AssistantRuntime;

static RUNTIME: OnceLock<Arc<AssistantRuntime>> = OnceLock::new();

fn runtime() -> Result<&'static Arc<AssistantRuntime>> {
    RUNTIME
        .get()
        .ok_or_else(|| CoreError::Internal("Assistant runtime not initialized".into()))
}

fn get_string(env: &mut JNIEnv<'_>, s: &JString<'_>) -> Result<String> {
    env.get_string(s)
        .map(Into::into)
        .map_err(|e| CoreError::Internal(format!("JNI string decode failed: {e}")))
}

fn to_jstring(env: &mut JNIEnv<'_>, text: &str) -> jstring {
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn throw_java_error(env: &mut JNIEnv<'_>, err: &CoreError) {
    let class = match err {
        CoreError::Validation(_) => "java/lang/IllegalArgumentException",
        _ => "java/io/IOException",
    };
    let safe_msg = match err {
        CoreError::Validation(m) => m.as_str(),
        CoreError::NotFound(m) => m.as_str(),
        CoreError::Conflict { message, .. } => message.as_str(),
        CoreError::Cancelled => "Cancelled",
        _ => "Device operation failed.",
    };
    let _ = env.throw_new(class, safe_msg);
}

fn guarded_string<F>(env: &mut JNIEnv<'_>, f: F) -> jstring
where
    F: FnOnce(&mut JNIEnv<'_>) -> Result<String>,
{
    match catch_unwind(AssertUnwindSafe(|| f(env))) {
        Ok(Ok(out)) => to_jstring(env, &out),
        Ok(Err(err)) => {
            throw_java_error(env, &err);
            std::ptr::null_mut()
        }
        Err(_) => {
            let _ = env.throw_new("java/lang/RuntimeException", "Native core panic");
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_ayaf_personalassistant_memory_NativeAssistantBridge_nativeStart(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    data_dir: JString<'_>,
    potion_dir: JString<'_>,
    embedder_json: JString<'_>,
    living_profile: jboolean,
) -> jstring {
    guarded_string(&mut env, |env| {
        let dir = PathBuf::from(get_string(env, &data_dir)?);
        let pdir = PathBuf::from(get_string(env, &potion_dir)?);
        let raw_cfg = get_string(env, &embedder_json)?;
        let cfg_val: Option<Value> = if raw_cfg.trim().is_empty() {
            None
        } else {
            Some(serde_json::from_str(&raw_cfg)?)
        };
        let lp = living_profile == JNI_TRUE;

        if let Some(rt) = RUNTIME.get() {
            let status = if let Some(cfg) = cfg_val.as_ref() {
                rt.configure(cfg, Some(lp))?
            } else {
                rt.memory.set_living_profile_enabled(lp);
                rt.status()?
            };
            return Ok(status.to_string());
        }

        let rt = AssistantRuntime::start(&dir, pdir, cfg_val.as_ref(), lp)?;
        let status = rt.status()?;
        let _ = RUNTIME.set(rt);
        Ok(status.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ayaf_personalassistant_memory_NativeAssistantBridge_nativeStatus(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    guarded_string(&mut env, |_| Ok(runtime()?.status()?.to_string()))
}

#[no_mangle]
pub extern "system" fn Java_com_ayaf_personalassistant_memory_NativeAssistantBridge_nativeConfigure(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    embedder_json: JString<'_>,
    living_profile_tri: jint,
) -> jstring {
    guarded_string(&mut env, |env| {
        let raw = get_string(env, &embedder_json)?;
        let cfg: Value = serde_json::from_str(&raw)?;
        let lp = match living_profile_tri {
            0 => Some(false),
            1 => Some(true),
            _ => None,
        };
        Ok(runtime()?.configure(&cfg, lp)?.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ayaf_personalassistant_memory_NativeAssistantBridge_nativeMaintain(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    provider: JString<'_>,
    base: JString<'_>,
    model: JString<'_>,
    api_key: JString<'_>,
) -> jstring {
    guarded_string(&mut env, |env| {
        let p = get_string(env, &provider)?;
        let b = get_string(env, &base)?;
        let m = get_string(env, &model)?;
        let k = get_string(env, &api_key)?;
        Ok(runtime()?.maintain(&p, &b, &m, &k)?.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ayaf_personalassistant_memory_NativeAssistantBridge_nativeRegenerateProfile(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    provider: JString<'_>,
    base: JString<'_>,
    model: JString<'_>,
    api_key: JString<'_>,
) -> jstring {
    guarded_string(&mut env, |env| {
        let p = get_string(env, &provider)?;
        let b = get_string(env, &base)?;
        let m = get_string(env, &model)?;
        let k = get_string(env, &api_key)?;
        Ok(runtime()?.regenerate_profile(&p, &b, &m, &k)?.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ayaf_personalassistant_memory_NativeAssistantBridge_nativePlan(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    claim: jboolean,
) -> jstring {
    guarded_string(&mut env, |_| {
        Ok(runtime()?.plan(claim == JNI_TRUE)?.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ayaf_personalassistant_memory_NativeAssistantBridge_nativeRequest(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    method: JString<'_>,
    path: JString<'_>,
    body: JString<'_>,
) -> jstring {
    guarded_string(&mut env, |env| {
        let m = get_string(env, &method)?;
        let p = get_string(env, &path)?;
        let b = get_string(env, &body)?;
        Ok(runtime()?.request(&m, &p, &b)?.to_string())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ayaf_personalassistant_memory_NativeAssistantBridge_nativeStartStream(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    path: JString<'_>,
    body: JString<'_>,
) -> jlong {
    match catch_unwind(AssertUnwindSafe(|| -> Result<u64> {
        let p = get_string(&mut env, &path)?;
        let b = get_string(&mut env, &body)?;
        runtime()?.start_stream(&p, &b)
    })) {
        Ok(Ok(handle)) => handle as jlong,
        Ok(Err(err)) => {
            throw_java_error(&mut env, &err);
            0
        }
        Err(_) => {
            let _ = env.throw_new("java/lang/RuntimeException", "Native stream panic");
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_ayaf_personalassistant_memory_NativeAssistantBridge_nativeNextStreamEvent(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    match catch_unwind(AssertUnwindSafe(|| -> Option<String> {
        let rt = RUNTIME.get()?;
        rt.next_stream_event(handle as u64)
    })) {
        Ok(Some(ev)) => to_jstring(&mut env, &ev),
        Ok(None) => std::ptr::null_mut(),
        Err(_) => {
            let _ = env.throw_new("java/lang/RuntimeException", "Native stream panic");
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_ayaf_personalassistant_memory_NativeAssistantBridge_nativeCancelStream(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(rt) = RUNTIME.get() {
            rt.cancel_stream(handle as u64);
        }
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_ayaf_personalassistant_memory_NativeAssistantBridge_nativeCloseStream(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(rt) = RUNTIME.get() {
            rt.close_stream(handle as u64);
        }
    }));
}
