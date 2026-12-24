package com.turmaps.navigator

import android.content.Context
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.MapTileProviderArray
import org.osmdroid.tileprovider.modules.IArchiveFile
import org.osmdroid.tileprovider.modules.MBTilesFileArchive
import org.osmdroid.tileprovider.modules.MapTileApproximater
import org.osmdroid.tileprovider.modules.MapTileFileArchiveProvider
import org.osmdroid.tileprovider.tilesource.BitmapTileSourceBase
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver
import java.io.File

/**
 * Тайловый источник для слоя MBTiles: задаёт диапазон зумов и размер тайла,
 * сами тайлы читает [MbtilesTileProvider].
 */
class MbtilesTileSource(
    name: String,
    meta: MbtilesMeta,
) : BitmapTileSourceBase(
    name,
    meta.minZoom.coerceAtLeast(0),
    meta.maxZoom.coerceAtLeast(meta.minZoom),
    meta.tileSize,
    ".png",
    "",
)

/**
 * Оффлайн-провайдер тайлов для одного файла MBTiles.
 *
 * Использует только [MapTileFileArchiveProvider] с явно переданным архивом
 * MBTiles (без сетевого загрузчика и без кэша osmdroid) и
 * [MapTileApproximater], который дорисовывает тайлы более высоких зумов
 * из более низких, если они есть в файле. Диапазон зумов провайдера
 * ограничен значениями из метаданных слоя. Архив закрывается провайдером
 * архива при [detach].
 */
class MbtilesTileProvider private constructor(
    context: Context,
    tileSource: MbtilesTileSource,
    archive: MBTilesFileArchive,
) : MapTileProviderArray(tileSource, SimpleRegisterReceiver(context)) {

    private val minZoom: Int = tileSource.getMinimumZoomLevel()
    private val maxZoom: Int = tileSource.getMaximumZoomLevel()

    init {
        val archiveProvider = MapTileFileArchiveProvider(
            SimpleRegisterReceiver(context),
            tileSource,
            arrayOf<IArchiveFile>(archive),
            true,
        )

        // В osmdroid 6.1.20 первый аргумент — число потоков, второй — максимальный зум аппроксимации.
        val approximater = MapTileApproximater(
            Configuration.getInstance().tileFileSystemThreads.toInt(),
            MbtilesMeta.MAX_ZOOM,
        )
        approximater.addProvider(archiveProvider)

        mTileProviderList.add(archiveProvider)
        mTileProviderList.add(approximater)
        setUseDataConnection(false)
    }

    override fun getMinimumZoomLevel(): Int = minZoom

    override fun getMaximumZoomLevel(): Int = maxZoom

    companion object {
        /**
         * Создаёт оффлайн-провайдер для файла MBTiles. Бросает исключение,
         * если файл не является корректной SQLite-базой MBTiles.
         */
        fun create(context: Context, layer: MbtilesLayer, file: File): MbtilesTileProvider {
            val archive = MBTilesFileArchive.getDatabaseFileArchive(file)
            val source = MbtilesTileSource("mbtiles:${layer.fileName}", layer.meta)
            return MbtilesTileProvider(context, source, archive)
        }
    }
}
