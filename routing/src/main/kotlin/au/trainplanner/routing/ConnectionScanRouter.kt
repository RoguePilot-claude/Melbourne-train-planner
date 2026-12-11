package au.trainplanner.routing

/**
 * Earliest-arrival Connection Scan Algorithm (Dibbelt et al., "Connection Scan Algorithm").
 *
 * One pass over the day's connections, sorted by departure, finds the earliest time you can
 * reach every station. It handles:
 *  - staying on the same train (no change time needed),
 *  - a minimum change time when switching trains at one station,
 *  - walking links between stations (Flinders Street to Town Hall and so on).
 *
 * It optimises arrival time only. For "fewest changes" as a second goal, see RAPTOR in the
 * design notes; the planner instead compares chosen interchanges side by side.
 */
class ConnectionScanRouter(private val tt: Timetable) {

    /**
     * @param origin station to start from
     * @param target station to reach
     * @param readyAt when the user can board a train at [origin]. Any change or walk time
     *   needed before boarding must already be included.
     * @param firstLine if set, a train boarded at [origin] must be on this line
     *   (matched against [Timetable.lineOf] for the hop leaving [origin]).
     */
    fun earliestArrival(origin: Int, target: Int, readyAt: Seconds, firstLine: String? = null): Journey? {
        if (origin == target) return null
        val n = tt.stations.size
        val arrival = IntArray(n) { INF }
        val ready = IntArray(n) { INF }
        val inConnection = IntArray(n) { -1 }
        val inWalkFrom = IntArray(n) { -1 }
        val inWalkSeconds = IntArray(n)
        // Where the trip used to reach each station was boarded (index into connections).
        val inBoard = IntArray(n) { -1 }
        // Trains ridden to reach each station; breaks ties in favour of fewer changes.
        val rides = IntArray(n) { INF }
        val boardedAt = IntArray(tt.trips.size) { -1 }
        val tripRides = IntArray(tt.trips.size) { INF }

        arrival[origin] = readyAt
        ready[origin] = readyAt
        rides[origin] = 0
        // With a pinned first line the trip must start on that train, so no walking off first.
        val originWalks = if (firstLine == null) tt.footpathsFrom[origin] else emptyList()
        for (f in originWalks) {
            val t = readyAt + f.seconds
            if (t < arrival[f.to]) {
                arrival[f.to] = t
                ready[f.to] = t
                rides[f.to] = 0
                inWalkFrom[f.to] = origin
                inWalkSeconds[f.to] = f.seconds
            }
        }

        val conns = tt.connections
        var i = firstDepartureAtOrAfter(readyAt)
        while (i < conns.size) {
            val c = conns[i]
            if (c.departure >= arrival[target]) break
            val onBoard = boardedAt[c.trip] != -1
            val lineOk = firstLine == null || c.from != origin || tt.lineOf(c) == firstLine
            val canBoardHere = lineOk && ready[c.from] <= c.departure
            // Board, or re-board the same train further along if that needs fewer changes.
            if (canBoardHere && (!onBoard || rides[c.from] + 1 < tripRides[c.trip])) {
                boardedAt[c.trip] = i
                tripRides[c.trip] = rides[c.from] + 1
            }
            if (boardedAt[c.trip] != -1) {
                val r = tripRides[c.trip]
                if (c.arrival < arrival[c.to] || (c.arrival == arrival[c.to] && r < rides[c.to])) {
                    arrival[c.to] = c.arrival
                    ready[c.to] = c.arrival + tt.minChangeSeconds[c.to]
                    rides[c.to] = r
                    inConnection[c.to] = i
                    inBoard[c.to] = boardedAt[c.trip]
                    inWalkFrom[c.to] = -1
                    for (f in tt.footpathsFrom[c.to]) {
                        val t = c.arrival + f.seconds
                        if (t < arrival[f.to] || (t == arrival[f.to] && r < rides[f.to])) {
                            arrival[f.to] = t
                            ready[f.to] = t
                            rides[f.to] = r
                            inWalkFrom[f.to] = c.to
                            inWalkSeconds[f.to] = f.seconds
                            inConnection[f.to] = -1
                        }
                    }
                }
            }
            i++
        }
        if (arrival[target] == INF) return null

        // Walk back from the target to rebuild the legs.
        val legs = ArrayDeque<Leg>()
        var s = target
        var guard = 0
        while (s != origin) {
            check(guard++ < n * 2) { "Journey reconstruction did not terminate" }
            val walkFrom = inWalkFrom[s]
            if (walkFrom != -1) {
                val end = arrival[s]
                legs.addFirst(Leg.Walk(walkFrom, s, end - inWalkSeconds[s], end))
                s = walkFrom
            } else {
                val alight = inConnection[s]
                check(alight != -1) { "Station ${tt.station(s).name} reached without a leg" }
                val trip = conns[alight].trip
                val board = inBoard[s]
                val stops = tt.tripConnections[trip].count { it in board..alight }
                legs.addFirst(
                    Leg.Ride(
                        from = conns[board].from,
                        to = s,
                        start = conns[board].departure,
                        end = conns[alight].arrival,
                        trip = trip,
                        stops = stops,
                    ),
                )
                s = conns[board].from
            }
        }
        return Journey(fixWalkTimes(legs.toList()))
    }

    /**
     * Arrival labels can improve after a leg was recorded, so a walk's start time may sit
     * earlier than the ride that feeds it. Shift each walk to start when the previous leg ends.
     */
    private fun fixWalkTimes(legs: List<Leg>): List<Leg> {
        val out = ArrayList<Leg>(legs.size)
        for (leg in legs) {
            val prevEnd = out.lastOrNull()?.end
            if (leg is Leg.Walk && prevEnd != null && leg.start != prevEnd) {
                val dur = leg.end - leg.start
                out.add(leg.copy(start = prevEnd, end = prevEnd + dur))
            } else {
                out.add(leg)
            }
        }
        return out
    }

    private fun firstDepartureAtOrAfter(t: Seconds): Int {
        val conns = tt.connections
        var lo = 0
        var hi = conns.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (conns[mid].departure < t) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private companion object {
        const val INF = Int.MAX_VALUE
    }
}
