// RouteGuide.kt - turn-by-turn from a route MotoNav is navigating, for the row under the speed.
//
// MotoNav (github.com/DeepFocusAU/motonav) sends its route once, when it starts, is rerouted or
// ends (DashNav.ACTION_ROUTE): the line, and each manoeuvre's instruction, type and where it
// begins on the line. The dash follows the route with its own GPS, so the next turn and the
// distance to it stay live while MotoNav is behind the dash. On start the dash asks MotoNav to
// send its route again (DashNav.ACTION_REQUEST), in case one was already running.
package com.husky701.dash

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class RouteGuide(private val clock: () -> Long) {
    /** What the row shows; null = nothing (no route, or arrived a while ago). */
    data class Step(
        val distM: Double,          // to the next manoeuvre (0 when arrived or off the route)
        val instruction: String,
        val type: Int,              // Valhalla manoeuvre type (MotoNav's TurnArrow)
        val arrived: Boolean = false,
        val offRoute: Boolean = false,
    )

    @Volatile var step: Step? = null; private set
    val active get() = lat.isNotEmpty()

    private var lat = DoubleArray(0)
    private var lon = DoubleArray(0)
    private var cum = DoubleArray(0)            // distance along the route at each point, metres
    private var texts: Array<String> = emptyArray()
    private var types = IntArray(0)
    private var begins = IntArray(0)
    private var seg = -1                        // last matched segment
    private var arrivedAtMs: Long? = null

    @Synchronized
    fun setRoute(la: DoubleArray, lo: DoubleArray, text: Array<String>, type: IntArray, begin: IntArray) {
        if (la.size < 2 || la.size != lo.size) { clear(); return }
        lat = la; lon = lo
        cum = DoubleArray(la.size)
        for (i in 1 until la.size) cum[i] = cum[i - 1] + distM(la[i - 1], lo[i - 1], la[i], lo[i])
        val n = minOf(text.size, type.size, begin.size)
        texts = text.copyOf(n).map { it ?: "" }.toTypedArray(); types = type.copyOf(n); begins = begin.copyOf(n)
        seg = -1; arrivedAtMs = null
        step = null
    }

    @Synchronized
    fun clear() {
        lat = DoubleArray(0); lon = DoubleArray(0); cum = DoubleArray(0)
        texts = emptyArray(); types = IntArray(0); begins = IntArray(0)
        seg = -1; arrivedAtMs = null
        step = null
    }

    @Synchronized
    fun update(gps: GpsSample) {
        if (!active) { step = null; return }
        if (!gps.fix) return                                   // keep the last step through a dropout
        val pLat = gps.latE7 / 1e7
        val pLon = gps.lonE7 / 1e7
        val (along, off) = project(pLat, pLon)
        val total = cum.last()
        val now = clock()
        if (total - along < ARRIVE_M && off < OFF_ROUTE_M) {
            val at = arrivedAtMs ?: now.also { arrivedAtMs = it }
            step = if (now - at < ARRIVED_SHOW_MS) Step(0.0, "Arrived", 4, arrived = true) else null
            return
        }
        if (off > OFF_ROUTE_M + gps.accuracyM.coerceIn(0f, 30f)) {
            step = Step(off, "Off route - rejoin", 0, offRoute = true)
            return
        }
        val i = begins.indices.firstOrNull { cum[begins[it].coerceIn(0, cum.size - 1)] > along + 5 }
        step = if (i == null) Step(total - along, "Destination ahead", 4)
               else Step(cum[begins[i].coerceIn(0, cum.size - 1)] - along, texts[i], types[i])
    }

    /** Distance along the route and distance off it, searching near the last match first. */
    private fun project(pLat: Double, pLon: Double): Pair<Double, Double> {
        val kx = cos(Math.toRadians(pLat)) * M_PER_DEG
        fun best(from: Int, to: Int): Triple<Int, Double, Double> {           // seg, offM, t
            var bs = -1; var bd = Double.MAX_VALUE; var bt = 0.0
            for (s in max(0, from)..min(lat.size - 2, to)) {
                val x1 = (lon[s] - pLon) * kx; val y1 = (lat[s] - pLat) * M_PER_DEG
                val x2 = (lon[s + 1] - pLon) * kx; val y2 = (lat[s + 1] - pLat) * M_PER_DEG
                val dx = x2 - x1; val dy = y2 - y1
                val len2 = dx * dx + dy * dy
                val t = if (len2 <= 0) 0.0 else (-(x1 * dx + y1 * dy) / len2).coerceIn(0.0, 1.0)
                val px = x1 + t * dx; val py = y1 + t * dy
                val d = sqrt(px * px + py * py)
                if (d < bd) { bd = d; bs = s; bt = t }
            }
            return Triple(bs, bd, bt)
        }
        // near the last match (mostly ahead), so a route that doubles back doesn't jump
        var r = if (seg >= 0) best(seg - WINDOW_BACK, seg + WINDOW_AHEAD) else Triple(-1, Double.MAX_VALUE, 0.0)
        if (r.second > OFF_ROUTE_M) {
            val all = best(0, lat.size - 2)
            if (all.second < r.second) r = all
        }
        seg = r.first
        val along = cum[seg] + (cum[seg + 1] - cum[seg]) * r.third
        return along to r.second
    }

    companion object {
        const val OFF_ROUTE_M = 50.0
        const val ARRIVE_M = 60.0
        const val ARRIVED_SHOW_MS = 60_000L
        const val WINDOW_BACK = 20
        const val WINDOW_AHEAD = 400
        private const val M_PER_DEG = 111_320.0

        fun distM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val x = (lon2 - lon1) * cos(Math.toRadians((lat1 + lat2) / 2)) * M_PER_DEG
            val y = (lat2 - lat1) * M_PER_DEG
            return sqrt(x * x + y * y)
        }

        /** "350 m" (to the 10 m) or "1.2 km", as MotoNav shows it. */
        fun formatDist(m: Double): String =
            if (m >= 1000) String.format(java.util.Locale.US, "%.1f km", m / 1000)
            else "${((m / 10).toInt() * 10).coerceAtLeast(10)} m"
    }
}
