//! Live delays, cancellations and service alerts from Transport Victoria's GTFS Realtime
//! feeds, and what they mean for a planned trip. The feeds are Protocol Buffers; the few
//! fields used here are read by a small decoder, so the core needs no extra crates.

use crate::timetable::{Journey, Leg, Timetable};
use crate::{clock, Seconds};
use std::collections::{HashMap, HashSet};

/// The Metro Train feeds. The API key goes in a request header (see [KEY_HEADERS]).
pub const TRIP_UPDATES_URL: &str =
    "https://api.opendata.transport.vic.gov.au/opendata/public-transport/gtfs/realtime/v1/metro/trip-updates";
pub const SERVICE_ALERTS_URL: &str =
    "https://api.opendata.transport.vic.gov.au/opendata/public-transport/gtfs/realtime/v1/metro/service-alerts";
/// The portal's page names the header KeyID and its OpenAPI files name the second, so both are sent.
pub const KEY_HEADERS: [&str; 2] = ["KeyID", "Ocp-Apim-Subscription-Key"];

/// How late one trip is running. Positive is late, in seconds.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct TripDelay {
    /// The delay at each stop the feed gave one for, by GTFS stop id.
    pub by_stop: HashMap<String, i32>,
    /// The first delay the feed gave (the next stop, as passed stops drop off).
    pub next: Option<i32>,
}

/// A disruption notice. Times are epoch seconds; 0 means open-ended.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct LiveAlert {
    pub header: String,
    pub description: String,
    pub route_ids: HashSet<String>,
    pub stop_ids: HashSet<String>,
    pub start: u64,
    pub end: u64,
}

impl LiveAlert {
    pub fn active_at(&self, now: i64) -> bool {
        let now = now.max(0) as u64;
        (self.start == 0 || now >= self.start) && (self.end == 0 || now <= self.end)
    }
}

/// What the live feeds said, read at `fetched_at` (epoch seconds). Trips by GTFS trip id.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct LiveFeed {
    pub fetched_at: i64,
    pub delays: HashMap<String, TripDelay>,
    pub cancelled: HashSet<String>,
    pub alerts: Vec<LiveAlert>,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, PartialOrd, Ord)]
pub enum LiveLevel {
    #[default]
    None,
    OnTime,
    Late,
    Problem,
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct LegLive {
    pub note: String,
    pub level: LiveLevel,
}

/// Live news for one option: a note for each leg, a one-line summary and any alerts.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct OptionLive {
    pub legs: Vec<LegLive>,
    pub summary: String,
    pub level: LiveLevel,
    pub cancelled: bool,
    pub missed_change: bool,
    pub live_arrival: Option<Seconds>,
    pub alerts: Vec<LiveAlert>,
}

/// The GTFS trip ids behind a router trip ("a+b" for a train that carries on, "@prev" for yesterday's).
pub fn realtime_trip_ids(gtfs_id: &str) -> Vec<&str> {
    gtfs_id.strip_suffix("@prev").unwrap_or(gtfs_id).split('+').collect()
}

fn minutes(seconds: i32) -> i32 {
    (seconds.abs() + 30) / 60
}

fn leg(note: &str, level: LiveLevel) -> LegLive {
    LegLive { note: note.to_string(), level }
}

