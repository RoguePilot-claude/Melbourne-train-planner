package au.trainplanner.routing

/** A saved trip: just the two station names, so it plans on any day's timetable. */
data class Favourite(val from: String, val to: String) {
    val title: String get() = "$from → $to"
}

/**
 * Saved trips, kept as plain text (one "From<TAB>To" per line) so both apps and any
 * timetable can read them. Newest first, no repeats.
 */
object Favourites {
    fun decode(text: String): List<Favourite> = text.lineSequence()
        .mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) Favourite(parts[0].trim(), parts[1].trim()) else null
        }
        .distinct()
        .toList()

    fun encode(list: List<Favourite>): String = list.joinToString("\n") { "${clean(it.from)}\t${clean(it.to)}" }

    /** Puts [f] at the top, removing an older copy of it. */
    fun add(list: List<Favourite>, f: Favourite): List<Favourite> = listOf(f) + list.filter { !same(it, f) }

    fun remove(list: List<Favourite>, f: Favourite): List<Favourite> = list.filter { !same(it, f) }

    fun contains(list: List<Favourite>, from: String?, to: String?): Boolean =
        from != null && to != null && list.any { same(it, Favourite(from, to)) }

    private fun same(a: Favourite, b: Favourite) =
        Timetable.normaliseName(a.from) == Timetable.normaliseName(b.from) &&
            Timetable.normaliseName(a.to) == Timetable.normaliseName(b.to)

    private fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').trim()
}
