package com.husky701.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RouteGuideTest {
    private val lat0 = -33.40
    private val lon0 = 151.30
    private val mLat = 1 / 111_320.0
    private val mLon = 1 / (111_320.0 * Math.cos(Math.toRadians(lat0)))
    private var now = 0L

    private fun gps(eastM: Double, northM: Double) = GpsSample(fix = true,
        latE7 = Math.round((lat0 + northM * mLat) * 1e7).toInt(),
        lonE7 = Math.round((lon0 + eastM * mLon) * 1e7).toInt(), accuracyM = 5f)

    /** A route from points in metres (east, north), with manoeuvres (text, type, point index). */
    private fun guide(pts: List<Pair<Double, Double>>, vararg m: Triple<String, Int, Int>): RouteGuide {
        val g = RouteGuide { now }
        g.setRoute(DoubleArray(pts.size) { lat0 + pts[it].second * mLat }, DoubleArray(pts.size) { lon0 + pts[it].first * mLon },
            m.map { it.first }.toTypedArray(), m.map { it.second }.toIntArray(), m.map { it.third }.toIntArray())
        return g
    }

    // north 1000 m, turn right, east 1000 m to the end
    private val lShape = listOf(0.0 to 0.0, 0.0 to 500.0, 0.0 to 1000.0, 500.0 to 1000.0, 1000.0 to 1000.0)
    private val lManoeuvres = arrayOf(
        Triple("Head north on Pacific Hwy", 1, 0),
        Triple("Turn right onto Main Rd", 10, 2),
        Triple("You have arrived", 4, 4),
    )

    @Test fun nextTurnAndDistance() {
        val g = guide(lShape, *lManoeuvres)
        g.update(gps(3.0, 300.0))
        assertEquals("Turn right onto Main Rd", g.step!!.instruction)
        assertEquals(10, g.step!!.type)
        assertEquals(700.0, g.step!!.distM, 1.0)
    }

    @Test fun afterTheTurnTheNextStepIsTheEnd() {
        val g = guide(lShape, *lManoeuvres)
        g.update(gps(3.0, 300.0))
        g.update(gps(400.0, 1002.0))
        assertEquals("You have arrived", g.step!!.instruction)
        assertEquals(600.0, g.step!!.distM, 1.0)
    }

    @Test fun arrivedThenClears() {
        val g = guide(lShape, *lManoeuvres)
        g.update(gps(990.0, 1000.0))
        assertEquals(true, g.step!!.arrived)
        now += RouteGuide.ARRIVED_SHOW_MS + 1
        g.update(gps(995.0, 1000.0))
        assertNull(g.step)
    }

    @Test fun offRoute() {
        val g = guide(lShape, *lManoeuvres)
        g.update(gps(3.0, 300.0))
        g.update(gps(200.0, 300.0))
        assertEquals(true, g.step!!.offRoute)
    }

    @Test fun outAndBackDoesNotJumpToTheReturnLeg() {
        // out 1000 m north, U-turn, back south to the start: on the way out we are on the out leg
        val pts = (0..10).map { 0.0 to it * 100.0 } + (9 downTo 0).map { 0.0 to it * 100.0 }
        val g = guide(pts, Triple("Make a U-turn", 12, 10), Triple("You have arrived", 4, 20))
        for (n in listOf(100.0, 200.0, 300.0)) g.update(gps(1.0, n))
        assertEquals("Make a U-turn", g.step!!.instruction)
        assertEquals(700.0, g.step!!.distM, 1.0)
    }

    @Test fun clearedRouteShowsNothing() {
        val g = guide(lShape, *lManoeuvres)
        g.update(gps(3.0, 300.0))
        g.clear()
        g.update(gps(3.0, 310.0))
        assertNull(g.step)
    }

    @Test fun distanceFormat() {
        assertEquals("350 m", RouteGuide.formatDist(355.0))
        assertEquals("10 m", RouteGuide.formatDist(4.0))
        assertEquals("1.2 km", RouteGuide.formatDist(1234.0))
    }
}
