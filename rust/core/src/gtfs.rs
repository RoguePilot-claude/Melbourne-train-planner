//! Reading GTFS into a compact [Feed], and saving it as a small cache file.
//!
//! Accepts the full Transport Victoria "GTFS Schedule" zip, where each mode sits in a
//! numbered folder holding its own zip (folder "2" is metropolitan train), or a plain GTFS
//! zip with stops.txt and friends at the top level.

use crate::date::Date;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fs::File;
use std::io::{self, BufReader, BufWriter, Cursor, Read, Seek, Write};
use std::path::Path;
use zip::ZipArchive;

pub const METRO_TRAIN_FOLDER: &str = "2";

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Stop {
    pub id: String,
    pub name: String,
    /// Index of the parent station in [Feed::stops], if any.
    pub parent: Option<u32>,
    pub location_type: u8,
    /// Position for the map; NaN when the feed has none.
    pub lat: f64,
    pub lon: f64,
    /// The platform number riders see ("1", "2A"), empty if none. Kept after the main cache
    /// record (see [Feed::save_cache]) so caches from before it still load.
    #[serde(skip)]
    pub platform: String,
}

/// The platform number riders see: `platform_code` if given, else "Platform N" in the name.
pub fn platform_from_name(name: &str, platform_code: &str) -> String {
    let code = platform_code.trim();
    if !code.is_empty() {
        return code.to_string();
    }
    let lower = name.to_ascii_lowercase();
    let mut from = 0;
    while let Some(at) = lower[from..].find("platform") {
        let start = from + at;
        let before_ok = start == 0 || !lower.as_bytes()[start - 1].is_ascii_alphanumeric();
        let rest = &name[start + "platform".len()..];
        let trimmed = rest.trim_start();
        if before_ok && trimmed.len() < rest.len() {
            let word: String = trimmed.chars().take_while(|c| c.is_alphanumeric() || *c == '_').collect();
            if !word.is_empty() {
                return word;
            }
        }
        from = start + "platform".len();
    }
    String::new()
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Route {
    pub id: String,
    pub short_name: String,
    pub long_name: String,
    /// route_color as 0xAARRGGBB, if the feed gives one.
    pub color: Option<u32>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Trip {
    pub id: String,
    pub route: u32,
    pub service: u32,
    pub headsign: String,
}

/// One timed stop of a trip; a trip's stop times are kept in stop_sequence order.
#[derive(Clone, Copy, Debug, Serialize, Deserialize)]
pub struct StopTime {
    pub stop: u32,
    pub arrival: i32,
    pub departure: i32,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Calendar {
    pub service: u32,
    /// Bit 0 = Monday ... bit 6 = Sunday.
    pub days: u8,
    pub start: Date,
    pub end: Date,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct CalendarDate {
    pub service: u32,
    pub date: Date,
    pub added: bool,
}

/// transfers.txt. Type 4 with trip ids means "stay in your seat": the same train carries on
/// as another trip, as Metro Tunnel trains do at Town Hall.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Transfer {
    pub from_stop: u32,
    pub to_stop: u32,
    pub kind: u8,
    pub min_seconds: Option<i32>,
    pub from_trip: Option<u32>,
    pub to_trip: Option<u32>,
}

impl Transfer {
    pub const IN_SEAT: u8 = 4;
    pub fn is_in_seat(&self) -> bool {
        self.kind == Self::IN_SEAT && self.from_trip.is_some() && self.to_trip.is_some()
    }
}

/// The parts of a GTFS feed the planner needs, with ids turned into indexes.
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
pub struct Feed {
    pub stops: Vec<Stop>,
    pub routes: Vec<Route>,
    pub trips: Vec<Trip>,
    /// Stop times per trip, same index as [Feed::trips].
    pub stop_times: Vec<Vec<StopTime>>,
    pub services: Vec<String>,
    pub calendars: Vec<Calendar>,
    pub calendar_dates: Vec<CalendarDate>,
    pub transfers: Vec<Transfer>,
    /// The railway track from shapes.txt, for the map: each shape simplified to 10 m, and
    /// shapes that follow the same track as an earlier one left out. (lat, lon) pairs.
    pub shapes: Vec<Vec<(f64, f64)>>,
}

#[derive(Debug)]
pub enum Error {
    Io(io::Error),
    Zip(zip::result::ZipError),
    Csv(csv::Error),
    Cache(bincode::Error),
    Missing(String),
}

impl std::fmt::Display for Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Error::Io(e) => write!(f, "{e}"),
            Error::Zip(e) => write!(f, "zip: {e}"),
            Error::Csv(e) => write!(f, "csv: {e}"),
            Error::Cache(e) => write!(f, "cache: {e}"),
            Error::Missing(s) => write!(f, "{s}"),
        }
    }
}
impl std::error::Error for Error {}
impl From<io::Error> for Error {
    fn from(e: io::Error) -> Self {
        Error::Io(e)
    }
}
impl From<zip::result::ZipError> for Error {
    fn from(e: zip::result::ZipError) -> Self {
        Error::Zip(e)
    }
}
impl From<csv::Error> for Error {
    fn from(e: csv::Error) -> Self {
        Error::Csv(e)
    }
}
impl From<bincode::Error> for Error {
    fn from(e: bincode::Error) -> Self {
        Error::Cache(e)
    }
}

