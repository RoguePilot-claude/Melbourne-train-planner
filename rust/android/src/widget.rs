//! The home-screen widget's Rust side. The widget itself is a small Java class
//! (java/au/trainplanner/rust/TripWidget.java) that build-apk.sh adds to the APK; it calls
//! [Java_au_trainplanner_rust_TripWidget_nativeView] for the lines to show, and the app calls
//! [refresh] so the widget redraws when saved trips, settings or the timetable change.

use super::{download_live, local_now, CACHE_FILE, FAVOURITES_FILE, LIVE_KEY_FILE, SETTINGS_FILE, WIDGET_TRIP_FILE};
use jni::objects::{JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jstring};
use jni::JNIEnv;
use std::ffi::c_void;
use std::path::Path;
use std::sync::atomic::{AtomicPtr, Ordering};
use std::sync::{Arc, Mutex};
use std::time::SystemTime;
use trainplanner_core::favourites;
use trainplanner_core::session::Session;
use trainplanner_core::settings::Settings;
use trainplanner_core::widget::{widget_view, LiveState};
use trainplanner_core::Feed;

/// The timetable loaded for the widget, kept while the app's process lives, with the time
/// the saved timetable file was written so a new download is picked up.
static LOADED: Mutex<Option<(SystemTime, Session)>> = Mutex::new(None);

/// The widget's lines for the saved trip it shows (the way back when `reverse`), encoded as
/// [trainplanner_core::widget::WidgetView::encode] describes.
pub fn widget_text(dir: &Path, reverse: bool) -> String {
    let read = |name: &str| std::fs::read_to_string(dir.join(name)).unwrap_or_default();
    let favs = favourites::decode(&read(FAVOURITES_FILE));
    let choice = read(WIDGET_TRIP_FILE).trim().parse::<usize>().unwrap_or(0);
    let settings = Settings::decode(&read(SETTINGS_FILE));
    let key = read(LIVE_KEY_FILE).trim().to_string();
    let (date, now) = local_now();

    let mut loaded = LOADED.lock().unwrap_or_else(|e| e.into_inner());
    let cache = dir.join(CACHE_FILE);
    let stamp = std::fs::metadata(&cache).and_then(|m| m.modified()).ok();
    if !favs.is_empty() && stamp.is_some() && loaded.as_ref().map(|l| l.0) != stamp {
        *loaded = None;
        match Feed::load_cache(&cache) {
            Ok(feed) => {
                let mut s = Session::default();
                s.set_feed(Arc::new(feed));
                *loaded = stamp.map(|t| (t, s));
            }
            Err(e) => log::warn!("widget: couldn't load the timetable: {e}"),
        }
    }
    let mut empty = Session::default();
    let session = match loaded.as_mut() {
        Some(l) if stamp.is_some() => &mut l.1,
        _ => &mut empty,
    };
    session.set_settings(settings);
    let live = if key.is_empty() || favs.is_empty() || !session.has_feed() {
        None
    } else {
        Some(download_live(&key).map_err(|e| log::warn!("widget: live info: {e}")))
    };
    let state = match &live {
        None => LiveState::Off,
        Some(Err(())) => LiveState::Failed,
        Some(Ok(f)) => LiveState::Loaded(f),
    };
    widget_view(session, &favs, choice, reverse, date, now, state).encode()
}

/// Called by TripWidget.nativeView(String dataDir, boolean reverse).
#[unsafe(no_mangle)]
pub extern "system" fn Java_au_trainplanner_rust_TripWidget_nativeView<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    dir: JString<'l>,
    reverse: jboolean,
) -> jstring {
    let dir: String = match env.get_string(&dir) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let text = std::panic::catch_unwind(|| widget_text(Path::new(&dir), reverse != 0))
        .unwrap_or_else(|_| "Trains (Rust)\u{1e}\u{1e}0\u{1e}Something went wrong working out the trains.".into());
    env.new_string(text).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

static VM: AtomicPtr<c_void> = AtomicPtr::new(std::ptr::null_mut());
static ACTIVITY: AtomicPtr<c_void> = AtomicPtr::new(std::ptr::null_mut());

/// Keeps the Java VM and the app's activity, so [refresh] can reach the widget.
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
pub fn set_java(vm: *mut c_void, activity: *mut c_void) {
    VM.store(vm, Ordering::Relaxed);
    ACTIVITY.store(activity, Ordering::Relaxed);
}

/// Asks any widgets on the home screen to redraw. Does nothing off Android or when there are
/// none; a failure is only logged, since the widget also refreshes by itself.
pub fn refresh() {
    let (vm, activity) = (VM.load(Ordering::Relaxed), ACTIVITY.load(Ordering::Relaxed));
    if vm.is_null() || activity.is_null() {
        return;
    }
    if let Err(e) = call_refresh(vm, activity) {
        log::warn!("widget refresh: {e}");
    }
}

fn call_refresh(vm: *mut c_void, activity: *mut c_void) -> Result<(), String> {
    // SAFETY: both pointers come from the running NativeActivity and live as long as it.
    let vm = unsafe { jni::JavaVM::from_raw(vm as *mut jni::sys::JavaVM) }.map_err(|e| e.to_string())?;
    let mut env = vm.attach_current_thread().map_err(|e| e.to_string())?;
    let activity = unsafe { JObject::from_raw(activity as jni::sys::jobject) };
    // The app's own classes are found through its class loader, not from a native thread.
    let result = (|| -> jni::errors::Result<()> {
        let loader = env.call_method(&activity, "getClassLoader", "()Ljava/lang/ClassLoader;", &[])?.l()?;
        let name = env.new_string("au.trainplanner.rust.TripWidget")?;
        let class = env.call_method(&loader, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;", &[JValue::Object(&name)])?.l()?;
        let class = JClass::from(class);
        env.call_static_method(&class, "refreshAll", "(Landroid/content/Context;)V", &[JValue::Object(&activity)])?;
        Ok(())
    })();
    if result.is_err() {
        let _ = env.exception_clear();
    }
    result.map_err(|e| e.to_string())
}
