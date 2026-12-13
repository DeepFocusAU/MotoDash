package com.husky701.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeedLimitTest {
    // A small patch of road network near (-33.40, 151.30), built in metres from the origin.
    private val lat0 = -33.40
    private val lon0 = 151.30
    private val mLat = 1 / 111_320.0
    private val mLon = 1 / (111_320.0 * Math.cos(Math.toRadians(lat0)))

    private fun pt(eastM: Double, northM: Double) = (lat0 + northM * mLat) to (lon0 + eastM * mLon)

    private fun way(id: Long, tags: String, vararg pts: Pair<Double, Double>): String {
        val geom = pts.joinToString(",") { (e, n) -> val (la, lo) = pt(e, n); "{\"lat\":$la,\"lon\":$lo}" }
        return "{\"type\":\"way\",\"id\":$id,\"tags\":{$tags},\"geometry\":[$geom]}"
    }

    private fun body(vararg ways: String) = "{\"elements\":[${ways.joinToString(",")}]}"

    private fun gps(eastM: Double, northM: Double, course: Float = 0f, kmh: Float = 40f, courseValid: Boolean = true): GpsSample {
        val (la, lo) = pt(eastM, northM)
        return GpsSample(fix = true, latE7 = Math.round(la * 1e7).toInt(), lonE7 = Math.round(lo * 1e7).toInt(),
            kmh = kmh, courseDeg = course, courseValid = courseValid, accuracyM = 5f, source = "test")
    }

    private var now = 1_000_000L
    private fun limiter(json: String): SpeedLimit = SpeedLimit({ now }, fetch = { json }, async = false)

    /** Feeds one position (twice, a second apart, as the dash would) and returns the limit. */
    private fun SpeedLimit.at(g: GpsSample): Int? { update(g); now += 1100; update(g); return limitKmh }

    // east-west main road at 60, a north-south side road at 40 crossing it at the origin,
    // a parallel lane 45 m north with no limit tagged
    private val town = body(
        way(1, "\"highway\":\"secondary\",\"maxspeed\":\"60\",\"name\":\"Main Rd\"", -800.0 to 0.0, 800.0 to 0.0),
        way(2, "\"highway\":\"residential\",\"maxspeed\":\"40\",\"name\":\"Side St\"", 0.0 to -800.0, 0.0 to 800.0),
        way(3, "\"highway\":\"service\"", -800.0 to 45.0, 800.0 to 45.0),
    )

    @Test fun parsesMaxspeedValues() {
        assertEquals(60, SpeedLimit.parseMaxspeed("60"))
        assertEquals(100, SpeedLimit.parseMaxspeed(" 100 "))
        assertEquals(97, SpeedLimit.parseMaxspeed("60 mph"))
        assertEquals(50, SpeedLimit.parseMaxspeed("AU:urban"))
        assertEquals(100, SpeedLimit.parseMaxspeed("AU:rural"))
        assertNull(SpeedLimit.parseMaxspeed("none"))
        assertNull(SpeedLimit.parseMaxspeed("signals"))
        assertNull(SpeedLimit.parseMaxspeed("40;60"))
        assertNull(SpeedLimit.parseMaxspeed(""))
        assertNull(SpeedLimit.parseMaxspeed(null))
    }

    @Test fun onTheMainRoad() {
        assertEquals(60, limiter(town).at(gps(300.0, 3.0, course = 90f)))
    }

    @Test fun directionPicksTheRoadAtAJunction() {
        // 6 m from both roads' crossing: heading north is the side street, heading east the main road
        assertEquals(40, limiter(town).at(gps(4.0, 4.0, course = 0f)))
        assertEquals(60, limiter(town).at(gps(4.0, 4.0, course = 90f)))
    }

    @Test fun untaggedRoadShowsNothing() {
        // on the lane 45 m north: it has no limit, so no sign (not the main road's 60)
        assertNull(limiter(town).at(gps(300.0, 44.0, course = 270f)))
    }

    @Test fun differentLimitEachWay() {
        val json = body(way(7, "\"highway\":\"primary\",\"maxspeed:forward\":\"50\",\"maxspeed:backward\":\"70\"",
            -800.0 to 0.0, 800.0 to 0.0))
        assertEquals(50, limiter(json).at(gps(100.0, 2.0, course = 90f)))   // with the nodes (east)
        assertEquals(70, limiter(json).at(gps(100.0, 2.0, course = 270f)))  // against them (west)
    }

    @Test fun noFixNoSign() {
        val s = limiter(town)
        s.at(gps(300.0, 3.0, course = 90f))
        s.update(GpsSample(fix = false))
        assertNull(s.limitKmh)
    }

    @Test fun offRoadClearsAfterTheHoldTime() {
        val s = limiter(town)
        assertEquals(60, s.at(gps(300.0, 3.0, course = 90f)))
        s.update(gps(300.0, 300.0)); assertEquals(60, s.limitKmh)        // a GPS wobble keeps it...
        now += SpeedLimit.HOLD_MS + 1000
        s.update(gps(301.0, 300.0)); assertNull(s.limitKmh)              // ...but not for long
    }

    @Test fun fetchesOnceThenWaitsAfterAFailure() {
        var calls = 0
        var fail = true
        val s = SpeedLimit({ now }, fetch = { calls++; if (fail) throw java.io.IOException("offline") else town }, async = false)
        s.update(gps(300.0, 3.0, course = 90f))
        assertEquals(1, calls); assertNull(s.limitKmh)
        now += 10_000; s.update(gps(310.0, 3.0, course = 90f))
        assertEquals(1, calls)                                            // waits a minute before retrying
        fail = false
        now += SpeedLimit.RETRY_MS; s.update(gps(320.0, 3.0, course = 90f))
        assertEquals(2, calls); assertEquals(60, s.limitKmh)
        now += 5_000; s.update(gps(330.0, 3.0, course = 90f))
        assertEquals(2, calls)                                            // still inside the fetched area
    }
}
