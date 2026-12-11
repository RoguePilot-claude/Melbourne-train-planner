//! Melbourne train planner core, in Rust.
//!
//! A port of the Kotlin `routing` and `gtfs` modules: read the Transport Victoria GTFS zip,
//! build one day's timetable (platforms grouped into stations, Metro Tunnel trains that
//! carry on as another line kept as one train), route with the Connection Scan Algorithm,
//! and compare where to change trains.

pub mod date;
pub mod gtfs;
pub mod links;
pub mod map;
pub mod planner;
pub mod router;
pub mod session;
pub mod timetable;

pub use date::Date;
pub use gtfs::Feed;
pub use links::WalkingLink;
pub use planner::{Interchange, Planner, RouteOption};
pub use timetable::{Journey, Leg, Timetable};

/// Seconds after midnight of the service day. Values past 86 400 are trains after midnight.
pub type Seconds = i32;

/// Formats seconds after midnight as a 24 hour clock, wrapping past midnight.
pub fn clock(t: Seconds) -> String {
    let total = t.rem_euclid(86_400);
    format!("{:02}:{:02}", total / 3600, (total % 3600) / 60)
}

/// Parses "HH:MM" or "HH:MM:SS" into seconds after midnight.
pub fn parse_clock(s: &str) -> Option<Seconds> {
    let mut it = s.trim().split(':');
    let h: i32 = it.next()?.trim().parse().ok()?;
    let m: i32 = it.next()?.trim().parse().ok()?;
    let sec: i32 = it.next().map(|x| x.trim().parse().ok()).unwrap_or(Some(0))?;
    if it.next().is_some() || !(0..60).contains(&m) || !(0..60).contains(&sec) || h < 0 {
        return None;
    }
    Some(h * 3600 + m * 60 + sec)
}
