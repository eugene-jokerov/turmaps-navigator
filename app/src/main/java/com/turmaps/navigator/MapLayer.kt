package com.turmaps.navigator

import org.osmdroid.tileprovider.tilesource.ITileSource
import org.osmdroid.tileprovider.tilesource.TileSourceFactory

/**
 * Описание слоя карты (тайлового источника) для меню выбора слоя:
 * встроенные онлайн-слои и импортированные пользователем файлы MBTiles.
 */
sealed class MapLayer {
    /** Устойчивый идентификатор для сохранения выбранного слоя. */
    abstract val id: String

    /** Встроенный слой osmdroid (OSM). */
    data class Builtin(
        val nameRes: Int,
        val sourceFactory: () -> ITileSource,
    ) : MapLayer() {
        override val id: String get() = BUILTIN_PREFIX + nameRes
    }

    /** Импортированный пользователем MBTiles-слой. */
    data class Custom(val layer: MbtilesLayer) : MapLayer() {
        override val id: String get() = layer.id
    }

    companion object {
        private const val BUILTIN_PREFIX = "builtin:"

        val OSM = Builtin(R.string.layer_osm) { TileSourceFactory.MAPNIK }
        val ALL_BUILTINS: List<Builtin> = listOf(OSM)
        val DEFAULT: Builtin = OSM

        /** Восстанавливает встроенный слой по строковому [id] или возвращает [DEFAULT]. */
        fun builtinFromId(id: String?): Builtin {
            if (id == null) return DEFAULT
            return ALL_BUILTINS.firstOrNull { it.id == id } ?: DEFAULT
        }
    }
}
