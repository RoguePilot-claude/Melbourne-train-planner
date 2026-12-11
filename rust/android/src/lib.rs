//! Melbourne train planner for Android, all in Rust: the routing core plus a Slint UI.
//!
//! Timetable flow: "Download timetable" fetches the official Transport Victoria zip
//! (about 263 MB) into the app's private storage, keeps only the metro train part
//! (2/google_transit.zip), parses it and saves a ~12 MB cache that loads in well under a
//! second on later starts. "Import zip" takes the newest .zip in the app's external files
//! folder (Android/data/au.trainplanner.rust/files), for copying a zip over from a PC.

use slint::{ComponentHandle, ModelRc, SharedString, VecModel};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use trainplanner_core::session::{OptionView, PinSpec, Session};
use trainplanner_core::{clock, parse_clock, Date, Feed};

slint::include_modules!();

const GTFS_URL: &str = "https://opendata.transport.vic.gov.au/dataset/3f4e292e-7f8a-4ffe-831f-1953be0fe448/\
resource/8af7737c-5c9e-4022-aa98-911aa04370a7/download/gtfs.zip";
const CACHE_FILE: &str = "feed.cache";

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
fn android_main(app: slint::android::AndroidApp) {
    android_logger::init_once(android_logger::Config::default().with_max_level(log::LevelFilter::Info).with_tag("trainplanner"));
    let data = app.internal_data_path().unwrap_or_else(|| PathBuf::from("/data/local/tmp"));
    let external = app.external_data_path();
    slint::android::init(app).expect("Slint Android init failed");
    if let Err(e) = run(data, external) {
        log::error!("app stopped: {e}");
    }
}

/// Local date and time from the phone's time zone (bionic's localtime reads it).
fn local_now() -> (Date, i32) {
    unsafe {
        let t = libc::time(std::ptr::null_mut());
        let mut tm: libc::tm = std::mem::zeroed();
        libc::localtime_r(&t, &mut tm);
        let date = Date::from_ymd(tm.tm_year + 1900, (tm.tm_mon + 1) as u32, tm.tm_mday as u32);
        (date, tm.tm_hour * 3600 + tm.tm_min * 60)
    }
}

struct App {
    session: Session,
    data_dir: PathBuf,
    external_dir: Option<PathBuf>,
    suggestions: Vec<PinSpec>,
}

type Shared = Arc<Mutex<App>>;

