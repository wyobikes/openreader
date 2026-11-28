//! JNI entry points for `dev.local.androidreader.browser.AdEngine`.
//!
//! An engine lives behind a handle (a pointer kept by the Kotlin side). Every entry point
//! catches panics and answers with the harmless result instead: nothing blocked, nothing hidden.

use std::collections::HashSet;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::RwLock;

use adblock::lists::{FilterSet, ParseOptions};
use adblock::request::Request;
use adblock::resources::Resource;
use adblock::Engine;
use jni::objects::{JByteArray, JClass, JObjectArray, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

type Shared = RwLock<Engine>;

/// Verdicts returned by `nativeCheck`.
const NO_MATCH: jint = 0;
const BLOCK: jint = 1;
/// A rule matched, but an exception rule says the request must be let through.
const EXCEPTION: jint = 2;

fn into_handle(engine: Engine) -> jlong {
    Box::into_raw(Box::new(RwLock::new(engine))) as jlong
}

/// # Safety
/// `handle` must be a value returned by `into_handle` that has not been freed.
unsafe fn shared<'a>(handle: jlong) -> Option<&'a Shared> {
    (handle as *const Shared).as_ref()
}

fn string(env: &mut JNIEnv, value: &JString) -> Option<String> {
    env.get_string(value).ok().map(Into::into)
}

fn new_string(env: &mut JNIEnv, value: &str) -> jstring {
    env.new_string(value).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

/// Builds an engine from filter-list files. A file that cannot be read is skipped.
#[no_mangle]
pub extern "system" fn Java_dev_local_androidreader_browser_AdEngine_nativeBuild<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    paths: JObjectArray<'l>,
) -> jlong {
    let mut files = Vec::new();
    let count = env.get_array_length(&paths).unwrap_or(0);
    for i in 0..count {
        if let Ok(item) = env.get_object_array_element(&paths, i) {
            if let Some(path) = string(&mut env, &JString::from(item)) {
                files.push(path);
            }
        }
    }
    catch_unwind(|| {
        let mut set = FilterSet::new(false);
        for path in files {
            if let Ok(bytes) = std::fs::read(&path) {
                set.add_filter_list(String::from_utf8_lossy(&bytes).into_owned(), ParseOptions::default());
            }
        }
        into_handle(Engine::new_with_filter_set(set))
    })
    .unwrap_or(0)
}

/// Rebuilds an engine from bytes written by `nativeSerialize`. Returns 0 if they are not usable.
#[no_mangle]
pub extern "system" fn Java_dev_local_androidreader_browser_AdEngine_nativeLoad<'l>(
    env: JNIEnv<'l>,
    _class: JClass<'l>,
    saved: JByteArray<'l>,
) -> jlong {
    let Ok(bytes) = env.convert_byte_array(&saved) else { return 0 };
    catch_unwind(|| {
        let mut engine = Engine::default();
        match engine.deserialize(&bytes) {
            Ok(()) => into_handle(engine),
            Err(_) => 0,
        }
    })
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_dev_local_androidreader_browser_AdEngine_nativeSerialize<'l>(
    env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
) -> jbyteArray {
    let bytes = catch_unwind(|| {
        let engine = unsafe { shared(handle) }?.read().ok()?;
        Some(engine.serialize())
    })
    .ok()
    .flatten();
    match bytes {
        Some(bytes) => env.byte_array_from_slice(&bytes).map(|a| a.into_raw()).unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

/// Gives the engine the scripts and stand-in files that some rules refer to by name.
#[no_mangle]
pub extern "system" fn Java_dev_local_androidreader_browser_AdEngine_nativeUseResources<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    json: JString<'l>,
) -> jboolean {
    let Some(json) = string(&mut env, &json) else { return JNI_FALSE };
    let done = catch_unwind(|| {
        let resources: Vec<Resource> = serde_json::from_str(&json).ok()?;
        let mut engine = unsafe { shared(handle) }?.write().ok()?;
        engine.use_resources(resources);
        Some(())
    })
    .ok()
    .flatten();
    if done.is_some() { JNI_TRUE } else { JNI_FALSE }
}

/// Should a request for `url`, made by the page at `source`, be blocked?
#[no_mangle]
pub extern "system" fn Java_dev_local_androidreader_browser_AdEngine_nativeCheck<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    url: JString<'l>,
    source: JString<'l>,
    kind: JString<'l>,
) -> jint {
    let (Some(url), Some(source), Some(kind)) = (string(&mut env, &url), string(&mut env, &source), string(&mut env, &kind)) else {
        return NO_MATCH;
    };
    catch_unwind(AssertUnwindSafe(|| {
        let Some(lock) = (unsafe { shared(handle) }) else { return NO_MATCH };
        let Ok(engine) = lock.read() else { return NO_MATCH };
        let Ok(request) = Request::new(&url, &source, &kind, "get") else { return NO_MATCH };
        let result = engine.check_network_request(&request);
        if result.should_block() {
            BLOCK
        } else if result.exception.is_some() {
            EXCEPTION
        } else {
            NO_MATCH
        }
    }))
    .unwrap_or(NO_MATCH)
}

