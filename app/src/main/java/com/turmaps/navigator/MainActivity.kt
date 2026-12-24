package com.turmaps.navigator

import android.app.AlertDialog
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import org.osmdroid.tileprovider.MapTileProviderBase
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController

/**
 * Единственный экран приложения: карта на весь экран, открывается сразу при запуске.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var map: WheelZoomMapView
    private lateinit var layerButton: MaterialButton
    private lateinit var mbtilesStore: MbtilesStore
    private var currentLayerId: String = MapLayer.DEFAULT.id

    private val openMbtilesDocument = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) importMbtiles(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        map = findViewById(R.id.map)
        layerButton = findViewById(R.id.layer_button)
        mbtilesStore = MbtilesStore(this)

        map.setTileSource(TileSourceFactory.MAPNIK)
        map.setMultiTouchControls(true)

        // Кнопки +/- для устройств без жестов масштабирования.
        map.zoomController.setVisibility(CustomZoomButtonsController.Visibility.SHOW_AND_FADEOUT)

        layerButton.setOnClickListener { showLayerPicker() }

        val savedLayer = savedInstanceState?.getString(STATE_LAYER) ?: MapLayer.DEFAULT.id
        applyLayerById(savedLayer)

        val controller = map.controller
        controller.setZoom(DEFAULT_ZOOM)
        controller.setCenter(DEFAULT_CENTER)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_LAYER, currentLayerId)
    }

    private fun showLayerPicker() {
        val customLayers = mbtilesStore.list().map { MapLayer.Custom(it) }
        val labels = (MapLayer.ALL_BUILTINS.map { layerTitle(it) } + getString(R.string.user_layers))
            .toTypedArray()
        val checked = if (currentLayerId.startsWith(MBTILES_PREFIX)) {
            customLayers.indexOfFirst { it.id == currentLayerId }
        } else {
            MapLayer.ALL_BUILTINS.indexOfFirst { it.id == currentLayerId }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_layer)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                if (which < MapLayer.ALL_BUILTINS.size) {
                    applyLayer(MapLayer.ALL_BUILTINS[which])
                } else {
                    showUserLayersPicker()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Пользовательские слои: выбор активного, добавление MBTiles, переименование и удаление. */
    private fun showUserLayersPicker() {
        val customLayers = mbtilesStore.list().map { MapLayer.Custom(it) }
        val items = buildList {
            addAll(customLayers.map { layerTitle(it) })
            add(getString(R.string.add_mbtiles))
        }.toTypedArray()
        val checked = customLayers.indexOfFirst { it.id == currentLayerId }
        AlertDialog.Builder(this)
            .setTitle(R.string.user_layers)
            .setSingleChoiceItems(items, checked) { dialog, which ->
                dialog.dismiss()
                if (which < customLayers.size) {
                    applyLayer(customLayers[which])
                } else {
                    openMbtilesDocument.launch(arrayOf("*/*"))
                }
            }
            .setNeutralButton(R.string.manage_layers) { _, _ ->
                if (customLayers.isNotEmpty()) showManagePicker(customLayers)
            }
            .setNegativeButton(R.string.back) { _, _ -> showLayerPicker() }
            .show()
    }

    /** Выбор кастомного слоя для переименования или удаления (встроенный OSM недоступен). */
    private fun showManagePicker(customLayers: List<MapLayer.Custom>) {
        val labels = customLayers.map { layerTitle(it) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.manage_layers_title)
            .setItems(labels) { _, which ->
                showLayerActions(customLayers[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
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

        val newProvider: MapTileProviderBase? = when (layer) {
            is MapLayer.Builtin -> {
                map.setTileSource(layer.sourceFactory())
                null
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
        if (newProvider != null) {
            map.setTileProvider(newProvider)
        }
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
        const val MBTILES_PREFIX = "mbtiles:"
        const val DEFAULT_ZOOM = 8.0
        val DEFAULT_CENTER = GeoPoint(44.95, 34.10)
    }
}
