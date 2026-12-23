package com.turmaps.navigator

/**
 * Описание слоя карты (тайлового источника) для меню выбора слоя.
 *
 * Название хранится строковым ресурсом, потому что оно видно пользователю.
 * Чтобы добавить локальный слой (архив тайлов/MBTiles), достаточно добавить
 * сюда элемент — меню выбора слоя строится по списку [MapLayers.ALL].
 */
enum class MapLayer(val titleRes: Int, val tileSource: () -> org.osmdroid.tileprovider.tilesource.ITileSource) {
    OSM(R.string.layer_osm, { org.osmdroid.tileprovider.tilesource.TileSourceFactory.MAPNIK });

    companion object {
        val ALL: List<MapLayer> = entries
        val DEFAULT: MapLayer = OSM

        fun fromId(id: Int): MapLayer = entries.firstOrNull { it.ordinal == id } ?: DEFAULT
    }
}
