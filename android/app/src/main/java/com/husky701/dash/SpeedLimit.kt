// SpeedLimit.kt - the posted speed limit of the road being ridden, from OpenStreetMap.
//
// Roads around the bike are fetched from the Overpass API (OpenStreetMap) with their
// maxspeed tags and geometry, roughly 1.5 km around, and fetched again when the bike nears
// the edge of what it has. Each GPS update is matched to the nearest road segment, using the
// direction of travel to pick the right road at junctions and the right side for
// maxspeed:forward/backward. A limit is only shown when the matched road has one tagged:
// roads with no maxspeed (most trails, many back roads) show nothing, never a guess.
//
// Needs a data connection; with no coverage the roads already fetched keep working, and
// past them the sign just disappears. Lookups are rate-limited (one in flight, a minute's
// wait after a failure) to stay well inside Overpass's fair-use limits.
package com.husky701.dash

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sqrt

class SpeedLimit(
    private val clock: () -> Long,
    private val fetch: (String) -> String = ::overpassPost,   // swapped out in tests
    private val async: Boolean = true,
) {
    /** The limit to show, in km/h, or null when not known. */
    @Volatile var limitKmh: Int? = null; private set
    /** Name of the matched road (or ""), for Diagnostics. */
    @Volatile var roadName: String = ""; private set
    /** One line for Diagnostics. */
    @Volatile var status: String = "waiting for GPS"; private set

    private class Way(
        val id: Long, val name: String, val oneway: Int,          // 1 = with the nodes, -1 = against, 0 = both ways
        val limit: Int?, val fwd: Int?, val back: Int?,
        val lat: DoubleArray, val lon: DoubleArray,
    ) {
        val minLat = lat.min(); val maxLat = lat.max(); val minLon = lon.min(); val maxLon = lon.max()
    }
    private class Area(val lat: Double, val lon: Double, val radiusM: Double, val ways: List<Way>, val atMs: Long)

    private val areas = ArrayDeque<Area>()                         // newest first
    @Volatile private var busy = false
    private var nextTryMs = 0L
    private var current: Way? = null
    private var lastMatchMs = 0L
    private var lastLatE7 = 0
    private var lastLonE7 = 0
    private var lastRunMs = 0L

    /** Call on every GPS update (cheap; lookups happen in the background). */
    fun update(gps: GpsSample) {
        val now = clock()
        if (!gps.fix) {
            limitKmh = null; roadName = ""; current = null
            status = "no GPS fix"
            return
        }
        val lat = gps.latE7 / 1e7
        val lon = gps.lonE7 / 1e7
        maybeFetch(lat, lon, now)
        // GPS moves about once a second: only match again when the position changes
        if (gps.latE7 == lastLatE7 && gps.lonE7 == lastLonE7 && now - lastRunMs < 1000) return
        lastLatE7 = gps.latE7; lastLonE7 = gps.lonE7; lastRunMs = now

        val m = match(lat, lon, gps)
        if (m != null) {
            current = m.first
            lastMatchMs = now
            limitKmh = m.second
            roadName = m.first.name
            status = (m.second?.let { "$it km/h" } ?: "no limit tagged") +
                (if (m.first.name.isNotEmpty()) "  ${m.first.name}" else "")
        } else if (now - lastMatchMs > HOLD_MS) {
            // off any road we know (a trail, a car park, or roads not fetched yet)
            current = null; limitKmh = null; roadName = ""
            if (!busy) status = if (areas.isEmpty()) "no road data" else "no road matched"
        }
    }

    // ------------------------------------------------------------------ fetching

    private fun maybeFetch(lat: Double, lon: Double, now: Long) {
        if (busy || now < nextTryMs) return
        val covered = synchronized(areas) { areas.toList() }.any { a ->
            distM(a.lat, a.lon, lat, lon) < a.radiusM - REFETCH_MARGIN_M && now - a.atMs < MAX_AGE_MS
        }
        if (covered) return
        busy = true
        status = "fetching roads..."
        val job = {
            try {
                val ways = parse(fetch(query(lat, lon, FETCH_RADIUS_M)))
                synchronized(areas) {
                    areas.addFirst(Area(lat, lon, FETCH_RADIUS_M, ways, now))
                    while (areas.size > MAX_AREAS) areas.removeLast()
                }
                nextTryMs = 0L
                status = "${ways.size} roads"
            } catch (e: Exception) {
                nextTryMs = clock() + RETRY_MS
                status = "no data: ${e.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
        if (async) thread(name = "speedlimit", isDaemon = true) { job() } else job()
    }

    // ------------------------------------------------------------------ matching

    /** Nearest road to the position, preferring one that runs the way the bike is going. */
    private fun match(lat: Double, lon: Double, gps: GpsSample): Pair<Way, Int?>? {
        val useCourse = gps.courseValid && gps.kmh >= COURSE_MIN_KMH
        val tol = MATCH_M + gps.accuracyM.coerceIn(0f, 30f)
        var best: Way? = null
        var bestScore = Double.MAX_VALUE
        var bestDir = 0                                         // +1 riding along the nodes, -1 against
        var currentScore = Double.MAX_VALUE
        var currentDir = 0
        val kx = cos(Math.toRadians(lat)) * M_PER_DEG
        val snapshot = synchronized(areas) { areas.toList() }
        val seen = HashSet<Long>()
        val padLat = tol / M_PER_DEG
        val padLon = tol / kx
        for (a in snapshot) for (w in a.ways) {
            if (lat < w.minLat - padLat || lat > w.maxLat + padLat ||
                lon < w.minLon - padLon || lon > w.maxLon + padLon) continue
            if (!seen.add(w.id)) continue
            for (i in 0 until w.lat.size - 1) {
                // local metres, bike at the origin
                val x1 = (w.lon[i] - lon) * kx; val y1 = (w.lat[i] - lat) * M_PER_DEG
                val x2 = (w.lon[i + 1] - lon) * kx; val y2 = (w.lat[i + 1] - lat) * M_PER_DEG
                val d = segDist(x1, y1, x2, y2)
                if (d > tol) continue
                var score = d
                var dir = 0
                if (useCourse) {
                    val segBrg = Math.toDegrees(atan2(x2 - x1, y2 - y1))   // 0 = north
                    val diff = angleDiff(gps.courseDeg.toDouble(), segBrg)  // 0..180
                    dir = if (diff <= 90) 1 else -1
                    val off = if (w.oneway == 0) minOf(diff, 180 - diff)
                              else if (w.oneway * dir > 0) diff.coerceAtMost(180 - diff) else 180.0
                    score += off * HEADING_M_PER_DEG
                }
                if (score < bestScore) { bestScore = score; best = w; bestDir = dir }
                if (w === current && score < currentScore) { currentScore = score; currentDir = dir }
            }
        }
        val pick = best ?: return null
        // stay on the current road unless another is clearly better (no flicker at junctions)
        val (way, dir) = if (current != null && currentScore < Double.MAX_VALUE &&
            currentScore <= bestScore + STICKY_M) current!! to currentDir else pick to bestDir
        val limit = when {
            dir > 0 && way.fwd != null -> way.fwd
            dir < 0 && way.back != null -> way.back
            else -> way.limit ?: if (way.fwd != null && way.fwd == way.back) way.fwd else null
        }
        return way to limit
    }

    // ------------------------------------------------------------------ parsing

    @Suppress("UNCHECKED_CAST")
    private fun parse(body: String): List<Way> {
        val root = MiniJson.parse(body) as? Map<String, Any?> ?: throw IllegalArgumentException("not a JSON object")
        val els = root["elements"] as? List<Any?> ?: throw IllegalArgumentException("no elements")
        val out = ArrayList<Way>(els.size)
        for (el in els) {
            val e = el as? Map<String, Any?> ?: continue
            if (e["type"] != "way") continue
            val g = e["geometry"] as? List<Any?> ?: continue
            if (g.size < 2) continue
            val tags = (e["tags"] as? Map<String, Any?>) ?: emptyMap()
            fun tag(k: String) = tags[k] as? String ?: ""
            val lat = DoubleArray(g.size); val lon = DoubleArray(g.size)
            for ((j, pt) in g.withIndex()) {
                val p = pt as? Map<String, Any?> ?: continue
                lat[j] = (p["lat"] as? Double) ?: 0.0; lon[j] = (p["lon"] as? Double) ?: 0.0
            }
            val oneway = when (tag("oneway")) {
                "yes", "true", "1" -> 1
                "-1", "reverse" -> -1
                else -> if (tag("junction") == "roundabout" ||
                    tag("highway").let { it == "motorway" || it == "motorway_link" }) 1 else 0
            }
            out += Way(
                id = (e["id"] as? Double)?.toLong() ?: 0L,
                name = tag("name").ifEmpty { tag("ref") },
                oneway = oneway,
                limit = parseMaxspeed(tag("maxspeed")),
                fwd = parseMaxspeed(tag("maxspeed:forward")),
                back = parseMaxspeed(tag("maxspeed:backward")),
                lat = lat, lon = lon,
            )
        }
        return out
    }

    companion object {
        const val FETCH_RADIUS_M = 1500.0
        const val REFETCH_MARGIN_M = 500.0     // fetch again when this close to the edge
        const val MAX_AGE_MS = 6 * 3600_000L   // roads don't change during a ride
        const val MAX_AREAS = 8
        const val RETRY_MS = 60_000L
        const val MATCH_M = 20.0               // + GPS accuracy (up to 30 m)
        const val HEADING_M_PER_DEG = 0.25     // 40 degrees off the road's line counts as 10 m further
        const val COURSE_MIN_KMH = 8f
        const val STICKY_M = 6.0
        const val HOLD_MS = 8000L              // keep the last limit through a GPS wobble
        private const val M_PER_DEG = 111_320.0

        private val ROADS = "motorway|motorway_link|trunk|trunk_link|primary|primary_link|secondary|" +
            "secondary_link|tertiary|tertiary_link|unclassified|residential|living_street|service|road|track"

        fun query(lat: Double, lon: Double, radiusM: Double) =
            "[out:json][timeout:20];way(around:${radiusM.toInt()},${"%.6f".format(java.util.Locale.US, lat)}," +
                "${"%.6f".format(java.util.Locale.US, lon)})[highway~\"^($ROADS)$\"];out tags geom;"

        /** km/h from an OSM maxspeed value: "60", "60 mph", "AU:urban"; null for none/signals/walk/unknown. */
        fun parseMaxspeed(v: String?): Int? {
            val s = v?.trim()?.lowercase() ?: return null
            if (s.isEmpty()) return null
            ZONES[s]?.let { return it }
            if (s.contains(';')) return null                    // several values: ambiguous
            val m = Regex("^(\\d{1,3})\\s*(mph|km/h|kmh|kph)?$").find(s) ?: return null
            val n = m.groupValues[1].toInt()
            val kmh = if (m.groupValues[2] == "mph") Math.round(n * 1.609344).toInt() else n
            return kmh.takeIf { it in 5..160 }
        }

        /** Implicit limits written as zone codes (the Australian defaults first). */
        private val ZONES = mapOf(
            "au:urban" to 50, "au:rural" to 100, "au:motorway" to 110,
            "nz:urban" to 50, "nz:rural" to 100,
        )

        fun overpassPost(q: String): String {
            var last: Exception? = null
            for (url in ENDPOINTS) {
                try {
                    val con = URL(url).openConnection() as HttpURLConnection
                    con.connectTimeout = 8000
                    con.readTimeout = 25000
                    con.requestMethod = "POST"
                    con.doOutput = true
                    con.setRequestProperty("User-Agent", "husky701-dash (github.com/DeepFocusAU/husky701-dash)")
                    con.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    con.outputStream.use { it.write(("data=" + URLEncoder.encode(q, "UTF-8")).toByteArray()) }
                    val code = con.responseCode
                    if (code !in 200..299) throw java.io.IOException("HTTP $code")
                    return con.inputStream.bufferedReader().use { it.readText() }
                } catch (e: Exception) { last = e }
            }
            throw last ?: java.io.IOException("no endpoint")
        }
        private val ENDPOINTS = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
        )

        fun distM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val x = (lon2 - lon1) * cos(Math.toRadians((lat1 + lat2) / 2)) * M_PER_DEG
            val y = (lat2 - lat1) * M_PER_DEG
            return sqrt(x * x + y * y)
        }

        /** Distance from the origin to the segment (x1,y1)-(x2,y2), metres. */
        private fun segDist(x1: Double, y1: Double, x2: Double, y2: Double): Double {
            val dx = x2 - x1; val dy = y2 - y1
            val len2 = dx * dx + dy * dy
            val t = if (len2 <= 0) 0.0 else (-(x1 * dx + y1 * dy) / len2).coerceIn(0.0, 1.0)
            val px = x1 + t * dx; val py = y1 + t * dy
            return sqrt(px * px + py * py)
        }

        private fun angleDiff(a: Double, b: Double): Double {
            val d = abs(((a - b) % 360 + 540) % 360 - 180)
            return max(0.0, d)
        }
    }
}
