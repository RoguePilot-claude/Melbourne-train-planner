package au.trainplanner.app.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import au.trainplanner.app.BuildConfig
import au.trainplanner.app.TrainPlannerApp
import au.trainplanner.app.data.SettingsStore
import au.trainplanner.app.data.importer.ImportProgress
import au.trainplanner.app.data.realtime.RealtimeClient
import au.trainplanner.app.widget.TripWidget
import au.trainplanner.routing.Favourite
import au.trainplanner.routing.Favourites
import au.trainplanner.routing.LiveFeed
import au.trainplanner.routing.OptionLive
import au.trainplanner.routing.PlanSettings
import au.trainplanner.routing.tuned
import au.trainplanner.routing.Vehicle
import au.trainplanner.routing.live
import au.trainplanner.routing.liveTrains
import au.trainplanner.routing.withLive
import au.trainplanner.routing.JourneyMap
import au.trainplanner.routing.Planner
import au.trainplanner.routing.RouteOption
import au.trainplanner.routing.Station
import au.trainplanner.routing.Timetable
import au.trainplanner.routing.enteredTime
import au.trainplanner.routing.timeEntry
import au.trainplanner.routing.toMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.time.LocalDate
import java.time.LocalTime
import java.util.Date

data class PlannerUiState(
    val feedSummary: String = "No timetable loaded yet",
    val busy: String? = null,
    /** 0..1 while an import knows its size; null shows a moving bar. */
    val progress: Float? = null,
    val error: String? = null,
    val warnings: List<String> = emptyList(),
    val stations: List<Station> = emptyList(),
    val origin: Station? = null,
    val destination: Station? = null,
    val date: LocalDate = LocalDate.now(),
    /** What is in the leave-time box; it only counts as a time once it reads like "08:30". */
    val timeText: String = clock(LocalTime.now()),
    /** First and last day the timetable has trains for, once one is loaded. */
    val firstDay: LocalDate? = null,
    val lastDay: LocalDate? = null,
    val results: List<RouteOption> = emptyList(),
    /** Which of [results] is drawn on the map. */
    val selected: Int = 0,
    /** The selected option's journey, ready to draw; null while there is none. */
    val map: JourneyMap? = null,
    val timetable: Timetable? = null,
    /** The day [results] were planned for. */
    val resultsDate: LocalDate? = null,
    val favourites: List<Favourite> = emptyList(),
    /** Live info for each of [results] (null where there's none), for today's options only. */
    val live: List<OptionLive?> = emptyList(),
    val liveStatus: String = "",
    val liveKeySet: Boolean = false,
    val liveBusy: Boolean = false,
    /** The timetable [results] were planned on: the day's, or the day's with live times. */
    val resultsTimetable: Timetable? = null,
    /** Whether [results] were planned on live times (late trains moved, cancelled ones out). */
    val plannedLive: Boolean = false,
    /** Live trains for the selected option's map: each train, true for the one you ride. */
    val trains: List<Pair<Vehicle, Boolean>> = emptyList(),
    /** "Live trains at 10:42: ..." under the map when trains are shown. */
    val trainsNote: String = "",
    /** The Settings tab's choices. */
    val settings: PlanSettings = PlanSettings(),
    /** Which saved trip the home-screen widget shows. */
    val widgetTrip: Int = 0,
)

private fun clock(t: LocalTime) = "%02d:%02d".format(t.hour, t.minute)

class PlannerViewModel(app: Application) : AndroidViewModel(app) {
    private val deps = app as TrainPlannerApp
    private val _state = MutableStateFlow(PlannerUiState())
    /** The day being loaded; a newer request cancels it so a slow older day can't win. */
    private var loadJob: Job? = null
    val state: StateFlow<PlannerUiState> = _state

    private val prefs = app.getSharedPreferences("planner", Context.MODE_PRIVATE)
    private val realtime = RealtimeClient()
    private var liveFeed: LiveFeed? = null
    private var liveAtMillis = 0L
    /** When the live info on hand arrived. */
    private var liveGotMillis = 0L
    /** The last trip planned, to plan again on new live info. */
    private var lastRequest: PlanRequest? = null
    private var plannedAtMillis = 0L
    /** Station names to pick once the day's timetable is loaded (last trip, or a saved one). */
    private var pendingFrom: String? = prefs.getString(LAST_FROM, null)
    private var pendingTo: String? = prefs.getString(LAST_TO, null)

