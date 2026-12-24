package com.turmaps.navigator

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream

/**
 * Хранилище импортированных пользователем слоёв MBTiles.
 *
 * Файлы лежат в приватном каталоге приложения `files/mbtiles` (разрешения
 * на хранилище не нужны), список слоёв с метаданными — в SharedPreferences.
 * Файл читается напрямую через [MbtilesTileProvider], сеть и кэш osmdroid
 * для него не используются.
 */
class MbtilesStore(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val directory: File
        get() = File(context.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }

    /** Все импортированные слои в порядке добавления. */
    fun list(): List<MbtilesLayer> {
        val raw = prefs.getString(KEY_LAYERS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val fileName = obj.optString("fileName")
                    if (fileName.isBlank()) continue
                    val meta = obj.optJSONObject("meta")
                    add(
                        MbtilesLayer(
                            fileName = fileName,
                            displayName = obj.optString("displayName")
                                .ifBlank { MbtilesUtils.displayNameOf(fileName) },
                            meta = MbtilesMeta(
                                minZoom = meta?.optInt("minZoom", MbtilesMeta.DEFAULT_MIN_ZOOM)
                                    ?: MbtilesMeta.DEFAULT_MIN_ZOOM,
                                maxZoom = meta?.optInt("maxZoom", MbtilesMeta.DEFAULT_MAX_ZOOM)
                                    ?: MbtilesMeta.DEFAULT_MAX_ZOOM,
                                tileSize = meta?.optInt("tileSize", MbtilesMeta.DEFAULT_TILE_SIZE)
                                    ?: MbtilesMeta.DEFAULT_TILE_SIZE,
                            ),
                        ),
                    )
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun find(id: String): MbtilesLayer? = list().firstOrNull { it.id == id }

    fun fileOf(layer: MbtilesLayer): File = File(directory, layer.fileName)

    /**
     * Меняет отображаемое название слоя (имя файла и его id не меняются).
     * Возвращает обновлённый слой или null, если название пустое.
     */
    fun rename(layer: MbtilesLayer, newName: String): MbtilesLayer? {
        val trimmed = newName.trim().take(MAX_DISPLAY_NAME_LENGTH)
        if (trimmed.isEmpty()) return null
        val updated = layer.copy(displayName = trimmed)
        val layers = list().map { if (it.id == layer.id) updated else it }
        save(layers)
        return updated
    }

    /** Удаляет слой из списка и стирает его файл с диска. */
    fun delete(layer: MbtilesLayer) {
        save(list().filterNot { it.id == layer.id })
        try {
            fileOf(layer).delete()
        } catch (_: Throwable) {
        }
    }

    /**
     * Импортирует MBTiles-файл из потока [input] в приватное хранилище.
     *
     * Сначала файл пишется во временный файл, затем проверяется, что это
     * корректная SQLite-база с таблицей `tiles`; при ошибке временный файл
     * удаляется. Возвращает созданный слой или бросает [ImportException].
     */
    fun import(displayName: String, input: InputStream): MbtilesLayer {
        val dir = directory
        val existingNames = list().map { it.fileName }.toMutableSet()
        dir.listFiles()?.forEach { existingNames.add(it.name) }

        val targetName = MbtilesUtils.uniqueFileName(displayName, existingNames)
        val tempFile = File(dir, "$targetName.part")
        val targetFile = File(dir, targetName)
        try {
            tempFile.outputStream().use { out -> input.use { it.copyTo(out) } }

            val meta = validate(tempFile)
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }

            val layer = MbtilesLayer(
                fileName = targetName,
                displayName = MbtilesUtils.displayNameOf(displayName)
                    .ifBlank { MbtilesUtils.displayNameOf(targetName) },
                meta = meta,
            )
            save(list() + layer)
            return layer
        } catch (e: ImportException) {
            cleanup(tempFile, targetFile)
            throw e
        } catch (e: Throwable) {
            cleanup(tempFile, targetFile)
            throw ImportException(ImportError.IO, e)
        }
    }

    private fun cleanup(vararg files: File) {
        files.forEach { file ->
            try {
                file.delete()
            } catch (_: Throwable) {
            }
        }
    }

    /** Открывает файл как SQLite, проверяет таблицу `tiles` и читает метаданные. */
    private fun validate(file: File): MbtilesMeta {
        val db = try {
            SQLiteDatabase.openDatabase(
                file.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
            )
        } catch (e: Throwable) {
            throw ImportException(ImportError.NOT_SQLITE, e)
        }
        try {
            val hasTiles = try {
                db.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type IN ('table','view') AND name='tiles'",
                    null,
                ).use { it.moveToFirst() }
            } catch (e: Throwable) {
                throw ImportException(ImportError.NOT_SQLITE, e)
            }
            if (!hasTiles) throw ImportException(ImportError.NOT_MBTILES)

            val metadata = mutableMapOf<String, String>()
            try {
                db.rawQuery("SELECT name, value FROM metadata", null).use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(0) ?: continue
                        val value = cursor.getString(1) ?: continue
                        metadata[name] = value
                    }
                }
            } catch (_: Throwable) {
                // Таблица metadata необязательна — используем значения по умолчанию.
            }
            return MbtilesMeta.fromMetadata(metadata)
        } finally {
            try {
                db.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun save(layers: List<MbtilesLayer>) {
        val array = JSONArray()
        layers.forEach { layer ->
            array.put(
                JSONObject()
                    .put("fileName", layer.fileName)
                    .put("displayName", layer.displayName)
                    .put(
                        "meta",
                        JSONObject()
                            .put("minZoom", layer.meta.minZoom)
                            .put("maxZoom", layer.meta.maxZoom)
                            .put("tileSize", layer.meta.tileSize),
                    ),
            )
        }
        prefs.edit().putString(KEY_LAYERS, array.toString()).apply()
    }

    enum class ImportError {
        NOT_SQLITE,
        NOT_MBTILES,
        IO,
    }

    class ImportException(val error: ImportError, cause: Throwable? = null) :
        Exception(cause?.message, cause)

    private companion object {
        const val PREFS_NAME = "mbtiles_layers"
        const val KEY_LAYERS = "layers"
        const val DIR_NAME = "mbtiles"
        const val MAX_DISPLAY_NAME_LENGTH = 80
    }
}
