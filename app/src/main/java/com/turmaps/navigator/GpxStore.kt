package com.turmaps.navigator

import android.content.Context
import java.io.File
import java.io.InputStream

/**
 * Хранилище загруженного пользователем GPX-файла.
 *
 * Файл копируется в приватный каталог приложения `files/gpx/track.gpx`
 * (разрешения на хранилище не нужны). Наличие файла означает, что GPX
 * загружен, поэтому трек переживает перезапуск без SharedPreferences.
 */
class GpxStore(private val context: Context) {

    val directory: File
        get() = File(context.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }

    val file: File
        get() = File(directory, FILE_NAME)

    fun exists(): Boolean = file.isFile && file.length() > 0

    /**
     * Копирует GPX из потока [input] в приватное хранилище, проверяя его
     * парсером. При ошибке недописанный файл удаляется.
     */
    fun import(input: InputStream): GpxData {
        val dir = directory
        val tempFile = File(dir, "$FILE_NAME.part")
        try {
            tempFile.outputStream().use { out -> input.use { it.copyTo(out) } }
            val data = tempFile.inputStream().use { GpxParser.parse(it) }
            val target = file
            if (target.exists()) target.delete()
            if (!tempFile.renameTo(target)) {
                tempFile.copyTo(target, overwrite = true)
                tempFile.delete()
            }
            return data
        } catch (e: Throwable) {
            try {
                tempFile.delete()
            } catch (_: Throwable) {
            }
            throw e
        }
    }

    /** Загружает сохранённый GPX или возвращает null, если его нет/он повреждён. */
    fun load(): GpxData? {
        if (!exists()) return null
        return try {
            file.inputStream().use { GpxParser.parse(it) }
        } catch (_: Throwable) {
            null
        }
    }

    /** Удаляет сохранённый GPX. */
    fun clear() {
        try {
            file.delete()
        } catch (_: Throwable) {
        }
    }

    private companion object {
        const val DIR_NAME = "gpx"
        const val FILE_NAME = "track.gpx"
    }
}
