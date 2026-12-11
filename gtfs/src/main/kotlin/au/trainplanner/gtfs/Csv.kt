package au.trainplanner.gtfs

import java.io.Reader

/**
 * Minimal streaming CSV reader for GTFS files: comma separated, double-quote escaping,
 * quoted fields may hold commas, quotes ("") and newlines. Strips a UTF-8 byte order mark.
 */
class CsvReader(private val input: Reader) {
    // Our own buffer: Reader.read() per character takes a lock each time, which made reading
    // the 150 MB of stop_times and shapes several times slower.
    private val buf = CharArray(1 shl 16)
    private var pos = 0
    private var len = 0
    private var firstChar = true

    private fun fill(): Boolean {
        if (pos < len) return true
        len = input.read(buf, 0, buf.size).coerceAtLeast(0)
        pos = 0
        return len > 0
    }

    private fun next(): Int = if (fill()) buf[pos++].code else -1
    private fun peek(): Int = if (fill()) buf[pos].code else -1

    /** Reads the next record, or null at end of file. */
    fun readRecord(): List<String>? {
        val fields = ArrayList<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var sawAnything = false
        while (true) {
            var ch = next()
            if (firstChar) {
                firstChar = false
                if (ch == 0xFEFF) ch = next()
            }
            if (ch == -1) {
                if (!sawAnything) return null
                fields.add(sb.toString())
                return fields
            }
            sawAnything = true
            val c = ch.toChar()
            if (inQuotes) {
                if (c == '"') {
                    if (peek() == '"'.code) {
                        next()
                        sb.append('"')
                    } else {
                        inQuotes = false
                    }
                } else {
                    sb.append(c)
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    ',' -> { fields.add(sb.toString()); sb.setLength(0) }
                    '\r' -> Unit
                    '\n' -> {
                        if (fields.isEmpty() && sb.isEmpty()) { sawAnything = false; continue }
                        fields.add(sb.toString())
                        return fields
                    }
                    else -> sb.append(c)
                }
            }
        }
    }
}

/** A CSV file read with its header row, so columns can be looked up by name. */
class CsvTable(reader: Reader) {
    private val csv = CsvReader(reader)
    private val columns: Map<String, Int> =
        (csv.readRecord() ?: emptyList()).mapIndexed { i, name -> name.trim() to i }.toMap()

    fun hasColumn(name: String) = name in columns

    fun forEachRow(block: (Row) -> Unit) {
        while (true) {
            val rec = csv.readRecord() ?: return
            block(Row(rec))
        }
    }

    inner class Row(private val values: List<String>) {
        operator fun get(name: String): String = columns[name]?.let { values.getOrNull(it) }?.trim().orEmpty()
        fun opt(name: String): String? = get(name).ifEmpty { null }
        fun int(name: String): Int? = get(name).toIntOrNull()
    }
}

/** Parses GTFS "HH:MM:SS" (hours may exceed 24) into seconds after midnight. */
fun parseGtfsTime(s: String): Int? {
    val parts = s.trim().split(':')
    if (parts.size != 3) return null
    val h = parts[0].toIntOrNull() ?: return null
    val m = parts[1].toIntOrNull() ?: return null
    val sec = parts[2].toIntOrNull() ?: return null
    return h * 3600 + m * 60 + sec
}
