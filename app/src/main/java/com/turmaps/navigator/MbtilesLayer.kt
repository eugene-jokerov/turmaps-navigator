package com.turmaps.navigator

/**
 * Метаданные MBTiles, нужные для отображения слоя: диапазон зумов и размер тайла.
 * Хранятся в списке импортированных слоёв, чтобы не открывать SQLite
 * при построении меню.
 */
data class MbtilesMeta(
    val minZoom: Int = DEFAULT_MIN_ZOOM,
    val maxZoom: Int = DEFAULT_MAX_ZOOM,
    val tileSize: Int = DEFAULT_TILE_SIZE,
) {
    companion object {
        const val DEFAULT_MIN_ZOOM = 0
        const val DEFAULT_MAX_ZOOM = 18
        const val DEFAULT_TILE_SIZE = 256
        const val MAX_ZOOM = 22

        /**
         * Собирает метаданные из пар name/value таблицы `metadata`.
         * Неизвестные или битые значения заменяются значениями по умолчанию.
         */
        fun fromMetadata(values: Map<String, String>): MbtilesMeta {
            val lower = values.entries.associate { it.key.lowercase() to it.value.trim() }
            val minZoom = (lower["minzoom"]?.toIntOrNull() ?: DEFAULT_MIN_ZOOM)
                .coerceIn(0, MAX_ZOOM)
            val maxZoom = (lower["maxzoom"]?.toIntOrNull() ?: DEFAULT_MAX_ZOOM)
                .coerceIn(0, MAX_ZOOM)
            val tileSize = lower["tilesize"]?.toIntOrNull()
                ?.takeIf { it in 64..1024 }
                ?: DEFAULT_TILE_SIZE
            return MbtilesMeta(
                minZoom = minOf(minZoom, maxZoom),
                maxZoom = maxOf(minZoom, maxZoom),
                tileSize = tileSize,
            )
        }
    }
}

/**
 * Пользовательский слой MBTiles, импортированный в приватное хранилище приложения.
 *
 * [fileName] — имя файла внутри каталога импортированных слоёв (без пути),
 * [displayName] — название, показанное в меню выбора слоя (обычно имя исходного файла).
 */
data class MbtilesLayer(
    val fileName: String,
    val displayName: String,
    val meta: MbtilesMeta,
) {
    /** Устойчивый идентификатор слоя (не зависит от порядка в списке). */
    val id: String get() = ID_PREFIX + fileName

    companion object {
        const val ID_PREFIX = "mbtiles:"
    }
}

/**
 * Чистые вспомогательные функции для работы с MBTiles (покрыты юнит-тестами).
 */
object MbtilesUtils {

    const val EXTENSION = ".mbtiles"

    /**
     * Строка таблицы `tiles` для XYZ-тайла osmdroid: в MBTiles/TMS ось Y
     * перевёрнута, row = 2^zoom - 1 - xyzY.
     */
    fun tileRow(zoom: Int, xyzY: Int): Int {
        require(zoom in 0..30) { "Unsupported zoom: $zoom" }
        val maxIndex = (1 shl zoom) - 1
        require(xyzY in 0..maxIndex) { "Invalid tile Y=$xyzY for zoom=$zoom" }
        return maxIndex - xyzY
    }

    /** Имя файла без пути, расширения и недопустимых символов. */
    fun sanitizeStem(raw: String): String {
        val name = raw.substringAfterLast('/').substringAfterLast('\\')
        val base = if (name.contains('.')) name.substringBeforeLast('.') else name
        val cleaned = base
            .replace(Regex("[^A-Za-z0-9А-Яа-яЁё._-]"), "_")
            .trim('_', '.')
            .take(80)
        return cleaned.ifBlank { "layer" }
    }

    /** Уникальное имя `.mbtiles`-файла в существующем наборе имён. */
    fun uniqueFileName(rawName: String, existing: Set<String>): String {
        val stem = sanitizeStem(rawName)
        var candidate = "$stem$EXTENSION"
        var index = 1
        while (existing.any { it.equals(candidate, ignoreCase = true) }) {
            candidate = "${stem}_$index$EXTENSION"
            index++
        }
        return candidate
    }

    /** Понятное название для меню: имя файла без расширения .mbtiles. */
    fun displayNameOf(fileName: String): String =
        fileName.substringBeforeLast('.', fileName).ifBlank { fileName }
}
