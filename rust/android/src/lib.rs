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
use trainplanner_core::map::{JourneyMap, MapLegKind, MapStopRole, TrackShapes, View};
use trainplanner_core::planner::REASONABLE_EXTRA_MINUTES;
use trainplanner_core::session::{OptionView, Session};
use trainplanner_core::{clock, entered_time, time_entry, Date as Day, Feed};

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
fn local_now() -> (Day, i32) {
    unsafe {
        let t = libc::time(std::ptr::null_mut());
        let mut tm: libc::tm = std::mem::zeroed();
        libc::localtime_r(&t, &mut tm);
        let date = Day::from_ymd(tm.tm_year + 1900, (tm.tm_mon + 1) as u32, tm.tm_mday as u32);
        (date, tm.tm_hour * 3600 + tm.tm_min * 60)
    }
}

struct App {
    session: Session,
    data_dir: PathBuf,
    external_dir: Option<PathBuf>,
    /// The leave-time box as it was after the last edit, to tell typing from deleting.
    time_text: String,
    /// The map of each option in the last plan, and which one is shown.
    maps: Vec<MapEntry>,
    selected: usize,
    view: View,
    /// Set until the map has a size, so the journey is fitted once it does.
    fit_pending: bool,
}

type Shared = Arc<Mutex<App>>;

