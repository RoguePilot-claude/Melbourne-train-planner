package au.trainplanner.app.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import au.trainplanner.app.BuildConfig
import au.trainplanner.app.TrainPlannerApp
import au.trainplanner.app.data.importer.ImportProgress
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
)

private fun clock(t: LocalTime) = "%02d:%02d".format(t.hour, t.minute)

class PlannerViewModel(app: Application) : AndroidViewModel(app) {
    private val deps = app as TrainPlannerApp
    private val _state = MutableStateFlow(PlannerUiState())
    /** The day being loaded; a newer request cancels it so a slow older day can't win. */
    private var loadJob: Job? = null
    val state: StateFlow<PlannerUiState> = _state

    init {
        refreshFeed()
    }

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
                s.copy(
                    timetable = tt,
                    warnings = build.warnings,
                    stations = tt.stations.filter { it.index in served }.sortedBy { it.name },
                    origin = same(s.origin),
                    destination = same(s.destination),
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(error = e.message ?: e.toString()) }
        } finally {
            // A cancelled load leaves "busy" to the load that replaced it.
            if (currentCoroutineContext().isActive) _state.update { it.copy(busy = null) }
        }
    }

    fun setOrigin(station: Station) = _state.update { it.copy(origin = station, results = emptyList()) }

    fun setDestination(station: Station) = _state.update { it.copy(destination = station, results = emptyList()) }

    fun swap() = _state.update { it.copy(origin = it.destination, destination = it.origin, results = emptyList()) }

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
        viewModelScope.launch {
            _state.update { it.copy(busy = "Planning…", error = null) }
            // The fastest trip, then every place to change that gets there within
            // REASONABLE_EXTRA_MINUTES of it.
            val rows = withContext(Dispatchers.Default) { Planner(tt).compare(o.index, d.index, departAfter) }
            val first = rows.indexOfFirst { it.journey != null }.coerceAtLeast(0)
            _state.update { it.copy(results = rows, busy = null, selected = first, map = null) }
            showOnMap(first)
        }
    }

    /** Draws option [index] of the results on the map. */
    fun select(index: Int) {
        if (index == _state.value.selected && _state.value.map != null) return
        _state.update { it.copy(selected = index) }
        showOnMap(index)
    }

    private var mapJob: Job? = null

    private fun showOnMap(index: Int) {
        val s = _state.value
        val tt = s.timetable ?: return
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
}