/// Applies the live feed to a journey: each train's delay where you board and get off,
/// cancelled trains, changes the delays make you miss, and alerts about its lines and stations.
pub fn journey_live(j: &Journey, tt: &Timetable, feed: &LiveFeed) -> OptionLive {
    let mut legs = Vec::new();
    let (mut cancelled, mut missed, mut known) = (false, false, false);
    let mut ready_at: Option<Seconds> = None;
    let mut had_ride = false;
    let mut lines: HashSet<u16> = HashSet::new();
    let mut stations: HashSet<u32> = HashSet::new();

    let delay_at = |ids: &[&str], part: usize, station: u32| -> Option<i32> {
        let d = ids.get(part).and_then(|id| feed.delays.get(*id)).or_else(|| ids.iter().find_map(|id| feed.delays.get(*id)))?;
        d.by_stop.iter().find(|(stop, _)| tt.stop_station.get(*stop) == Some(&station)).map(|(_, &v)| v).or(d.next)
    };

    for (i, l) in j.legs.iter().enumerate() {
        stations.insert(l.from());
        stations.insert(l.to());
        match *l {
            Leg::Walk { start, end, .. } => {
                ready_at = Some(ready_at.unwrap_or(start).max(start) + (end - start));
                legs.push(LegLive::default());
            }
            Leg::Ride { from, to, start, end, trip, .. } => {
                lines.extend(tt.ride_segments(l).iter().map(|s| s.0));
                let t = &tt.trips[trip as usize];
                let ids = realtime_trip_ids(&t.gtfs_id);
                let part = t.parts.iter().rposition(|p| p.0 <= start).unwrap_or(0);
                let arr_part = t.parts.iter().rposition(|p| p.0 < end).unwrap_or(0).max(part);
                let is_cancelled = ids.iter().any(|id| feed.cancelled.contains(*id));
                let dep = delay_at(&ids, part, from);
                let arr = delay_at(&ids, arr_part, to).or(dep);
                let departs = start + dep.unwrap_or(0).max(0);
                let change = if i > 0 && j.legs[i - 1].is_ride() { tt.min_change[from as usize] } else { 0 };
                let miss = !is_cancelled && had_ride && ready_at.is_some_and(|r| r + change > departs);
                legs.push(match dep {
                    _ if is_cancelled => leg("Cancelled", LiveLevel::Problem),
                    _ if miss => leg("You may miss this one: the train before is running late", LiveLevel::Problem),
                    None => LegLive::default(),
                    Some(d) if d >= 60 => leg(&format!("Running about {} min late", minutes(d)), LiveLevel::Late),
                    Some(d) if d <= -60 => leg(&format!("Running about {} min early", minutes(d)), LiveLevel::Late),
                    Some(_) => leg("On time", LiveLevel::OnTime),
                });
                known |= is_cancelled || dep.is_some();
                cancelled |= is_cancelled;
                missed |= miss;
                ready_at = Some(end + arr.unwrap_or(0));
                had_ride = true;
            }
        }
    }

    let alerts: Vec<LiveAlert> = {
        let mut seen = HashSet::new();
        feed.alerts
            .iter()
            .filter(|a| a.active_at(feed.fetched_at))
            .filter(|a| {
                a.route_ids.iter().any(|r| tt.route_line.get(r).is_some_and(|l| lines.contains(l)))
                    || a.stop_ids.iter().any(|s| tt.stop_station.get(s).is_some_and(|st| stations.contains(st)))
            })
            .filter(|a| seen.insert(a.header.clone()))
            .cloned()
            .collect()
    };

    let live_arrival = if known { ready_at } else { None };
    let late = live_arrival.map(|a| a - j.arrival()).unwrap_or(0);
    let level = if cancelled || missed {
        LiveLevel::Problem
    } else if late >= 60 || !alerts.is_empty() {
        LiveLevel::Late
    } else if known {
        LiveLevel::OnTime
    } else {
        LiveLevel::None
    };
    let mut parts = Vec::new();
    if cancelled {
        parts.push("A train on this trip is cancelled".to_string());
    } else if missed {
        parts.push("Delays may make you miss a change".to_string());
    } else if let Some(a) = live_arrival.filter(|_| late >= 60) {
        parts.push(format!("Arrives about {}, {} min late", clock(a), minutes(late)));
    } else if known {
        parts.push("Running on time".to_string());
    }
    match alerts.len() {
        0 => {}
        1 => parts.push("1 service alert".to_string()),
        n => parts.push(format!("{n} service alerts")),
    }
    OptionLive { legs, summary: parts.join(". "), level, cancelled, missed_change: missed, live_arrival, alerts }
}

// ---- Protocol Buffers: just enough of gtfs-realtime.proto ----

struct Reader<'a> {
    b: &'a [u8],
    i: usize,
}

enum Field<'a> {
    Varint(u64),
    Bytes(&'a [u8]),
    Other,
}

