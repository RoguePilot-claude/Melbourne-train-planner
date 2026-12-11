//! Earliest-arrival Connection Scan Algorithm (Dibbelt et al.).
//!
//! One pass over the day's connections, sorted by departure, finds the earliest time you
//! can reach every station. Staying on the same train needs no change time; switching
//! trains at a station needs that station's minimum change time; walks are footpaths.
//! Ties on arrival go to the route with fewer trains.

use crate::timetable::{Journey, Leg, Timetable};
use crate::Seconds;

const INF: Seconds = Seconds::MAX;

pub struct Router<'a> {
    tt: &'a Timetable,
}

impl<'a> Router<'a> {
    pub fn new(tt: &'a Timetable) -> Self {
        Router { tt }
    }

    /// Earliest arrival at `target` when you can board at `origin` from `ready_at`.
    /// With `first_line` set, the first train must be on that line (and you may not walk
    /// off to another station first).
    pub fn earliest_arrival(&self, origin: u32, target: u32, ready_at: Seconds, first_line: Option<u16>) -> Option<Journey> {
        if origin == target {
            return None;
        }
        let tt = self.tt;
        let n = tt.stations.len();
        let mut arrival = vec![INF; n];
        let mut ready = vec![INF; n];
        let mut in_conn = vec![u32::MAX; n];
        let mut in_walk_from = vec![u32::MAX; n];
        let mut in_walk_secs = vec![0; n];
        let mut in_board = vec![u32::MAX; n];
        let mut rides = vec![u32::MAX; n];
        let mut boarded_at = vec![u32::MAX; tt.trips.len()];
        let mut trip_rides = vec![u32::MAX; tt.trips.len()];
        let (o, tg) = (origin as usize, target as usize);

        arrival[o] = ready_at;
        ready[o] = ready_at;
        rides[o] = 0;
        if first_line.is_none() {
            for f in &tt.footpaths_from[o] {
                let t = ready_at + f.seconds;
                let to = f.to as usize;
                if t < arrival[to] {
                    arrival[to] = t;
                    ready[to] = t;
                    rides[to] = 0;
                    in_walk_from[to] = origin;
                    in_walk_secs[to] = f.seconds;
                }
            }
        }

        let conns = &tt.connections;
        let mut i = conns.partition_point(|c| c.departure < ready_at);
        while i < conns.len() {
            let c = conns[i];
            if c.departure >= arrival[tg] {
                break;
            }
            let (from, to, trip) = (c.from as usize, c.to as usize, c.trip as usize);
            let on_board = boarded_at[trip] != u32::MAX;
            let line_ok = first_line.is_none() || c.from != origin || Some(c.line) == first_line;
            let can_board = line_ok && ready[from] <= c.departure;
            if can_board && (!on_board || rides[from].saturating_add(1) < trip_rides[trip]) {
                boarded_at[trip] = i as u32;
                trip_rides[trip] = rides[from] + 1;
            }
            if boarded_at[trip] != u32::MAX {
                let r = trip_rides[trip];
                if c.arrival < arrival[to] || (c.arrival == arrival[to] && r < rides[to]) {
                    arrival[to] = c.arrival;
                    ready[to] = c.arrival + tt.min_change[to];
                    rides[to] = r;
                    in_conn[to] = i as u32;
                    in_board[to] = boarded_at[trip];
                    in_walk_from[to] = u32::MAX;
                    for f in &tt.footpaths_from[to] {
                        let t = c.arrival + f.seconds;
                        let ft = f.to as usize;
                        if t < arrival[ft] || (t == arrival[ft] && r < rides[ft]) {
                            arrival[ft] = t;
                            ready[ft] = t;
                            rides[ft] = r;
                            in_walk_from[ft] = c.to;
                            in_walk_secs[ft] = f.seconds;
                            in_conn[ft] = u32::MAX;
                        }
                    }
                }
            }
            i += 1;
        }
        if arrival[tg] == INF {
            return None;
        }

        // Walk back from the target to rebuild the legs.
        let mut legs = Vec::new();
        let mut s = target;
        let mut guard = 0;
        while s != origin {
            guard += 1;
            assert!(guard < n * 2 + 2, "journey reconstruction did not terminate");
            let su = s as usize;
            if in_walk_from[su] != u32::MAX {
                let end = arrival[su];
                legs.push(Leg::Walk { from: in_walk_from[su], to: s, start: end - in_walk_secs[su], end });
                s = in_walk_from[su];
            } else {
                let alight = in_conn[su];
                assert!(alight != u32::MAX, "station reached without a leg");
                let ca = conns[alight as usize];
                let board = in_board[su];
                let stops =
                    tt.trip_connections[ca.trip as usize].iter().filter(|&&ci| ci >= board && ci <= alight).count() as u32;
                let cb = conns[board as usize];
                legs.push(Leg::Ride { from: cb.from, to: s, start: cb.departure, end: ca.arrival, trip: ca.trip, stops });
                s = cb.from;
            }
        }
        legs.reverse();
        Some(Journey { legs: fix_walk_times(legs) })
    }
}

/// Arrival labels can improve after a walk was recorded, so a walk may start before the
/// ride feeding it ends. Shift each walk to start when the previous leg ends.
fn fix_walk_times(legs: Vec<Leg>) -> Vec<Leg> {
    let mut out: Vec<Leg> = Vec::with_capacity(legs.len());
    for leg in legs {
        let prev_end = out.last().map(Leg::end);
        match (leg, prev_end) {
            (Leg::Walk { from, to, start, end }, Some(p)) if start != p => {
                out.push(Leg::Walk { from, to, start: p, end: p + (end - start) })
            }
            _ => out.push(leg),
        }
    }
    out
}