/// What the Map tab shows for one option: its title, a line under it, and the drawing.
#[derive(Clone)]
struct MapEntry {
    title: String,
    subtitle: String,
    map: Option<JourneyMap>,
}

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
    let app: Shared = Arc::new(Mutex::new(App {
        session: Session::default(),
        data_dir,
        external_dir,
        time_text: clock(now),
        maps: Vec::new(),
        selected: 0,
        view: View::new(0.0, 0.0),
        fit_pending: false,
    }));
    refresh_date_label(&ui);
    ui.set_options_note(format!("Plan lists every place to change that gets you there within {REASONABLE_EXTRA_MINUTES} minutes of the fastest trip, quickest first.").into());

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
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_to_edited(move |text| {
        let ui = weak.unwrap();
        let date = selected_date(&ui);
        let m = a.lock().unwrap().session.search(date, &text, 6);
        ui.set_to_matches(strings(m));
    });
    let weak = ui.as_weak();
    ui.on_from_picked(move |name| {
        let ui = weak.unwrap();
        ui.set_from_text(name);
        ui.set_from_matches(strings(vec![]));
    });
    let weak = ui.as_weak();
    ui.on_to_picked(move |name| {
        let ui = weak.unwrap();
        ui.set_to_text(name);
        ui.set_to_matches(strings(vec![]));
    });
    let weak = ui.as_weak();
    ui.on_swap(move || {
        let ui = weak.unwrap();
        let (f, t) = (ui.get_from_text(), ui.get_to_text());
        ui.set_from_text(t);
        ui.set_to_text(f);
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_now(move || {
        let ui = weak.unwrap();
        let (_, now) = local_now();
        a.lock().unwrap().time_text = clock(now);
        ui.set_time_text(clock(now).into());
        ui.set_day_offset(0);
        refresh_date_label(&ui);
    });
    let weak = ui.as_weak();
    ui.on_set_day(move |d| {
        let ui = weak.unwrap();
        ui.set_day_offset(d);
        refresh_date_label(&ui);
    });
    let weak = ui.as_weak();
    ui.on_open_date_picker(move || {
        let ui = weak.unwrap();
        let (y, m, d) = selected_date(&ui).ymd();
        ui.set_picker_year(y);
        ui.set_picker_month(m as i32);
        ui.set_picker_day(d as i32);
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_date_picked(move |y, m, d| {
        let ui = weak.unwrap();
        if !(1..=12).contains(&m) || !(1..=31).contains(&d) {
            return;
        }
        let date = Day::from_ymd(y, m as u32, d as u32);
        if let Some((first, last)) = a.lock().unwrap().session.date_range() {
            if date < first || date > last {
                ui.set_error(format!("The timetable has trains from {first} to {last}. Pick a day in that range, or download a newer timetable.").into());
                return;
            }
        }
        ui.set_error("".into());
        ui.set_day_offset(date.0 - local_now().0 .0);
        refresh_date_label(&ui);
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_time_edited(move |text| {
        let ui = weak.unwrap();
        let mut g = a.lock().unwrap();
        let tidy = time_entry(&g.time_text, &text);
        g.time_text = tidy.clone();
        if tidy != text.as_str() {
            ui.set_time_text(tidy.into());
        }
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_plan(move || {
        let ui = weak.unwrap();
        plan(&ui, &a);
    });

    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_select(move |i| {
        let ui = weak.unwrap();
        {
            let mut g = a.lock().unwrap();
            if i < 0 || i as usize >= g.maps.len() {
                return;
            }
            g.selected = i as usize;
            g.fit_pending = true;
        }
        ui.set_selected(i);
        show_selected_map(&ui, &a);
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_map_resized(move |w, h| {
        let ui = weak.unwrap();
        if w <= 0.0 || h <= 0.0 {
            return;
        }
        {
            let mut g = a.lock().unwrap();
            let (w, h) = (w as f64, h as f64);
            // A new size (full screen, or the phone turned): fit the journey again.
            if (g.view.width - w).abs() > 1.0 || (g.view.height - h).abs() > 1.0 {
                g.fit_pending = true;
            }
            g.view.resize(w, h);
        }
        draw_map(&ui, &a);
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_map_pan(move |dx, dy| {
        let ui = weak.unwrap();
        a.lock().unwrap().view.pan(dx as f64, dy as f64);
        draw_map(&ui, &a);
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_map_zoom(move |f| {
        let ui = weak.unwrap();
        {
            let mut g = a.lock().unwrap();
            let (w, h) = (g.view.width, g.view.height);
            g.view.zoom(f as f64, w / 2.0, h / 2.0);
        }
        draw_map(&ui, &a);
    });
    let weak = ui.as_weak();
    let a = app.clone();
    ui.on_map_fit(move || {
        let ui = weak.unwrap();
        a.lock().unwrap().fit_pending = true;
        draw_map(&ui, &a);
    });

    ui.run()
}

fn strings(v: Vec<String>) -> ModelRc<SharedString> {
    ModelRc::new(VecModel::from(v.into_iter().map(SharedString::from).collect::<Vec<_>>()))
}

fn selected_date(ui: &AppWindow) -> Day {
    local_now().0.add_days(ui.get_day_offset())
}

fn refresh_date_label(ui: &AppWindow) {
    let d = selected_date(ui);
    let offset = ui.get_day_offset();
    let when = match offset {
        0 => "today, ".to_string(),
        1 => "tomorrow, ".to_string(),
        _ => String::new(),
    };
    ui.set_date_label(format!("{when}{} {}", d.weekday_name(), d).into());
}

fn plan(ui: &AppWindow, app: &Shared) {
    let date = selected_date(ui);
    let Some(time) = entered_time(&ui.get_time_text()) else {
        ui.set_error("Type the leave time as four digits, like 0830 for 08:30".into());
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
            {
                let mut g = app.lock().unwrap();
                let n = rows.len();
                g.maps = rows
                    .iter()
                    .enumerate()
                    .map(|(i, r)| MapEntry {
                        title: r.label.clone(),
                        subtitle: format!(
                            "Option {} of {n}, arrive {}{}",
                            i + 1,
                            r.arrive,
                            if r.fastest { ", fastest" } else { "" }
                        ),
                        map: r.map.clone(),
                    })
                    .collect();
                g.selected = 0;
                g.fit_pending = true;
            }
            ui.set_selected(0);
            ui.set_results(ModelRc::new(VecModel::from(rows.into_iter().map(option_row).collect::<Vec<_>>())));
            show_selected_map(ui, app);
        }
        Err(e) => {
            ui.set_error(e.into());
            ui.set_results(ModelRc::new(VecModel::from(Vec::<OptionRow>::new())));
            ui.set_result_note("".into());
            app.lock().unwrap().maps.clear();
        }
    }
}

/// Puts the selected option's title, legend and (once the map has a size) drawing on screen.
fn show_selected_map(ui: &AppWindow, app: &Shared) {
    let (title, subtitle, legend, empty) = {
        let g = app.lock().unwrap();
        match g.maps.get(g.selected) {
            Some(e) => match &e.map {
                Some(m) => (e.title.clone(), e.subtitle.clone(), legend_rows(m), m.is_empty()),
                None => (e.title.clone(), e.subtitle.clone(), Vec::new(), true),
            },
            None => (String::new(), String::new(), Vec::new(), true),
        }
    };
    ui.set_map_title(title.into());
    ui.set_map_subtitle(subtitle.into());
    ui.set_map_legend(ModelRc::new(VecModel::from(legend)));
    ui.set_map_empty(empty);
    draw_map(ui, app);
}

fn legend_rows(m: &JourneyMap) -> Vec<LegendRow> {
    m.legs
        .iter()
        .map(|l| LegendRow {
            color: slint::Color::from_argb_encoded(l.color),
            text: match l.kind {
                MapLegKind::Walk => "Walk (dashed)".into(),
                MapLegKind::Bus => format!("{} (dashed)", l.line.as_deref().unwrap_or("Bus")).into(),
                MapLegKind::Train => format!("{} train", l.line.as_deref().unwrap_or("")).into(),
            },
        })
        .collect()
}

/// The network in grey, the journey in its line colours, station markers on top.
fn draw_map(ui: &AppWindow, app: &Shared) {
    let mut g = app.lock().unwrap();
    if g.view.width <= 0.0 || g.view.height <= 0.0 {
        return;
    }
    let Some(map) = g.maps.get(g.selected).and_then(|e| e.map.clone()) else { return };
    if g.fit_pending {
        if let Some(b) = map.bounds() {
            // Room at the sides for the station names next to the end markers.
            let pad = (g.view.width / 5.0).clamp(36.0, 90.0);
            g.view.fit(b, pad);
        }
        g.fit_pending = false;
    }
    let view = g.view;
    let track: Option<Arc<TrackShapes>> = g.session.track();
    drop(g);
    let (network, lines, markers) = render(&map, track.as_deref(), &view);
    ui.set_map_network(network.into());
    ui.set_map_lines(ModelRc::new(VecModel::from(lines)));
    ui.set_map_markers(ModelRc::new(VecModel::from(markers)));
    ui.set_map_scale(scale_text(&view).into());
}

fn render(map: &JourneyMap, track: Option<&TrackShapes>, view: &View) -> (String, Vec<MapLine>, Vec<MapMarker>) {
    let mut network = String::new();
    if let Some(t) = track {
        for shape in t.all() {
            let p = view.path(shape);
            if !p.is_empty() {
                network.push(' ');
                network.push_str(&p);
            }
        }
    }
    let white = slint::Color::from_argb_encoded(0xFFFF_FFFF);
    let mut lines = Vec::new();
    // A white casing under every line keeps it readable over the grey network.
    for leg in &map.legs {
        lines.push(MapLine { path: view.path(&leg.points).into(), color: white, width: 9.0 });
    }
    for leg in &map.legs {
        let color = slint::Color::from_argb_encoded(leg.color);
        let (path, width) = match leg.kind {
            MapLegKind::Train => (view.path(&leg.points), 6.0),
            MapLegKind::Bus | MapLegKind::Walk => (view.dashed_path(&leg.points, 7.0, 6.0), 5.0),
        };
        lines.push(MapLine { path: path.into(), color, width });
    }
    let markers = place_markers(map, view);
    (network, lines, markers)
}

/// Station markers, with names placed so they don't cover each other or run off the map.
/// Start and end are named first, then changes, then (only once zoomed in, like the Kotlin
/// map) the stops on the way; each name tries the right, left, above and below its marker,
/// and is left off if none of those is free.
fn place_markers(map: &JourneyMap, view: &View) -> Vec<MapMarker> {
    let close = view.metres_per_pixel() < 12.0;
    let mut markers: Vec<MapMarker> = map
        .stops
        .iter()
        .map(|s| {
            let (x, y) = view.project(s.at);
            let role = match s.role {
                MapStopRole::Start => 0,
                MapStopRole::End => 1,
                MapStopRole::Change => 2,
                MapStopRole::Stop => 3,
            };
            MapMarker { x: x as f32, y: y as f32, label: s.name.clone().into(), role, show_label: false, label_x: 0.0, label_y: 0.0 }
        })
        .filter(|m| m.x > -50.0 && m.y > -50.0 && (m.x as f64) < view.width + 50.0 && (m.y as f64) < view.height + 50.0)
        .collect();
    let mut order: Vec<usize> = (0..markers.len()).collect();
    order.sort_by_key(|&i| markers[i].role);
    let mut taken: Vec<(f32, f32, f32, f32)> = markers.iter().map(|m| (m.x - 8.0, m.y - 8.0, m.x + 8.0, m.y + 8.0)).collect();
    let (w, h) = (view.width as f32, view.height as f32);
    for i in order {
        let m = &markers[i];
        if m.role == 3 && !close {
            continue;
        }
        // About 7 px a letter at 13 px, plus the tag's padding.
        let per_char = if m.role == 3 { 6.2 } else { 7.4 };
        let tw = m.label.chars().count() as f32 * per_char + 8.0;
        let th = 20.0;
        let candidates = [
            (m.x + 11.0, m.y - th / 2.0),
            (m.x - 11.0 - tw, m.y - th / 2.0),
            (m.x - tw / 2.0, m.y - 12.0 - th),
            (m.x - tw / 2.0, m.y + 12.0),
        ];
        let free = |r: (f32, f32, f32, f32)| {
            r.0 >= 2.0
                && r.1 >= 2.0
                && r.2 <= w - 64.0 // keep clear of the zoom buttons
                && r.3 <= h - 2.0
                && !taken.iter().any(|t| r.0 < t.2 && t.0 < r.2 && r.1 < t.3 && t.1 < r.3)
        };
        if let Some(&(lx, ly)) = candidates.iter().find(|&&(lx, ly)| free((lx, ly, lx + tw, ly + th))) {
            taken.push((lx, ly, lx + tw, ly + th));
            let m = &mut markers[i];
            m.show_label = true;
            m.label_x = lx;
            m.label_y = ly;
        }
    }
    markers
}

/// "1 km" style scale: the width of 80 pixels, rounded.
fn scale_text(view: &View) -> String {
    let m = view.metres_per_pixel() * 80.0;
    if m >= 1000.0 {
        format!("80 px ≈ {:.1} km", m / 1000.0)
    } else {
        format!("80 px ≈ {:.0} m", (m / 10.0).round() * 10.0)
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
