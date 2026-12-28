package com.turmaps.navigator

import android.app.AlertDialog
import android.database.Cursor
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import org.osmdroid.tileprovider.MapTileProviderBase
import org.osmdroid.tileprovider.MapTileProviderBasic
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Overlay
import org.osmdroid.views.overlay.Polyline

/**
 * Единственный экран приложения: карта на весь экран, открывается сразу при запуске.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var map: WheelZoomMapView
    private lateinit var layerButton: MaterialButton
    private lateinit var gpxButton: MaterialButton
    private lateinit var mbtilesStore: MbtilesStore
    private lateinit var gpxStore: GpxStore
    private var currentLayerId: String = MapLayer.DEFAULT.id
    private val gpxOverlays = mutableListOf<Overlay>()
    private var gpxImported = false

    private val openMbtilesDocument = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) importMbtiles(uri)
    }

    private val openGpxDocument = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) importGpx(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        map = findViewById(R.id.map)
        layerButton = findViewById(R.id.layer_button)
        gpxButton = findViewById(R.id.gpx_button)
        mbtilesStore = MbtilesStore(this)
        gpxStore = GpxStore(this)

        map.setTileSource(TileSourceFactory.MAPNIK)
        map.setMultiTouchControls(true)

        // Кнопки +/- для устройств без жестов масштабирования.
        map.zoomController.setVisibility(CustomZoomButtonsController.Visibility.SHOW_AND_FADEOUT)

        layerButton.setOnClickListener { showLayerPicker() }
        gpxButton.setOnClickListener { onGpxButtonClick() }

        val savedLayer = savedInstanceState?.getString(STATE_LAYER) ?: MapLayer.DEFAULT.id
        applyLayerById(savedLayer)

        val controller = map.controller
        controller.setZoom(DEFAULT_ZOOM)
        controller.setCenter(DEFAULT_CENTER)

        // Восстанавливаем загруженный GPX после перезапуска/пересоздания экрана.
        val savedGpx = gpxStore.load()
        if (savedGpx != null) {
            showGpx(savedGpx, zoomToTrack = savedInstanceState == null)
        } else {
            updateGpxButton()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_LAYER, currentLayerId)
    }

    private fun showLayerPicker() {
        val layers = buildList {
            addAll(MapLayer.ALL_BUILTINS)
            addAll(mbtilesStore.list().map { MapLayer.Custom(it) })
        }
        val labels = layers.map { layerTitle(it) }.toTypedArray()
        val checked = layers.indexOfFirst { it.id == currentLayerId }
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_layer)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                applyLayer(layers[which])
            }
            // Пользовательские слои — только управление ими, без выбора активного.
            .setPositiveButton(R.string.user_layers) { _, _ -> showUserLayersMenu() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Управление пользовательскими слоями: добавление, переименование, удаление. */
    private fun showUserLayersMenu() {
        val customLayers = mbtilesStore.list().map { MapLayer.Custom(it) }
        val items = buildList {
            add(getString(R.string.add_mbtiles))
            addAll(customLayers.map { layerTitle(it) })
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.user_layers)
            .setItems(items) { _, which ->
                if (which == 0) {
                    openMbtilesDocument.launch(arrayOf("*/*"))
                } else {
                    showLayerActions(customLayers[which - 1])
                }
            }
            .setNegativeButton(R.string.back) { _, _ -> showLayerPicker() }
            .show()
    }

    private fun showLayerActions(mapLayer: MapLayer.Custom) {
        val label = layerTitle(mapLayer)
        AlertDialog.Builder(this)
            .setTitle(label)
            .setItems(
                arrayOf(
                    getString(R.string.rename_layer),
                    getString(R.string.remove_layer),
                ),
            ) { _, which ->
                when (which) {
                    0 -> showRenameDialog(mapLayer)
                    1 -> deleteCustomLayer(mapLayer)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showRenameDialog(mapLayer: MapLayer.Custom) {
        val input = EditText(this).apply {
            setText(mapLayer.layer.displayName)
            setSelection(text.length)
            setSingleLine(true)
        }
        val container = FrameLayout(this).apply {
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding / 2, padding, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename_layer_title)
            .setView(container)
            .setPositiveButton(R.string.rename_ok) { _, _ ->
                val updated = mbtilesStore.rename(mapLayer.layer, input.text.toString())
                if (updated == null) {
                    Toast.makeText(this, R.string.rename_empty_error, Toast.LENGTH_SHORT).show()
                } else {
                    onLayerRenamed(updated)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun onLayerRenamed(updated: MbtilesLayer) {
        // id слоя не меняется (он привязан к имени файла), поэтому просто
        // обновляем подпись у кнопки, если слой сейчас активен.
        if (currentLayerId == updated.id) {
            layerButton.contentDescription = getString(
                R.string.layer_button_description,
                updated.displayName,
            )
        }
    }

    private fun deleteCustomLayer(mapLayer: MapLayer.Custom) {
        val layer = mapLayer.layer
        val wasCurrent = currentLayerId == layer.id
        if (wasCurrent) {
            // Сначала переключаем карту на OSM (это освободит архив SQLite),
            // потом удаляем файл слоя.
            applyLayer(MapLayer.DEFAULT)
        }
        mbtilesStore.delete(layer)
        Toast.makeText(
            this,
            getString(R.string.layer_removed, layer.displayName),
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun importMbtiles(uri: Uri) {
        val displayName = queryDisplayName(uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: getString(R.string.mbtiles_default_name)

        Thread {
            val result = runCatching {
                val input = contentResolver.openInputStream(uri)
                    ?: throw java.io.IOException("Cannot open stream for $uri")
                mbtilesStore.import(displayName, input)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { layer ->
                    Toast.makeText(
                        this,
                        getString(R.string.mbtiles_imported, layer.displayName),
                        Toast.LENGTH_SHORT,
                    ).show()
                    applyLayer(MapLayer.Custom(layer))
                }.onFailure { error ->
                    val messageRes = when ((error as? MbtilesStore.ImportException)?.error) {
                        MbtilesStore.ImportError.NOT_SQLITE -> R.string.mbtiles_error_not_sqlite
                        MbtilesStore.ImportError.NOT_MBTILES -> R.string.mbtiles_error_not_mbtiles
                        else -> R.string.mbtiles_error_io
                    }
                    Toast.makeText(this, messageRes, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun onGpxButtonClick() {
        if (gpxImported || gpxStore.exists()) {
            clearGpx()
        } else {
            // MIME-тип у GPX зависит от файлового менеджера — открываем любой файл
            // и проверяем содержимое парсером.
            openGpxDocument.launch(arrayOf("*/*"))
        }
    }

    private fun importGpx(uri: Uri) {
        Thread {
            val result = runCatching {
                val input = contentResolver.openInputStream(uri)
                    ?: throw java.io.IOException("Cannot open stream for $uri")
                gpxStore.import(input)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { data ->
                    showGpx(data, zoomToTrack = true)
                    Toast.makeText(this, R.string.gpx_imported, Toast.LENGTH_SHORT).show()
                }.onFailure { error ->
                    val messageRes = when ((error as? GpxParser.ParseException)?.error) {
                        GpxParser.ParseError.NOT_GPX -> R.string.gpx_error_not_gpx
                        GpxParser.ParseError.INVALID_XML -> R.string.gpx_error_invalid_xml
                        GpxParser.ParseError.NO_POINTS -> R.string.gpx_error_no_points
                        else -> R.string.gpx_error_io
                    }
                    Toast.makeText(this, messageRes, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun showGpx(data: GpxData, zoomToTrack: Boolean) {
        removeGpxOverlays()

        if (data.track.isNotEmpty()) {
            val points = data.track.map { GeoPoint(it.lat, it.lon) }
            val line = Polyline(map).apply {
                setPoints(points)
                outlinePaint.color = ContextCompat.getColor(this@MainActivity, R.color.gpx_track)
                outlinePaint.strokeWidth = TRACK_STROKE_DP * resources.displayMetrics.density
            }
            gpxOverlays.add(line)
            map.overlays.add(line)
        }

        val waypointIcon = AppCompatResources.getDrawable(this, R.drawable.ic_waypoint)
        data.waypoints.forEach { waypoint ->
            val marker = Marker(map).apply {
                position = GeoPoint(waypoint.point.lat, waypoint.point.lon)
                if (waypointIcon != null) icon = waypointIcon
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
            }
            gpxOverlays.add(marker)
            map.overlays.add(marker)
        }

        gpxImported = true
        updateGpxButton()
        map.invalidate()

        if (zoomToTrack) zoomToGpx(data)
    }

    private fun zoomToGpx(data: GpxData) {
        val all = data.track + data.waypoints.map { it.point }
        if (all.isEmpty()) return
        val controller = map.controller
        if (all.size == 1) {
            controller.setZoom(DEFAULT_ZOOM)
            controller.setCenter(GeoPoint(all[0].lat, all[0].lon))
            return
        }
        val north = all.maxOf { it.lat }
        val south = all.minOf { it.lat }
        val east = all.maxOf { it.lon }
        val west = all.minOf { it.lon }
        val box = BoundingBox(north, east, south, west)
        map.post {
            map.zoomToBoundingBox(box, false, TRACK_BOUNDING_PADDING_PX)
        }
    }

    private fun clearGpx() {
        gpxStore.clear()
        removeGpxOverlays()
        gpxImported = false
        updateGpxButton()
    }

    private fun removeGpxOverlays() {
        gpxOverlays.forEach { map.overlays.remove(it) }
        gpxOverlays.clear()
        map.invalidate()
    }

    private fun updateGpxButton() {
        val loaded = gpxImported
        gpxButton.setIconResource(if (loaded) R.drawable.ic_gpx_clear else R.drawable.ic_gpx_upload)
        gpxButton.iconTint = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.black),
        )
        gpxButton.contentDescription = getString(
            if (loaded) R.string.gpx_button_clear_description
            else R.string.gpx_button_load_description,
        )
    }

    private fun queryDisplayName(uri: Uri): String? {
        var cursor: Cursor? = null
        return try {
            cursor = contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )
            if (cursor != null && cursor.moveToFirst()) {
                cursor.getString(0)?.takeIf { it.isNotBlank() }
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            cursor?.close()
        }
    }

    private fun applyLayerById(id: String) {
        val custom = mbtilesStore.find(id)
        applyLayer(if (custom != null) MapLayer.Custom(custom) else MapLayer.builtinFromId(id))
    }

    private fun applyLayer(layer: MapLayer) {
        currentLayerId = layer.id
        val controller = map.controller
        val center = map.mapCenter
        val zoom = map.zoomLevelDouble

        val newProvider: MapTileProviderBase = when (layer) {
            is MapLayer.Builtin -> {
                // Новый провайдер: у прежнего (например, MbtilesTileProvider) нет
                // сетевого загрузчика, и setTileSource сам его не заменяет.
                MapTileProviderBasic(this, layer.sourceFactory())
            }
            is MapLayer.Custom -> {
                val file = mbtilesStore.fileOf(layer.layer)
                try {
                    MbtilesTileProvider.create(this, layer.layer, file)
                } catch (_: Throwable) {
                    Toast.makeText(this, R.string.mbtiles_error_open, Toast.LENGTH_LONG).show()
                    applyLayer(MapLayer.DEFAULT)
                    return
                }
            }
        }
        map.setTileProvider(newProvider)
        // Допустимый диапазон зумов зависит от слоя — возвращаем вид на место.
        controller.setZoom(zoom.coerceIn(map.minZoomLevel, map.maxZoomLevel))
        controller.setCenter(center)
        layerButton.contentDescription =
            getString(R.string.layer_button_description, layerTitle(layer))
    }

    private fun layerTitle(layer: MapLayer): String = when (layer) {
        is MapLayer.Builtin -> getString(layer.nameRes)
        is MapLayer.Custom -> layer.layer.displayName
    }

    override fun onResume() {
        super.onResume()
        map.onResume()
    }

    override fun onPause() {
        map.onPause()
        super.onPause()
    }

    private companion object {
        const val STATE_LAYER = "state_layer"
        const val DEFAULT_ZOOM = 8.0
        const val TRACK_STROKE_DP = 4f
        const val TRACK_BOUNDING_PADDING_PX = 64
        val DEFAULT_CENTER = GeoPoint(44.95, 34.10)
    }
}