pub type Result<T> = std::result::Result<T, Error>;

/// Parses GTFS "HH:MM:SS" (hours may pass 24) into seconds after midnight.
pub fn parse_gtfs_time(s: &str) -> Option<i32> {
    let mut it = s.trim().split(':');
    let h: i32 = it.next()?.parse().ok()?;
    let m: i32 = it.next()?.parse().ok()?;
    let sec: i32 = it.next()?.parse().ok()?;
    if it.next().is_some() {
        return None;
    }
    Some(h * 3600 + m * 60 + sec)
}

impl Feed {
    /// Reads a zip file from disk: the full Victorian download or a plain GTFS zip.
    pub fn read_zip_file(path: &Path) -> Result<Feed> {
        Self::read_zip(BufReader::new(File::open(path)?))
    }

    pub fn read_zip<R: Read + Seek>(reader: R) -> Result<Feed> {
        let mut outer = ZipArchive::new(reader)?;
        if outer.index_for_name("stops.txt").is_some() {
            return Self::read_archive(&mut outer);
        }
        // Victorian layout: "<folder>/google_transit.zip" for each mode.
        let inner_name = outer
            .file_names()
            .find(|n| {
                let n = n.replace('\\', "/");
                let dir = n.rsplit_once('/').map(|(d, _)| d).unwrap_or("");
                n.to_ascii_lowercase().ends_with(".zip") && dir.rsplit('/').next() == Some(METRO_TRAIN_FOLDER)
            })
            .map(str::to_string)
            .ok_or_else(|| Error::Missing("No stops.txt and no metro train folder (2/) in this zip".into()))?;
        let mut bytes = Vec::new();
        outer.by_name(&inner_name)?.read_to_end(&mut bytes)?;
        let mut inner = ZipArchive::new(Cursor::new(bytes))?;
        Self::read_archive(&mut inner)
    }

    /// Copies only the metro train zip out of the full Victorian download, so a phone can
    /// keep 26 MB instead of 263 MB. Returns false if `src` is already a plain GTFS zip.
    pub fn extract_metro_zip(src: &Path, dest: &Path) -> Result<bool> {
        let mut outer = ZipArchive::new(BufReader::new(File::open(src)?))?;
        if outer.index_for_name("stops.txt").is_some() {
            return Ok(false);
        }
        let name = outer
            .file_names()
            .find(|n| n.replace('\\', "/").trim_start_matches("./") == format!("{METRO_TRAIN_FOLDER}/google_transit.zip"))
            .map(str::to_string)
            .ok_or_else(|| Error::Missing("No 2/google_transit.zip in this download".into()))?;
        let mut out = BufWriter::new(File::create(dest)?);
        io::copy(&mut outer.by_name(&name)?, &mut out)?;
        Ok(true)
    }

