package com.turmaps.navigator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MbtilesUtilsTest {

    @Test
    fun tileRow_flipsYAxis() {
        assertEquals(0, MbtilesUtils.tileRow(0, 0))
        assertEquals(1, MbtilesUtils.tileRow(1, 0))
        assertEquals(0, MbtilesUtils.tileRow(1, 1))
        assertEquals(0, MbtilesUtils.tileRow(2, 3))
        assertEquals(3, MbtilesUtils.tileRow(2, 0))
        assertEquals(262143, MbtilesUtils.tileRow(18, 0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun tileRow_rejectsOutOfRangeY() {
        MbtilesUtils.tileRow(2, 4)
    }

    @Test
    fun sanitizeStem_stripsPathAndBadChars() {
        assertEquals("map", MbtilesUtils.sanitizeStem("/storage/emulated/0/Download/map.mbtiles"))
        assertEquals("my_layer", MbtilesUtils.sanitizeStem("my layer?.mbtiles"))
        assertEquals("layer", MbtilesUtils.sanitizeStem("///"))
        assertEquals("layer", MbtilesUtils.sanitizeStem(""))
    }

    @Test
    fun uniqueFileName_handlesDuplicates() {
        assertEquals("map.mbtiles", MbtilesUtils.uniqueFileName("map.mbtiles", emptySet()))
        assertEquals(
            "map_1.mbtiles",
            MbtilesUtils.uniqueFileName("map.mbtiles", setOf("MAP.mbtiles")),
        )
        assertEquals(
            "map_2.mbtiles",
            MbtilesUtils.uniqueFileName("map.mbtiles", setOf("map.mbtiles", "map_1.mbtiles")),
        )
    }

    @Test
    fun displayNameOf_dropsExtension() {
        assertEquals("crimea", MbtilesUtils.displayNameOf("crimea.mbtiles"))
        assertEquals("crimea", MbtilesUtils.displayNameOf("crimea"))
        assertTrue(MbtilesUtils.displayNameOf("a.b.mbtiles").startsWith("a.b"))
    }

    @Test
    fun meta_fromMetadataUsesDefaultsAndClamps() {
        assertEquals(MbtilesMeta(), MbtilesMeta.fromMetadata(emptyMap()))
        assertEquals(
            MbtilesMeta(minZoom = 4, maxZoom = 16, tileSize = 512),
            MbtilesMeta.fromMetadata(mapOf("minzoom" to "4", "maxzoom" to "16", "tilesize" to "512")),
        )
        // min > max меняются местами, зум ограничен 0..22, размер тайла — 64..1024.
        assertEquals(
            MbtilesMeta(minZoom = 3, maxZoom = 20, tileSize = 256),
            MbtilesMeta.fromMetadata(mapOf("minzoom" to "20", "maxzoom" to "3", "tilesize" to "9999")),
        )
        assertEquals(
            MbtilesMeta(minZoom = 0, maxZoom = 22, tileSize = 256),
            MbtilesMeta.fromMetadata(mapOf("minzoom" to "-5", "maxzoom" to "99", "tilesize" to "abc")),
        )
    }

    @Test
    fun layer_id_isStable() {
        val layer = MbtilesLayer("crimea.mbtiles", "crimea", MbtilesMeta())
        assertEquals("mbtiles:crimea.mbtiles", layer.id)
    }
}
