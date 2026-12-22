//! Lightweight JNI bridge for background Freenet dApp contract alerts.
//!
//! Intentionally independent of `freenet-core` so it compiles quickly and ships
//! alongside `libfreenet.so` in both JNI and prebuilt-node APK builds.

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;

use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::jstring;
use serde::Serialize;

mod engine;
mod terraflux;

#[derive(Serialize)]
struct Envelope<T: Serialize> {
    ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    data: Option<T>,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

fn ok_json<T: Serialize>(data: T) -> String {
    serde_json::to_string(&Envelope {
        ok: true,
        data: Some(data),
        error: None,
    })
    .unwrap_or_else(|_| r#"{"ok":false,"error":"serialize failed"}"#.to_owned())
}

fn err_json(msg: impl Into<String>) -> String {
    serde_json::to_string(&Envelope::<()> {
        ok: false,
        data: None,
        error: Some(msg.into()),
    })
    .unwrap_or_else(|_| r#"{"ok":false,"error":"serialize failed"}"#.to_owned())
}

fn jni_json(env: &mut JNIEnv, f: impl FnOnce(&mut JNIEnv) -> String) -> jstring {
    let json = match catch_unwind(AssertUnwindSafe(|| f(env))) {
        Ok(s) => s,
        Err(_) => err_json("watcher panicked across JNI boundary"),
    };
    match env.new_string(json) {
        Ok(s) => s.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_freenet_androidnode_DappWatcherBridge_nativeStartWatcher(
    mut env: JNIEnv,
    _class: JClass,
    config_json: JString,
) -> jstring {
    jni_json(&mut env, |env| match env.get_string(&config_json) {
        Ok(cfg) => match engine::watcher_manager().and_then(|m| m.start(&cfg.to_string_lossy())) {
            Ok(status) => ok_json(status),
            Err(e) => err_json(e),
        },
        Err(e) => err_json(format!("invalid JNI config string: {e}")),
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_freenet_androidnode_DappWatcherBridge_nativeStopWatcher(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    jni_json(&mut env, |_| match engine::watcher_manager() {
        Ok(m) => ok_json(m.stop()),
        Err(e) => err_json(e),
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_freenet_androidnode_DappWatcherBridge_nativePollAlerts(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    jni_json(&mut env, |_| match engine::watcher_manager() {
        Ok(m) => ok_json(m.poll_alerts()),
        Err(e) => err_json(e),
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_freenet_androidnode_DappWatcherBridge_nativeWatcherStatus(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    jni_json(&mut env, |_| match engine::watcher_manager() {
        Ok(m) => ok_json(m.status()),
        Err(e) => err_json(e),
    })
}