    /// Copies the metro train zip out of the full Victorian download while it streams in,
    /// then stops reading, so the 300 MB file never has to be saved. Writes it to `out` and
    /// returns false if the stream has no `2/google_transit.zip`. The download has sizes in
    /// its local headers, which streaming needs; Import zip still reads any layout.
    pub fn extract_metro_zip_from_stream<R: Read, W: Write>(mut reader: R, out: &mut W) -> Result<bool> {
        let want = format!("{METRO_TRAIN_FOLDER}/google_transit.zip");
        while let Some(mut entry) = zip::read::read_zipfile_from_stream(&mut reader)? {
            if entry.name().replace('\\', "/").trim_start_matches("./") == want {
                io::copy(&mut entry, out)?;
                return Ok(true);
            }
            // Dropping the entry reads past it to the next one.
        }
        Ok(false)
    }

    fn read_archive<R: Read + Seek>(zip: &mut ZipArchive<R>) -> Result<Feed> {
        let mut feed = Feed::default();
        let mut stop_ix: HashMap<String, u32> = HashMap::new();
        let mut parents: Vec<Option<String>> = Vec::new();
        read_csv(zip, "stops.txt", true, |h, r| {
            let id = h.get(r, "stop_id").to_string();
            stop_ix.insert(id.clone(), feed.stops.len() as u32);
            parents.push(Some(h.get(r, "parent_station").to_string()).filter(|s| !s.is_empty()));
            let name = h.get(r, "stop_name").to_string();
            feed.stops.push(Stop {
                id,
                platform: platform_from_name(&name, h.get(r, "platform_code")),
                name,
                parent: None,
                location_type: h.get(r, "location_type").parse().unwrap_or(0),
                lat: h.get(r, "stop_lat").parse().unwrap_or(f64::NAN),
                lon: h.get(r, "stop_lon").parse().unwrap_or(f64::NAN),
            });
        })?;
        for (i, p) in parents.into_iter().enumerate() {
            feed.stops[i].parent = p.and_then(|p| stop_ix.get(&p).copied());
        }

        let mut route_ix: HashMap<String, u32> = HashMap::new();
        read_csv(zip, "routes.txt", true, |h, r| {
            let id = h.get(r, "route_id").to_string();
            route_ix.insert(id.clone(), feed.routes.len() as u32);
            feed.routes.push(Route {
                id,
                short_name: h.get(r, "route_short_name").to_string(),
                long_name: h.get(r, "route_long_name").to_string(),
                color: parse_gtfs_color(h.get(r, "route_color")),
            });
        })?;

        let mut service_ix: HashMap<String, u32> = HashMap::new();
        let mut services: Vec<String> = Vec::new();
        let mut service = |id: &str| -> u32 {
            if let Some(&i) = service_ix.get(id) {
                return i;
            }
            services.push(id.to_string());
            service_ix.insert(id.to_string(), services.len() as u32 - 1);
            services.len() as u32 - 1
        };

        const DAYS: [&str; 7] = ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"];
        read_csv(zip, "calendar.txt", false, |h, r| {
            let mut days = 0u8;
            for (i, d) in DAYS.iter().enumerate() {
                if h.get(r, d) == "1" {
                    days |= 1 << i;
                }
            }
            if let (Some(start), Some(end)) = (Date::parse_compact(h.get(r, "start_date")), Date::parse_compact(h.get(r, "end_date"))) {
                feed.calendars.push(Calendar { service: service(h.get(r, "service_id")), days, start, end });
            }
        })?;
        read_csv(zip, "calendar_dates.txt", false, |h, r| {
            if let Some(date) = Date::parse_compact(h.get(r, "date")) {
                feed.calendar_dates.push(CalendarDate {
                    service: service(h.get(r, "service_id")),
                    date,
                    added: h.get(r, "exception_type") == "1",
                });
            }
        })?;

        let mut trip_ix: HashMap<String, u32> = HashMap::new();
        read_csv(zip, "trips.txt", true, |h, r| {
            let Some(&route) = route_ix.get(h.get(r, "route_id")) else { return };
            let id = h.get(r, "trip_id").to_string();
            trip_ix.insert(id.clone(), feed.trips.len() as u32);
            feed.trips.push(Trip { id, route, service: service(h.get(r, "service_id")), headsign: h.get(r, "trip_headsign").to_string() });
        })?;
        feed.services = services;

        let mut times: Vec<Vec<(u32, StopTime)>> = vec![Vec::new(); feed.trips.len()];
        read_csv(zip, "stop_times.txt", true, |h, r| {
            let (Some(&t), Some(&stop)) = (trip_ix.get(h.get(r, "trip_id")), stop_ix.get(h.get(r, "stop_id"))) else { return };
            let arr = parse_gtfs_time(h.get(r, "arrival_time"));
            let dep = parse_gtfs_time(h.get(r, "departure_time"));
            // Rows with no times are untimed stops; skipped, as in the Kotlin reader.
            let (Some(arrival), Some(departure)) = (arr.or(dep), dep.or(arr)) else { return };
            let seq: u32 = h.get(r, "stop_sequence").parse().unwrap_or(0);
            times[t as usize].push((seq, StopTime { stop, arrival, departure }));
        })?;
        feed.stop_times = times
            .into_iter()
            .map(|mut v| {
                v.sort_by_key(|(s, _)| *s);
                v.into_iter().map(|(_, st)| st).collect()
            })
            .collect();

        read_csv(zip, "transfers.txt", false, |h, r| {
            let (Some(&from_stop), Some(&to_stop)) = (stop_ix.get(h.get(r, "from_stop_id")), stop_ix.get(h.get(r, "to_stop_id"))) else { return };
            feed.transfers.push(Transfer {
                from_stop,
                to_stop,
                kind: h.get(r, "transfer_type").parse().unwrap_or(0),
                min_seconds: h.get(r, "min_transfer_time").parse().ok(),
                from_trip: trip_ix.get(h.get(r, "from_trip_id")).copied(),
                to_trip: trip_ix.get(h.get(r, "to_trip_id")).copied(),
            });
        })?;
        feed.shapes = read_shapes(zip)?;
        Ok(feed)
    }

