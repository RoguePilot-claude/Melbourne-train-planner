package au.trainplanner.routing

import kotlin.math.abs

/** How late one trip is running, from the live Trip Updates feed. Positive is late. */
data class TripDelay(
    /** The delay at each stop the feed gave one for, by GTFS stop id. */
    val byStop: Map<String, Int> = emptyMap(),
    /** The first delay the feed gave (the next stop, as passed stops drop off), if any. */
    val next: Int? = null,
)

/** A disruption notice from the live Service Alerts feed. Times are epoch seconds, 0 = open. */
data class LiveAlert(
    val header: String,
    val description: String = "",
    val routeIds: Set<String> = emptySet(),
    val stopIds: Set<String> = emptySet(),
    val start: Long = 0,
    val end: Long = 0,
) {
    fun activeAt(epochSeconds: Long): Boolean =
        (start == 0L || epochSeconds >= start) && (end == 0L || epochSeconds <= end)
}

/** What the live feeds said, read at [fetchedAt] (epoch seconds). Trips are keyed by GTFS trip id. */
data class LiveFeed(
    val fetchedAt: Long,
    val delays: Map<String, TripDelay> = emptyMap(),
    val cancelled: Set<String> = emptySet(),
    val alerts: List<LiveAlert> = emptyList(),
)

/** How one leg is running. */
enum class LiveLevel { NONE, ON_TIME, LATE, PROBLEM }

data class LegLive(val note: String = "", val level: LiveLevel = LiveLevel.NONE)

/** Live news for one option: a note for each leg, a one-line summary and any alerts. */
data class OptionLive(
    val legs: List<LegLive>,
    val summary: String,
    val level: LiveLevel,
    val cancelled: Boolean,
    val missedChange: Boolean,
    /** When you would get there going by the live delays, or null if nothing is known. */
    val liveArrival: Seconds?,
    val alerts: List<LiveAlert>,
)

/** The GTFS trip ids behind a router trip ("a+b" for a train that carries on, "@prev" for yesterday's). */
fun realtimeTripIds(gtfsId: String): List<String> = gtfsId.removeSuffix("@prev").split('+')

private fun minutes(seconds: Int) = (abs(seconds) + 30) / 60

/**
 * Applies the live feed to this journey: each train's delay where you board and get off,
 * cancelled trains, changes the delays make you miss, and alerts about its lines and stations.
 */
fun Journey.live(tt: Timetable, feed: LiveFeed): OptionLive {
    val legNotes = ArrayList<LegLive>()
    var cancelled = false
    var missed = false
    var known = false
    var readyAt: Seconds? = null // when you are ready to board the next leg, live
    var lastRideIndex = -1
    val alertLines = HashSet<String>()
    val alertStations = HashSet<Int>()

    fun delayAt(ids: List<String>, part: Int, station: Int): Int? {
        val d = ids.getOrNull(part)?.let { feed.delays[it] } ?: ids.firstNotNullOfOrNull { feed.delays[it] } ?: return null
        val atStop = d.byStop.entries.firstOrNull { tt.stopStation[it.key] == station }?.value
        return atStop ?: d.next
    }

    for ((i, leg) in legs.withIndex()) {
        alertStations.add(leg.from)
        alertStations.add(leg.to)
        when (leg) {
            is Leg.Walk -> {
                readyAt = maxOf(readyAt ?: leg.start, leg.start) + (leg.end - leg.start)
                legNotes.add(LegLive())
            }
            is Leg.Ride -> {
                for ((line, _) in tt.rideSegments(leg)) alertLines.add(line)
                val trip = tt.trips[leg.trip]
                val ids = realtimeTripIds(trip.gtfsId)
                val part = trip.parts.indexOfLast { it.startsAt <= leg.start }.coerceAtLeast(0)
                val isCancelled = ids.any { it in feed.cancelled }
                val depDelay = delayAt(ids, part, leg.from)
                val arrPart = trip.parts.indexOfLast { it.startsAt < leg.end }.coerceAtLeast(part)
                val arrDelay = delayAt(ids, arrPart, leg.to) ?: depDelay
                val departs = leg.start + maxOf(0, depDelay ?: 0)
                val change = if (i > 0 && legs[i - 1] is Leg.Ride) tt.minChangeSeconds[leg.from] else 0
                val missThis = !isCancelled && readyAt != null && readyAt + change > departs && lastRideIndex >= 0
                val note = when {
                    isCancelled -> LegLive("Cancelled", LiveLevel.PROBLEM)
                    missThis -> LegLive("You may miss this one: the train before is running late", LiveLevel.PROBLEM)
                    depDelay == null -> LegLive()
                    depDelay >= 60 -> LegLive("Running about ${minutes(depDelay)} min late", LiveLevel.LATE)
                    depDelay <= -60 -> LegLive("Running about ${minutes(depDelay)} min early", LiveLevel.LATE)
                    else -> LegLive("On time", LiveLevel.ON_TIME)
                }
                if (isCancelled || depDelay != null) known = true
                cancelled = cancelled || isCancelled
                missed = missed || missThis
                legNotes.add(note)
                readyAt = leg.end + (arrDelay ?: 0)
                lastRideIndex = i
            }
        }
    }

    val now = feed.fetchedAt
    val lineRoutes = tt.routeLine.filterValues { it in alertLines }.keys
    val alerts = feed.alerts
        .filter { a -> a.activeAt(now) && (a.routeIds.any { it in lineRoutes } || a.stopIds.any { tt.stopStation[it] in alertStations }) }
        .distinctBy { it.header }

    val liveArrival = if (known) readyAt else null
    val late = liveArrival?.let { it - arrival } ?: 0
    val level = when {
        cancelled || missed -> LiveLevel.PROBLEM
        late >= 60 || alerts.isNotEmpty() -> LiveLevel.LATE
        known -> LiveLevel.ON_TIME
        else -> LiveLevel.NONE
    }
    val parts = buildList {
        if (cancelled) add("A train on this trip is cancelled")
        else if (missed) add("Delays may make you miss a change")
        else if (liveArrival != null && late >= 60) add("Arrives about ${liveArrival.toClock()}, ${minutes(late)} min late")
        else if (known) add("Running on time")
        if (alerts.isNotEmpty()) add(if (alerts.size == 1) "1 service alert" else "${alerts.size} service alerts")
    }
    return OptionLive(legNotes, parts.joinToString(". "), level, cancelled, missed, liveArrival, alerts)
}
