package au.trainplanner.routing

/**
 * Earliest-arrival Connection Scan Algorithm (Dibbelt et al., "Connection Scan Algorithm"),
 * with fewest trains as the tie-break.
 *
 * One pass over the day's connections, sorted by departure, finds the earliest time you can
 * reach the target. It handles:
 *  - staying on the same train (no change time needed),
 *  - a minimum change time when switching trains at one station,
 *  - walking links between stations (Flinders Street to Town Hall and so on), whose time
 *    already allows for the change.
 *
 * Two details matter on the real timetable:
 *  - Labels are kept per number of trains ridden ("rounds", as in RAPTOR), so among the
 *    journeys that arrive earliest the one with the fewest trains is returned.
 *  - Within a round, a station's label is ranked by when you are *ready to board* there, not
 *    by when you arrive: a train arriving at 14:57 with a 3 minute change is ready at 15:00,
 *    which is worse than walking in at 14:59. Ranking by arrival lost such walks and with them
 *    earlier trains. The target is ranked by arrival.
 *  - Equal times go to the label with less walking, so a tie never picks a pointless walk
 *    (State Library to Melbourne Central and back) over staying on a train.
 *
 * The Rust port in rust/core/src/router.rs is the same algorithm step for step.
 */
class ConnectionScanRouter(private val tt: Timetable) {

    /**
     * How each label was reached: a ride (boarded at [board], alighted at [alight], boarded from
     * a label in round [fromRound]), optionally followed by a walk from the alighting station.
     * `alight == NONE` means a walk straight from the origin. [walked] is all walking so far.
     */
    private class Labels(size: Int) {
        val time = IntArray(size) { INF }
        val walked = IntArray(size)
        val alight = IntArray(size) { NONE }
        val board = IntArray(size) { NONE }
        val fromRound = IntArray(size)
        val walkFrom = IntArray(size) { NONE }
        val walkSecs = IntArray(size)

        /** Earlier wins; at equal times, less walking. */
        fun beats(i: Int, t: Int, walkedSoFar: Int) = t < time[i] || (t == time[i] && walkedSoFar < walked[i])

        fun set(i: Int, t: Int, walkedSoFar: Int, alightAt: Int, boardAt: Int, round: Int, walkFromStation: Int, walkSeconds: Int) {
            time[i] = t
            walked[i] = walkedSoFar
            alight[i] = alightAt
            board[i] = boardAt
            fromRound[i] = round
            walkFrom[i] = walkFromStation
            walkSecs[i] = walkSeconds
        }
    }

    /**
     * @param origin station to start from
     * @param target station to reach
     * @param readyAt when the user can board a train at [origin]. Any change or walk time
     *   needed before boarding must already be included.
     * @param firstLine if set, a train boarded at [origin] must be on this line
     *   (matched against [Timetable.lineOf] for the hop leaving [origin]).
     * @return the earliest arrival, using as few trains as that arrival allows.
     */
    fun earliestArrival(origin: Int, target: Int, readyAt: Seconds, firstLine: String? = null): Journey? {
        if (origin == target) return null
        val n = tt.stations.size
        val k = MAX_RIDES
        // ready[r * n + s]: earliest time you can board at s having ridden exactly r trains.
        val ready = Labels((k + 1) * n)
        // arrive[r]: earliest arrival at the target with exactly r trains.
        val arrive = Labels(k + 1)
        val boardedAt = IntArray(tt.trips.size) { NONE }
        // Trains ridden, this one included, and walking done, when the trip was boarded.
        val tripRides = IntArray(tt.trips.size) { Int.MAX_VALUE }
        val tripWalked = IntArray(tt.trips.size)
        var best = INF

        ready.time[origin] = readyAt
        // With a pinned first line the trip must start on that train, so no walking off first.
        if (firstLine == null) {
            for (f in tt.footpathsFrom[origin]) {
                val t = readyAt + f.seconds
                if (ready.beats(f.to, t, f.seconds)) ready.set(f.to, t, f.seconds, NONE, NONE, 0, origin, f.seconds)
                if (f.to == target && arrive.beats(0, t, f.seconds)) {
                    arrive.set(0, t, f.seconds, NONE, NONE, 0, origin, f.seconds)
                    best = minOf(best, t)
                }
            }
        }

        val conns = tt.connections
        var i = firstDepartureAtOrAfter(readyAt)
        while (i < conns.size) {
            val c = conns[i]
            if (c.departure >= best) break
            val lineOk = firstLine == null || c.from != origin || tt.lineOf(c) == firstLine
            if (lineOk) {
                // Board, or re-board the same train further along if that needs fewer trains.
                // Among equal trains, board where less walking came before.
                var r = 0
                while (r < k && ready.time[r * n + c.from] > c.departure) r++
                if (r < k) {
                    val walked = ready.walked[r * n + c.from]
                    if (r + 1 < tripRides[c.trip] || (r + 1 == tripRides[c.trip] && walked < tripWalked[c.trip])) {
                        tripRides[c.trip] = r + 1
                        tripWalked[c.trip] = walked
                        boardedAt[c.trip] = i
                    }
                }
            }
            if (boardedAt[c.trip] != NONE) {
                val q = tripRides[c.trip]
                val board = boardedAt[c.trip]
                val walked = tripWalked[c.trip]
                if (c.to == target && arrive.beats(q, c.arrival, walked)) {
                    arrive.set(q, c.arrival, walked, i, board, q - 1, NONE, 0)
                    best = minOf(best, c.arrival)
                }
                val x = q * n + c.to
                val afterChange = c.arrival + tt.minChangeSeconds[c.to]
                if (ready.beats(x, afterChange, walked)) ready.set(x, afterChange, walked, i, board, q - 1, NONE, 0)
                for (f in tt.footpathsFrom[c.to]) {
                    val t = c.arrival + f.seconds
                    val y = q * n + f.to
                    val w = walked + f.seconds
                    if (ready.beats(y, t, w)) ready.set(y, t, w, i, board, q - 1, c.to, f.seconds)
                    if (f.to == target && arrive.beats(q, t, w)) {
                        arrive.set(q, t, w, i, board, q - 1, c.to, f.seconds)
                        best = minOf(best, t)
                    }
                }
            }
            i++
        }
        if (best == INF) return null

        // Rebuild from the fewest trains that reach the target at [best]. Each step back goes to
        // a lower round, so this ends after at most MAX_RIDES steps.
        var labels = arrive
        var li = (0..k).first { arrive.time[it] == best }
        val legs = ArrayDeque<Leg>()
        var at = target
        while (true) {
            val walkFrom = labels.walkFrom[li]
            if (walkFrom != NONE) {
                val end = labels.time[li]
                legs.addFirst(Leg.Walk(walkFrom, at, end - labels.walkSecs[li], end))
                at = walkFrom
            }
            val alight = labels.alight[li]
            if (alight == NONE) break
            val board = labels.board[li]
            val trip = conns[alight].trip
            val stops = tt.tripConnections[trip].count { it in board..alight }
            legs.addFirst(
                Leg.Ride(
                    from = conns[board].from,
                    to = at,
                    start = conns[board].departure,
                    end = conns[alight].arrival,
                    trip = trip,
                    stops = stops,
                ),
            )
            at = conns[board].from
            if (at == origin) break
            li = labels.fromRound[li] * n + at
            labels = ready
        }
        return Journey(legs.toList())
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
        const val NONE = -1

        /** Most trains in one journey. Melbourne metro trips need four or five at most. */
        const val MAX_RIDES = 10
    }
}