impl<'a> Reader<'a> {
    fn new(b: &'a [u8]) -> Self {
        Reader { b, i: 0 }
    }

    fn varint(&mut self) -> Result<u64, String> {
        let mut v = 0u64;
        for shift in (0..64).step_by(7) {
            let byte = *self.b.get(self.i).ok_or("live feed: cut off")?;
            self.i += 1;
            v |= u64::from(byte & 0x7F) << shift;
            if byte & 0x80 == 0 {
                return Ok(v);
            }
        }
        Err("live feed: bad number".into())
    }

    fn take(&mut self, n: usize) -> Result<&'a [u8], String> {
        let end = self.i.checked_add(n).filter(|&e| e <= self.b.len()).ok_or("live feed: cut off")?;
        let s = &self.b[self.i..end];
        self.i = end;
        Ok(s)
    }

    /// The next (field number, value), or None at the end.
    fn next(&mut self) -> Result<Option<(u64, Field<'a>)>, String> {
        if self.i >= self.b.len() {
            return Ok(None);
        }
        let key = self.varint()?;
        let field = match key & 7 {
            0 => Field::Varint(self.varint()?),
            1 => {
                self.take(8)?;
                Field::Other
            }
            2 => {
                let n = self.varint()? as usize;
                Field::Bytes(self.take(n)?)
            }
            5 => {
                self.take(4)?;
                Field::Other
            }
            _ => return Err("live feed: not a GTFS Realtime feed".into()),
        };
        Ok(Some((key >> 3, field)))
    }
}

fn text(b: &[u8]) -> String {
    String::from_utf8_lossy(b).into_owned()
}

/// TranslatedString: the English (or untagged) translation, else the first.
fn translated(b: &[u8]) -> Result<String, String> {
    let mut first = None;
    let mut r = Reader::new(b);
    while let Some((f, v)) = r.next()? {
        if let (1, Field::Bytes(t)) = (f, v) {
            let (mut s, mut lang) = (String::new(), String::new());
            let mut tr = Reader::new(t);
            while let Some((f, v)) = tr.next()? {
                match (f, v) {
                    (1, Field::Bytes(x)) => s = text(x),
                    (2, Field::Bytes(x)) => lang = text(x),
                    _ => {}
                }
            }
            if lang.is_empty() || lang.starts_with("en") {
                return Ok(s);
            }
            first.get_or_insert(s);
        }
    }
    Ok(first.unwrap_or_default())
}

fn trip_update(b: &[u8], feed: &mut LiveFeed) -> Result<(), String> {
    let (mut trip_id, mut cancelled, mut delay) = (String::new(), false, TripDelay::default());
    let mut trip_level: Option<i32> = None;
    let mut r = Reader::new(b);
    while let Some((f, v)) = r.next()? {
        match (f, v) {
            (1, Field::Bytes(t)) => {
                let mut tr = Reader::new(t);
                while let Some((f, v)) = tr.next()? {
                    match (f, v) {
                        (1, Field::Bytes(x)) => trip_id = text(x),
                        (4, Field::Varint(3)) => cancelled = true, // CANCELED
                        _ => {}
                    }
                }
            }
            (2, Field::Bytes(u)) => {
                let (mut stop, mut d, mut skipped) = (String::new(), None, false);
                let mut ur = Reader::new(u);
                while let Some((f, v)) = ur.next()? {
                    match (f, v) {
                        // Departure delay wins over arrival delay at the same stop.
                        (2 | 3, Field::Bytes(ev)) => {
                            let mut er = Reader::new(ev);
                            while let Some((f, v)) = er.next()? {
                                if let (1, Field::Varint(x)) = (f, v) {
                                    d = Some(x as i64 as i32);
                                }
                            }
                        }
                        (4, Field::Bytes(x)) => stop = text(x),
                        (5, Field::Varint(1)) => skipped = true,
                        _ => {}
                    }
                }
                if let (Some(d), false) = (d, skipped) {
                    delay.next.get_or_insert(d);
                    if !stop.is_empty() {
                        delay.by_stop.insert(stop, d);
                    }
                }
            }
            (5, Field::Varint(x)) => trip_level = Some(x as i64 as i32),
            _ => {}
        }
    }
    if trip_id.is_empty() {
        return Ok(());
    }
    if delay.next.is_none() {
        delay.next = trip_level;
    }
    if cancelled {
        feed.cancelled.insert(trip_id.clone());
    }
    if delay.next.is_some() {
        feed.delays.insert(trip_id, delay);
    }
    Ok(())
}