/// What to hide on the page at `url`, as JSON:
/// `{"hide": [selectors], "exceptions": [...], "script": "...", "generichide": bool}`.
#[no_mangle]
pub extern "system" fn Java_dev_local_androidreader_browser_AdEngine_nativeCosmetics<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    url: JString<'l>,
) -> jstring {
    let Some(url) = string(&mut env, &url) else { return std::ptr::null_mut() };
    let json = catch_unwind(AssertUnwindSafe(|| {
        let engine = unsafe { shared(handle) }?.read().ok()?;
        let found = engine.url_cosmetic_resources(&url);
        let mut hide: Vec<&String> = found.hide_selectors.iter().collect();
        hide.sort();
        let mut exceptions: Vec<&String> = found.exceptions.iter().collect();
        exceptions.sort();
        Some(
            serde_json::json!({
                "hide": hide,
                "exceptions": exceptions,
                "script": found.injected_script,
                "generichide": found.generichide,
            })
            .to_string(),
        )
    }))
    .ok()
    .flatten();
    match json {
        Some(json) => new_string(&mut env, &json),
        None => std::ptr::null_mut(),
    }
}

/// Which general-purpose hiding rules apply to a page that uses the given class and id names.
/// Takes `{"classes": [...], "ids": [...], "exceptions": [...]}` and returns a JSON array of selectors.
#[no_mangle]
pub extern "system" fn Java_dev_local_androidreader_browser_AdEngine_nativeGenericSelectors<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    handle: jlong,
    names: JString<'l>,
) -> jstring {
    let Some(names) = string(&mut env, &names) else { return std::ptr::null_mut() };
    let json = catch_unwind(AssertUnwindSafe(|| {
        let names: serde_json::Value = serde_json::from_str(&names).ok()?;
        let list = |key: &str| -> Vec<String> {
            names[key].as_array().map(|a| a.iter().filter_map(|v| v.as_str().map(String::from)).collect()).unwrap_or_default()
        };
        let exceptions: HashSet<String> = list("exceptions").into_iter().collect();
        let engine = unsafe { shared(handle) }?.read().ok()?;
        let mut selectors = engine.hidden_class_id_selectors(list("classes"), list("ids"), &exceptions);
        selectors.sort();
        serde_json::to_string(&selectors).ok()
    }))
    .ok()
    .flatten();
    match json {
        Some(json) => new_string(&mut env, &json),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_local_androidreader_browser_AdEngine_nativeFree<'l>(_env: JNIEnv<'l>, _class: JClass<'l>, handle: jlong) {
    if handle != 0 {
        // Safety: the Kotlin side frees a handle once, and only when nothing else is using it.
        drop(unsafe { Box::from_raw(handle as *mut Shared) });
    }
}