    pub fn stop_time_count(&self) -> usize {
        self.stop_times.iter().map(Vec::len).sum()
    }

    /// The first and last day any service runs, from calendar.txt.
    pub fn date_range(&self) -> Option<(Date, Date)> {
        let start = self.calendars.iter().map(|c| c.start).min()?;
        let end = self.calendars.iter().map(|c| c.end).max()?;
        Some((start, end))
    }

    /// Station (parent) of a stop, or the stop itself.
    pub fn station_of(&self, stop: u32) -> u32 {
        self.stops[stop as usize].parent.unwrap_or(stop)
    }

    pub fn save_cache(&self, path: &Path) -> Result<()> {
        let tmp = path.with_extension("tmp");
        {
            let mut w = BufWriter::new(File::create(&tmp)?);
            w.write_all_magic()?;
            bincode::serialize_into(&mut w, self)?;
            // Platform numbers, one per stop, after the feed: an older cache simply ends
            // before them.
            let platforms: Vec<&str> = self.stops.iter().map(|s| s.platform.as_str()).collect();
            bincode::serialize_into(&mut w, &platforms)?;
        }
        std::fs::rename(tmp, path)?;
        Ok(())
    }

    pub fn load_cache(path: &Path) -> Result<Feed> {
        let mut r = BufReader::new(File::open(path)?);
        let mut magic = [0u8; 8];
        r.read_exact(&mut magic)?;
        if &magic != CACHE_MAGIC {
            return Err(Error::Missing("Timetable cache is from another version; import again".into()));
        }
        let mut feed: Feed = bincode::deserialize_from(&mut r)?;
        let platforms: Vec<String> = bincode::deserialize_from(&mut r).unwrap_or_default();
        if platforms.len() == feed.stops.len() {
            for (s, p) in feed.stops.iter_mut().zip(platforms) {
                s.platform = p;
            }
        }
        Ok(feed)
    }
}

// Version 2 added stop positions, line colours and the track shapes for the map.
const CACHE_MAGIC: &[u8; 8] = b"MTPFEED2";

trait WriteMagic {
    fn write_all_magic(&mut self) -> io::Result<()>;
}
impl<W: io::Write> WriteMagic for W {
    fn write_all_magic(&mut self) -> io::Result<()> {
        self.write_all(CACHE_MAGIC)
    }
}

/// Parses a GTFS colour such as "34ACE1" into 0xAARRGGBB, or None.
pub fn parse_gtfs_color(hex: &str) -> Option<u32> {
    let h = hex.trim().trim_start_matches('#');
    if h.len() != 6 {
        return None;
    }
    u32::from_str_radix(h, 16).ok().map(|c| 0xFF00_0000 | c)
}

