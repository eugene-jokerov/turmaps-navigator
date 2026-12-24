package com.turmaps.navigator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GpxParserTest {

    private fun parse(xml: String): GpxData = GpxParser.parse(xml.byteInputStream())

    @Test
    fun parsesTrackSegmentsAndWaypoints() {
        val data = parse(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1" creator="test" xmlns="http://www.topografix.com/GPX/1/1">
              <wpt lat="44.95" lon="34.10"><name>Старт</name></wpt>
              <wpt lat="44.96" lon="34.11"/>
              <trk>
                <trkseg>
                  <trkpt lat="44.95" lon="34.10"/>
                  <trkpt lat="44.955" lon="34.105"/>
                </trkseg>
                <trkseg>
                  <trkpt lat="44.96" lon="34.11"/>
                </trkseg>
              </trk>
            </gpx>
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                GpxPoint(44.95, 34.10),
                GpxPoint(44.955, 34.105),
                GpxPoint(44.96, 34.11),
            ),
            data.track,
        )
        assertEquals(
            listOf(GpxWaypoint(GpxPoint(44.95, 34.10)), GpxWaypoint(GpxPoint(44.96, 34.11))),
            data.waypoints,
        )
    }

    @Test
    fun fallsBackToWaypointsWhenNoTrack() {
        val data = parse(
            """<gpx><wpt lat="45.0" lon="35.0"/><wpt lat="45.1" lon="35.1"/></gpx>""",
        )
        assertEquals(listOf(GpxPoint(45.0, 35.0), GpxPoint(45.1, 35.1)), data.track)
        assertEquals(2, data.waypoints.size)
    }

    @Test
    fun fallsBackToRoutePoints() {
        val data = parse(
            """<gpx><rte><rtept lat="45.0" lon="35.0"/><rtept lat="45.2" lon="35.2"/></rte></gpx>""",
        )
        assertEquals(listOf(GpxPoint(45.0, 35.0), GpxPoint(45.2, 35.2)), data.track)
        assertTrue(data.waypoints.isEmpty())
    }

    @Test
    fun skipsPointsWithInvalidCoordinates() {
        val data = parse(
            """
            <gpx>
              <trkpt lat="999" lon="35"/>
              <trkpt lat="45" lon="35"/>
            </gpx>
            """.trimIndent(),
        )
        assertEquals(listOf(GpxPoint(45.0, 35.0)), data.track)
    }

    @Test
    fun rejectsNonGpx() {
        try {
            parse("<html><body>no</body></html>")
            throw AssertionError("expected ParseException")
        } catch (e: GpxParser.ParseException) {
            assertEquals(GpxParser.ParseError.NOT_GPX, e.error)
        }
    }

    @Test
    fun rejectsEmptyGpx() {
        try {
            parse("<gpx></gpx>")
            throw AssertionError("expected ParseException")
        } catch (e: GpxParser.ParseException) {
            assertEquals(GpxParser.ParseError.NO_POINTS, e.error)
        }
    }

    @Test
    fun rejectsBrokenXml() {
        try {
            parse("<gpx><trkpt lat=")
            throw AssertionError("expected ParseException")
        } catch (e: GpxParser.ParseException) {
            assertTrue(
                e.error == GpxParser.ParseError.INVALID_XML ||
                    e.error == GpxParser.ParseError.NO_POINTS,
            )
        }
    }
}
