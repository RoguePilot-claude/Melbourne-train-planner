/// A walk between two stations, given by name so it survives GTFS id changes.
#[derive(Clone, Debug, PartialEq)]
pub struct WalkingLink {
    pub station_a: String,
    pub station_b: String,
    pub seconds: i32,
    pub note: String,
}

/// Defaults from Transport Victoria pages read on 11 December 2026: about four minutes across
/// each concourse (State Library to Melbourne Central, Town Hall to Flinders Street) and
/// 8 minutes from North Melbourne to Arden.
pub const DEFAULT_TEXT: &str = "\
# Walks the planner can use between stations.
# Format: Station A | Station B | seconds | note
Melbourne Central | State Library | 240 | Underground concourse, about 4 min
Flinders Street | Town Hall | 240 | Campbell Arcade / Degraves St subway, about 4 min
North Melbourne | Arden | 480 | Street walk, about 8 min
";

pub fn defaults() -> Vec<WalkingLink> {
    parse(DEFAULT_TEXT)
}

/// Parses lines of "Station A | Station B | seconds | note"; blank lines and # comments are skipped.
pub fn parse(text: &str) -> Vec<WalkingLink> {
    text.lines()
        .map(str::trim)
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
        .filter_map(|line| {
            let parts: Vec<&str> = line.split('|').map(str::trim).collect();
            let seconds = parts.get(2)?.parse().ok()?;
            Some(WalkingLink {
                station_a: parts[0].to_string(),
                station_b: parts[1].to_string(),
                seconds,
                note: parts.get(3).unwrap_or(&"").to_string(),
            })
        })
        .collect()
}
