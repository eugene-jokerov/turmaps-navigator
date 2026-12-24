package com.turmaps.navigator

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream

/** Точка на местности из GPX-файла (широта, долгота). */
data class GpxPoint(val lat: Double, val lon: Double)

/** Путевая точка `<wpt>` GPX-файла. */
data class GpxWaypoint(val point: GpxPoint)

/** Разобранное содержимое GPX: линия трека и путевые точки. */
data class GpxData(
    val track: List<GpxPoint>,
    val waypoints: List<GpxWaypoint>,
)

/**
 * Разбор GPX 1.0/1.1 на чистом XmlPullParser (без сетевых и Android-зависимостей,
 * чтобы парсер тестировался в JVM).
 *
 * Линия трека строится из `<trkpt>` всех сегментов. Если трекпуктов нет, берутся
 * `<rtept>`, а если нет и их — `<wpt>`. Маркеры строятся только из `<wpt>`.
 */
object GpxParser {

    fun parse(input: InputStream): GpxData {
        val parser = try {
            XmlPullParserFactory.newInstance()
                .newPullParser()
                .apply { setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false) }
                .also { it.setInput(input, null) }
        } catch (e: Throwable) {
            throw ParseException(ParseError.NOT_GPX, e)
        }

        val trackPoints = mutableListOf<GpxPoint>()
        val routePoints = mutableListOf<GpxPoint>()
        val waypointPoints = mutableListOf<GpxPoint>()
        val waypoints = mutableListOf<GpxWaypoint>()
        var rootSeen = false

        try {
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    val name = parser.name
                    if (!rootSeen) {
                        rootSeen = true
                        if (!name.equals("gpx", ignoreCase = true)) {
                            throw ParseException(ParseError.NOT_GPX)
                        }
                    }
                    when (name) {
                        "trkpt" -> readCoordinates(parser)?.let { trackPoints.add(it) }
                        "rtept" -> readCoordinates(parser)?.let { routePoints.add(it) }
                        "wpt" -> readCoordinates(parser)?.let {
                            waypointPoints.add(it)
                            waypoints.add(GpxWaypoint(it))
                        }
                    }
                }
                event = parser.next()
            }
        } catch (e: ParseException) {
            throw e
        } catch (e: Throwable) {
            throw ParseException(ParseError.INVALID_XML, e)
        }

        if (!rootSeen) throw ParseException(ParseError.NOT_GPX)

        val track = when {
            trackPoints.isNotEmpty() -> trackPoints
            routePoints.isNotEmpty() -> routePoints
            waypointPoints.isNotEmpty() -> waypointPoints
            else -> emptyList()
        }
        if (track.isEmpty() && waypoints.isEmpty()) {
            throw ParseException(ParseError.NO_POINTS)
        }
        return GpxData(track = track, waypoints = waypoints)
    }

    /** Читает lat/lon текущего элемента `<*>pt`; без валидных координат возвращает null. */
    private fun readCoordinates(parser: XmlPullParser): GpxPoint? {
        val lat = parser.getAttributeValue(null, "lat")?.toDoubleOrNull()
        val lon = parser.getAttributeValue(null, "lon")?.toDoubleOrNull()
        if (lat == null || lon == null) return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        if (lat.isNaN() || lon.isNaN()) return null
        return GpxPoint(lat, lon)
    }

    enum class ParseError {
        NOT_GPX,
        INVALID_XML,
        NO_POINTS,
    }

    class ParseException(val error: ParseError, cause: Throwable? = null) :
        Exception(cause?.message, cause)
}
