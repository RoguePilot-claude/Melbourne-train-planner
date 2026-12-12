# Design

## Goal

Plan Melbourne metro train trips and compare where to change trains, side by side:
arrival time, waiting, walking and number of changes. Works offline once the timetable
is loaded. Knows the Metro Tunnel walking links.

## Modules

```
routing/   Pure Kotlin. Timetable model, Connection Scan router, Planner (pinned
           interchanges, suggestions, comparison). No Android, fully unit tested.
gtfs/      Pure Kotlin. Streaming GTFS zip reader (handles the Victorian zip-in-zip
           layout), service calendar, TimetableBuilder (GTFS -> routing.Timetable for
           one day), walking links, and a desktop command-line check.
app/       Android (Kotlin, Jetpack Compose, Room). Import, storage, screens.
```

Keeping `routing` and `gtfs` free of Android means they build and test on any PC with
Java, and the same code runs in the app.

## Data flow

```
Transport Victoria gtfs.zip (or a picked file)
   │  streamed; folder 2 (metro train, ~26 MB) copied to the cache, connection closed
   ▼
GtfsReader ──► GtfsSink ──► Room (stops, routes, trips, stop_times, calendar, ...)
                                   │  per day, on demand
                                   ▼
                TimetableRepository: active services for the day (and the day before,
                for trains after midnight) ──► TimetableBuilder ──► Timetable in memory
                                   │
                                   ▼
                     Planner.compare / Planner.via ──► Compose screen
```

- **Import** streams the download and copies out only folder 2's zip (about 26 MB) at
  network speed, closes the connection, then writes that to Room; the 300 MB download
  never sits on the phone. The first version wrote to Room while still reading the
  network, so the server waited on a slow reader for minutes and reset the stream
  (`stream was reset: PROTOCOL_ERROR`); it also took about 9 minutes. Now the download
  takes ~10 s and saving ~8 s (release build, emulator). Only the metro train rows are
  stored, and a re-import replaces everything in one transaction, so a failed import
  leaves the old timetable in place.
- **Per-day timetable** is built from Room on demand (about 2-4 s in a release build on
  the emulator; a debug build is around three times slower) and the last two days are
  kept, so switching between Today and Tomorrow doesn't rebuild.
- **Per-day timetable**: platforms are grouped under their parent station so "Flinders
  Street" is one place. A weekday is tens of thousands of connections, small enough
  to route in memory in milliseconds.

## Routing

### Connection Scan Algorithm (CSA)

Every train hop between two stops is a "connection". Sorted by departure, one pass finds
the earliest arrival at every station. Rules:

- staying on the same train needs no change time,
- changing at one station needs `minChangeSeconds` (default 3 min, or the feed's
  `transfers.txt` value),
- walking links are footpaths: arrive at Melbourne Central, and State Library becomes
  reachable 4 minutes later. The walk time already allows for the change, so you can
  board as soon as you walk in.

Each station keeps its best label per number of trains ridden (0, 1, 2 … up to 10, the
"rounds" of RAPTOR), and within a round a station is ranked by when you are **ready to
board** there, not by when you arrive. Both matter on the real timetable:

- A train arriving at Flinders Street at 14:57 is ready at 15:00 (3 minute change);
  walking in from Town Hall at 14:59 is ready at 14:59 and catches the 14:59 Lilydale
  train. Ranking by arrival kept the 14:57 train and lost the earlier connection: on
  16,000 random trips over four days the first router arrived later than necessary on 10.
- Changing to a Williamstown train reaches North Melbourne at 18:17; walking from Arden
  gets there at 18:19. Both catch the 18:30 bus, but a single label per station kept only
  the first, so "Fastest" showed two changes where one would do. With rounds, the earliest
  arrival is reported with the fewest trains (163 of those 16,000 trips now have fewer).
- Equal times go to the label with less walking, so a tie doesn't pick a pointless walk
  such as State Library to Melbourne Central and back.

Every label points straight at the ride (and walk) that produced it, so rebuilding the
legs is exact and takes at most one step per train.

`rust/core/examples/routercheck.rs` checks the router against a slow but simple reference
search (Dijkstra on ready time, riding every later train) on thousands of random trips
from a real feed; run it after any router change. The Kotlin and Rust routers are the same
algorithm step for step, and the 19 comparison queries give byte-identical output.

### Trains that carry on as another line (in-seat transfers)

