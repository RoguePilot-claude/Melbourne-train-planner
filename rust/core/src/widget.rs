//! The home-screen widget: the next trains for one saved trip, as plain lines. The Android
//! crate fills these into the widget's views.

use crate::favourites::Favourite;
use crate::live::{LiveFeed, LiveLevel};
use crate::session::Session;
use crate::{clock, Date, Seconds};

/// Trains shown at most.
pub const ROWS: usize = 3;

#[derive(Clone, Debug, Default, PartialEq)]
pub struct WidgetView {
    pub title: String,
    /// One entry per train ("08:00 → 09:26  in 5 min · platform 1 · on time" and the
    /// option's name on a second line), or a single message when there are no trains to show.
    pub rows: Vec<String>,
    pub footer: String,
    /// Whether the way-back button makes sense (a saved trip is shown).
    pub can_flip: bool,
    /// A warning that the timetable is out of date, or empty.
    pub warning: String,
}

impl WidgetView {
    fn message(title: String, text: &str, can_flip: bool) -> WidgetView {
        WidgetView { title, rows: vec![text.to_string()], footer: String::new(), can_flip, warning: String::new() }
    }

    /// The view as one string for the trip across to the widget's Java code: title, footer,
    /// "1" or "0" for the way-back button, the warning, then the rows, split by U+001E.
    pub fn encode(&self) -> String {
        let mut parts = vec![
            self.title.clone(),
            self.footer.clone(),
            if self.can_flip { "1" } else { "0" }.to_string(),
            self.warning.clone(),
        ];
        parts.extend(self.rows.iter().cloned());
        parts.join("\u{1e}")
    }
}

/// Live info for the widget.
#[derive(Clone, Copy, Debug)]
pub enum LiveState<'a> {
    /// No API key set.
    Off,
    /// A key is set but the feeds didn't load.
    Failed,
    Loaded(&'a LiveFeed),
}

/// The next trains for `favs[choice]` (or the first saved trip), the way back when
/// `reverse`, leaving after `now` on `date`. `session` must already have the timetable.
pub fn widget_view(
    session: &mut Session,
    favs: &[Favourite],
    choice: usize,
    reverse: bool,
    date: Date,
    now: Seconds,
    live_state: LiveState,
) -> WidgetView {
    let live = match live_state {
        LiveState::Loaded(f) => Some(f),
        _ => None,
    };
    let Some(fav) = favs.get(choice).or(favs.first()) else {
        return WidgetView::message(
            "Trains (Rust)".into(),
            "Save a trip on the app's Saved tab to see its next trains here.",
            false,
        );
    };
    let (from, to) = if reverse { (&fav.to, &fav.from) } else { (&fav.from, &fav.to) };
    let title = format!("{from} → {to}");
    if !session.has_feed() {
        return WidgetView::message(title, "Open Trains (Rust) and download the timetable first.", true);
    }
    session.set_live(date, live);
    let mut views = match session.plan(date, from, to, now) {
        Ok(v) => v,
        Err(e) => return WidgetView::message(title, &format!("{e} in today's timetable."), true),
    };
    session.apply_live(&mut views, live);
    let times_live = session.planned_live();
    let mut trains: Vec<_> = views.into_iter().filter(|v| v.has_journey).collect();
    trains.sort_by_key(|v| v.depart_at);
    trains.truncate(ROWS);
    if trains.is_empty() {
        return WidgetView::message(title, "No more trains today in the timetable.", true);
    }
    let rows = trains
        .iter()
        .map(|v| {
            let mins = (v.depart_at - now) / 60;
            let leaves = match mins {
                m if m <= 0 => "leaves now".to_string(),
                m if m < 60 => format!("in {m} min"),
                m => format!("in {} h {} min", m / 60, m % 60),
            };
            let news = match v.live_level {
                LiveLevel::None => String::new(),
                _ if v.live_summary.contains("cancelled") => " · cancelled".into(),
                LiveLevel::OnTime => " · on time".into(),
                _ => format!(" · {}", v.live_summary.split(". ").next().unwrap_or_default()),
            };
            let platform = if v.platform.is_empty() { String::new() } else { format!(" · platform {}", v.platform) };
            format!("{} → {}  {leaves}{platform}{news}\n{}", clock(v.depart_at), v.arrive, v.label)
        })
        .collect();
    let live_text = match live_state {
        LiveState::Off => "",
        LiveState::Failed => ", live info didn't load",
        LiveState::Loaded(_) if times_live => ", with live times",
        LiveState::Loaded(_) => ", live",
    };
    WidgetView { title, rows, footer: format!("Worked out at {}{live_text}", clock(now)), can_flip: true, warning: String::new() }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;

    #[test]
    fn widget_lists_next_trains_and_flips() {
        let favs = vec![Favourite::new("Westall", "Upfield")];
        let d = Date::from_ymd(2026, 12, 14);
        let mut s = Session::default();
        let empty = widget_view(&mut s, &[], 0, false, d, 0, LiveState::Off);
        assert!(!empty.can_flip && empty.rows[0].starts_with("Save a trip"));
        let no_feed = widget_view(&mut s, &favs, 0, false, d, 0, LiveState::Off);
        assert_eq!(no_feed.title, "Westall → Upfield");
        assert!(no_feed.rows[0].contains("download the timetable"));

        s.set_feed(Arc::new(crate::session::tests::feed()));
        let w = widget_view(&mut s, &favs, 5, false, d, 7 * 3600 + 55 * 60, LiveState::Off);
        assert_eq!(w.rows[0], "08:00 → 09:26  in 5 min\nChange at Arden, walk to North Melbourne", "{w:?}");
        assert_eq!(w.footer, "Worked out at 07:55");
        assert!(w.can_flip);
        assert_eq!(w.encode().split('\u{1e}').count(), 4 + w.rows.len());

        // Live news: the Upfield train is 3 min late.
        let mut feed = LiveFeed::default();
        feed.delays.insert("u1".into(), crate::live::TripDelay { next: Some(180), ..Default::default() });
        let w = widget_view(&mut s, &favs, 0, false, d, 7 * 3600 + 55 * 60, LiveState::Loaded(&feed));
        assert!(w.rows[0].starts_with("08:00 → ") && w.rows[0].contains(" · "), "{w:?}");
        assert!(w.footer.starts_with("Worked out at 07:55, "), "{w:?}");
        // A cancelled train is left out of live plans.
        feed.cancelled.insert("u1".into());
        let w = widget_view(&mut s, &favs, 0, false, d, 7 * 3600 + 55 * 60, LiveState::Loaded(&feed));
        assert_eq!(w.rows, vec!["No more trains today in the timetable."]);

        // The way back has no trains in this tiny timetable.
        let back = widget_view(&mut s, &favs, 0, true, d, 7 * 3600, LiveState::Failed);
        assert_eq!(back.title, "Upfield → Westall");
        assert_eq!(back.rows.len(), 1);
    }
}
