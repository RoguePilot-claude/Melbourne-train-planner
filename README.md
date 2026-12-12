# Melbourne Train Planner (starter)

An Android app that plans Melbourne metro train trips and lets you choose where to
change trains, comparing the options side by side. It knows the Metro Tunnel walking
links (State Library to Melbourne Central, Town Hall to Flinders Street, Arden to North
Melbourne) and line switches such as Caulfield onto a Frankston train into the City Loop.

Status (12 Dec 2026): builds and runs. The Kotlin app was built and tested in an Android
emulator against the real Transport Victoria timetable; 29 Kotlin and 14 Rust unit tests
pass. There is also an all-Rust version of the app in `rust/` (see section 5) that gives
byte-for-byte the same plans as the Kotlin planner on the real timetable, and the router
matches a brute-force reference on 16,000 random trips.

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
   Arguments: zip, from, to, leave-after time, date. It prints one block per way of
   making the trip, quickest first, with the top one marked "(fastest)": for example
   State Library/Melbourne Central, Town Hall/Flinders Street, Arden/North Melbourne
   and Caulfield onto a Frankston train.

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
   # Development only: a live-feed key built into your own debug builds. Normal use is
   # to type the key into the app (see "Live delays" below), so leave this out of any
   # build you share.
   transportVicApiKey=your-key
   ```
   See `local.properties.example`.
4. Run on your Pixel (USB debugging on) or an emulator: Run ▶ `app`.

From the command line: `./gradlew :app:assembleRelease`, then
`adb install app/build/outputs/apk/release/app-release.apk`. Use the release build for
day-to-day use: Android runs debug builds about three times slower (loading a day's
timetable took 9.7 s in debug and 3.5 s in release on the emulator). The release build is
signed with your local debug key so it installs without extra setup.

### Or download a build from GitHub

The **Android release** workflow (`.github/workflows/android-release.yml`) runs the tests,
builds the Kotlin app and the Rust app (arm64), and publishes both APKs as a GitHub
release. Start it from the Actions tab with **Run workflow**, or push a tag such as
`v0.2.0` (a tag with a dash, like `v0.2.0-test1`, makes a pre-release). On the phone, open
the release page, download an APK and open it.

Builds are signed with a test key kept in the repository secrets `ANDROID_KEYSTORE_B64`
(the PKCS12 keystore, base64) and `ANDROID_KEYSTORE_PASSWORD`, so each new build installs
over the last. Without them a throwaway key is used, and you have to uninstall before
installing the next build.

## 3. Load the timetable in the app

Two ways, both on the first screen:

- **Download timetable**: fetches the official zip (about 300 MB), keeps only the metro
  train data (about 26 MB) and saves it. Use Wi-Fi. Under half a minute on a good
  connection; the progress bar shows megabytes, then train times saved.
- **Import zip**: pick a zip already on the phone, either the full download or just the
  metro train zip (folder `2/google_transit.zip` inside the full one, much smaller).
  Copying that inner zip to the phone from your PC is the quickest route.

The data covers about 30 days and Transport Victoria updates it weekly, so re-import
every week or two.

## 4. Use it

Pick From and To, type the leave time (digits only: 0830 becomes 08:30), choose
Today, Tomorrow or any day the timetable covers with **Pick a date**, and press
**Plan**. It lists every place to change that gets you there within 30 minutes of the
fastest trip (Caulfield onto a Frankston train, the Metro Tunnel walks, Flinders
Street and so on), quickest first, with the top one marked Fastest; changes that
don't work at that time are left out. The table shows leave, arrive, total, wait, walk
and changes for each option, and the cards below list each leg. The **Map** tab shows
the selected option full size, with arrows to step through the others; the Map button
on a card opens it straight on that option. Both apps work the same way. The command-line tools still take `--via` to force a route.

More on the Trip tab:

- **Replacement buses** are orange: a BUS banner on the option, an orange bar and
  "Replacement bus" label on the leg, and an orange dashed line on the map.
- **Later trains** plans again from a minute after the top option leaves.
- **Leaves in N min** shows on each option when it's for today.
- **☆ Save trip** keeps From and To on the **Saved** tab, where you set a time and tap
  **Plan**, or **Way back** for the reverse trip. The last trip you planned is filled
  in when the app opens.
- The phone's **back button** goes back to the Trip tab (and closes the date picker or
  key box) before it closes the app.

### Live delays

Each option can show live delays, cancellations, changes you may miss because a train is
late, and service alerts (works, buses replacing trains) for the lines and stations it
uses. This comes from Transport Victoria's GTFS Realtime metro train feeds, which need a
free API key of your own:

1. Make a free account at https://opendata.transport.vic.gov.au and log in.
2. Open **My Account**, then **Profile**, then **API tokens**, and copy your key.
3. In the app, open the **Settings** tab, tap **Add API key** and paste it.

The key is kept in the app's private storage on the phone only; it is never in the
code, the repository or the APK. Live info shows on today's options, refreshes when you
plan, with **Refresh**, and every two minutes for an hour after planning. The feeds allow
24 requests a minute and the app makes three per refresh (delays, alerts and train
positions).

Each option shows the live news as one line (for example "Arrives about 09:17, 7 min
late"). Service alerts stay folded behind it: tap **Details** to read them and **Hide**
to fold them again. The comparison table just marks an option "Running late",
"Disruption" or "Alerts".

With a key, both apps also:

- **Plan around late and cancelled trains**: today's plans use live times, so a late
  train is moved to when it will really run and a cancelled one is left out. The result
  note says "with live times" when this happened. New live info plans the trip again.
- **Show live trains on the map**: a blue dot for your train and grey dots for other
  trains on the lines of the selected option.

### Settings tab

Both apps have a **Settings** tab with the live API key and these choices, each a
dropdown that lists all its choices (planning choices apply the next time you plan):

- **Change options**: show changes up to 15, 30, 45 or 60 minutes slower than the fastest.
- **Time to change trains**: the timetable's minimum, or 2 or 5 minutes more.
- **Walking pace**: normal, or walks taking 125% or 150% of the usual time.
- **Update by itself**: live info every two minutes for an hour after planning, or only
  when you plan or tap Refresh.
- **Trip it shows** (Kotlin app): which saved trip the home-screen widget shows.

The Trip tab keeps a one-line live status with **Refresh**.

### Map

Drag to move and pinch (or double-tap) to zoom, in both apps; the Rust app also has +, −
and Fit buttons. In the Rust app the map moves the picture already drawn while your
fingers are on it, and draws it again, sharp, a moment after they stop.

The tabs at the top are tall, and the whole of each tab can be tapped.

### Platform numbers

Each leg shows the platform where the timetable gives one, for example
"Westall (platform 1) → Town Hall (platform 3)". Download the timetable again once after
updating so the platforms are saved.

### Home-screen widget (both apps)

Long-press the home screen, tap **Widgets**, find **Train Planner** (or **Trains (Rust)**)
and drag **Next trains** onto the screen. It shows the next three trains for a saved trip
(the first one, or the one picked on the Settings tab), with live delays when a key is set.
Tap ⇄ to flip the direction and ↻ to update it; it also updates itself about every 30
minutes, and when you change saved trips or settings in the app.

The Rust app's widget is a small Java class (`rust/android/java/`) that asks the app's Rust
code for the lines to show. cargo-apk can't add Java code, so `build-apk.sh` rebuilds the
APK around cargo-apk's native libraries with the SDK's aapt2, javac, d8, zipalign and
apksigner.

## 5. The Rust version (`rust/`)

The same planner rewritten in Rust, plus an Android app whose UI is also Rust
([Slint](https://slint.dev)), no Kotlin or Java code.

```
rust/core/     GTFS reader, timetable builder, Connection Scan router, planner, app session (+ tests)
rust/cli/      desktop check, same arguments and output as the Kotlin one
rust/android/  Android app (Slint UI), built with cargo-apk
```

Desktop check (needs [rustup](https://rustup.rs)):
```
cd rust
cargo test
cargo run --release -p trainplanner-cli -- ~/Downloads/gtfs.zip Westall Upfield 08:00 2026-12-14
```
Add `--save-cache feed.cache` once, then pass `feed.cache` instead of the zip: it loads in
about 0.05 s.

Android APK (needs JDK 17, the Android SDK with platform 35, and **NDK r30 or newer**:
Slint's Skia renderer is prebuilt against a newer libc++ than r27/r29 ship, and the app
crashes on start with `cannot locate symbol "_ZNSt6__ndk113__hash_memoryEPKvm"` if built
with an older NDK):
```
rustup target add aarch64-linux-android x86_64-linux-android
cargo install cargo-apk
sdkmanager "ndk;30.0.16248370"
export ANDROID_HOME=~/Android/Sdk
rust/android/build-apk.sh          # phone (arm64); `x86_64` for the emulator
adb install rust/target/release/apk/MelbourneTrainPlannerRust.apk
```
The script picks the newest NDK under `$ANDROID_HOME/ndk`, bundles `libc++_shared.so`, and
signs with `~/.android/debug.keystore` unless `CARGO_APK_RELEASE_KEYSTORE` is set. Launch
from the command line with `adb shell am start -n au.trainplanner.rust/android.app.NativeActivity`.

It installs as "Trains (Rust)" next to the Kotlin app. **Download timetable** works the
same way (about 7 s on the emulator: it copies the metro zip out of the download as it
streams, never saving the 300 MB file), and the timetable is cached so the next start
takes a fraction of a second. **Import zip** takes the newest `.zip` in
`Android/data/au.trainplanner.rust/files/` on the phone (for example
`adb push google_transit.zip /sdcard/Android/data/au.trainplanner.rust/files/`), because a
pure Rust app has no Android file picker.

## Project layout

```
routing/  router and planner (plain Kotlin)          + tests
gtfs/     GTFS reader, timetable builder, PC tool    + tests
app/      Android app: Room, import, Compose UI
rust/     the same planner and an Android app in Rust (section 5)
docs/     data sources and design notes
```

## Licence of the data

Timetable data: Transport Victoria, Creative Commons Attribution 4.0.
