package com.turmaps.navigator

import android.Manifest
import android.app.ActivityManager
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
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
    private lateinit var distanceText: android.widget.TextView
    private lateinit var mbtilesStore: MbtilesStore
    private lateinit var gpxStore: GpxStore
    private var currentLayerId: String = MapLayer.DEFAULT.id
    private val gpxOverlays = mutableListOf<Overlay>()
    private var gpxImported = false

    // --- Измерение по треку ---
    private var currentTrack: List<GpxPoint> = emptyList()
    private var tracker: TrackPositionTracker? = null
    private var activeSource: SensorSource = SensorSource.STEP
    /** Датчик, выбранный в настройках для запуска движения (IDLE). */
    private var defaultSource: SensorSource = SensorSource.STEP
    private var service: MeasurementService? = null
    private var serviceBound = false
    private var serviceConnection: ServiceConnection? = null
    private var restorePending = false
    /** Указатель перетаскивали, пока привязка к сервису ещё не завершилась. */
    private var pointerMovedBeforeBind = false
    private val serviceListener = object : MeasurementService.Listener {
        override fun onProgressChanged(
            distance: Double,
            state: TrackPositionTracker.State,
            source: SensorSource,
            sensorDistance: Double,
        ) {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                applyProgress(distance, state, source, sensorDistance)
            }
        }

        override fun onMessage(text: String) {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
            }
        }
    }
    private var bleScanHandler: Handler? = null
    private var bleScanStopRunnable: Runnable? = null
    private var bleScanCallback: ScanCallback? = null
    /** Ожидаем, что пользователь включит геолокацию и мы продолжим сканирование. */
    private var pendingBleScanAfterLocation = false
    /** «Продолжить» с BLE-датчиком отложено до выдачи разрешений/сканирования. */
    private var pausedBluetoothResume = false
    /** Пользователь выбрал датчик в настройках, когда измерение уже идёт. */
    private var pendingSwitch = false
    /** Перевод идущего измерения на BLE отложен до разрешений/включения геолокации. */
    private var pendingBleForSwitch = false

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

    private val requestNotifications = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, R.string.permission_notifications_explanation, Toast.LENGTH_LONG).show()
        }
    }

    private val requestActivityRecognition = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            if (pausedBluetoothResume) {
                // Разрешение запрашивали для «Продолжить»: идём в resume,
                // а не в старт с датчика из настроек.
                pausedBluetoothResume = false
                resumeMeasurement()
            } else if (StepSensorSource.hasHardwareStepSensor(this)) {
                // Пользователь мог успеть сменить датчик в настройках, пока
                // открыт диалог разрешения.
                startSelectedSensor()
            }
        } else {
            pausedBluetoothResume = false
            Toast.makeText(this, R.string.permission_activity_recognition_explanation, Toast.LENGTH_LONG).show()
        }
    }

    private val requestBluetoothPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        if (result.values.all { it }) {
            if (pendingBleForSwitch) {
                // Разрешения выданы для перевода идущего измерения на BLE.
                onBleSourceChosen()
            } else if (pausedBluetoothResume) {
                pausedBluetoothResume = false
                onResumeButtonClick()
            } else {
                startBleScan()
            }
        } else {
            pendingBleForSwitch = false
            pendingSwitch = false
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
        distanceText = findViewById(R.id.distance_text)
        mbtilesStore = MbtilesStore(this)
        gpxStore = GpxStore(this)
        defaultSource = loadDefaultSource()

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
                val t = tracker
                if (t != null) {
                    t.moveTo(point)
                    // Во время измерения позицию держит сервис: синхронизируем
                    // его, чтобы шаги после переноса продолжились с новой точки.
                    if (t.state == TrackPositionTracker.State.RUNNING) {
                        if (serviceBound) {
                            MeasurementService.moveTo(this, t.distance)
                        } else {
                            pointerMovedBeforeBind = true
                        }
                    }
                    updateDistanceText()
                    updatePointerFromTracker()
                }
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
        // Прогресс измерения хранится в SharedPreferences (пишет сервис),
        // поэтому он переживает и поворот экрана, и перезапуск процесса.
        // Если процесс перезапущен, «RUNNING» в prefs — устаревшее состояние
        // (датчик пропал вместе с процессом): показываем паузу, чтобы
        // пользователь сам продолжил с сохранённого места.
        tracker?.let { t ->
            val saved = MeasurementService.savedProgress(this)
            activeSource = saved.source
            val state = if (saved.state == TrackPositionTracker.State.RUNNING) {
                TrackPositionTracker.State.PAUSED
            } else {
                saved.state
            }
            t.restore(saved.distance, state, saved.sensorDistance)
            updateStartButton()
            updateDistanceText()
            updatePointerFromTracker()
        }
        restorePending = true
        bindMeasurementService()
    }

    private fun applyProgress(
        distance: Double,
        state: TrackPositionTracker.State,
        source: SensorSource,
        sensorDistance: Double,
    ) {
        val t = tracker ?: return
        activeSource = source
        t.restore(distance, state, sensorDistance)
        if (state == TrackPositionTracker.State.IDLE) {
            pointerView.clearPosition()
        }
        updateStartButton()
        updateDistanceText()
        updatePointerFromTracker()
    }

    private fun bindMeasurementService() {
        if (serviceBound) return
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val local = binder as? MeasurementService.LocalBinder
                service = local?.getService()
                serviceBound = service != null
                finishBind()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                service?.setListener(null)
                service = null
                serviceBound = false
            }
        }
        serviceConnection = connection
        bindService(
            Intent(this, MeasurementService::class.java),
            connection,
            BIND_AUTO_CREATE,
        )
    }

    private fun unbindMeasurementService() {
        service?.setListener(null)
        serviceConnection?.let { connection ->
            try {
                unbindService(connection)
            } catch (_: Throwable) {
            }
        }
        serviceConnection = null
        service = null
        serviceBound = false
    }

    /** Завершает привязку: подписывается на прогресс и синхронизирует UI. */
    private fun finishBind() {
        val s = service
        if (s != null) {
            // fetchProgress подтягивает сохранённый прогресс, если сервис
            // только что создан (после поворота/запуска).
            // Перетаскивание до завершения привязки могло пройти мимо сервиса —
            // сохраняем позицию до подписки (fetchProgress/setListener перетрут
            // состояние UI данными сервиса) и досылаем её после.
            val pendingDistance = if (pointerMovedBeforeBind) {
                pointerMovedBeforeBind = false
                tracker
                    ?.takeIf { it.state == TrackPositionTracker.State.RUNNING }
                    ?.distance
            } else {
                null
            }
            val progress = s.fetchProgress()
            s.setListener(serviceListener)
            if (pendingDistance != null) {
                // Сервис применит позицию и разошлёт onProgressChanged — UI
                // обновится по нему; сразу показываем только указатель.
                MeasurementService.moveTo(this, pendingDistance)
                return
            }
            applyProgress(progress.distance, progress.state, progress.source, progress.sensorDistance)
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
        updateDistanceText()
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
            TrackPositionTracker.State.IDLE -> startSelectedSensor()
            TrackPositionTracker.State.RUNNING -> {
                pausedBluetoothResume = false
                t.pause()
                updateStartButton()
                updatePointerFromTracker()
                MeasurementService.pause(this)
            }
            TrackPositionTracker.State.PAUSED -> onResumeButtonClick()
        }
    }

    /** «Продолжить» после паузы: датчик берётся из сохранённого прогресса. */
    private fun onResumeButtonClick() {
        val t = tracker ?: return
        if (t.state != TrackPositionTracker.State.PAUSED) return
        val source = activeSource
        if (source == SensorSource.STEP) {
            // Разрешение ACTIVITY_RECOGNITION нужно только для аппаратного
            // шагомера; fallback по акселерометру работает без него.
            if (StepSensorSource.needsPermission() &&
                StepSensorSource.hasHardwareStepSensor(this) &&
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.ACTIVITY_RECOGNITION,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                pausedBluetoothResume = true
                requestActivityRecognition.launch(Manifest.permission.ACTIVITY_RECOGNITION)
                return
            }
            pausedBluetoothResume = false
            resumeMeasurement()
        } else {
            pausedBluetoothResume = true
            onBleSourceChosen()
        }
    }

    private fun resumeMeasurement() {
        val t = tracker ?: return
        if (t.state != TrackPositionTracker.State.PAUSED) return
        // Возобновляем через сервис: он запускает/восстанавливает
        // датчик и продолжает отсчёт с сохранённой позиции. UI
        // обновится по onProgressChanged; кнопку переключаем сразу,
        // чтобы не было двойного нажатия.
        pausedBluetoothResume = false
        t.resume()
        updateStartButton()
        requestNotificationPermissionIfNeeded()
        MeasurementService.resume(this)
    }

    /**
     * Запуск с датчика, выбранного в настройках. Если BLE-датчик отвязан
     * или ещё не выбран — открываем сканирование.
     */
    private fun startSelectedSensor() {
        if (defaultSource == SensorSource.STEP) {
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

    /**
     * Перед стартом с BLE: проверяем разрешения; если датчик не выбран
     * или отвязан — идём сканировать; если на Android 6–11 выключена
     * геолокация — просим включить (сканирование продолжится само).
     */
    private fun onBleSourceChosen() {
        val missing = requiredBluetoothPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestBluetoothPermissions.launch(missing.toTypedArray())
            return
        }
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            pausedBluetoothResume = false
            pendingBleForSwitch = false
            pendingSwitch = false
            Toast.makeText(this, R.string.sensor_no_ble_support, Toast.LENGTH_LONG).show()
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            (savedBleAddress().isNullOrEmpty() || pendingBleForSwitch) &&
            !isLocationEnabled()
        ) {
            pendingBleScanAfterLocation = true
            showLocationOffDialog()
            return
        }
        if (pendingBleForSwitch) {
            pendingBleForSwitch = false
            scanBleForSwitch()
            return
        }
        val address = savedBleAddress()
        if (address.isNullOrEmpty()) {
            pausedBluetoothResume = false
            scanForCscDevices(adapter)
        } else if (pausedBluetoothResume) {
            // «Продолжить»: по привязанному датчику продолжает сервис сам
            // (resume() восстановит источник BLE и подключит датчик).
            resumeMeasurement()
        } else {
            startBleAuto()
        }
    }

    /** Подключение к сохранённому BLE-датчику через фоновый сервис. */
    private fun startBleAuto() {
        val address = savedBleAddress()
        if (address.isNullOrEmpty()) {
            val adapter = (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            if (adapter != null) scanForCscDevices(adapter)
            return
        }
        pausedBluetoothResume = false
        // Если датчик ответит не за 8 с, сервис поставит паузу и подскажет
        // выбрать датчик заново в списке.
        requestNotificationPermissionIfNeeded()
        MeasurementService.startBleAuto(this)
    }

    private fun savedBleAddress(): String? =
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(PREF_BLE_ADDRESS, null)
            ?.takeIf { it.isNotEmpty() }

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
        if (!savedAddress.isNullOrEmpty()) {
            // Подключаемся к последнему датчику в фоновом сервисе. Если он не
            // ответит за 8 с, сервис поставит паузу и подскажет выбрать датчик
            // заново в списке.
            requestNotificationPermissionIfNeeded()
            MeasurementService.startBleAuto(this)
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
                pausedBluetoothResume = false
                pendingBleForSwitch = false
                pendingSwitch = false
            }
            .setOnCancelListener {
                pausedBluetoothResume = false
                pendingBleForSwitch = false
                pendingSwitch = false
            }
            .show()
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
            .setOnCancelListener {
                pausedBluetoothResume = false
                pendingBleForSwitch = false
                pendingSwitch = false
            }
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            val entry = listAdapter.getItem(position) ?: return@setOnItemClickListener
            // В подписи адрес стоит последним токеном — по нему и ищем устройство.
            val address = entry.substringAfterLast(' ').trim()
            if (address != entry && address in found) {
                dialog.dismiss()
                val name = found[address] ?: address
                // Выбранный при идущем измерении датчик перехватывает его
                // (расстояние и позиция сохраняются); иначе запускаем с нуля.
                val switching = tracker?.state == TrackPositionTracker.State.RUNNING &&
                    pendingSwitch
                if (switching) {
                    pendingSwitch = false
                    connectBleSensor(address, name, switchRunning = true)
                } else {
                    connectBleSensor(address, name)
                }
            }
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

    private fun stepLengthMeters(): Double {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val meters = prefs.getFloat(PREF_STEP_METERS, 0f).toDouble()
        return if (meters > 0.0) meters else TrackGeometry.STEP_METERS
    }

    private fun loadDefaultSource(): SensorSource {
        val name = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(PREF_DEFAULT_SOURCE, null)
        return runCatching { SensorSource.valueOf(name ?: "") }.getOrDefault(SensorSource.STEP)
    }

    private fun saveDefaultSource(source: SensorSource) {
        defaultSource = source
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(PREF_DEFAULT_SOURCE, source.name)
            .commit()
    }

    private fun sourceTitle(source: SensorSource): String = getString(
        when (source) {
            SensorSource.STEP -> R.string.sensor_step_counter
            SensorSource.BLE -> R.string.sensor_ble_speed
        },
    )

    private fun showSettingsDialog() {
        val wheelMm = (wheelCircumferenceMeters() * 1000).toInt()
        val stepText = String.format(java.util.Locale.US, "%.2f", stepLengthMeters())
        val items = arrayOf(
            getString(R.string.settings_source_summary, sourceTitle(defaultSource)),
            getString(R.string.settings_wheel_summary, wheelMm),
            getString(R.string.settings_step_summary, stepText),
            getString(R.string.settings_reset_distance),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showSensorSettingsDialog()
                    1 -> showWheelSettingsDialog()
                    2 -> showStepLengthSettingsDialog()
                    3 -> resetDistance()
                }
            }
            .show()
    }

    /**
     * Выбор датчика по умолчанию и управление привязанным BLE-датчиком.
     *
     * Отдельный пункт выбора, потому что тестовое подключение к BLE-датчику
     * могло оставить сохранённое состояние измерения в PAUSED с источником
     * BLE — тогда «Старт» подхватит старый BLE-датчик вместо шагомера.
     */
    private fun showSensorSettingsDialog() {
        val sources = listOf(SensorSource.STEP, SensorSource.BLE)
        val items = sources.map { source ->
            if (source == defaultSource) "✓ ${sourceTitle(source)}" else sourceTitle(source)
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_sensor_title)
            .setItems(items) { _, which ->
                val chosen = sources[which]
                saveDefaultSource(chosen)
                // На паузе сбрасываем сохранённый прогресс: «Старт» запустит
                // выбранный датчик с начала.
                if (tracker?.state == TrackPositionTracker.State.PAUSED) {
                    tracker?.stop()
                    activeSource = chosen
                    MeasurementService.saveProgress(this, MeasurementProgress(source = chosen))
                    updateStartButton()
                    updatePointerFromTracker()
                    pointerView.clearPosition()
                }
                // Идёт движение: переводим его на выбранный датчик с
                // сохранением расстояния и позиции.
                if (tracker?.state == TrackPositionTracker.State.RUNNING) {
                    pendingSwitch = true
                }
                // Привязанный датчик показываем с возможностью отвязать, а
                // если датчик ещё не привязан — запускаем поиск. Выбранный
                // в поиске датчик продолжит идущее движение.
                if (chosen == SensorSource.BLE) {
                    if (savedBleAddress() != null) {
                        showBleDeviceDialog()
                    } else {
                        pausedBluetoothResume = false
                        startBleSwitchScan()
                    }
                } else if (pendingSwitch) {
                    pendingSwitch = false
                    if (tracker?.state == TrackPositionTracker.State.RUNNING) {
                        switchRunningSource(SensorSource.STEP)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Показывает привязанный BLE-датчик и позволяет его отвязать. */
    private fun showBleDeviceDialog() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val address = prefs.getString(PREF_BLE_ADDRESS, null).orEmpty()
        val name = prefs.getString(PREF_BLE_NAME, null).orEmpty()
        if (address.isEmpty()) {
            Toast.makeText(this, R.string.settings_ble_not_bound, Toast.LENGTH_SHORT).show()
            return
        }
        // Пока измерение идёт или на паузе, датчик нужен для продолжения —
        // отвязать его можно после сброса измерения.
        val canUnbind = tracker?.state == TrackPositionTracker.State.IDLE
        val message = getString(
            R.string.settings_ble_bound_message,
            name.ifEmpty { address },
            address,
        ) + if (canUnbind) "" else "\n\n" + getString(R.string.settings_ble_unbind_running)
        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.settings_ble_bound_title)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
        if (canUnbind) {
            builder.setNeutralButton(R.string.settings_ble_unbind) { _, _ ->
                prefs.edit()
                    .remove(PREF_BLE_ADDRESS)
                    .remove(PREF_BLE_NAME)
                    .commit()
                // Сохранённая пауза с BLE-источником не должна подхватывать
                // отвязанный датчик: сбрасываем её (отвязка доступна только в IDLE).
                tracker?.stop()
                activeSource = SensorSource.STEP
                MeasurementService.saveProgress(this, MeasurementProgress(source = SensorSource.STEP))
                updateStartButton()
                updatePointerFromTracker()
                pointerView.clearPosition()
                // При отвязке датчика возвращаемся к шагомеру, чтобы «Старт»
                // сразу запускал движение без поиска датчика.
                saveDefaultSource(SensorSource.STEP)
                Toast.makeText(this, R.string.settings_ble_unbound, Toast.LENGTH_SHORT).show()
            }
        }
        builder.setOnCancelListener { pausedBluetoothResume = false }
        builder.show()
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

    private fun connectBleSensor(address: String, name: String, switchRunning: Boolean = false) {
        Toast.makeText(this, R.string.sensor_ble_connecting, Toast.LENGTH_SHORT).show()
        requestNotificationPermissionIfNeeded()
        if (switchRunning) {
            MeasurementService.switchToBleDevice(this, address, name)
        } else {
            MeasurementService.startBleDevice(this, address, name)
        }
    }

    /**
     * Переводит идущее измерение на выбранный датчик (расстояние и позиция
     * сохраняются). Для BLE без привязанного датчика открываем поиск.
     */
    private fun switchRunningSource(source: SensorSource) {
        if (tracker?.state != TrackPositionTracker.State.RUNNING) return
        when (source) {
            SensorSource.STEP -> {
                val probe = StepSensorSource(this, stepLengthMeters()) { }
                if (!probe.available) {
                    Toast.makeText(this, R.string.sensor_no_step_counter, Toast.LENGTH_LONG).show()
                    return
                }
                MeasurementService.switchToStep(this)
            }
            SensorSource.BLE -> {
                val address = savedBleAddress()
                if (address.isNullOrEmpty()) {
                    startBleSwitchScan()
                } else {
                    requestNotificationPermissionIfNeeded()
                    MeasurementService.switchToBleAuto(this)
                }
            }
        }
    }

    /** Поиск BLE-датчика для перевода на него идущего измерения. */
    private fun startBleSwitchScan() {
        if (tracker?.state != TrackPositionTracker.State.RUNNING) return
        pendingSwitch = true
        // Разрешения/геолокацию проверяет onBleSourceChosen; после выдачи
        // разрешений он продолжит в scanBleForSwitch().
        pendingBleForSwitch = true
        onBleSourceChosen()
    }

    /** Идущее измерение переводим на BLE: сканируем, даже если датчик привязан. */
    private fun scanBleForSwitch() {
        if (tracker?.state != TrackPositionTracker.State.RUNNING) return
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Toast.makeText(this, R.string.sensor_no_ble_support, Toast.LENGTH_LONG).show()
            return
        }
        scanForCscDevices(adapter)
    }

    private fun startMeasurement(source: SensorSource) {
        if (currentTrack.isEmpty()) return
        requestNotificationPermissionIfNeeded()
        when (source) {
            SensorSource.STEP -> {
                // Проверяем наличие источника до запуска сервиса, чтобы сразу
                // показать сообщение, если шагомера и акселерометра нет.
                val probe = StepSensorSource(this, stepLengthMeters()) { }
                if (!probe.available) {
                    Toast.makeText(this, R.string.sensor_no_step_counter, Toast.LENGTH_LONG).show()
                    return
                }
                MeasurementService.startStep(this)
            }
            SensorSource.BLE -> {
                if (savedBleAddress() == null) {
                    onBleSourceChosen()
                } else {
                    MeasurementService.startBleAuto(this)
                }
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Сброс пройденного расстояния: данные датчиков обнуляются, указатель — в начало трека. */
    private fun resetDistance() {
        val t = tracker ?: return
        // Снимаем измерение (сервис/датчик останавливаются), обнуляем позицию
        // на треке и расстояние по датчикам; указатель возвращается в начало.
        MeasurementService.stop(this)
        t.stop()
        activeSource = SensorSource.STEP
        MeasurementService.saveProgress(this, MeasurementProgress())
        updateStartButton()
        updateDistanceText()
        updatePointerFromTracker()
        pointerView.clearPosition()
        // Показываем начало трека (только визуально, измерение не запускаем).
        if (currentTrack.isNotEmpty()) {
            map.controller.setCenter(GeoPoint(currentTrack.first().lat, currentTrack.first().lon))
        }
        Toast.makeText(this, R.string.settings_reset_done, Toast.LENGTH_SHORT).show()
    }

    private fun stopMeasurement() {
        MeasurementService.stop(this)
        tracker?.stop()
        activeSource = SensorSource.STEP
        MeasurementService.saveProgress(this, MeasurementProgress())
        updateStartButton()
        updateDistanceText()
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
        updateDistanceText()
    }

    /** Показывает пройденное расстояние под кнопкой настроек (только когда оно есть). */
    private fun updateDistanceText() {
        val t = tracker
        val show = gpxImported && t != null && t.state != TrackPositionTracker.State.IDLE
        distanceText.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
        if (show && t != null) {
            distanceText.text = DistanceFormat.format(t.sensorDistance)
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
        // Подтягиваем прогресс из сервиса (он мог идти в фоне) при каждом
        // возврате на передний план.
        if (restorePending && !serviceBound) {
            bindMeasurementService()
        }
    }

    override fun onPause() {
        // Измерение продолжает идти в фоне (MeasurementService); здесь только
        // останавливаем сканирование BLE и снимаем подписку на обновления.
        stopActiveScan()
        unbindMeasurementService()
        map.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        stopActiveScan()
        unbindMeasurementService()
        super.onDestroy()
    }

    private companion object {
        const val STATE_LAYER = "state_layer"
        const val PREFS_NAME = "turmaps_prefs"
        const val PREF_WHEEL_MM = "wheel_mm"
        const val PREF_STEP_METERS = "step_meters"
        const val PREF_DEFAULT_SOURCE = "default_source"
        const val PREF_BLE_ADDRESS = "ble_address"
        const val PREF_BLE_NAME = "ble_name"
        const val RECONNECT_FALLBACK_MS = 8_000L
        const val DEFAULT_ZOOM = 8.0
        const val TRACK_STROKE_DP = 4f
        const val TRACK_BOUNDING_PADDING_PX = 64
        val DEFAULT_CENTER = GeoPoint(44.95, 34.10)
    }
}