    init {
        // The key is the user's own, typed into the app; a key in local.properties is only a
        // fallback for development builds.
        val key = liveKey()
        _state.update {
            it.copy(
                favourites = Favourites.decode(prefs.getString(FAVOURITES, "") ?: ""),
                settings = SettingsStore.load(prefs),
                widgetTrip = SettingsStore.widgetTrip(prefs),
                liveKeySet = key.isNotBlank(),
                liveStatus = if (key.isBlank()) {
                    "Off. Add a free Transport Victoria API key to see delays, cancellations and disruptions on today's trips."
                } else "On. Live info shows on today's trips.",
            )
        }
        refreshFeed()
        // Keep live info fresh while today's options are showing, for an hour after planning.
        viewModelScope.launch {
            while (true) {
                delay(30_000)
                val s = _state.value
                val now = System.currentTimeMillis()
                if (liveKey().isNotBlank() && s.settings.liveAuto && !s.liveBusy && s.resultsDate == LocalDate.now() &&
                    now - plannedAtMillis < LIVE_FOR_MS && now - liveAtMillis >= LIVE_EVERY_MS
                ) refreshLive()
            }
        }
    }

    private fun liveKey(): String = prefs.getString(LIVE_KEY, null)?.takeIf { it.isNotBlank() } ?: BuildConfig.TRANSPORT_VIC_API_KEY

    fun downloadTimetable() = runImport("Downloading timetable") { progress ->
        deps.importer.importFromUrl(BuildConfig.GTFS_SCHEDULE_URL, progress)
    }

    fun importFile(uri: Uri) = runImport("Importing file") { progress ->
        deps.importer.importFromUri(uri, progress)
    }

    private fun runImport(what: String, block: suspend ((ImportProgress) -> Unit) -> Long) {
        viewModelScope.launch {
            _state.update { it.copy(busy = "$what…", progress = null, error = null) }
            try {
                block { p ->
                    val text = if (p.saving) {
                        "Saving timetable… ${p.stopTimes / 1000}k train times"
                    } else {
                        val size = if (p.totalBytes > 0) " of ${p.totalBytes / 1_000_000}" else ""
                        "$what… ${p.bytes / 1_000_000}$size MB"
                    }
                    _state.update {
                        it.copy(
                            busy = text,
                            progress = if (p.totalBytes > 0) (p.bytes.toFloat() / p.totalBytes).coerceIn(0f, 1f) else null,
                        )
                    }
                }
                _state.update { it.copy(progress = null) }
                deps.repository.invalidate()
                refreshFeed()
                TripWidget.refreshAll(getApplication())
            } catch (e: Exception) {
                _state.update { it.copy(error = e.message ?: e.toString()) }
            } finally {
                _state.update { it.copy(busy = null, progress = null) }
            }
        }
    }

    private fun refreshFeed() {
        viewModelScope.launch {
            val info = deps.repository.feedInfo() ?: return@launch
            val stamp = DateFormat.getDateTimeInstance().format(Date(info.importedAtMillis))
            val range = if (info.firstDayEpoch != null && info.lastDayEpoch != null) {
                ", covers ${LocalDate.ofEpochDay(info.firstDayEpoch)} to ${LocalDate.ofEpochDay(info.lastDayEpoch)}"
            } else ""
            _state.update {
                it.copy(
                    feedSummary = "Timetable loaded $stamp$range",
                    firstDay = info.firstDayEpoch?.let(LocalDate::ofEpochDay),
                    lastDay = info.lastDayEpoch?.let(LocalDate::ofEpochDay),
                )
            }
            startLoad(_state.value.date)
        }
    }