fn alert(b: &[u8]) -> Result<LiveAlert, String> {
    let mut a = LiveAlert::default();
    let mut r = Reader::new(b);
    while let Some((f, v)) = r.next()? {
        match (f, v) {
            (1, Field::Bytes(p)) => {
                let mut pr = Reader::new(p);
                while let Some((f, v)) = pr.next()? {
                    match (f, v) {
                        (1, Field::Varint(x)) => a.start = x,
                        (2, Field::Varint(x)) => a.end = x,
                        _ => {}
                    }
                }
            }
            (5, Field::Bytes(e)) => {
                let mut er = Reader::new(e);
                while let Some((f, v)) = er.next()? {
                    match (f, v) {
                        (2, Field::Bytes(x)) => {
                            a.route_ids.insert(text(x));
                        }
                        (5, Field::Bytes(x)) => {
                            a.stop_ids.insert(text(x));
                        }
                        _ => {}
                    }
                }
            }
            (10, Field::Bytes(t)) => a.header = translated(t)?,
            (11, Field::Bytes(t)) => a.description = translated(t)?,
            _ => {}
        }
    }
    Ok(a)
}

/// Reads one GTFS Realtime feed (trip updates, alerts or both) into `feed`.
pub fn read_feed(bytes: &[u8], feed: &mut LiveFeed) -> Result<(), String> {
    let mut r = Reader::new(bytes);
    while let Some((f, v)) = r.next()? {
        let (2, Field::Bytes(entity)) = (f, v) else { continue };
        let mut er = Reader::new(entity);
        while let Some((f, v)) = er.next()? {
            match (f, v) {
                (3, Field::Bytes(tu)) => trip_update(tu, feed)?,
                (5, Field::Bytes(al)) => {
                    let a = alert(al)?;
                    if !a.header.is_empty() {
                        feed.alerts.push(a);
                    }
                }
                _ => {}
            }
        }
    }
    Ok(())
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use crate::timetable::{Connection, Station, TripInfo};

    // A tiny protobuf writer, to build feeds the way the portal sends them.
    pub fn varint(mut v: u64, out: &mut Vec<u8>) {
        loop {
            let b = (v & 0x7F) as u8;
            v >>= 7;
            if v == 0 {
                out.push(b);
                return;
            }
            out.push(b | 0x80);
        }
    }
    pub fn int(field: u64, v: i64) -> Vec<u8> {
        let mut o = Vec::new();
        varint(field << 3, &mut o);
        varint(v as u64, &mut o);
        o
    }
    pub fn msg(field: u64, body: &[u8]) -> Vec<u8> {
        let mut o = Vec::new();
        varint((field << 3) | 2, &mut o);
        varint(body.len() as u64, &mut o);
        o.extend_from_slice(body);
        o
    }
    pub fn s(field: u64, t: &str) -> Vec<u8> {
        msg(field, t.as_bytes())
    }
    fn cat(parts: &[Vec<u8>]) -> Vec<u8> {
        parts.concat()
    }

    fn hm(h: i32, m: i32) -> i32 {
        h * 3600 + m * 60
    }

    // Westall -(Cranbourne)-> Town Hall, walk 4 min to Flinders Street, Upfield train on.
    fn network(bus: bool) -> (Timetable, Journey) {
        let stations = vec![
            Station::new("WTL", "Westall"),
            Station::new("THL", "Town Hall"),
            Station::new("FSS", "Flinders Street"),
            Station::new("UFD", "Upfield"),
        ];
        let lines = vec!["Cranbourne".to_string(), if bus { "Upfield replacement bus" } else { "Upfield" }.to_string()];
        let trips = vec![
            TripInfo { gtfs_id: "cbe1".into(), line: 0, headsign: "Town Hall".into(), parts: vec![] },
            TripInfo { gtfs_id: "ufd1".into(), line: 1, headsign: "Upfield".into(), parts: vec![] },
        ];
        let conns = vec![
            Connection { from: 0, to: 1, departure: hm(8, 0), arrival: hm(8, 30), trip: 0, line: 0 },
            Connection { from: 2, to: 3, departure: hm(8, 40), arrival: hm(9, 10), trip: 1, line: 1 },
        ];
        let mut tt = Timetable::new(stations, trips, lines, conns, &[(1, 2, 240)], None);
        tt.stop_station =
            [("WTL", 0), ("THL", 1), ("THL-P1", 1), ("FSS", 2), ("FSS-P5", 2), ("UFD", 3)].iter().map(|&(k, v)| (k.to_string(), v)).collect();
        tt.route_line = [("r-cbe", 0u16), ("r-ufd", 1)].iter().map(|&(k, v)| (k.to_string(), v)).collect();
        let j = Journey {
            legs: vec![
                Leg::Ride { from: 0, to: 1, start: hm(8, 0), end: hm(8, 30), trip: 0, stops: 1 },
                Leg::Walk { from: 1, to: 2, start: hm(8, 30), end: hm(8, 34) },
                Leg::Ride { from: 2, to: 3, start: hm(8, 40), end: hm(9, 10), trip: 1, stops: 1 },
            ],
        };
        (tt, j)
    }

    fn delays(list: &[(&str, i32)]) -> LiveFeed {
        LiveFeed {
            delays: list.iter().map(|&(id, d)| (id.to_string(), TripDelay { by_stop: HashMap::new(), next: Some(d) })).collect(),
            ..Default::default()
        }
    }

    #[test]
    fn nothing_live_means_nothing_to_say() {
        let (tt, j) = network(false);
        let l = journey_live(&j, &tt, &LiveFeed::default());
        assert_eq!(l.summary, "");
        assert_eq!(l.level, LiveLevel::None);
        assert_eq!(l.live_arrival, None);
        assert_eq!(l.legs.len(), 3);
    }

    #[test]
    fn on_time_late_and_missed_changes() {
        let (tt, j) = network(false);
        let l = journey_live(&j, &tt, &delays(&[("cbe1", 20), ("ufd1", 0)]));
        assert_eq!((l.legs[0].note.as_str(), l.summary.as_str()), ("On time", "Running on time"));
        assert_eq!(l.live_arrival, Some(hm(9, 10)));

        let mut f = LiveFeed::default();
        f.delays.insert(
            "ufd1".into(),
            TripDelay { by_stop: [("FSS-P5".to_string(), 420), ("UFD".to_string(), 420)].into_iter().collect(), next: Some(120) },
        );
        let l = journey_live(&j, &tt, &f);
        assert_eq!(l.legs[2].note, "Running about 7 min late");
        assert_eq!(l.summary, "Arrives about 09:17, 7 min late");
        assert_eq!(l.level, LiveLevel::Late);

        // 8 min late into Town Hall misses the 08:40 after the 4 min walk; 4 min late doesn't.
        let l = journey_live(&j, &tt, &delays(&[("cbe1", 480), ("ufd1", 0)]));
        assert!(l.missed_change && l.legs[2].note.starts_with("You may miss this one"), "{l:?}");
        assert_eq!(l.level, LiveLevel::Problem);
        assert!(!journey_live(&j, &tt, &delays(&[("cbe1", 240)])).missed_change);
    }

    #[test]
    fn cancelled_trains_and_alerts() {
        let (tt, j) = network(false);
        let mut f = LiveFeed { fetched_at: 1000, ..Default::default() };
        f.cancelled.insert("ufd1".into());
        let a = |h: &str, r: &[&str], s: &[&str], start: u64, end: u64| LiveAlert {
            header: h.into(),
            description: String::new(),
            route_ids: r.iter().map(|x| x.to_string()).collect(),
            stop_ids: s.iter().map(|x| x.to_string()).collect(),
            start,
            end,
        };
        f.alerts = vec![
            a("Buses replace Upfield trains", &["r-ufd"], &[], 0, 0),
            a("Lift out of order at Town Hall", &[], &["THL-P1"], 0, 0),
            a("Sunbury line works", &["r-sun"], &[], 0, 0),
            a("Old notice", &["r-cbe"], &[], 1, 999),
        ];
        let l = journey_live(&j, &tt, &f);
        assert!(l.cancelled);
        assert_eq!(l.legs[2].note, "Cancelled");
        assert_eq!(l.summary, "A train on this trip is cancelled. 2 service alerts");
        assert_eq!(
            l.alerts.iter().map(|a| a.header.as_str()).collect::<Vec<_>>(),
            ["Buses replace Upfield trains", "Lift out of order at Town Hall"]
        );
        assert_eq!(realtime_trip_ids("a+b@prev"), ["a", "b"]);
    }

    #[test]
    fn replacement_buses_are_named() {
        let (tt, j) = network(true);
        assert_eq!(crate::timetable::replacement_buses(&tt, &j), ["Upfield replacement bus"]);
        assert!(crate::timetable::is_bus(&tt, &j.legs[2]) && !crate::timetable::is_bus(&tt, &j.legs[0]));
        let (tt, j) = network(false);
        assert!(crate::timetable::replacement_buses(&tt, &j).is_empty());
    }

    #[test]
    fn reads_trip_updates_and_alerts() {
        // trip ufd1: 3 min late at FSS-P5 (departure), arrival -30 s earlier stop, then cancelled cbe1.
        let stu = |stop: &str, arr: Option<i64>, dep: Option<i64>| {
            let mut b = s(4, stop);
            if let Some(a) = arr {
                b.extend(msg(2, &int(1, a)));
            }
            if let Some(d) = dep {
                b.extend(msg(3, &int(1, d)));
            }
            msg(2, &b)
        };
        let tu1 = msg(3, &cat(&[msg(1, &s(1, "ufd1")), stu("FSS-P5", Some(120), Some(180)), stu("UFD", Some(-30), None)]));
        let tu2 = msg(3, &cat(&[msg(1, &cat(&[s(1, "cbe1"), int(4, 3)]))]));
        let tu3 = msg(3, &cat(&[msg(1, &s(1, "x9")), int(5, 60)]));
        let translation = |t: &str, lang: &str| msg(1, &cat(&[s(1, t), s(2, lang)]));
        let al = msg(
            5,
            &cat(&[
                msg(1, &cat(&[int(1, 100), int(2, 200)])),
                msg(5, &s(2, "r-ufd")),
                msg(5, &s(5, "FSS")),
                msg(10, &cat(&[translation("Bonjour", "fr"), translation("Buses replace trains", "en")])),
                msg(11, &translation("Between Upfield and Coburg", "")),
            ]),
        );
        let body = cat(&[msg(1, &s(1, "2.0")), msg(2, &cat(&[s(1, "e1"), tu1])), msg(2, &tu2), msg(2, &tu3), msg(2, &al)]);
        let mut f = LiveFeed::default();
        read_feed(&body, &mut f).unwrap();
        let d = &f.delays["ufd1"];
        assert_eq!(d.next, Some(180));
        assert_eq!(d.by_stop["FSS-P5"], 180);
        assert_eq!(d.by_stop["UFD"], -30);
        assert_eq!(f.delays["x9"].next, Some(60));
        assert!(f.cancelled.contains("cbe1") && !f.delays.contains_key("cbe1"));
        assert_eq!(f.alerts.len(), 1);
        let a = &f.alerts[0];
        assert_eq!((a.header.as_str(), a.description.as_str()), ("Buses replace trains", "Between Upfield and Coburg"));
        assert!(a.route_ids.contains("r-ufd") && a.stop_ids.contains("FSS"));
        assert_eq!((a.start, a.end), (100, 200));
        assert!(read_feed(&[0x0A, 0x05, 1], &mut f).is_err(), "cut off feed");
    }
}
