package au.trainplanner.app.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import au.trainplanner.app.BuildConfig
import au.trainplanner.app.TrainPlannerApp
import au.trainplanner.app.data.importer.ImportProgress
import au.trainplanner.routing.Interchange
import au.trainplanner.routing.JourneyMap
import au.trainplanner.routing.Planner
import au.trainplanner.routing.RouteOption
import au.trainplanner.routing.Station
import au.trainplanner.routing.Timetable
import au.trainplanner.routing.label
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

/** A suggested change with the text shown on its chip. */
data class Suggestion(val interchange: Interchange, val label: String)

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
    val time: LocalTime = LocalTime.now().withSecond(0).withNano(0),
    val suggestions: List<Suggestion> = emptyList(),
    /** Changes the user pinned, in travel order. Empty means "compare all suggestions". */
    val pinned: List<Interchange> = emptyList(),
    val results: List<RouteOption> = emptyList(),
    /** Which of [results] is drawn on the map. */
    val selected: Int = 0,
    /** The selected option's journey, ready to draw; null while there is none. */
    val map: JourneyMap? = null,
    val timetable: Timetable? = null,
) {
    val pinnedLabel: String? get() = timetable?.let { tt -> pinned.takeIf { it.isNotEmpty() }?.label(tt) }
}

class PlannerViewModel(app: Application) : AndroidViewModel(app) {
    private val deps = app as TrainPlannerApp
    private val _state = MutableStateFlow(PlannerUiState())
    /** The day being loaded; a newer request cancels it so a slow older day can't win. */
    private var loadJob: Job? = null
    private var suggestJob: Job? = null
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
            _state.update { it.copy(feedSummary = "Timetable loaded $stamp$range") }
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
                    // Station indexes can change between days, so pinned changes are cleared.
                    pinned = emptyList(),
                )
            }
            updateSuggestions()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(error = e.message ?: e.toString()) }
        } finally {
            // A cancelled load leaves "busy" to the load that replaced it.
            if (currentCoroutineContext().isActive) _state.update { it.copy(busy = null) }
        }
    }

    fun setOrigin(station: Station) {
        _state.update { it.copy(origin = station, results = emptyList(), pinned = emptyList()) }
        updateSuggestions()
    }

    fun setDestination(station: Station) {
        _state.update { it.copy(destination = station, results = emptyList(), pinned = emptyList()) }
        updateSuggestions()
    }

    fun swap() {
        _state.update { it.copy(origin = it.destination, destination = it.origin, results = emptyList(), pinned = emptyList()) }
        updateSuggestions()
    }

    fun setTime(time: LocalTime) = _state.update { it.copy(time = time) }

    fun setDate(date: LocalDate) {
        _state.update { it.copy(date = date, results = emptyList()) }
        startLoad(date)
    }

    /** Tapping a suggestion pins it (added at the end) or unpins it. */
    fun toggle(ic: Interchange) = _state.update {
        it.copy(pinned = if (ic in it.pinned) it.pinned - ic else it.pinned + ic)
    }

    /** Pin a change at any station, optionally onto a given line. */
    fun addChange(station: Station, line: String?) = _state.update {
        it.copy(pinned = it.pinned + Interchange(station.index, station.index, line))
    }

    fun clearPinned() = _state.update { it.copy(pinned = emptyList()) }

    /** Lines whose trains leave [station], for the "onto which line" chips. */
    fun linesAt(station: Station): List<String> =
        _state.value.timetable?.linesAt(station.index)?.sorted().orEmpty()

    private fun updateSuggestions() {
        val s = _state.value
        val tt = s.timetable ?: return
        val o = s.origin ?: return
        val d = s.destination ?: return
        suggestJob?.cancel()
        suggestJob = viewModelScope.launch {
            val list = withContext(Dispatchers.Default) {
                Planner(tt).suggestInterchanges(o.index, d.index)
                    .map { Suggestion(it, it.label(tt)) }
                    .sortedWith(compareBy({ it.interchange.boardLine != null }, { it.label }))
            }
            _state.update { it.copy(suggestions = list) }
        }
    }

    fun plan() {
        val s = _state.value
        val tt = s.timetable ?: return
        val o = s.origin ?: return
        val d = s.destination ?: return
        val departAfter = s.time.toSecondOfDay()
        viewModelScope.launch {
            _state.update { it.copy(busy = "Planning…", error = null) }
            val rows = withContext(Dispatchers.Default) {
                val planner = Planner(tt)
                if (s.pinned.isEmpty()) {
                    planner.compare(o.index, d.index, departAfter)
                } else {
                    val fastest = planner.fastest(o.index, d.index, departAfter)
                    val pinned = planner.via(o.index, d.index, departAfter, s.pinned)
                    listOf(
                        RouteOption("Fastest", emptyList(), fastest),
                        RouteOption(
                            s.pinned.label(tt), s.pinned, pinned,
                            sameAsFastest = pinned != null && pinned.legs == fastest?.legs,
                        ),
                    )
                }
            }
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