/// Reads shapes.txt (the biggest file in the metro feed: about 1.3 million points in 2,000
/// shapes, most of them the same tracks again) into simplified, de-duplicated tracks.
/// Exact copies are skipped before simplifying, and shapes that simplify to the same track
/// as an earlier one after it. Rows of one shape are expected together, as feeds write them;
/// within a shape they are put in shape_pt_sequence order.
fn read_shapes<R: Read + Seek>(zip: &mut ZipArchive<R>) -> Result<Vec<Vec<(f64, f64)>>> {
    use std::collections::hash_map::DefaultHasher;
    use std::collections::HashSet;
    use std::hash::{Hash, Hasher};

    let mut out = Vec::new();
    let mut seen_raw: HashSet<u64> = HashSet::new();
    let mut seen_track: HashSet<u64> = HashSet::new();
    let mut id = String::new();
    let mut pts: Vec<(u32, f64, f64)> = Vec::new();
    let mut flush = |pts: &mut Vec<(u32, f64, f64)>, out: &mut Vec<Vec<(f64, f64)>>| {
        if pts.len() >= 2 {
            pts.sort_by_key(|p| p.0);
            let mut raw = DefaultHasher::new();
            for p in pts.iter() {
                p.1.to_bits().hash(&mut raw);
                p.2.to_bits().hash(&mut raw);
            }
            if seen_raw.insert(raw.finish()) {
                let line: Vec<(f64, f64)> = pts.iter().map(|p| (p.1, p.2)).collect();
                let simple = crate::map::simplify(&line, crate::map::SIMPLIFY_METRES);
                let mut sig = DefaultHasher::new();
                crate::map::track_signature(&simple).hash(&mut sig);
                if seen_track.insert(sig.finish()) {
                    out.push(simple);
                }
            }
        }
        pts.clear();
    };
    read_csv(zip, "shapes.txt", false, |h, r| {
        let (Ok(lat), Ok(lon)) = (h.get(r, "shape_pt_lat").parse::<f64>(), h.get(r, "shape_pt_lon").parse::<f64>()) else { return };
        let shape = h.get(r, "shape_id");
        if shape != id {
            flush(&mut pts, &mut out);
            id.clear();
            id.push_str(shape);
        }
        pts.push((h.get(r, "shape_pt_sequence").parse().unwrap_or(pts.len() as u32), lat, lon));
    })?;
    flush(&mut pts, &mut out);
    Ok(out)
}

/// Column lookup by header name.
struct Header(HashMap<String, usize>);

impl Header {
    fn get<'a>(&self, r: &'a csv::StringRecord, name: &str) -> &'a str {
        self.0.get(name).and_then(|&i| r.get(i)).map(str::trim).unwrap_or("")
    }
}