pub fn run(data_dir: PathBuf, external_dir: Option<PathBuf>) -> Result<(), slint::PlatformError> {
    let _ = std::fs::create_dir_all(&data_dir);
    if let Some(d) = &external_dir {
        let _ = std::fs::create_dir_all(d);
    }
    let ui = AppWindow::new()?;
    let (_, now) = local_now();
    ui.set_time_text(clock(now).into());
    ui.set_day_offset(0);
    ui.set_top_inset(36.0);
    let app: Shared = Arc::new(Mutex::new(App { session: Session::default(), data_dir, external_dir, suggestions: Vec::new() }));
    refresh_date_label(&ui);

    // Load the saved timetable in the background.
    {
        let cache = app.lock().unwrap().data_dir.join(CACHE_FILE);
        if cache.exists() {
            ui.set_busy("Loading saved timetable…".into());
            spawn_load(&ui, &app, move |_| Feed::load_cache(&cache).map_err(|e| e.to_string()), false);
        }
    }

    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_download(move || {
        let ui = weak.unwrap();
        let dir = a.lock().unwrap().data_dir.clone();
        ui.set_error("".into());
        ui.set_busy("Downloading timetable (about 263 MB, use Wi-Fi)…".into());
        ui.set_progress(0.0);
        spawn_load(&ui, &a, move |progress| download_and_import(&dir, progress), true);
    });

    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_import_local(move || {
        let ui = weak.unwrap();
        let (dir, ext) = {
            let g = a.lock().unwrap();
            (g.data_dir.clone(), g.external_dir.clone())
        };
        ui.set_error("".into());
        let Some(zip) = ext.as_deref().and_then(newest_zip) else {
            let folder = ext.map(|p| p.display().to_string()).unwrap_or_else(|| "the app's files folder".into());
            ui.set_error(
                format!("No .zip found. Copy gtfs.zip (or the smaller 2/google_transit.zip from inside it) into {folder}, then tap Import zip.")
                    .into(),
            );
            return;
        };
        ui.set_busy(format!("Importing {}…", zip.file_name().unwrap_or_default().to_string_lossy()).into());
        ui.set_progress(-1.0);
        spawn_load(&ui, &a, move |_| import_zip(&zip, &dir), true);
    });

    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_from_edited(move |text| {
        let ui = weak.unwrap();
        let date = selected_date(&ui);
        let m = a.lock().unwrap().session.search(date, &text, 6);
        ui.set_from_matches(strings(m));
        refresh_suggestions(&ui, &a);
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_to_edited(move |text| {
        let ui = weak.unwrap();
        let date = selected_date(&ui);
        let m = a.lock().unwrap().session.search(date, &text, 6);
        ui.set_to_matches(strings(m));
        refresh_suggestions(&ui, &a);
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_from_picked(move |name| {
        let ui = weak.unwrap();
        ui.set_from_text(name);
        ui.set_from_matches(strings(vec![]));
        refresh_suggestions(&ui, &a);
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_to_picked(move |name| {
        let ui = weak.unwrap();
        ui.set_to_text(name);
        ui.set_to_matches(strings(vec![]));
        refresh_suggestions(&ui, &a);
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_swap(move || {
        let ui = weak.unwrap();
        let (f, t) = (ui.get_from_text(), ui.get_to_text());
        ui.set_from_text(t);
        ui.set_to_text(f);
        a.lock().unwrap().session.pins.clear();
        refresh_suggestions(&ui, &a);
    });
    let weak = ui.as_weak();
    ui.on_now(move || {
        let ui = weak.unwrap();
        let (_, now) = local_now();
        ui.set_time_text(clock(now).into());
        ui.set_day_offset(0);
        refresh_date_label(&ui);
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_set_day(move |d| {
        let ui = weak.unwrap();
        ui.set_day_offset(d);
        refresh_date_label(&ui);
        refresh_suggestions(&ui, &a);
    });
    ui.on_time_edited(|_| {});
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_toggle(move |i| {
        let ui = weak.unwrap();
        {
            let mut g = a.lock().unwrap();
            if let Some(p) = g.suggestions.get(i as usize).cloned() {
                g.session.toggle(p);
            }
        }
        refresh_suggestions(&ui, &a);
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_clear_pins(move || {
        let ui = weak.unwrap();
        a.lock().unwrap().session.pins.clear();
        refresh_suggestions(&ui, &a);
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_plan(move || {
        let ui = weak.unwrap();
        plan(&ui, &a);
    });

    ui.run()
}

fn strings(v: Vec<String>) -> ModelRc<SharedString> {
    ModelRc::new(VecModel::from(v.into_iter().map(SharedString::from).collect::<Vec<_>>()))
}

fn selected_date(ui: &AppWindow) -> Date {
    local_now().0.add_days(ui.get_day_offset())
}

fn refresh_date_label(ui: &AppWindow) {
    let d = selected_date(ui);
    ui.set_date_label(format!("{} {}", d.weekday_name(), d).into());
}

fn refresh_suggestions(ui: &AppWindow, app: &Shared) {
    let date = selected_date(ui);
    let mut g = app.lock().unwrap();
    let from = g.session.resolve(date, &ui.get_from_text());
    let to = g.session.resolve(date, &ui.get_to_text());
    let list = match (from, to) {
        (Some(f), Some(t)) => g.session.suggestions(date, &f, &t),
        _ => Vec::new(),
    };
    let pins = g.session.pins.clone();
    let rows: Vec<Suggestion> = list
        .iter()
        .map(|(spec, label)| Suggestion {
            label: label.into(),
            pinned: pins.iter().position(|p| p == spec).map(|i| i as i32 + 1).unwrap_or(0),
        })
        .collect();
    g.suggestions = list.into_iter().map(|(s, _)| s).collect();
    ui.set_pinned_label(g.session.pinned_label(date).into());
    ui.set_suggestions(ModelRc::new(VecModel::from(rows)));
}

fn plan(ui: &AppWindow, app: &Shared) {
    let date = selected_date(ui);
    let Some(time) = parse_clock(&ui.get_time_text()) else {
        ui.set_error("Leave time should look like 08:00".into());
        return;
    };
    ui.set_error("".into());
    let started = std::time::Instant::now();
    let result = {
        let mut g = app.lock().unwrap();
        g.session.plan(date, &ui.get_from_text(), &ui.get_to_text(), time)
    };
    match result {
        Ok(rows) => {
            ui.set_result_note(
                format!(
                    "{} option{}, planned in {} ms for {} {}",
                    rows.len(),
                    if rows.len() == 1 { "" } else { "s" },
                    started.elapsed().as_millis(),
                    date.weekday_name(),
                    date
                )
                .into(),
            );
            ui.set_results(ModelRc::new(VecModel::from(rows.into_iter().map(option_row).collect::<Vec<_>>())));
        }
        Err(e) => {
            ui.set_error(e.into());
            ui.set_results(ModelRc::new(VecModel::from(Vec::<OptionRow>::new())));
            ui.set_result_note("".into());
        }
    }
}

fn option_row(v: OptionView) -> OptionRow {
    OptionRow {
        label: v.label.into(),
        arrive: v.arrive.into(),
        minutes: v.minutes.into(),
        changes: v.changes.into(),
        wait: v.wait.into(),
        walk: v.walk.into(),
        same_as_fastest: v.same_as_fastest,
        fastest: v.fastest,
        has_journey: v.has_journey,
        legs: ModelRc::new(VecModel::from(
            v.legs
                .into_iter()
                .map(|l| LegRow { kind: l.kind.into(), title: l.title.into(), detail: l.detail.into(), note: l.note.into() })
                .collect::<Vec<_>>(),
        )),
    }
}

/// Progress callback: (message, fraction or -1 for unknown).
type Progress = Box<dyn Fn(String, f32) + Send>;

/// Runs `work` on a thread, then installs the feed in the session and updates the UI.
fn spawn_load(
    ui: &AppWindow,
    app: &Shared,
    work: impl FnOnce(&Progress) -> Result<Feed, String> + Send + 'static,
    save: bool,
) {
    let weak = ui.as_weak();
    let app = app.clone();
    std::thread::spawn(move || {
        let w = weak.clone();
        let progress: Progress = Box::new(move |msg, frac| {
            let _ = w.upgrade_in_event_loop(move |ui| {
                ui.set_busy(msg.into());
                ui.set_progress(frac);
            });
        });
        let started = std::time::Instant::now();
        let result = work(&progress).and_then(|feed| {
            if save {
                progress("Saving timetable…".into(), -1.0);
                let path = app.lock().unwrap().data_dir.join(CACHE_FILE);
                feed.save_cache(&path).map_err(|e| e.to_string())?;
            }
            Ok(feed)
        });
        let secs = started.elapsed().as_secs_f32();
        let summary = result.as_ref().ok().map(|f| feed_summary(f, secs));
        let feed = result.map(Arc::new);
        let warnings = match &feed {
            Ok(f) => {
                let mut g = app.lock().unwrap();
                g.session.set_feed(f.clone());
                g.session.ensure(local_now().0).unwrap_or_default()
            }
            Err(_) => Vec::new(),
        };
        let _ = weak.upgrade_in_event_loop(move |ui| {
            ui.set_busy("".into());
            match feed {
                Ok(_) => {
                    ui.set_ready(true);
                    ui.set_feed_summary(summary.unwrap_or_default().into());
                    ui.set_warnings(strings(warnings));
                    refresh_suggestions(&ui, &app);
                }
                Err(e) => ui.set_error(e.into()),
            }
        });
    });
}

fn feed_summary(f: &Feed, secs: f32) -> String {
    let range = f.date_range().map(|(a, b)| format!(", covers {a} to {b}")).unwrap_or_default();
    format!("Metro trains: {} trips, {} stop times{range}. Loaded in {secs:.1} s.", f.trips.len(), f.stop_time_count())
}

fn newest_zip(dir: &Path) -> Option<PathBuf> {
    std::fs::read_dir(dir)
        .ok()?
        .filter_map(Result::ok)
        .filter(|e| e.path().extension().is_some_and(|x| x.eq_ignore_ascii_case("zip")))
        .max_by_key(|e| e.metadata().and_then(|m| m.modified()).ok())
        .map(|e| e.path())
}

/// Reads a full Victorian zip or a plain metro zip into a feed.
fn import_zip(zip: &Path, data_dir: &Path) -> Result<Feed, String> {
    // Keep only the metro part on disk when given the full download.
    let metro = data_dir.join("metro.zip");
    let src = if Feed::extract_metro_zip(zip, &metro).map_err(|e| e.to_string())? { metro.as_path() } else { zip };
    let feed = Feed::read_zip_file(src).map_err(|e| e.to_string());
    let _ = std::fs::remove_file(&metro);
    feed
}

/// Reports download progress every 2 MB while the zip streams through.
struct Counting<'a, R> {
    inner: R,
    done: u64,
    last: u64,
    total: Option<u64>,
    progress: &'a Progress,
}

impl<R: Read> Read for Counting<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.done += n as u64;
        if self.done - self.last > 2 << 20 {
            self.last = self.done;
            let mb = self.done as f32 / 1_048_576.0;
            match self.total {
                Some(t) => (self.progress)(
                    format!("Downloading timetable… {mb:.0} of {:.0} MB", t as f32 / 1_048_576.0),
                    self.done as f32 / t as f32,
                ),
                None => (self.progress)(format!("Downloading timetable… {mb:.0} MB"), -1.0),
            }
        }
        Ok(n)
    }
}

/// Streams the download and keeps only the metro train zip (about 26 MB): the 300 MB
/// file is never written to the phone, and the connection closes as soon as it's copied.
fn download_and_import(data_dir: &Path, progress: &Progress) -> Result<Feed, String> {
    let metro = data_dir.join("metro.zip.part");
    let resp = ureq::get(GTFS_URL).call().map_err(|e| format!("Download failed: {e}"))?;
    let total: Option<u64> = resp.header("Content-Length").and_then(|v| v.parse().ok());
    let reader = Counting { inner: resp.into_reader(), done: 0, last: 0, total, progress };
    let mut out = std::io::BufWriter::new(std::fs::File::create(&metro).map_err(|e| e.to_string())?);
    let found = Feed::extract_metro_zip_from_stream(reader, &mut out)
        .map_err(|e| format!("Download failed: {e}. Check the connection and try again."));
    let flushed = out.flush().map_err(|e| e.to_string());
    drop(out);
    let result = match (found, flushed) {
        (Ok(true), Ok(())) => {
            progress("Reading metro train timetable…".into(), -1.0);
            Feed::read_zip_file(&metro).map_err(|e| e.to_string())
        }
        (Ok(false), _) => Err("The download has no metro train timetable (folder 2). Has the file changed?".into()),
        (Err(e), _) | (_, Err(e)) => Err(e),
    };
    let _ = std::fs::remove_file(&metro);
    result
}
