package au.trainplanner.app.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import au.trainplanner.routing.Favourite
import au.trainplanner.routing.Favourites
import au.trainplanner.routing.Leg
import au.trainplanner.routing.LiveLevel
import au.trainplanner.routing.OptionLive
import au.trainplanner.routing.PlanSettings
import au.trainplanner.routing.isBus
import au.trainplanner.routing.replacementBuses
import au.trainplanner.routing.RouteOption
import au.trainplanner.routing.Station
import au.trainplanner.routing.Timetable
import au.trainplanner.routing.toClock
import au.trainplanner.routing.vehicleName
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneOffset
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay

@Composable
fun PlannerScreen(vm: PlannerViewModel) {
    val state by vm.state.collectAsState()
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importFile(uri)
    }

    // Four tabs: Trip (plan and the options), Map (the selected option, full size), Saved
    // (saved trips, planned with just a time) and Settings (live key and planning choices).
    var tab by rememberSaveable { mutableIntStateOf(0) }
    // The phone's back button goes back to the Trip tab before it closes the app.
    BackHandler(enabled = tab != 0) { tab = 0 }

    // Seconds since midnight, ticking every 30 s for "Leaves in 7 min".
    var nowSecs by remember { mutableLongStateOf(LocalTime.now().toSecondOfDay().toLong()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowSecs = LocalTime.now().toSecondOfDay().toLong()
            delay(30_000)
        }
    }
    val today = state.resultsDate == LocalDate.now()

    Scaffold { padding ->
      Column(Modifier.fillMaxSize().padding(padding)) {
        TabRow(selectedTabIndex = tab) {
            // Taller than the default, so each tab is an easy target for a thumb.
            listOf("Trip", "Map", "Saved", "Settings").forEachIndexed { i, name ->
                Tab(selected = tab == i, onClick = { tab = i }, modifier = Modifier.height(56.dp), text = { Text(name) })
            }
        }
        if (tab == 3) {
            SettingsTab(state, vm)
        } else if (tab == 2) {
            SavedTrips(
                state = state,
                onPlan = { f, back -> vm.planFavourite(f, back); tab = 0 },
                onRemove = vm::removeFavourite,
                onDate = vm::setDate,
                onTime = vm::editTime,
                onNow = vm::now,
            )
        } else if (tab == 1) {
            val n = state.results.size
            val sel = state.results.getOrNull(state.selected)
            if (sel == null) {
                Text("Plan a trip on the Trip tab to see it here.", Modifier.padding(16.dp))
            } else {
                JourneyMapPane(
                    title = sel.label,
                    subtitle = "Option ${state.selected + 1} of $n, arrive ${sel.journey?.arrival?.toClock() ?: "-"}" +
                        if (sel.fastest) ", fastest" else "",
                    map = state.map,
                    trains = state.trains,
                    trainsNote = state.trainsNote,
                    canPrev = state.selected > 0,
                    canNext = state.selected < n - 1,
                    onPrev = { vm.select(state.selected - 1) },
                    onNext = { vm.select(state.selected + 1) },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        } else
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text("Melbourne train planner", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 12.dp))
                Text(state.feedSummary, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = vm::downloadTimetable, enabled = state.busy == null) { Text("Download timetable") }
                    OutlinedButton(
                        onClick = { pickFile.launch(arrayOf("application/zip", "application/octet-stream")) },
                        enabled = state.busy == null,
                    ) { Text("Import zip") }
                }
                state.busy?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                    val fraction = state.progress
                    if (fraction != null) {
                        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                state.warnings.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            }

            item {
                // Live delays at a glance; the key itself is on the Settings tab.
                if (state.liveKeySet) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Live: ${state.liveStatus}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = vm::refreshLive, enabled = !state.liveBusy) { Text("Refresh") }
                    }
                } else {
                    TextButton(onClick = { tab = 3 }) { Text("Live delays are off. Add your API key in Settings") }
                }
            }

            item {
                StationPicker("From", state.stations, state.origin, vm::setOrigin)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = vm::swap) { Text("⇅ Swap") }
                    val saved = Favourites.contains(state.favourites, state.origin?.name, state.destination?.name)
                    TextButton(
                        onClick = vm::toggleFavourite,
                        enabled = state.origin != null && state.destination != null,
                    ) { Text(if (saved) "★ Saved" else "☆ Save trip") }
                }
                StationPicker("To", state.stations, state.destination, vm::setDestination)
            }

            item { WhenRow(state.date, state.firstDay, state.lastDay, state.timeText, vm::setDate, vm::editTime, vm::now) }

            item {
                Text(
                    "Plan lists every place to change that gets you there within " +
                        "${state.settings.cutoffMinutes} minutes of the fastest trip, quickest first.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                    Button(
                        onClick = vm::plan,
                        enabled = state.timetable != null && state.busy == null && state.origin != null && state.destination != null,
                    ) { Text("Plan") }
                    if (state.results.any { it.journey != null }) {
                        OutlinedButton(onClick = vm::later, enabled = state.busy == null) { Text("Later trains") }
                    }
                }
            }

            val tt = state.resultsTimetable ?: state.timetable
            if (tt != null && state.results.isNotEmpty()) {
                if (state.plannedLive) item {
                    Text(
                        "Planned with live times: late trains are moved and cancelled ones left out.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Tone.good,
                    )
                }
                item { ComparisonTable(state.results, tt, state.live, state.selected, vm::select) }
                itemsIndexed(state.results) { i, r ->
                    OptionCard(
                        r, tt, state.live.getOrNull(i),
                        leavesIn = if (today) r.journey?.let { departIn(it.departure - nowSecs) } else null,
                        selected = i == state.selected,
                        onSelect = { vm.select(i) },
                        onMap = { vm.select(i); tab = 1 },
                    )
                }
            }
            item { Spacer(Modifier.padding(24.dp)) }
        }
      }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StationPicker(label: String, stations: List<Station>, selected: Station?, onPick: (Station) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var query by remember(selected) { mutableStateOf(selected?.name.orEmpty()) }
    val matches = remember(query, stations) {
        val q = query.trim()
        if (q.isEmpty()) stations else stations.filter { it.name.contains(q, ignoreCase = true) }
    }.take(30)
    // A typed name that matches a station exactly counts as picking it, even when it was typed
    // before the timetable finished loading.
    LaunchedEffect(query, stations) {
        val exact = stations.firstOrNull { it.name.equals(query.trim(), ignoreCase = true) }
        if (exact != null && exact.gtfsId != selected?.gtfsId) {
            expanded = false
            onPick(exact)
        }
    }

    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it; expanded = true },
            label = { Text(label) },
            singleLine = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryEditable),
        )
        ExposedDropdownMenu(expanded = expanded && matches.isNotEmpty(), onDismissRequest = { expanded = false }) {
            matches.forEach { st ->
                DropdownMenuItem(
                    text = { Text(st.name) },
                    onClick = {
                        query = st.name
                        expanded = false
                        onPick(st)
                    },
                )
            }
        }
    }
}