    private fun startLoad(date: LocalDate) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch { loadDay(date) }
    }

    private suspend fun loadDay(date: LocalDate) {
        _state.update { it.copy(busy = "Loading $date…") }
        try {
            val build = deps.repository.timetableFor(date)
            val tt = build.timetable
            val served = HashSet<Int>().apply { tt.connections.forEach { add(it.from); add(it.to) } }
            _state.update { s ->
                fun same(st: Station?) = st?.let { o -> tt.stations.firstOrNull { it.gtfsId == o.gtfsId } }
                val stations = tt.stations.filter { it.index in served }.sortedBy { it.name }
                s.copy(
                    timetable = tt,
                    warnings = build.warnings,
                    stations = stations,
                    origin = pendingFrom?.let { named(stations, it) } ?: same(s.origin),
                    destination = pendingTo?.let { named(stations, it) } ?: same(s.destination),
                )
            }
            pendingFrom = null
            pendingTo = null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(error = e.message ?: e.toString()) }
        } finally {
            // A cancelled load leaves "busy" to the load that replaced it.
            if (currentCoroutineContext().isActive) _state.update { it.copy(busy = null) }
        }
    }

    fun setOrigin(station: Station) = _state.update { it.copy(origin = station, results = emptyList(), live = emptyList()) }

    fun setDestination(station: Station) = _state.update { it.copy(destination = station, results = emptyList(), live = emptyList()) }

    fun swap() = _state.update { it.copy(origin = it.destination, destination = it.origin, results = emptyList(), live = emptyList()) }

    /** Saves the trip in From and To, or takes it off the saved list if it's there. */
    fun toggleFavourite() {
        val s = _state.value
        val o = s.origin ?: return
        val d = s.destination ?: return
        val f = Favourite(o.name, d.name)
        val list = if (Favourites.contains(s.favourites, o.name, d.name)) Favourites.remove(s.favourites, f)
        else Favourites.add(s.favourites, f)
        saveFavourites(list)
    }

    fun removeFavourite(f: Favourite) = saveFavourites(Favourites.remove(_state.value.favourites, f))

    private fun saveFavourites(list: List<Favourite>) {
        prefs.edit().putString(FAVOURITES, Favourites.encode(list)).apply()
        _state.update { it.copy(favourites = list) }
        TripWidget.refreshAll(getApplication())
    }

    /** Plans a saved trip (or its way back) at the time in the box. */
    fun planFavourite(f: Favourite, reverse: Boolean) {
        val (from, to) = if (reverse) f.to to f.from else f.from to f.to
        val s = _state.value
        val o = named(s.stations, from)
        val d = named(s.stations, to)
        if (o == null || d == null) {
            _state.update { it.copy(error = "Couldn't find ${if (o == null) from else to} in the timetable for ${s.date}.") }
            return
        }
        _state.update { it.copy(origin = o, destination = d) }
        plan()
    }

    /** The trains after the top option: plans again from a minute after it leaves. */
    fun later() {
        val s = _state.value
        val j = s.results.firstOrNull()?.journey ?: return
        var next = j.departure + 60
        if (next >= DAY) {
            next -= DAY
            _state.update { it.copy(timeText = clock(LocalTime.ofSecondOfDay(next.toLong()))) }
            setDate(s.date.plusDays(1))
            viewModelScope.launch {
                loadJob?.join()
                plan()
            }
        } else {
            _state.update { it.copy(timeText = clock(LocalTime.ofSecondOfDay(next.toLong()))) }
            plan()
        }
    }

    /** Sets a setting to the choice at `index`: 0 change options, 1 change time, 2 walking pace, 3 live updates (0 on, 1 off). */
    fun chooseSetting(which: Int, index: Int) {
        val old = _state.value.settings
        val s = when (which) {
            0 -> old.copy(cutoffMinutes = PlanSettings.CUTOFF_CHOICES.getOrElse(index) { old.cutoffMinutes })
            1 -> old.copy(extraChangeMinutes = PlanSettings.EXTRA_CHANGE_CHOICES.getOrElse(index) { old.extraChangeMinutes })
            2 -> old.copy(walkPercent = PlanSettings.WALK_CHOICES.getOrElse(index) { old.walkPercent })
            else -> old.copy(liveAuto = index == 0)
        }
        SettingsStore.save(prefs, s)
        _state.update { it.copy(settings = s) }
        if (which != 3) TripWidget.refreshAll(getApplication())
    }

    /** Picks the saved trip the home-screen widget shows. */
    fun setWidgetTrip(index: Int) {
        SettingsStore.setWidgetTrip(prefs, index)
        _state.update { it.copy(widgetTrip = index) }
        TripWidget.refreshAll(getApplication())
    }

    fun saveLiveKey(key: String) {
        val k = key.trim()
        if (k.isEmpty()) return
        prefs.edit().putString(LIVE_KEY, k).apply()
        liveFeed = null
        _state.update { it.copy(liveKeySet = true, liveStatus = "Key saved. Checking it…") }
        refreshLive()
    }

    fun clearLiveKey() {
        prefs.edit().remove(LIVE_KEY).apply()
        liveFeed = null
        _state.update {
            it.copy(
                liveKeySet = liveKey().isNotBlank(),
                liveStatus = "Off. The key was removed from this phone.",
                live = emptyList(),
                trains = emptyList(),
                trainsNote = "",
            )
        }
    }

    /** Gets both live feeds, then shows them on today's options. */
    fun refreshLive() {
        val key = liveKey()
        if (key.isBlank() || _state.value.liveBusy) return
        liveAtMillis = System.currentTimeMillis()
        _state.update { it.copy(liveBusy = true, liveStatus = "Getting live info…") }
        viewModelScope.launch {
            try {
                val feed = realtime.fetch(key)
                liveFeed = feed
                liveGotMillis = System.currentTimeMillis()
                val alerts = feed.alerts.count { it.activeAt(feed.fetchedAt) }
                val today = _state.value.resultsDate?.let { it == LocalDate.now() } ?: true
                val status = "Live info from ${clock(LocalTime.now())}" + when (alerts) {
                    0 -> ", no service alerts on the network."
                    1 -> ", 1 service alert on the network."
                    else -> ", $alerts service alerts on the network."
                } + if (today) "" else " Live info only shows on today's trips."
                _state.update { it.copy(liveStatus = status) }
                // Plan today's trip again on the live times, then lay the news over it.
                val r = lastRequest
                if (r != null && r.date == LocalDate.now() && _state.value.resultsDate == r.date && _state.value.results.isNotEmpty()) {
                    runPlan(r, quiet = true)
                } else applyLive()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(liveStatus = e.message ?: "Live info failed. Try Refresh later.") }
            } finally {
                _state.update { it.copy(liveBusy = false) }
            }
        }
    }

    private suspend fun applyLive() {
        val s = _state.value
        val tt = s.resultsTimetable ?: s.timetable
        val feed = liveFeed
        val rows: List<OptionLive?> = if (tt == null || feed == null || s.resultsDate != LocalDate.now()) emptyList()
        else withContext(Dispatchers.Default) { s.results.map { r -> r.journey?.live(tt, feed, s.plannedLive) } }
        _state.update { if (it.results === s.results) it.copy(live = rows) else it }
        updateTrains()
    }

    /** Puts the live trains for the selected option on the map. */
    private fun updateTrains() = _state.update { s ->
        val tt = s.resultsTimetable ?: s.timetable
        val feed = liveFeed
        val j = s.results.getOrNull(s.selected)?.journey
        val trains = if (tt == null || feed == null || j == null || s.resultsDate != LocalDate.now()) emptyList()
        else j.liveTrains(tt, feed)
        val note = if (trains.isEmpty()) "" else {
            val at = LocalTime.now().minusSeconds((System.currentTimeMillis() - liveGotMillis).coerceAtLeast(0) / 1000)
            "Live trains at ${clock(at)}: " + (if (trains.any { it.second }) "the blue dot is your train, " else "") +
                "grey dots are other trains on these lines."
        }
        s.copy(trains = trains, trainsNote = note)
    }

    /** Tidies each edit of the leave-time box: digits only, colon added after the hour. */
    fun editTime(input: String) = _state.update { it.copy(timeText = timeEntry(it.timeText, input)) }

    fun now() {
        _state.update { it.copy(timeText = clock(LocalTime.now())) }
        if (_state.value.date != LocalDate.now()) setDate(LocalDate.now())
    }

    fun setDate(date: LocalDate) {
        val s = _state.value
        if ((s.firstDay != null && date < s.firstDay) || (s.lastDay != null && date > s.lastDay)) {
            _state.update {
                it.copy(error = "The timetable has trains from ${s.firstDay} to ${s.lastDay}. Pick a day in that range, or download a newer timetable.")
            }
            return
        }
        _state.update { it.copy(date = date, results = emptyList(), error = null) }
        startLoad(date)
    }

    fun plan() {
        val s = _state.value
        val tt = s.timetable ?: return
        val o = s.origin ?: return
        val d = s.destination ?: return
        val departAfter = enteredTime(s.timeText) ?: run {
            _state.update { it.copy(error = "Type the leave time as four digits, like 0830 for 08:30") }
            return
        }
        viewModelScope.launch { runPlan(PlanRequest(tt, o.index, d.index, departAfter, s.date), quiet = false) }
    }

    /**
     * Plans [r]: on today's live times when live info arrived in the last few minutes, else on
     * the timetable. [quiet] is a re-plan on new live info: it keeps the option shown and
     * doesn't fetch live info again.
     */
    private suspend fun runPlan(r: PlanRequest, quiet: Boolean) {
        if (!quiet) _state.update { it.copy(busy = "Planning…", error = null) }
        val feed = liveFeed
        val fresh = r.date == LocalDate.now() && feed != null && System.currentTimeMillis() - liveGotMillis < LIVE_PLAN_MS
        // The fastest trip, then every place to change that gets there within the Settings
        // cut-off of it, with the Settings' change time and walking pace.
        val settings = _state.value.settings
        val (base, ptt, rows) = withContext(Dispatchers.Default) {
            val base = if (fresh) r.tt.withLive(feed!!) else r.tt
            val ptt = base.tuned(settings)
            Triple(base, ptt, Planner(ptt).compare(r.from, r.to, r.departAfter, maxExtraMinutes = settings.cutoffMinutes))
        }
        if (quiet && (_state.value.timetable !== r.tt || _state.value.resultsDate != r.date)) return
        val first = rows.indexOfFirst { it.journey != null }.coerceAtLeast(0)
        val old = _state.value
        val keep = quiet && old.results.size == rows.size && old.selected < rows.size
        _state.update {
            it.copy(
                results = rows, busy = if (quiet) it.busy else null, selected = if (keep) it.selected else first,
                map = if (keep) it.map else null, resultsDate = r.date, live = emptyList(),
                resultsTimetable = ptt, plannedLive = base !== r.tt,
            )
        }
        lastRequest = r
        if (!quiet) {
            val st = r.tt.stations
            prefs.edit().putString(LAST_FROM, st[r.from].name).putString(LAST_TO, st[r.to].name).apply()
            plannedAtMillis = System.currentTimeMillis()
        }
        showOnMap(_state.value.selected)
        if (!quiet && r.date == LocalDate.now() && liveKey().isNotBlank() &&
            System.currentTimeMillis() - liveAtMillis >= 60_000
        ) refreshLive() else applyLive()
    }

    /** Draws option [index] of the results on the map. */
    fun select(index: Int) {
        if (index == _state.value.selected && _state.value.map != null) return
        _state.update { it.copy(selected = index) }
        showOnMap(index)
        updateTrains()
    }

    private var mapJob: Job? = null

    private fun showOnMap(index: Int) {
        val s = _state.value
        val tt = s.resultsTimetable ?: s.timetable ?: return
        val journey = s.results.getOrNull(index)?.journey
        mapJob?.cancel()
        mapJob = viewModelScope.launch {
            val map = journey?.let {
                val shapes = deps.repository.trackShapes()
                withContext(Dispatchers.Default) { it.toMap(tt, shapes) }
            }
            _state.update { if (it.selected == index && it.results === s.results) it.copy(map = map) else it }
        }
    }

    private companion object {
        const val FAVOURITES = "favourites"
        const val LAST_FROM = "last_from"
        const val LAST_TO = "last_to"
        const val LIVE_KEY = "live_key"
        const val DAY = 24 * 3600
        const val LIVE_EVERY_MS = 120_000L
        const val LIVE_FOR_MS = 60 * 60_000L
        /** Live delays older than this aren't used to plan. */
        const val LIVE_PLAN_MS = 10 * 60_000L
    }
}

/** One planning request: the day's timetable, the stations, the leave time and the day. */
internal class PlanRequest(val tt: Timetable, val from: Int, val to: Int, val departAfter: Int, val date: LocalDate)

private fun named(stations: List<Station>, name: String): Station? {
    val n = Timetable.normaliseName(name)
    return stations.firstOrNull { Timetable.normaliseName(it.name) == n }
}
