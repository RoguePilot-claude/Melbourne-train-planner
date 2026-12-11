package au.trainplanner.gtfs

import au.trainplanner.routing.LatLon
import au.trainplanner.routing.TrackShapes
import java.io.InputStream

/**
 * Reads shapes.txt for the map. It is the biggest file in the metro feed (86 MB, 1.3 million
 * points in 2,000 shapes, most of them the same tracks again), and on a phone the general CSV
 * reader spent half a minute turning it into strings. This one works on the bytes: it only
 * reads the four columns it needs, and keeps the points of one shape in plain arrays.
 *
 * Each shape is simplified to 10 m ([TrackShapes.simplify]); exact copies are skipped before
 * that, and shapes that simplify to the same track as an earlier one are skipped after it.
 * Rows of one shape are expected together, as every feed writes them.
 */
internal class ShapesReader(private val input: InputStream, private val onShape: (List<LatLon>) -> Unit) {
    private val buf = ByteArray(1 shl 16)
    private var pos = 0
    private var len = 0

    // The shape being collected.
    private var id = ByteArray(64)
    private var idLen = -1
    private var lat = DoubleArray(1024)
    private var lon = DoubleArray(1024)
    private var seq = IntArray(1024)
    private var n = 0

    private val seenRaw = HashSet<Long>()
    private val seenTrack = HashSet<String>()

    // One line's fields, as start and end offsets into [line].
    private var line = ByteArray(256)
    private val starts = IntArray(32)
    private val ends = IntArray(32)

    fun read() {
        val header = nextLine() ?: return
        val names = (0 until header).map { String(line, starts[it], ends[it] - starts[it], Charsets.UTF_8).trim().removePrefix("﻿") }
        val cId = names.indexOf("shape_id")
        val cLat = names.indexOf("shape_pt_lat")
        val cLon = names.indexOf("shape_pt_lon")
        val cSeq = names.indexOf("shape_pt_sequence")
        if (cId < 0 || cLat < 0 || cLon < 0) return
        while (true) {
            val fields = nextLine() ?: break
            if (fields <= maxOf(cId, cLat, cLon)) continue
            val la = number(cLat)
            val lo = number(cLon)
            if (la.isNaN() || lo.isNaN()) continue
            if (!sameId(cId)) {
                flush()
                val l = ends[cId] - starts[cId]
                if (id.size < l) id = ByteArray(l * 2)
                System.arraycopy(line, starts[cId], id, 0, l)
                idLen = l
            }
            if (n == lat.size) {
                lat = lat.copyOf(n * 2)
                lon = lon.copyOf(n * 2)
                seq = seq.copyOf(n * 2)
            }
            lat[n] = la
            lon[n] = lo
            seq[n] = if (cSeq in 0 until fields) number(cSeq).let { if (it.isNaN()) n else it.toInt() } else n
            n++
        }
        flush()
    }

    private fun flush() {
        if (n >= 2) {
            // Put the points in sequence order if they aren't already.
            if ((1 until n).any { seq[it] < seq[it - 1] }) {
                val order = (0 until n).sortedBy { seq[it] }
                val la = DoubleArray(n) { lat[order[it]] }
                val lo = DoubleArray(n) { lon[order[it]] }
                la.copyInto(lat)
                lo.copyInto(lon)
            }
            var h = n.toLong()
            for (i in 0 until n) h = h * 1_000_003 + lat[i].toBits() * 31 + lon[i].toBits()
            if (seenRaw.add(h)) {
                val points = TrackShapes.simplify(lat, lon, n)
                if (seenTrack.add(TrackShapes.signature(points))) onShape(points)
            }
        }
        n = 0
    }

    private fun sameId(c: Int): Boolean {
        val l = ends[c] - starts[c]
        if (l != idLen) return false
        for (i in 0 until l) if (line[starts[c] + i] != id[i]) return false
        return true
    }

    /** A decimal number in field [c], such as -37.86818421, or NaN. */
    private fun number(c: Int): Double {
        var i = starts[c]
        val end = ends[c]
        while (i < end && line[i] == ' '.code.toByte()) i++
        var neg = false
        if (i < end && (line[i] == '-'.code.toByte() || line[i] == '+'.code.toByte())) {
            neg = line[i] == '-'.code.toByte()
            i++
        }
        var mantissa = 0L
        var scale = 0
        var digits = 0
        var dot = false
        while (i < end) {
            val b = line[i].toInt()
            when {
                b in '0'.code..'9'.code -> {
                    if (digits < 17) {
                        mantissa = mantissa * 10 + (b - '0'.code)
                        if (dot) scale++
                        digits++
                    } else if (!dot) {
                        scale--
                    }
                }
                b == '.'.code && !dot -> dot = true
                b == ' '.code -> Unit
                else -> return String(line, starts[c], end - starts[c], Charsets.UTF_8).trim().toDoubleOrNull() ?: Double.NaN
            }
            i++
        }
        if (digits == 0) return Double.NaN
        val v = if (scale >= 0) mantissa / POW10[scale.coerceAtMost(POW10.size - 1)] else mantissa * POW10[(-scale).coerceAtMost(POW10.size - 1)]
        return if (neg) -v else v
    }

    /** Reads one line into [line] and splits it; returns the number of fields, or null at the end. */
    private fun nextLine(): Int? {
        var l = 0
        var fields = 0
        var inQuotes = false
        var fieldStart = 0
        var any = false
        while (true) {
            if (pos == len) {
                len = input.read(buf, 0, buf.size).coerceAtLeast(0)
                pos = 0
                if (len == 0) break
            }
            val b = buf[pos++]
            any = true
            if (b == '\n'.code.toByte() && !inQuotes) {
                if (l == 0 && fields == 0) { any = false; continue } // blank line
                break
            }
            if (b == '"'.code.toByte()) {
                inQuotes = !inQuotes
                continue
            }
            if (b == '\r'.code.toByte() && !inQuotes) continue
            if (b == ','.code.toByte() && !inQuotes) {
                if (fields < starts.size) { starts[fields] = fieldStart; ends[fields] = l }
                fields++
                fieldStart = l
                continue
            }
            if (l == line.size) line = line.copyOf(l * 2)
            line[l++] = b
        }
        if (!any) return null
        if (fields < starts.size) { starts[fields] = fieldStart; ends[fields] = l }
        return (fields + 1).coerceAtMost(starts.size)
    }

    private companion object {
        val POW10 = DoubleArray(23) { Math.pow(10.0, it.toDouble()) }
    }
}
