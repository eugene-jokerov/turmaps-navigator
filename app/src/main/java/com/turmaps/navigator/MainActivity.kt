package com.turmaps.navigator

import android.app.AlertDialog
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView

/**
 * Единственный экран приложения: карта на весь экран, открывается сразу при запуске.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var map: WheelZoomMapView
    private lateinit var layerButton: MaterialButton
    private var currentLayer: MapLayer = MapLayer.DEFAULT

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        map = findViewById(R.id.map)
        layerButton = findViewById(R.id.layer_button)

        map.setTileSource(TileSourceFactory.MAPNIK)
        map.setMultiTouchControls(true)

        // Кнопки +/- для устройств без жестов масштабирования.
        map.zoomController.setVisibility(CustomZoomButtonsController.Visibility.SHOW_AND_FADEOUT)

        layerButton.setOnClickListener { showLayerPicker() }

        val savedLayer = savedInstanceState?.getInt(STATE_LAYER, MapLayer.DEFAULT.ordinal)
            ?: MapLayer.DEFAULT.ordinal
        applyLayer(MapLayer.fromId(savedLayer))

        val controller = map.controller
        controller.setZoom(DEFAULT_ZOOM)
        controller.setCenter(DEFAULT_CENTER)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_LAYER, currentLayer.ordinal)
    }

    private fun showLayerPicker() {
        val labels = MapLayer.ALL.map { getString(it.titleRes) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_layer)
            .setSingleChoiceItems(labels, currentLayer.ordinal) { dialog, which ->
                applyLayer(MapLayer.fromId(which))
                dialog.dismiss()
            }
            .show()
    }

    private fun applyLayer(layer: MapLayer) {
        currentLayer = layer
        map.setTileSource(layer.tileSource())
        layerButton.contentDescription = getString(R.string.layer_button_description, getString(layer.titleRes))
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
        val DEFAULT_CENTER = GeoPoint(44.95, 34.10)
    }
}
