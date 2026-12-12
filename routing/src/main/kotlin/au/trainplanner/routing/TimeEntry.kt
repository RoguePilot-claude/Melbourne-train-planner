package au.trainplanner.routing

/**
 * Tidies what is in the leave-time box after each edit: digits only, at most four, with the
 * colon added once the two hour digits are in ("8" becomes "08:", "083" becomes "08:3").
 * A first digit of 3 to 9 can only be an hour like 09, so it is padded; digits that can't
 * start a valid time (hour 24 or more, minutes 60 or more) are ignored. When the text got
 * shorter the user is deleting, so the colon isn't put back: deleting it after "08" leaves
 * "08", and the next delete leaves "0". The Rust app has the same rules (time_entry).
 */
fun timeEntry(previous: String, input: String): String {
    val deleting = input.length < previous.length
    val d = StringBuilder()
    for (c in input) {
        if (c !in '0'..'9') continue
        when (d.length) {
            0 -> if (c > '2') d.append('0').append(c) else d.append(c)
            1 -> if (!(d[0] == '2' && c > '3')) d.append(c)
            2 -> if (c <= '5') d.append(c)
            3 -> d.append(c)
        }
    }
    val digits = d.toString()
    return when {
        digits.length < 2 -> digits
        digits.length == 2 && deleting && !input.trimEnd().endsWith(':') -> digits
        digits.length == 2 -> "$digits:"
        else -> digits.substring(0, 2) + ":" + digits.substring(2)
    }
}

/** The time in a finished leave-time box ("08:30") as seconds after midnight, or null while it is still being typed. */
fun enteredTime(text: String): Seconds? {
    if (text.length != 5 || text[2] != ':') return null
    val h = text.substring(0, 2).toIntOrNull() ?: return null
    val m = text.substring(3).toIntOrNull() ?: return null
    if (text.any { it != ':' && it !in '0'..'9' } || h > 23 || m > 59) return null
    return h * 3600 + m * 60
}