/**
 * Leave time and date. The time box takes digits only and adds the colon itself; the date is
 * today, tomorrow, or any day the timetable covers, from a calendar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WhenRow(
    date: LocalDate,
    firstDay: LocalDate?,
    lastDay: LocalDate?,
    timeText: String,
    onDate: (LocalDate) -> Unit,
    onTime: (String) -> Unit,
    onNow: () -> Unit,
) {
    var picking by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                // The cursor always sits at the end, so typing carries on after an added colon.
                value = TextFieldValue(timeText, TextRange(timeText.length)),
                onValueChange = { onTime(it.text) },
                label = { Text("Leave after") },
                placeholder = { Text("HH:MM") },
                isError = timeText.isNotEmpty() && timeText.length < 5,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                modifier = Modifier.width(170.dp),
            )
            TextButton(onClick = onNow) { Text("Now") }
        }
        val today = LocalDate.now()
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = date == today, onClick = { onDate(today) }, label = { Text("Today") })
            FilterChip(selected = date == today.plusDays(1), onClick = { onDate(today.plusDays(1)) }, label = { Text("Tomorrow") })
            FilterChip(
                selected = date != today && date != today.plusDays(1),
                onClick = { picking = true },
                label = { Text("Pick a date") },
            )
        }
        Text(date.format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy")), style = MaterialTheme.typography.bodySmall)
    }
    if (picking) {
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long): Boolean {
                    val day = Instant.ofEpochMilli(utcTimeMillis).atZone(ZoneOffset.UTC).toLocalDate()
                    return (firstDay == null || day >= firstDay) && (lastDay == null || day <= lastDay)
                }
            },
        )
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton(onClick = {
                    pickerState.selectedDateMillis?.let {
                        onDate(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate())
                    }
                    picking = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { picking = false }) { Text("Cancel") } },
        ) {
            DatePicker(state = pickerState, title = { Text("Travel date", Modifier.padding(start = 24.dp, top = 16.dp)) })
        }
    }
}

/** The side-by-side view: one row per option, the numbers that decide it. Tap a row to map it. */
@Composable
private fun ComparisonTable(rows: List<RouteOption>, tt: Timetable, live: List<OptionLive?>, selected: Int, onSelect: (Int) -> Unit) {
    Card {
        Column(Modifier.padding(12.dp).horizontalScroll(rememberScrollState())) {
            TableRow(listOf("Option", "Leave", "Arrive", "Total", "Wait", "Walk", "Changes"), bold = true)
            HorizontalDivider()
            rows.forEachIndexed { i, r ->
                val j = r.journey
                TableRow(
                    modifier = Modifier
                        .background(if (i == selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                        .clickable(enabled = j != null) { onSelect(i) },
                    // The highlight follows the phone's colours, so the text must too.
                    color = if (i == selected) MaterialTheme.colorScheme.onSecondaryContainer else Color.Unspecified,
                    cells =
                    if (j == null) listOf(r.label, "-", "-", "no service", "", "", "")
                    else listOf(
                        r.label + (if (r.fastest) " (fastest)" else "") +
                            (if (j.replacementBuses(tt).isNotEmpty()) "\nReplacement bus" else "") +
                            (live.getOrNull(i)?.let { problemTag(it) }?.let { "\n$it" } ?: ""),
                        j.departure.toClock(),
                        j.arrival.toClock(),
                        "${j.durationSeconds / 60} min",
                        "${j.waitSeconds / 60} min",
                        "${j.walkSeconds / 60} min",
                        j.changes.toString(),
                    ),
                )
            }
        }
    }
}

@Composable
private fun TableRow(cells: List<String>, bold: Boolean = false, modifier: Modifier = Modifier, color: Color = Color.Unspecified) {
    val widths = listOf(230, 60, 60, 70, 60, 60, 60)
    Row(modifier.padding(vertical = 4.dp)) {
        cells.forEachIndexed { i, c ->
            Text(
                c,
                modifier = Modifier.width(widths[i].dp),
                color = color,
                fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** "Leaves in 7 min" for an option leaving soon, or null. */
private fun departIn(secs: Long): String? = when {
    secs < -60L && secs > -3600L -> "Left ${-secs / 60} min ago"
    secs in -60L until 60L -> "Leaves now"
    secs in 60L until 3L * 3600 -> {
        val m = (secs + 59) / 60
        if (m < 60) "Leaves in $m min" else "Leaves in ${m / 60} h ${m % 60} min"
    }
    else -> null
}

/** Colours for replacement buses and live info, readable in light and dark mode. */
private object Tone {
    val bus @Composable get() = if (isSystemInDarkTheme()) Color(0xFFFFB74D) else Color(0xFFE65100)
    val good @Composable get() = if (isSystemInDarkTheme()) Color(0xFF81C784) else Color(0xFF2E7D32)
    val bad @Composable get() = if (isSystemInDarkTheme()) Color(0xFFEF9A9A) else Color(0xFFC62828)

    @Composable
    fun of(level: LiveLevel): Color = when (level) {
        LiveLevel.PROBLEM -> bad
        LiveLevel.LATE -> bus
        LiveLevel.ON_TIME -> good
        LiveLevel.NONE -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}

@Composable
private fun Pill(text: String, color: Color) {
    Text(
        text,
        color = color,
        fontWeight = FontWeight.SemiBold,
        style = MaterialTheme.typography.labelSmall,
        modifier = Modifier
            .background(color.copy(alpha = 0.15f), RoundedCornerShape(4.dp))
            .border(1.dp, color, RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

@Composable
private fun OptionCard(
    option: RouteOption,
    tt: Timetable,
    live: OptionLive?,
    leavesIn: String?,
    selected: Boolean,
    onSelect: () -> Unit,
    onMap: () -> Unit,
) {
    Card(
        onClick = onSelect,
        enabled = option.journey != null,
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    if (option.fastest) {
                        Text("Fastest", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    Text(option.label, style = MaterialTheme.typography.titleSmall)
                    leavesIn?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                TextButton(onClick = onMap, enabled = option.journey != null) { Text("Map") }
            }
            val j = option.journey
            if (j == null) {
                Text("No trains fit this option after the chosen time.")
                return@Column
            }
            if (live != null && (live.summary.isNotEmpty() || live.alerts.isNotEmpty())) {
                ProblemsBox(live, key = option.label)
            }
            val buses = j.replacementBuses(tt)
            if (buses.isNotEmpty()) {
                val bus = Tone.bus
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(bus.copy(alpha = 0.10f), RoundedCornerShape(6.dp))
                        .border(1.dp, bus, RoundedCornerShape(6.dp))
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Pill("BUS", bus)
                    Text(
                        "Replacement bus: ${buses.joinToString(", ") { it.removeSuffix(" replacement bus") }}. " +
                            "Buses take longer and stop outside the station.",
                        color = bus,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            for ((i, leg) in j.legs.withIndex()) {
                val legLive = live?.legs?.getOrNull(i)
                when (leg) {
                    is Leg.Ride -> {
                        val segs = tt.rideSegments(leg)
                        val carriesOn = segs.drop(1).joinToString("") { (line, at) ->
                            "\n      becomes $line at ${tt.station(at).name}, stay on board"
                        }
                        val isBus = tt.isBus(leg)
                        val platforms = tt.platforms(leg)
                        val bus = Tone.bus
                        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            // A coloured bar marks a replacement bus leg.
                            Spacer(
                                Modifier.width(4.dp).fillMaxHeight()
                                    .background(if (isBus) bus else Color.Transparent, RoundedCornerShape(2.dp)),
                            )
                            Column {
                                if (isBus) Pill("REPLACEMENT BUS", bus)
                                Text(
                                    "${leg.start.toClock()}  ${vehicleName(segs.first().first)} to ${tt.headsignFor(leg)}\n" +
                                        "      ${withPlatform(tt.station(leg.from).name, platforms.first)} to " +
                                        "${withPlatform(tt.station(leg.to).name, platforms.second)}, " +
                                        "arrive ${leg.end.toClock()} (${leg.stops} stop${if (leg.stops == 1) "" else "s"})" + carriesOn,
                                    color = if (isBus) bus else Color.Unspecified,
                                )
                                if (legLive != null && legLive.note.isNotEmpty()) {
                                    Text(legLive.note, color = Tone.of(legLive.level), fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    is Leg.Walk -> Text(
                        "${leg.start.toClock()}  Walk ${tt.station(leg.from).name} to ${tt.station(leg.to).name} " +
                            "(${(leg.end - leg.start) / 60} min)",
                        modifier = Modifier.padding(start = 12.dp),
                    )
                }
            }
        }
    }
}

/** A short word for the comparison table when an option has live trouble, or null. */
private fun problemTag(live: OptionLive): String? = when {
    live.level == LiveLevel.PROBLEM -> "⚠ Disruption"
    live.level == LiveLevel.LATE -> "Running late"
    live.alerts.isNotEmpty() -> "⚠ Alerts"
    else -> null
}

/** The live summary in one line; the service alerts behind it show only once it is tapped. */
@Composable
private fun ProblemsBox(live: OptionLive, key: String) {
    var open by rememberSaveable(key) { mutableStateOf(false) }
    val c = if (live.level == LiveLevel.NONE || live.level == LiveLevel.ON_TIME && live.alerts.isNotEmpty()) Tone.bus else Tone.of(live.level)
    val n = live.alerts.size
    Column(
        Modifier
            .fillMaxWidth()
            .background(c.copy(alpha = 0.10f), RoundedCornerShape(6.dp))
            .clickable(enabled = n > 0) { open = !open }
            .heightIn(min = 44.dp)
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                live.summary.ifEmpty { if (n == 1) "1 service alert" else "$n service alerts" },
                color = c,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            if (n > 0) {
                Text(if (open) "Hide ▾" else "Details ▸", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (open) {
            for (a in live.alerts) {
                Column {
                    Text("⚠ ${a.header}", color = Tone.bus, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                    if (a.description.isNotEmpty()) Text(a.description, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** Live delays: needs the user's own Transport Victoria API key, kept on the phone. */
@Composable
private fun LiveCard(
    status: String,
    keySet: Boolean,
    busy: Boolean,
    onRefresh: () -> Unit,
    onSave: (String) -> Unit,
    onClear: () -> Unit,
) {
    var editing by rememberSaveable { mutableStateOf(false) }
    var key by remember { mutableStateOf("") }
    // Back closes the key box first.
    BackHandler(enabled = editing) { editing = false }
    Card {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Live delays", style = MaterialTheme.typography.titleSmall)
                    Text(status, style = MaterialTheme.typography.bodySmall)
                }
                if (keySet && !editing) OutlinedButton(onClick = onRefresh, enabled = !busy) { Text("Refresh") }
            }
            if (!editing) {
                TextButton(onClick = { editing = true }) { Text(if (keySet) "Change API key" else "Add API key") }
            } else {
                Text(
                    "Paste the API key from your Transport Victoria Open Data account (My Account, Profile, API tokens). " +
                        "It is kept on this phone only.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it.trim() },
                    label = { Text("API key") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onSave(key); key = ""; editing = false }, enabled = key.isNotBlank()) { Text("Save") }
                    OutlinedButton(onClick = { editing = false }) { Text("Cancel") }
                    if (keySet) OutlinedButton(onClick = { onClear(); editing = false }) { Text("Remove") }
                }
            }
        }
    }
}

/** Settings: the live API key, how trips are planned, and the widget's trip. */
@Composable
private fun SettingsTab(state: PlannerUiState, vm: PlannerViewModel) {
    val s = state.settings
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Text("Settings", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 12.dp)) }
        item { LiveCard(state.liveStatus, state.liveKeySet, state.liveBusy, vm::refreshLive, vm::saveLiveKey, vm::clearLiveKey) }
        item { Text("Planning", style = MaterialTheme.typography.titleMedium) }
        item {
            SettingChoice(
                "Show change options up to",
                PlanSettings.CUTOFF_CHOICES.map { "$it minutes slower than the fastest" },
                PlanSettings.CUTOFF_CHOICES.indexOf(s.cutoffMinutes),
            ) { vm.chooseSetting(0, it) }
        }
        item {
            SettingChoice(
                "Time to change trains",
                PlanSettings.EXTRA_CHANGE_CHOICES.map {
                    if (it == 0) "Timetable minimum" else "$it minutes more"
                },
                PlanSettings.EXTRA_CHANGE_CHOICES.indexOf(s.extraChangeMinutes),
            ) { vm.chooseSetting(1, it) }
        }
        item {
            SettingChoice(
                "Walking pace",
                PlanSettings.WALK_CHOICES.map {
                    when {
                        it == 100 -> "Normal"
                        it <= 125 -> "A bit slower ($it% of the time)"
                        else -> "Much slower ($it% of the time)"
                    }
                },
                PlanSettings.WALK_CHOICES.indexOf(s.walkPercent),
            ) { vm.chooseSetting(2, it) }
        }
        item { Text("Live info", style = MaterialTheme.typography.titleMedium) }
        item {
            SettingChoice(
                "Update by itself",
                listOf("On, every 2 min for an hour", "Off, only on Plan or Refresh"),
                if (s.liveAuto) 0 else 1,
            ) { vm.chooseSetting(3, it) }
        }
        item { Text("Home-screen widget", style = MaterialTheme.typography.titleMedium) }
        item {
            if (state.favourites.isEmpty()) {
                Text("Save a trip to choose which one the widget shows.", style = MaterialTheme.typography.bodySmall)
            } else {
                val shown = state.widgetTrip.coerceIn(0, state.favourites.size - 1)
                SettingChoice("Trip it shows", state.favourites.map { it.title }, shown) { vm.setWidgetTrip(it) }
            }
        }
        item {
            Text(
                "Tap a setting to see all its choices. Planning changes apply the next time you plan.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        item { Spacer(Modifier.padding(24.dp)) }
    }
}

/** One setting as a dropdown: tapping it lists every choice, with the current one ticked. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingChoice(title: String, choices: List<String>, current: Int, onChoose: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = choices.getOrElse(current) { "" },
            onValueChange = {},
            readOnly = true,
            label = { Text(title) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            choices.forEachIndexed { i, choice ->
                DropdownMenuItem(
                    text = { Text(if (i == current) "✓  $choice" else choice, fontWeight = if (i == current) FontWeight.SemiBold else null) },
                    onClick = {
                        expanded = false
                        if (i != current) onChoose(i)
                    },
                )
            }
        }
    }
}

/** Saved trips: pick a time, then Plan or Way back. */
@Composable
private fun SavedTrips(
    state: PlannerUiState,
    onPlan: (Favourite, Boolean) -> Unit,
    onRemove: (Favourite) -> Unit,
    onDate: (LocalDate) -> Unit,
    onTime: (String) -> Unit,
    onNow: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Text("Saved trips", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 12.dp)) }
        if (state.favourites.isEmpty()) {
            item { Text("Nothing saved yet. Pick From and To on the Trip tab and tap ☆ Save trip.") }
        } else {
            item { WhenRow(state.date, state.firstDay, state.lastDay, state.timeText, onDate, onTime, onNow) }
            state.error?.let { e -> item { Text(e, color = MaterialTheme.colorScheme.error) } }
            items(state.favourites) { f ->
                Card {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(f.title, style = MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val ready = state.timetable != null && state.busy == null
                            Button(onClick = { onPlan(f, false) }, enabled = ready) { Text("Plan") }
                            OutlinedButton(onClick = { onPlan(f, true) }, enabled = ready) { Text("Way back") }
                            TextButton(onClick = { onRemove(f) }) { Text("Remove") }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.padding(24.dp)) }
    }
}

/** "Westall (platform 1)", or just the name when the platform isn't known. */
private fun withPlatform(name: String, platform: String?) = if (platform == null) name else "$name (platform $platform)"
