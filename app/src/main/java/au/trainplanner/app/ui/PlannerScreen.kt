package au.trainplanner.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import au.trainplanner.routing.Leg
import au.trainplanner.routing.REASONABLE_EXTRA_MINUTES
import au.trainplanner.routing.RouteOption
import au.trainplanner.routing.Station
import au.trainplanner.routing.Timetable
import au.trainplanner.routing.toClock
import au.trainplanner.routing.vehicleName
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

@Composable
fun PlannerScreen(vm: PlannerViewModel) {
    val state by vm.state.collectAsState()
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importFile(uri)
    }

    // Two tabs: Trip (plan and the options) and Map (the selected option, full size).
    var tab by rememberSaveable { mutableIntStateOf(0) }

    Scaffold { padding ->
      Column(Modifier.fillMaxSize().padding(padding)) {
        TabRow(selectedTabIndex = tab) {
            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Trip") })
            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Map") })
        }
        if (tab == 1) {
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
                StationPicker("From", state.stations, state.origin, vm::setOrigin)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = vm::swap) { Text("Swap") }
                }
                StationPicker("To", state.stations, state.destination, vm::setDestination)
            }

            item { WhenRow(state.date, state.firstDay, state.lastDay, state.timeText, vm::setDate, vm::editTime, vm::now) }

            item {
                Text(
                    "Plan lists every place to change that gets you there within " +
                        "$REASONABLE_EXTRA_MINUTES minutes of the fastest trip, quickest first.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Button(
                    onClick = vm::plan,
                    enabled = state.timetable != null && state.busy == null && state.origin != null && state.destination != null,
                    modifier = Modifier.padding(top = 8.dp),
                ) { Text("Plan") }
            }

            val tt = state.timetable
            if (tt != null && state.results.isNotEmpty()) {
                item { ComparisonTable(state.results, state.selected, vm::select) }
                itemsIndexed(state.results) { i, r ->
                    OptionCard(r, tt, selected = i == state.selected, onSelect = { vm.select(i) }, onMap = { vm.select(i); tab = 1 })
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
private fun ComparisonTable(rows: List<RouteOption>, selected: Int, onSelect: (Int) -> Unit) {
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
                        r.label + if (r.fastest) " (fastest)" else "",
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

@Composable
private fun OptionCard(option: RouteOption, tt: Timetable, selected: Boolean, onSelect: () -> Unit, onMap: () -> Unit) {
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
                }
                TextButton(onClick = onMap, enabled = option.journey != null) { Text("Map") }
            }
            val j = option.journey
            if (j == null) {
                Text("No trains fit this option after the chosen time.")
                return@Column
            }
            for (leg in j.legs) {
                when (leg) {
                    is Leg.Ride -> {
                        val segs = tt.rideSegments(leg)
                        val carriesOn = segs.drop(1).joinToString("") { (line, at) ->
                            "\n      becomes $line at ${tt.station(at).name}, stay on board"
                        }
                        Text(
                            "${leg.start.toClock()}  ${vehicleName(segs.first().first)} to ${tt.headsignFor(leg)}\n" +
                                "      ${tt.station(leg.from).name} to ${tt.station(leg.to).name}, " +
                                "arrive ${leg.end.toClock()} (${leg.stops} stop${if (leg.stops == 1) "" else "s"})" + carriesOn,
                        )
                    }
                    is Leg.Walk -> Text(
                        "${leg.start.toClock()}  Walk ${tt.station(leg.from).name} to ${tt.station(leg.to).name} " +
                            "(${(leg.end - leg.start) / 60} min)",
                    )
                }
            }
        }
    }
}
