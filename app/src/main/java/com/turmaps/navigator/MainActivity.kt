package com.turmaps.navigator

import android.Manifest
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.MotionEvent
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
    private lateinit var measureControls: android.view.View
    private lateinit var startButton: MaterialButton
    private lateinit var settingsButton: MaterialButton
    private lateinit var pointerView: TrackPointerView
    private lateinit var mbtilesStore: MbtilesStore
    private lateinit var gpxStore: GpxStore
    private var currentLayerId: String = MapLayer.DEFAULT.id
    private val gpxOverlays = mutableListOf<Overlay>()
    private var gpxImported = false

    // --- Измерение по треку ---
    private var currentTrack: List<GpxPoint> = emptyList()
    private var tracker: TrackPositionTracker? = null
    private var activeSensor: DistanceSensor? = null
    private var activeSource: SensorSource = SensorSource.STEP
    private var bleScanHandler: Handler? = null
    private var bleScanStopRunnable: Runnable? = null
    private var bleScanCallback: ScanCallback? = null
    /** Ожидаем, что пользователь включит геолокацию и мы продолжим сканирование. */
    private var pendingBleScanAfterLocation = false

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

    private val requestActivityRecognition = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startMeasurement(SensorSource.STEP)
        } else {
            Toast.makeText(this, R.string.permission_activity_recognition_explanation, Toast.LENGTH_LONG).show()
        }
    }

    private val requestBluetoothPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (result.values.all { it }) {
            startBleScan()
        } else {
            Toast.makeText(this, R.string.permission_bluetooth_explanation, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        map = findViewById(R.id.map)
        layerButton = findViewById(R.id.layer_button)
        gpxButton = findViewById(R.id.gpx_button)
        measureControls = findViewById(R.id.measure_controls)
        startButton = findViewById(R.id.start_button)
        settingsButton = findViewById(R.id.settings_button)
        pointerView = findViewById(R.id.track_pointer)
        mbtilesStore = MbtilesStore(this)
        gpxStore = GpxStore(this)

        map.setTileSource(TileSourceFactory.MAPNIK)
        map.setMultiTouchControls(true)

        // Кнопки +/- для устройств без жестов масштабирования.
        map.zoomController.setVisibility(CustomZoomButtonsController.Visibility.SHOW_AND_FADEOUT)

        layerButton.setOnClickListener { showLayerPicker() }
        gpxButton.setOnClickListener { onGpxButtonClick() }
        startButton.setOnClickListener { onStartButtonClick() }
        settingsButton.setOnClickListener { showSettingsDialog() }

        // Указатель: перетаскивание по треку.
        pointerView.onDragStart = {
            map.setMultiTouchControls(false)
        }
        pointerView.onDrag = { x, y ->
            val point = pointAtScreen(x, y)
            if (point != null) {
                tracker?.moveTo(point)
                updatePointerFromTracker()
            }
        }
        pointerView.onDragEnd = {
            map.setMultiTouchControls(true)
        }
        map.addMapListener(object : org.osmdroid.events.MapListener {
            override fun onScroll(event: org.osmdroid.events.ScrollEvent?): Boolean {
                updatePointerFromTracker()
                return false
            }

            override fun onZoom(event: org.osmdroid.events.ZoomEvent?): Boolean {
                updatePointerFromTracker()
                return false
            }
        })

        val savedLayer = savedInstanceState?.getString(STATE_LAYER) ?: MapLayer.DEFAULT.id
        applyLayerById(savedLayer)

        val controller = map.controller
        controller.setZoom(DEFAULT_ZOOM)
        controller.setCenter(DEFAULT_CENTER)

        // Восстанавливаем загруженный GPX после перезапуска/пересоздания экрана.
        val savedGpx = gpxStore.load()
        if (savedGpx != null) {
            showGpx(savedGpx, zoomToTrack = savedInstanceState == null)
            restoreMeasurementState(savedInstanceState)
        } else {
            updateGpxButton()
            updateMeasureControlsVisibility()
        }
    }

    private fun restoreMeasurementState(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) return
        val t = tracker ?: return
        val dist = savedInstanceState.getDouble(STATE_DISTANCE, -1.0)
        val stateName = savedInstanceState.getString(STATE_STATE)
        if (dist >= 0.0 && stateName != null) {
            val state = runCatching { TrackPositionTracker.State.valueOf(stateName) }
                .getOrDefault(TrackPositionTracker.State.IDLE)
            val source = runCatching {
                SensorSource.valueOf(savedInstanceState.getString(STATE_SOURCE) ?: SensorSource.STEP.name)
            }.getOrDefault(SensorSource.STEP)
            activeSource = source
            t.restore(dist, state)
            if (state == TrackPositionTracker.State.RUNNING || state == TrackPositionTracker.State.PAUSED) {
                // Пересоздать активный сенсор того же типа. BLE после поворота
                // потребует повторного подключения (выбор датчика), поэтому
                // восстанавливаем только шагомер; BLE-сессия сбрасывается в паузу.
                if (source == SensorSource.STEP) {
                    val step = StepSensorSource(this, stepLengthMeters()) { delta -> onSensorDistance(delta) }
                    if (step.available) {
                        activeSensor = step
                        if (state == TrackPositionTracker.State.RUNNING) step.start()
                    }
                } else {
                    t.pause()
                }
            }
            updateStartButton()
            updatePointerFromTracker()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_LAYER, currentLayerId)
        val t = tracker
        if (t != null) {
            outState.putDouble(STATE_DISTANCE, t.distance)
            outState.putString(STATE_STATE, t.state.name)
            outState.putString(STATE_SOURCE, activeSource.name)
        }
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

        currentTrack = data.track
        tracker?.let { t ->
            // При повторном показе того же трека сохраняем позицию, если трек совпал.
        }
        val saved = tracker
        if (saved == null || !sameTrack(saved.geometry, data.track)) {
            tracker = if (data.track.isNotEmpty()) TrackPositionTracker(data.track) else null
        }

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
        updateMeasureControlsVisibility()
        tracker?.let { t ->
            if (t.state != TrackPositionTracker.State.IDLE) updatePointerFromTracker()
        }
        map.invalidate()

        if (zoomToTrack) zoomToGpx(data)
    }

    private fun sameTrack(geometry: TrackGeometry, track: List<GpxPoint>): Boolean {
        if (geometry.totalLength <= 0.0 && track.isEmpty()) return true
        if (track.isEmpty()) return false
        val first = geometry.pointAt(0.0)
        val last = geometry.pointAt(geometry.totalLength)
        return kotlin.math.abs(first.lat - track.first().lat) < 1e-9 &&
            kotlin.math.abs(first.lon - track.first().lon) < 1e-9 &&
            kotlin.math.abs(last.lat - track.last().lat) < 1e-9 &&
            kotlin.math.abs(last.lon - track.last().lon) < 1e-9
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
            updatePointerFromTracker()
        }
    }

    private fun clearGpx() {
        stopMeasurement()
        gpxStore.clear()
        removeGpxOverlays()
        gpxImported = false
        currentTrack = emptyList()
        tracker = null
        pointerView.clearPosition()
        pointerView.setPointerVisible(false)
        updateGpxButton()
        updateMeasureControlsVisibility()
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

    private fun updateMeasureControlsVisibility() {
        measureControls.visibility = if (gpxImported) android.view.View.VISIBLE else android.view.View.GONE
        updateStartButton()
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
        updatePointerFromTracker()
    }

    private fun layerTitle(layer: MapLayer): String = when (layer) {
        is MapLayer.Builtin -> getString(layer.nameRes)
        is MapLayer.Custom -> layer.layer.displayName
    }

    // ---------------------------------------------------------------------
    // Измерение по треку
    // ---------------------------------------------------------------------

    /** Единая кнопка Старт/Пауза/Продолжить. */
    private fun onStartButtonClick() {
        val t = tracker
        if (t == null || currentTrack.isEmpty()) return
        when (t.state) {
            TrackPositionTracker.State.IDLE -> chooseSensor()
            TrackPositionTracker.State.RUNNING -> {
                t.pause()
                activeSensor?.stop()
                updateStartButton()
                updatePointerFromTracker()
            }
            TrackPositionTracker.State.PAUSED -> {
                t.resume()
                activeSensor?.start()
                updateStartButton()
                updatePointerFromTracker()
            }
        }
    }

    private fun chooseSensor() {
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_sensor_title)
            .setItems(
                arrayOf(
                    getString(R.string.sensor_step_counter),
                    getString(R.string.sensor_ble_speed),
                ),
            ) { _, which ->
                if (which == 0) {
                    // Разрешение ACTIVITY_RECOGNITION нужно только для аппаратного
                    // шагомера; fallback по акселерометру работает без него.
                    if (StepSensorSource.needsPermission() &&
                        StepSensorSource.hasHardwareStepSensor(this) &&
                        ContextCompat.checkSelfPermission(
                            this,
                            Manifest.permission.ACTIVITY_RECOGNITION,
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        requestActivityRecognition.launch(Manifest.permission.ACTIVITY_RECOGNITION)
                    } else {
                        startMeasurement(SensorSource.STEP)
                    }
                } else {
                    onBleSourceChosen()
                }
            }
            .show()
    }

    private fun onBleSourceChosen() {
        val missing = requiredBluetoothPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestBluetoothPermissions.launch(missing.toTypedArray())
        } else {
            startBleScan()
        }
    }

    private fun requiredBluetoothPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun startBleScan() {
        val missing = requiredBluetoothPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestBluetoothPermissions.launch(missing.toTypedArray())
            return
        }

        val adapter = (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Toast.makeText(this, R.string.sensor_no_ble_support, Toast.LENGTH_LONG).show()
            return
        }

        // На Android 6–11 сканер BLE не возвращает результатов, если выключена
        // системная геолокация (даже при выданном разрешении). Предлагаем включить.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !isLocationEnabled()) {
            pendingBleScanAfterLocation = true
            showLocationOffDialog()
            return
        }

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val savedAddress = prefs.getString(PREF_BLE_ADDRESS, null)
        val savedName = prefs.getString(PREF_BLE_NAME, null)
        if (!savedAddress.isNullOrEmpty()) {
            // Пробуем автопереподключиться к последнему датчику; если он не
            // ответит — показываем обычный список устройств.
            attemptReconnectOrScan(savedAddress, savedName ?: savedAddress, adapter)
            return
        }

        scanForCscDevices(adapter)
    }

    /** Включена ли системная геолокация (нужна для BLE-сканирования на Android 6–11). */
    private fun isLocationEnabled(): Boolean {
        val lm = getSystemService(LOCATION_SERVICE) as? android.location.LocationManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            (lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER))
        }
    }

    private fun showLocationOffDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.ble_location_off_title)
            .setMessage(R.string.ble_location_off_message)
            .setPositiveButton(R.string.ble_location_off_settings) { _, _ ->
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                } catch (_: Throwable) {
                    Toast.makeText(this, R.string.ble_location_off_resume, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                pendingBleScanAfterLocation = false
            }
            .show()
    }

    /** Автопереподключение к последнему датчику с откатом к сканированию. */
    private fun attemptReconnectOrScan(
        address: String,
        name: String,
        adapter: BluetoothAdapter,
    ) {
        var fallbackShown = false
        var connectedOnce = false
        val handler = Handler(Looper.getMainLooper())
        val fallback = Runnable {
            if (!fallbackShown) {
                fallbackShown = true
                disconnectBleIfAny()
                scanForCscDevices(adapter)
            }
        }
        handler.postDelayed(fallback, RECONNECT_FALLBACK_MS)

        val sensor = BleCscSensor(
            context = this,
            wheelCircumferenceMeters = wheelCircumferenceMeters(),
            onDistance = { delta -> onSensorDistance(delta) },
            onConnected = { connectedName ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    connectedOnce = true
                    handler.removeCallbacks(fallback)
                    Toast.makeText(
                        this,
                        getString(R.string.sensor_ble_connected, connectedName),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            },
            onDisconnected = { },
            onError = { },
            onReconnectFailed = {
                runOnUiThread {
                    // Только если так и не подключились — откатываемся к сканированию.
                    if (!connectedOnce) fallback.run()
                }
            },
        )
        if (!sensor.supported) {
            Toast.makeText(this, R.string.sensor_no_ble_support, Toast.LENGTH_LONG).show()
            return
        }
        startMeasurementWithSensor(SensorSource.BLE, sensor)
        sensor.connect(address, name)
    }

    private fun disconnectBleIfAny() {
        val sensor = activeSensor
        if (sensor is BleCscSensor) {
            sensor.disconnect()
        }
        activeSensor = null
    }

    private fun scanForCscDevices(adapter: BluetoothAdapter) {
        val found = LinkedHashMap<String, String>() // address -> name
        val listView = android.widget.ListView(this)
        val listAdapter = android.widget.ArrayAdapter<String>(this, android.R.layout.simple_list_item_1)
        listView.adapter = listAdapter

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.sensor_ble_scan_title)
            .setMessage(R.string.sensor_ble_scan_hint)
            .setView(listView)
            .setNegativeButton(R.string.sensor_ble_stop_scan, null)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            val entry = listAdapter.getItem(position) ?: return@setOnItemClickListener
            // В подписи хранится адрес последним токеном — по нему и ищем устройство.
            val address = found.keys.firstOrNull { entry.contains(it) }
                ?: return@setOnItemClickListener
            dialog.dismiss()
            connectBleSensor(address, found[address] ?: address)
        }
        dialog.show()

        // Все найденные устройства показываем в списке; CSC-совместимые —
        // отдельной строкой метки, чтобы сразу было видно, что выбрать.
        val cscAddresses = mutableSetOf<String>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device ?: return
                val address = device.address ?: return
                val name = device.name ?: result.scanRecord?.deviceName
                    ?: getString(R.string.sensor_ble_unknown)
                val isCsc = supportsCsc(result.scanRecord)
                if (isCsc) cscAddresses.add(address)
                if (found.containsKey(address)) {
                    // Если ранее пришло без имени, а теперь с именем — обновим подпись.
                    if (found[address] == getString(R.string.sensor_ble_unknown) && name != getString(R.string.sensor_ble_unknown)) {
                        found[address] = name
                        refreshScanList(listAdapter, found, cscAddresses)
                    }
                    return
                }
                found[address] = name
                refreshScanList(listAdapter, found, cscAddresses)
            }
        }
        bleScanCallback = callback
        try {
            val settings = android.bluetooth.le.ScanSettings.Builder()
                .setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            adapter.bluetoothLeScanner?.startScan(null, settings, callback)
        } catch (_: Throwable) {
            Toast.makeText(this, R.string.sensor_ble_error, Toast.LENGTH_LONG).show()
            return
        }

        val mainHandler = Handler(Looper.getMainLooper())
        val stopRunnable = object : Runnable {
            override fun run() {
                stopBleScan(adapter, callback)
                if (found.isEmpty()) {
                    listAdapter.add(getString(R.string.sensor_ble_none_found))
                    listAdapter.notifyDataSetChanged()
                }
            }
        }
        mainHandler.postDelayed(stopRunnable, 15_000L)
        dialog.setOnDismissListener {
            mainHandler.removeCallbacks(stopRunnable)
            stopBleScan(adapter, callback)
        }
        bleScanHandler = mainHandler
        bleScanStopRunnable = stopRunnable
    }

    /**
     * Обновляет список в диалоге: сначала CSC-совместимые устройства, затем
     * остальные. В подписи — имя, метка CSC и адрес (чтобы отличать безымянные).
     */
    private fun refreshScanList(
        adapterView: android.widget.ArrayAdapter<String>,
        found: Map<String, String>,
        cscAddresses: Set<String>,
    ) {
        val cscList = found.entries.filter { it.key in cscAddresses }
        val otherList = found.entries.filter { it.key !in cscAddresses }
        val cscTag = getString(R.string.sensor_ble_csc_tag)
        adapterView.clear()
        cscList.forEach { (address, name) ->
            adapterView.add("$name  [$cscTag]  $address")
        }
        otherList.forEach { (address, name) ->
            adapterView.add("$name  $address")
        }
        adapterView.notifyDataSetChanged()
    }

    /** Поддерживает ли найденное устройство профиль CSC (0x1816) в advertising-данных. */
    private fun supportsCsc(record: android.bluetooth.le.ScanRecord?): Boolean {
        if (record == null) return false
        val uuids = record.serviceUuids
        if (uuids != null && uuids.any { it.uuid == BleCscSensor.CSC_SERVICE_UUID }) return true
        // Некоторые датчики рекламируют сервис в Service Data, а не в UUID-списке.
        val serviceData = record.serviceData
        if (serviceData != null && serviceData.keys.any { it.uuid == BleCscSensor.CSC_SERVICE_UUID }) return true
        return false
    }

    private fun stopBleScan(adapter: BluetoothAdapter, callback: ScanCallback) {
        try {
            adapter.bluetoothLeScanner?.stopScan(callback)
        } catch (_: Throwable) {
        }
        if (bleScanCallback === callback) bleScanCallback = null
    }

    private fun stopActiveScan() {
        bleScanCallback?.let { callback ->
            val adapter = (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            if (adapter != null) stopBleScan(adapter, callback)
        }
        bleScanHandler?.let { handler ->
            bleScanStopRunnable?.let { handler.removeCallbacks(it) }
        }
        bleScanHandler = null
        bleScanStopRunnable = null
    }

    private fun wheelCircumferenceMeters(): Double {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val mm = prefs.getInt(PREF_WHEEL_MM, 0)
        return if (mm > 0) mm / 1000.0 else TrackGeometry.WHEEL_CIRCUMFERENCE_METERS
    }

    private fun rememberBleDevice(address: String, name: String) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(PREF_BLE_ADDRESS, address)
            .putString(PREF_BLE_NAME, name)
            .apply()
    }

    private fun stepLengthMeters(): Double {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val meters = prefs.getFloat(PREF_STEP_METERS, 0f).toDouble()
        return if (meters > 0.0) meters else TrackGeometry.STEP_METERS
    }

    private fun showSettingsDialog() {
        val wheelMm = (wheelCircumferenceMeters() * 1000).toInt()
        val stepText = String.format(java.util.Locale.US, "%.2f", stepLengthMeters())
        val items = arrayOf(
            getString(R.string.settings_wheel_summary, wheelMm),
            getString(R.string.settings_step_summary, stepText),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showWheelSettingsDialog()
                    1 -> showStepLengthSettingsDialog()
                }
            }
            .show()
    }

    private fun showStepLengthSettingsDialog() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(String.format(java.util.Locale.US, "%.2f", stepLengthMeters()))
            setSelection(text.length)
        }
        val container = FrameLayout(this).apply {
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding / 2, padding, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_step_title)
            .setView(container)
            .setPositiveButton(R.string.settings_step_ok) { _, _ ->
                val text = input.text.toString().replace(',', '.')
                val meters = text.toDoubleOrNull()
                if (meters == null || meters !in 0.3..1.5) {
                    Toast.makeText(this, R.string.settings_step_invalid, Toast.LENGTH_SHORT).show()
                } else {
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putFloat(PREF_STEP_METERS, meters.toFloat())
                        .apply()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showWheelSettingsDialog() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText((wheelCircumferenceMeters() * 1000).toInt().toString())
            setSelection(text.length)
        }
        val container = FrameLayout(this).apply {
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding / 2, padding, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_wheel_title)
            .setView(container)
            .setPositiveButton(R.string.settings_wheel_ok) { _, _ ->
                val mm = input.text.toString().toIntOrNull()
                if (mm == null || mm !in 500..4000) {
                    Toast.makeText(this, R.string.settings_wheel_invalid, Toast.LENGTH_SHORT).show()
                } else {
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putInt(PREF_WHEEL_MM, mm)
                        .apply()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun connectBleSensor(address: String, name: String) {
        Toast.makeText(this, R.string.sensor_ble_connecting, Toast.LENGTH_SHORT).show()
        val sensor = BleCscSensor(
            context = this,
            wheelCircumferenceMeters = wheelCircumferenceMeters(),
            onDistance = { delta -> onSensorDistance(delta) },
            onConnected = { connectedName ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    // Запоминаем датчик только после успешного подключения.
                    rememberBleDevice(address, connectedName)
                    Toast.makeText(
                        this,
                        getString(R.string.sensor_ble_connected, connectedName),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            },
            onDisconnected = {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val t = tracker ?: return@runOnUiThread
                    if (activeSensor != null && t.state == TrackPositionTracker.State.RUNNING) {
                        Toast.makeText(this, R.string.sensor_ble_reconnecting, Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onError = {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, R.string.sensor_ble_error, Toast.LENGTH_LONG).show()
                }
            },
        )
        if (!sensor.supported) {
            Toast.makeText(this, R.string.sensor_no_ble_support, Toast.LENGTH_LONG).show()
            return
        }
        startMeasurementWithSensor(SensorSource.BLE, sensor)
        sensor.connect(address, name)
    }

    /** Обработка приращения расстояния от датчика (может приходить из фонового потока). */
    private fun onSensorDistance(deltaMeters: Double) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val t = tracker ?: return@runOnUiThread
            if (t.state != TrackPositionTracker.State.RUNNING) return@runOnUiThread
            t.addDistance(deltaMeters)
            updatePointerFromTracker()
        }
    }

    private fun startMeasurement(source: SensorSource) {
        val t = tracker ?: return
        stopActiveSensor()
        t.start()
        activeSource = source
        if (source == SensorSource.STEP) {
            val step = StepSensorSource(this, stepLengthMeters()) { delta -> onSensorDistance(delta) }
            if (!step.available) {
                Toast.makeText(this, R.string.sensor_no_step_counter, Toast.LENGTH_LONG).show()
                t.stop()
                updatePointerFromTracker()
                return
            }
            activeSensor = step
            step.start()
            if (step.isUsingAccelerometer()) {
                Toast.makeText(this, R.string.sensor_accelerometer_fallback, Toast.LENGTH_LONG).show()
            }
        }
        updateStartButton()
        updatePointerFromTracker()
    }

    private fun startMeasurementWithSensor(source: SensorSource, sensor: DistanceSensor) {
        val t = tracker ?: return
        stopActiveSensor()
        t.start()
        activeSource = source
        activeSensor = sensor
        sensor.start()
        updateStartButton()
        updatePointerFromTracker()
    }

    private fun stopActiveSensor() {
        val sensor = activeSensor
        activeSensor = null
        if (sensor is BleCscSensor) {
            sensor.disconnect()
        } else {
            sensor?.stop()
        }
    }

    private fun stopMeasurement() {
        stopActiveSensor()
        tracker?.stop()
        activeSource = SensorSource.STEP
        updateStartButton()
        updatePointerFromTracker()
        pointerView.clearPosition()
    }

    /** Обновляет единую кнопку Старт/Пауза/Продолжить по состоянию трекера. */
    private fun updateStartButton() {
        val t = tracker
        val state = t?.state ?: TrackPositionTracker.State.IDLE
        when (state) {
            TrackPositionTracker.State.IDLE -> {
                startButton.setIconResource(R.drawable.ic_start)
                startButton.contentDescription = getString(R.string.start_button_description)
            }
            TrackPositionTracker.State.RUNNING -> {
                startButton.setIconResource(R.drawable.ic_pause)
                startButton.contentDescription = getString(R.string.pause_button_description)
            }
            TrackPositionTracker.State.PAUSED -> {
                startButton.setIconResource(R.drawable.ic_start)
                startButton.contentDescription = getString(R.string.resume_button_description)
            }
        }
    }

    /** Обновляет экранную позицию указателя по текущему состоянию трекера. */
    private fun updatePointerFromTracker() {
        val t = tracker ?: return
        if (t.state == TrackPositionTracker.State.IDLE) {
            pointerView.setPointerVisible(false)
            pointerView.clearPosition()
            return
        }
        // В IDLE позиция скрыта, но как только измеритель активен — показываем указатель.
        // (Метод вызывается также при перемещении карты, чтобы указатель перемещался по экрану.)
        val pos = t.currentPosition
        val projected = map.projection.toPixels(GeoPoint(pos.lat, pos.lon), null)
        if (projected != null) {
            pointerView.setPointerVisible(true)
            pointerView.setScreenPosition(projected.x.toFloat(), projected.y.toFloat())
        }
    }

    private fun pointAtScreen(x: Float, y: Float): GpxPoint? {
        val geo = map.projection.fromPixels(x.toInt(), y.toInt()) ?: return null
        return GpxPoint(geo.latitude, geo.longitude)
    }

    override fun onResume() {
        super.onResume()
        map.onResume()
        if (pendingBleScanAfterLocation) {
            pendingBleScanAfterLocation = false
            if (isLocationEnabled()) {
                startBleScan()
            }
        }
    }

    override fun onPause() {
        // Только на переднем плане: при уходе в фон измерение ставится на паузу.
        val t = tracker
        if (t != null && t.state == TrackPositionTracker.State.RUNNING) {
            t.pause()
            stopActiveSensor()
            updateStartButton()
        }
        stopActiveScan()
        map.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        stopActiveSensor()
        stopActiveScan()
        super.onDestroy()
    }

    private companion object {
        const val STATE_LAYER = "state_layer"
        const val STATE_DISTANCE = "state_distance"
        const val STATE_STATE = "state_state"
        const val STATE_SOURCE = "state_source"
        const val PREFS_NAME = "turmaps_prefs"
        const val PREF_WHEEL_MM = "wheel_mm"
        const val PREF_STEP_METERS = "step_meters"
        const val PREF_BLE_ADDRESS = "ble_address"
        const val PREF_BLE_NAME = "ble_name"
        const val RECONNECT_FALLBACK_MS = 8_000L
        const val DEFAULT_ZOOM = 8.0
        const val TRACK_STROKE_DP = 4f
        const val TRACK_BOUNDING_PADDING_PX = 64
        val DEFAULT_CENTER = GeoPoint(44.95, 34.10)
    }
}
