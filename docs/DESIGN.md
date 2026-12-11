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
   │  streamed, only folder 2 (metro train) is read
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

- **Import** streams the download, so the 263 MB zip never sits on the phone. Only the
  metro train rows are stored. A weekly re-import replaces everything in one transaction.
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
  reachable 4 minutes later.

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

When two routes arrive at the same time, the router keeps the one with fewer trains
(it re-boards the same train at a later station if that saves a change). This is a
simple tie-break per station, not a full multi-goal search; RAPTOR would do that properly.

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

- **RAPTOR** (round-based) gives Pareto-best trips on arrival time *and* number of
  changes in one search; worth switching to if you want "fewest changes" as an option.
- **Profile search** ("every trip in the next hour") for a departure-board style list.
- **Live delays**: apply GTFS Realtime Trip Updates delays to connections before routing
  (`data/realtime/RealtimeClient.kt` already fetches them).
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
