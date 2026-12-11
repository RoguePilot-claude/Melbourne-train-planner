# Melbourne Train Planner (starter)

An Android app that plans Melbourne metro train trips and lets you choose where to
change trains, comparing the options side by side. It knows the Metro Tunnel walking
links (State Library to Melbourne Central, Town Hall to Flinders Street, Arden to North
Melbourne) and line switches such as Caulfield onto a Frankston train into the City Loop.

Status: starter project. The routing and timetable code is complete and tested
(23 unit tests). The Android screens are a first working version that hasn't been
built yet; expect a few small fixes on the first Android Studio build.

- `docs/DATA_SOURCES.md`: where the data comes from, what needs a key, Metro Tunnel facts.
- `docs/DESIGN.md`: architecture and routing.

## 1. Try the planner on your PC first (no phone needed)

Needs Java 17 or newer. On Debian: `sudo apt install openjdk-17-jdk`.

1. Download the timetable zip from the Transport Victoria Open Data Portal, dataset
   "GTFS Schedule" (about 263 MB, no account needed):
   https://opendata.transport.vic.gov.au/dataset/gtfs-schedule
2. Run the tests:
   ```
   ./gradlew :routing:test :gtfs:test
   ```
3. Plan a trip against the real timetable:
   ```
   ./gradlew :gtfs:run --args="$HOME/Downloads/gtfs.zip Westall Upfield 08:00 2026-12-14"
   ```
   Arguments: zip, from, to, leave-after time, date. It prints the fastest trip and one
   block per change option: State Library/Melbourne Central, Town Hall/Flinders Street,
   Arden/North Melbourne and Caulfield onto a Frankston train.

   To pin your own changes, in order, add `--via` (separate changes with `;`,
   `Station:Line` boards that line, `A>B` walks from A to B):
   ```
   ./gradlew :gtfs:run --args="$HOME/Downloads/gtfs.zip Westall Upfield 08:00 2026-12-14 --via 'Caulfield:Frankston;Flinders Street'"
   ```
   `--links my_links.txt` uses your own walking times.
   If a walking link's station name isn't found it says so; fix the name in
   `app/src/main/assets/walking_links.txt`.

The Gradle wrapper downloads Gradle 8.14.3 on first run. Without an Android SDK the
build skips the `app` module and prints a note, so the PC check works on its own.

## 2. Build the Android app

1. Install Android Studio (Ladybug or newer). Open this folder.
2. Let it sync. It creates `local.properties` with `sdk.dir`.
3. Optional settings in `local.properties` (never commit this file):
   ```
   # Override the timetable download address if the portal changes it
   gtfsScheduleUrl=https://opendata.transport.vic.gov.au/...
   # Phase 2, live delays: key from a free Transport Victoria Open Data Portal account
   transportVicApiKey=your-key
   gtfsrTripUpdatesUrl=address from the Metro Train Trip Updates OpenAPI file
   ```
   See `local.properties.example`.
4. Run on your Pixel (USB debugging on) or an emulator: Run ▶ `app`.

From the command line: `./gradlew :app:assembleDebug`, then
`adb install app/build/outputs/apk/debug/app-debug.apk`.

## 3. Load the timetable in the app

Two ways, both on the first screen:

- **Download timetable**: streams the official zip (about 263 MB) and keeps only the
  metro train data. Use Wi-Fi. Takes a few minutes.
- **Import zip**: pick a zip already on the phone, either the full download or just the
  metro train zip (folder `2/google_transit.zip` inside the full one, much smaller).
  Copying that inner zip to the phone from your PC is the quickest route.

The data covers about 30 days and Transport Victoria updates it weekly, so re-import
every week or two.

## 4. Use it

Pick From and To, set the time and press **Plan**. With nothing pinned it compares
every sensible change point. To force a route, tap suggestions under "Where to change"
in the order you want them, or use "Add a change at…" to pick any station and the
line to board there (for example Caulfield, Frankston). The table shows leave,
arrive, total, wait, walk and changes for each option; the cards below list each leg.

## Project layout

```
routing/  router and planner (plain Kotlin)          + tests
gtfs/     GTFS reader, timetable builder, PC tool    + tests
app/      Android app: Room, import, Compose UI
docs/     data sources and design notes
```

## Licence of the data

Timetable data: Transport Victoria, Creative Commons Attribution 4.0.