The Victorian feed splits every Metro Tunnel train at Town Hall: a Cranbourne or Pakenham
trip ends there and a separate Sunbury trip starts on the same platform at the same
minute (and the other way round). `transfers.txt` joins the two halves with
`transfer_type` 4, "stay in your seat" (about 14,300 rows, all of them in-seat links).
The builder follows these links and builds each chain as **one** router trip, so riding
Westall to Arden is one train, not a change at Town Hall. Every hop keeps the line it
runs as (`Connection.line`), so the trip still shows "Cranbourne train ... becomes
Sunbury at Town Hall", a pinned "Sunbury train" still means a Sunbury hop, and "switch
line" suggestions skip lines you can reach without changing.

Without this, State Library and Arden were not reachable from Westall without a
"change", so the State Library/Melbourne Central and Arden/North Melbourne options never
appeared for Westall to Upfield.

### Pinned interchange ("change at Flinders Street")

`Planner.via(origin, destination, time, Interchange(alightAt, boardAt))` runs CSA twice:
earliest arrival at `alightAt`, then add the walk (or the change time if the same
station), then earliest arrival from `boardAt` to the destination. Because you can always
wait at a station, this two-step search gives the true earliest arrival for that
interchange.

### Pinning a line, and more than one change

An `Interchange` can carry `boardLine`, the line the next train must be on (and the
search may not walk off to another station before boarding it). "Change at
Caulfield" alone could just mean the next tunnel train; "change at Caulfield, Frankston
train" forces the switch into the City Loop. `Planner.via` takes a list of interchanges
and chains the searches, so "Caulfield (Frankston), then Flinders Street" works. The part
after the last pinned change is free, so it may add one more change where needed.

### Ties

When two routes arrive at the same time, the router returns the one with the fewest
trains, then the least walking. Walking is compared label by label, not over the whole
trip, so it is a tie-break rather than a promise: a route that walks to a stop a minute
earlier than a train gets there wins even if both catch the same next train.

A pinned first line ("onto a Craigieburn train at North Melbourne") must be the first
train, with no walk before it; if that train heads away from the destination, the honest
answer is out and back, and the router gives it.

### Suggestions and comparison

`suggestInterchanges` finds stations where a train from the origin meets a train to the
destination, plus walking links between such stations, plus "switch line" changes: a
station on the way where a line that doesn't serve the origin leaves (Caulfield onto a
Frankston train). For Westall to Upfield that's State Library/Melbourne Central, Town
Hall/Flinders Street, Arden/North Melbourne and Caulfield onto Frankston. Switch-line
rows that find no trip, or arrive more than 45 minutes after the fastest, are dropped.
Rows are sorted by arrival, then number of changes, then label (so the order is stable).
`compare` returns "Fastest" first, then one row per interchange sorted by arrival; a
row identical to the fastest trip is kept and flagged so you still see it.

### Later improvements

- **Fewest changes as an option**: the router already keeps labels per number of trains,
  so it could also offer "one change, arriving 10 minutes later" next to the fastest.
- **Profile search** ("every trip in the next hour") for a departure-board style list.
- **Live delays in routing** (done): for today, `withLive` / `with_live` builds a copy of
  the timetable with each late trip moved by its delay (never earlier than timetabled,
  never leaving before it arrived at the previous stop) and cancelled trip parts dropped,
  and the router plans on that. Plans made this way don't add the delay a second time.
- **Line filters** ("Cranbourne trains only") and avoided stations.
- Times are stored as seconds after midnight of the service day; GTFS times past 24:00
  are normal and handled.

## Screen

- From / To with type-ahead station search, Swap.
- Leave-after time, Today / Tomorrow.
- "Where to change": nothing pinned compares every suggestion. Tap suggestions to pin
  them in order, or add a change at any station and pick the line to board there.
- Results: a comparison table (Leave, Arrive, Total, Wait, Walk, Changes) and a card per
  option with each leg.
- Timetable status, Download timetable, Import zip.

## Settings and secrets

- No keys in code. `local.properties` (git-ignored) holds `transportVicApiKey`,
  `gtfsrTripUpdatesUrl` and optionally `gtfsScheduleUrl`; Gradle puts them in
  `BuildConfig`. A key in BuildConfig still ends up inside the APK, which is fine for a
  personal app but not for one you publish.
- Walking times are in `app/src/main/assets/walking_links.txt`, easy to edit.
