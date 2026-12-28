package com.turmaps.navigator

import android.app.Application
import org.osmdroid.config.Configuration

/**
 * Выполняет базовую настройку osmdroid до первого обращения к карте:
 * User-Agent (этого требует тайловый сервер OSM) и каталоги кэша тайлов
 * во внешнем приватном хранилище приложения (без запроса разрешений).
 */
class TurmapsApp : Application() {

    override fun onCreate() {
        super.onCreate()

        val config = Configuration.getInstance()
        config.userAgentValue = packageName
        config.osmdroidBasePath = getExternalFilesDir(null) ?: filesDir
        config.osmdroidTileCache = (config.osmdroidBasePath ?: filesDir).resolve("osmdroid")

        // TODO: временно — подробные debug-логи osmdroid для диагностики загрузки тайлов.
        config.setDebugMode(true)
        config.setDebugTileProviders(true)
        config.setDebugMapTileDownloader(true)
    }
}