fn read_csv<R: Read + Seek>(
    zip: &mut ZipArchive<R>,
    name: &str,
    required: bool,
    mut row: impl FnMut(&Header, &csv::StringRecord),
) -> Result<()> {
    let Some(index) = zip.index_for_name(name) else {
        return if required { Err(Error::Missing(format!("{name} missing from the GTFS zip"))) } else { Ok(()) };
    };
    let file = zip.by_index(index)?;
    let mut rdr = csv::ReaderBuilder::new().flexible(true).from_reader(BufReader::with_capacity(1 << 16, file));
    let header = Header(
        rdr.headers()?
            .iter()
            .enumerate()
            .map(|(i, h)| (h.trim_start_matches('\u{feff}').trim().to_string(), i))
            .collect(),
    );
    let mut rec = csv::StringRecord::new();
    while rdr.read_record(&mut rec)? {
        row(&header, &rec);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use zip::write::SimpleFileOptions;

    fn zip_of(files: &[(&str, &[u8])]) -> Vec<u8> {
        let mut w = zip::ZipWriter::new(Cursor::new(Vec::new()));
        for (name, bytes) in files {
            w.start_file(*name, SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated)).unwrap();
            w.write_all(bytes).unwrap();
        }
        w.finish().unwrap().into_inner()
    }

    #[test]
    fn metro_zip_is_copied_out_of_a_streamed_download() {
        let inner = zip_of(&[("stops.txt", b"stop_id,stop_name\nW,Westall\n")]);
        let decoy = zip_of(&[("stops.txt", b"stop_id,stop_name\nT1,Tram stop\n")]);
        let outer = zip_of(&[("1/google_transit.zip", &decoy), ("2/google_transit.zip", &inner), ("3/google_transit.zip", &decoy)]);
        let mut out = Vec::new();
        assert!(Feed::extract_metro_zip_from_stream(Cursor::new(&outer), &mut out).unwrap());
        assert_eq!(out, inner);
        // A plain feed has no metro folder to copy out.
        assert!(!Feed::extract_metro_zip_from_stream(Cursor::new(&inner), &mut Vec::new()).unwrap());
    }

    #[test]
    fn positions_colours_and_track_are_read_for_the_map() {
        let files: &[(&str, &[u8])] = &[
            ("stops.txt", b"stop_id,stop_name,stop_lat,stop_lon,location_type,parent_station\nW,Westall,-37.938,145.139,1,\nW1,Westall Platform 1,-37.938,145.139,0,W\nX,Nowhere,,,1,\n"),
            ("routes.txt", b"route_id,route_short_name,route_long_name,route_color\nCBE,Cranbourne,Cranbourne Line,279FD5\nUFD,Upfield,Upfield Line,\n"),
            ("trips.txt", b"route_id,service_id,trip_id\n"),
            ("stop_times.txt", b"trip_id,stop_id,arrival_time,departure_time,stop_sequence\n"),
            // Shape b is a copy of a; shape c is a's track with a point on the straight bit (simplifies to the same).
            ("shapes.txt", b"shape_id,shape_pt_lat,shape_pt_lon,shape_pt_sequence\n\
a,-37.80,144.90,1\na,-37.80,144.92,2\na,-37.82,144.92,3\n\
b,-37.80,144.90,1\nb,-37.80,144.92,2\nb,-37.82,144.92,3\n\
c,-37.80,144.90,1\nc,-37.80,144.91,2\nc,-37.80,144.92,3\nc,-37.82,144.92,4\n\
d,-37.90,145.00,2\nd,-37.90,145.10,1\n"),
        ];
        let feed = Feed::read_zip(Cursor::new(zip_of(files))).unwrap();
        assert_eq!((feed.stops[0].lat, feed.stops[0].lon), (-37.938, 145.139));
        assert!(feed.stops[2].lat.is_nan(), "no position given");
        assert_eq!(feed.routes[0].color, Some(0xFF27_9FD5));
        assert_eq!(feed.routes[1].color, None);
        assert_eq!(feed.shapes.len(), 2, "copies left out: {:?}", feed.shapes);
        assert_eq!(feed.shapes[0], vec![(-37.80, 144.90), (-37.80, 144.92), (-37.82, 144.92)]);
        // Points come in shape_pt_sequence order.
        assert_eq!(feed.shapes[1], vec![(-37.90, 145.10), (-37.90, 145.00)]);

        // The cache keeps them.
        let dir = std::env::temp_dir().join(format!("mtp-cache-test-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("feed.cache");
        feed.save_cache(&path).unwrap();
        let back = Feed::load_cache(&path).unwrap();
        assert_eq!(back.shapes, feed.shapes);
        assert_eq!(back.routes[0].color, Some(0xFF27_9FD5));
        // Platform numbers come back too, and a cache from before them still loads, without them.
        assert_eq!(feed.stops[1].platform, "1");
        assert_eq!(back.stops[1].platform, "1");
        let old = dir.join("old.cache");
        {
            let mut w = std::fs::File::create(&old).unwrap();
            w.write_all(CACHE_MAGIC).unwrap();
            bincode::serialize_into(&mut w, &feed).unwrap();
        }
        let back = Feed::load_cache(&old).unwrap();
        assert_eq!(back.stops.len(), 3);
        assert_eq!(back.stops[1].platform, "");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn platform_numbers_from_platform_code_or_the_name() {
        assert_eq!(platform_from_name("Westall", " 2 "), "2");
        assert_eq!(platform_from_name("Southern Cross platform 2A", ""), "2A");
        assert_eq!(platform_from_name("Southern Cross Platform 2A", "7"), "7");
        assert_eq!(platform_from_name("Flinders Street Station", ""), "");
        assert_eq!(platform_from_name("Replatform 3", ""), "");
        assert_eq!(platform_from_name("Platform", ""), "");
    }
}
