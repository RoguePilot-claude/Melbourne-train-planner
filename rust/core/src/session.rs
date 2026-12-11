//! What the app screen needs, with no UI toolkit in sight: station search, suggested and
//! pinned changes, and planning results as display strings. The Android crate maps these
//! onto Slint; tests drive them directly.

use crate::links::WalkingLink;
use crate::map::{journey_map, JourneyMap, TrackShapes};
use crate::planner::{label_all, Interchange, Planner};
use crate::timetable::{self, vehicle_name, Leg, Timetable};
use crate::{clock, links, Date, Feed, Seconds};
use std::sync::Arc;

/// A change pinned by the user, stored by name so it survives a rebuild for another day.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PinSpec {
    pub alight: String,
    pub board: String,
    pub line: Option<String>,
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct LegView {
    pub kind: &'static str,
    pub title: String,
    pub detail: String,
    pub note: String,
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct OptionView {
    pub label: String,
    pub arrive: String,
    pub minutes: String,
    pub changes: String,
    pub wait: String,
    pub walk: String,
    pub same_as_fastest: bool,
    pub fastest: bool,
    pub has_journey: bool,
    pub legs: Vec<LegView>,
    /// What to draw on the map for this option, if it has a journey.
    pub map: Option<JourneyMap>,
}

pub struct Session {
    feed: Option<Arc<Feed>>,
    shapes: Option<Arc<TrackShapes>>,
    links: Vec<WalkingLink>,
    built: Option<(Date, Timetable, Vec<String>)>,
    pub pins: Vec<PinSpec>,
}

impl Default for Session {
    fn default() -> Self {
        Session { feed: None, shapes: None, links: links::defaults(), built: None, pins: Vec::new() }
    }
}

impl Session {
    pub fn set_feed(&mut self, feed: Arc<Feed>) {
        self.shapes = Some(Arc::new(TrackShapes::new(&feed.shapes)));
        self.feed = Some(feed);
        self.built = None;
    }

    /// The railway track of the whole network, for the map (empty if the feed had no shapes).
    pub fn track(&self) -> Option<Arc<TrackShapes>> {
        self.shapes.clone()
    }

    pub fn has_feed(&self) -> bool {
        self.feed.is_some()
    }

    pub fn feed(&self) -> Option<&Arc<Feed>> {
        self.feed.as_ref()
    }

    /// Builds (or reuses) the timetable for `date`. Returns its warnings.
    pub fn ensure(&mut self, date: Date) -> Option<Vec<String>> {
        let feed = self.feed.as_ref()?;
        if self.built.as_ref().map(|b| b.0) != Some(date) {
            let b = timetable::build(feed, date, &self.links);
            self.built = Some((date, b.timetable, b.warnings));
        }
        self.built.as_ref().map(|b| b.2.clone())
    }

    fn tt(&mut self, date: Date) -> Option<&Timetable> {
        self.ensure(date)?;
        self.built.as_ref().map(|b| &b.1)
    }

    /// Stations whose name matches `query`: names starting with it first, then names
    /// containing it. Empty when the query is blank or already names a station exactly.
    pub fn search(&mut self, date: Date, query: &str, max: usize) -> Vec<String> {
        let q = query.trim().to_lowercase();
        let Some(tt) = self.tt(date) else { return Vec::new() };
        if q.is_empty() {
            return Vec::new();
        }
        let mut served: Vec<&str> = tt
            .stations
            .iter()
            .enumerate()
            .filter(|(i, _)| !tt.footpaths_from[*i].is_empty() || tt.connections.iter().any(|c| c.from as usize == *i))
            .map(|(_, s)| s.name.as_str())
            .collect();
        served.sort_unstable();
        served.dedup();
        if served.iter().any(|n| n.to_lowercase() == q) {
            return Vec::new();
        }
        let starts = served.iter().filter(|n| n.to_lowercase().starts_with(&q));
        let contains = served.iter().filter(|n| {
            let l = n.to_lowercase();
            !l.starts_with(&q) && l.contains(&q)
        });
        starts.chain(contains).take(max).map(|s| s.to_string()).collect()
    }

    /// The exact station name for what the user typed, if there is one.
    pub fn resolve(&mut self, date: Date, name: &str) -> Option<String> {
        let tt = self.tt(date)?;
        tt.station_by_name(name).map(|i| tt.station(i).name.clone())
    }

    /// Suggested changes between two stations, with their labels.
    pub fn suggestions(&mut self, date: Date, from: &str, to: &str) -> Vec<(PinSpec, String)> {
        let Some(tt) = self.tt(date) else { return Vec::new() };
        let (Some(a), Some(b)) = (tt.station_by_name(from), tt.station_by_name(to)) else { return Vec::new() };
        if a == b {
            return Vec::new();
        }
        let mut out: Vec<(PinSpec, String)> = Planner::new(tt)
            .suggest_interchanges(a, b)
            .into_iter()
            .map(|ic| (spec_of(tt, &ic), ic.label(tt)))
            .collect();
        out.sort_by(|x, y| x.1.cmp(&y.1));
        out
    }

    /// Pins or unpins a change; pinned changes are used in the order they were tapped.
    pub fn toggle(&mut self, pin: PinSpec) {
        if let Some(i) = self.pins.iter().position(|p| *p == pin) {
            self.pins.remove(i);
        } else {
            self.pins.push(pin);
        }
    }

    pub fn pinned_label(&mut self, date: Date) -> String {
        if self.pins.is_empty() {
            return String::new();
        }
        let pins = self.pins.clone();
        match self.tt(date) {
            Some(tt) => match to_interchanges(tt, &pins) {
                Some(ics) => label_all(&ics, tt),
                None => "a pinned change isn't served on this day".into(),
            },
            None => String::new(),
        }
    }

    /// Plans from `from` to `to` leaving after `time`. With nothing pinned, compares every
    /// suggestion; with pins, shows the fastest and the pinned route.
    pub fn plan(&mut self, date: Date, from: &str, to: &str, time: Seconds) -> Result<Vec<OptionView>, String> {
        let pins = self.pins.clone();
        let shapes = self.shapes.clone();
        let tt = self.tt(date).ok_or("Load a timetable first")?;
        let a = tt.station_by_name(from).ok_or_else(|| format!("No station called \"{from}\""))?;
        let b = tt.station_by_name(to).ok_or_else(|| format!("No station called \"{to}\""))?;
        if a == b {
            return Err("From and To are the same station".into());
        }
        let planner = Planner::new(tt);
        let rows = if pins.is_empty() {
            planner.compare(a, b, time, None, 45)
        } else {
            let ics = to_interchanges(tt, &pins).ok_or("A pinned change isn't served on this day; clear it and try again")?;
            let fastest = planner.fastest(a, b, time);
            let pinned = planner.via(a, b, time, &ics);
            let same = matches!((&fastest, &pinned), (Some(f), Some(p)) if f.legs == p.legs);
            vec![
                crate::planner::RouteOption { label: "Fastest".into(), interchanges: vec![], journey: fastest, same_as_fastest: false },
                crate::planner::RouteOption { label: label_all(&ics, tt), interchanges: ics, journey: pinned, same_as_fastest: same },
            ]
        };
        Ok(rows
            .iter()
            .enumerate()
            .map(|(i, r)| {
                let mut v = OptionView {
                    label: r.label.clone(),
                    same_as_fastest: r.same_as_fastest,
                    fastest: i == 0,
                    has_journey: r.journey.is_some(),
                    ..Default::default()
                };
                if let Some(j) = &r.journey {
                    v.arrive = clock(j.arrival());
                    v.minutes = (j.duration() / 60).to_string();
                    v.changes = j.changes().to_string();
                    v.wait = (j.wait_seconds() / 60).to_string();
                    v.walk = (j.walk_seconds() / 60).to_string();
                    v.legs = j.legs.iter().map(|l| leg_view(tt, l)).collect();
                    v.map = Some(journey_map(j, tt, shapes.as_deref()));
                } else {
                    v.arrive = "-".into();
                }
                v
            })
            .collect())
    }
}

fn spec_of(tt: &Timetable, ic: &Interchange) -> PinSpec {
    PinSpec {
        alight: tt.station(ic.alight).name.clone(),
        board: tt.station(ic.board).name.clone(),
        line: ic.board_line.map(|l| tt.line_name(l).to_string()),
    }
}

fn to_interchanges(tt: &Timetable, pins: &[PinSpec]) -> Option<Vec<Interchange>> {
    pins.iter()
        .map(|p| {
            Some(Interchange {
                alight: tt.station_by_name(&p.alight)?,
                board: tt.station_by_name(&p.board)?,
                board_line: match &p.line {
                    Some(l) => Some(tt.line_id(l)?),
                    None => None,
                },
            })
        })
        .collect()
}

fn leg_view(tt: &Timetable, leg: &Leg) -> LegView {
    match *leg {
        Leg::Ride { from, to, start, end, stops, .. } => {
            let segs = tt.ride_segments(leg);
            let note = segs[1..]
                .iter()
                .map(|&(line, at)| {
                    let name = tt.line_name(line);
                    let article = if name.starts_with(['A', 'E', 'I', 'O', 'U']) { "an" } else { "a" };
                    format!("Becomes {article} {name} train at {}: stay on board", tt.station(at).name)
                })
                .collect::<Vec<_>>()
                .join("\n");
            LegView {
                kind: "ride",
                title: format!(
                    "{}  {} to {}",
                    clock(start),
                    vehicle_name(tt.line_name(segs[0].0)),
                    tt.headsign_for(leg)
                ),
                detail: format!(
                    "{} → {}, arrive {} ({} stop{})",
                    tt.station(from).name,
                    tt.station(to).name,
                    clock(end),
                    stops,
                    if stops == 1 { "" } else { "s" }
                ),
                note,
            }
        }
        Leg::Walk { from, to, start, end } => LegView {
            kind: "walk",
            title: format!("{}  Walk to {}", clock(start), tt.station(to).name),
            detail: format!("{} → {}, {} min", tt.station(from).name, tt.station(to).name, (end - start) / 60),
            note: String::new(),
        },
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::gtfs::*;

    /// A tiny feed with a Metro Tunnel style in-seat transfer at Town Hall.
    fn feed() -> Feed {
        let stop = |id: &str, name: &str| Stop { id: id.into(), name: format!("{name} Railway Station"), parent: None, location_type: 1, lat: f64::NAN, lon: f64::NAN };
        let st = |stop: u32, t: i32| StopTime { stop, arrival: t, departure: t };
        let hm = |h: i32, m: i32| h * 3600 + m * 60;
        Feed {
            stops: vec![stop("W", "Westall"), stop("T", "Town Hall"), stop("A", "Arden"), stop("N", "North Melbourne"), stop("U", "Upfield")],
            routes: vec![
                Route { id: "CBE".into(), short_name: "Cranbourne".into(), long_name: "Cranbourne Line".into(), color: None },
                Route { id: "SUY".into(), short_name: "Sunbury".into(), long_name: "Sunbury Line".into(), color: None },
                Route { id: "UFD".into(), short_name: "Upfield".into(), long_name: "Upfield Line".into(), color: None },
            ],
            trips: vec![
                Trip { id: "c1".into(), route: 0, service: 0, headsign: "West Footscray via Metro Tunnel".into() },
                Trip { id: "s1".into(), route: 1, service: 0, headsign: "West Footscray".into() },
                Trip { id: "u1".into(), route: 2, service: 0, headsign: "Upfield".into() },
            ],
            stop_times: vec![
                vec![st(0, hm(8, 0)), st(1, hm(8, 30))],
                vec![st(1, hm(8, 30)), st(2, hm(8, 37))],
                vec![st(3, hm(8, 57)), st(4, hm(9, 26))],
            ],
            services: vec!["WD".into()],
            calendars: vec![Calendar { service: 0, days: 0b11111, start: Date::from_ymd(2026, 12, 1), end: Date::from_ymd(2026, 12, 31) }],
            calendar_dates: vec![],
            transfers: vec![Transfer { from_stop: 1, to_stop: 1, kind: 4, min_seconds: None, from_trip: Some(0), to_trip: Some(1) }],
            shapes: vec![],
        }
    }

    #[test]
    fn in_seat_transfer_plans_as_one_train_and_search_works() {
        let mut s = Session::default();
        s.set_feed(Arc::new(feed()));
        let d = Date::from_ymd(2026, 12, 14);
        assert_eq!(s.search(d, "nor", 6), vec!["North Melbourne"]);
        assert_eq!(s.search(d, "town", 6), vec!["Town Hall"]);
        assert!(s.search(d, "Upfield", 6).is_empty(), "exact name needs no suggestions");
        let rows = s.plan(d, "Westall", "Upfield", 7 * 3600 + 55 * 60).unwrap();
        assert_eq!(rows[0].arrive, "09:26");
        assert_eq!(rows[0].changes, "1");
        assert!(rows[0].legs[0].note.contains("Becomes a Sunbury train at Town Hall"), "{:?}", rows[0].legs[0]);
        assert!(rows[0].legs[0].title.ends_with("to West Footscray via Metro Tunnel"), "{:?}", rows[0].legs[0]);
        // Every option with a journey comes with its map: here the stations have no position,
        // so there is nothing to place, but the map is still there (and empty).
        assert!(rows.iter().all(|r| r.map.is_some() == r.has_journey));
        // Boarding the same train at Town Hall shows the Sunbury part's headsign.
        let rows = s.plan(d, "Town Hall", "Arden", 8 * 3600).unwrap();
        assert!(rows[0].legs[0].title.ends_with("Sunbury train to West Footscray"), "{:?}", rows[0].legs[0]);
        let sug = s.suggestions(d, "Westall", "Upfield");
        assert!(sug.iter().any(|(_, l)| l == "Change at Arden, walk to North Melbourne"), "{sug:?}");
        s.toggle(sug.iter().find(|(_, l)| l.contains("Arden")).unwrap().0.clone());
        assert_eq!(s.pinned_label(d), "Change at Arden, walk to North Melbourne");
        let rows = s.plan(d, "Westall", "Upfield", 7 * 3600 + 55 * 60).unwrap();
        assert_eq!(rows.len(), 2);
        assert!(rows[1].same_as_fastest);
        // Saturday: weekday service doesn't run.
        let sat = Date::from_ymd(2026, 12, 19);
        s.pins.clear();
        let rows = s.plan(sat, "Westall", "Upfield", 8 * 3600).unwrap_or_default();
        assert!(rows.is_empty() || !rows[0].has_journey);
    }
}
