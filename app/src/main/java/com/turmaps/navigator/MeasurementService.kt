package com.turmaps.navigator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Фоновый Foreground-сервис измерения по треку.
 *
 * Держит датчик (шагомер или BLE CSC) и прогресс ([MeasurementProgress]) в
 * памяти процесса, пока измерение не остановлено. Постоянное уведомление с
 * `foregroundServiceType="connectedDevice|health"` не даёт системе убить
 * сервис, когда приложение свёрнуто, — пройденное продолжает считаться.
 * Тип для `startForeground` выбирается по источнику ([foregroundServiceTypeFor]):
 * шагомер/акселерометр — `health`, BLE — `connectedDevice` (на Android 14+
 * у каждого типа свои предпосылки запуска).
 *
 * Activity подключается к сервису через [Listener], чтобы отображать
 * указатель; сам сервис от Activity не зависит. Прогресс дублируется в
 * SharedPreferences, чтобы пережить перезапуск процесса.
 */
class MeasurementService : Service() {

    /** Слушатель изменений прогресса (Activity). Вызывается на главном потоке. */
    interface Listener {
        fun onProgressChanged(
            distance: Double,
            state: TrackPositionTracker.State,
            source: SensorSource,
            sensorDistance: Double,
        )

        /** Короткое сообщение (тост/уведомление), которое сервис хочет показать. */
        fun onMessage(text: String) {}
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeSensor: DistanceSensor? = null
    private var currentTracker: TrackPositionTracker? = null
    private var progress = MeasurementProgress()
    private var track: List<GpxPoint> = emptyList()
    private var listener: Listener? = null
    private var foregroundStarted = false
    private var bleConnected = false
    private var bleWatchdog: Runnable? = null
    private var lastNotificationAt = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    private val binder = LocalBinder()

    inner class LocalBinder : android.os.Binder() {
        fun getService(): MeasurementService = this@MeasurementService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            null -> stopAndFinish()
            ACTION_START_STEP -> startStep()
            ACTION_SWITCH_STEP -> switchRunningSource(SensorSource.STEP)
            ACTION_START_BLE_AUTO -> startBleAuto()
            ACTION_SWITCH_BLE_AUTO -> switchRunningSource(SensorSource.BLE)
            ACTION_START_BLE_DEVICE -> {
                val address = intent.getStringExtra(EXTRA_ADDRESS)
                val name = intent.getStringExtra(EXTRA_NAME) ?: address
                if (!address.isNullOrEmpty()) startBleDevice(address, name ?: address)
            }
            ACTION_SWITCH_BLE_DEVICE -> {
                val address = intent.getStringExtra(EXTRA_ADDRESS)
                val name = intent.getStringExtra(EXTRA_NAME) ?: address
                if (!address.isNullOrEmpty()) {
                    switchRunningSource(SensorSource.BLE, address, name ?: address)
                }
            }
            ACTION_PAUSE -> pause()
            ACTION_RESUME -> resume()
            ACTION_STOP -> stopAndFinish()
            ACTION_MOVE_TO -> {
                val distance = intent.getDoubleExtra(EXTRA_DISTANCE, Double.NaN)
                if (distance.isFinite()) movePointerTo(distance)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseSensor()
        releaseWakeLock()
        listener = null
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Подключение Activity
    // ------------------------------------------------------------------

    fun setListener(l: Listener?) {
        listener = l
        if (l != null) {
            if (currentTracker == null) fetchProgress()
            l.onProgressChanged(progress.distance, progress.state, progress.source, progress.sensorDistance)
        }
    }

    /** Текущий прогресс (копия). */
    fun currentProgress(): MeasurementProgress = progress

    // ------------------------------------------------------------------
    // Запуск/пауза/возобновление/стоп
    // ------------------------------------------------------------------

    private fun ensureTracker() {
        if (currentTracker == null && track.isNotEmpty()) {
            currentTracker = TrackPositionTracker(track)
        }
    }

    private fun startStep() {
        if (!loadTrackIfNeeded()) {
            stopAndFinish()
            return
        }
        // Идущее измерение на BLE перехватываем шагомером с сохранением
        // расстояния, если выбрали шагомер.
        val running = currentTracker
        if (running?.state == TrackPositionTracker.State.RUNNING) {
            switchToStep(running)
            return
        }
        stopActiveSensor()
        ensureTracker()
        val t = currentTracker ?: return
        t.start()
        progress = progress.copy(
            distance = 0.0,
            state = TrackPositionTracker.State.RUNNING,
            source = SensorSource.STEP,
        )
        val step = createStepSensor(notifyFallback = true) ?: run {
            t.stop()
            progress = progress.copy(state = TrackPositionTracker.State.IDLE)
            persist()
            listener?.onProgressChanged(0.0, TrackPositionTracker.State.IDLE, progress.source, 0.0)
            stopSelf()
            return
        }
        activeSensor = step
        step.start()
        enterForeground()
        acquireWakeLock()
        dispatchProgress()
        persist()
    }

    /** Создаёт шагомер; null — если ни шагомера, ни акселерометра нет. */
    private fun createStepSensor(notifyFallback: Boolean): StepSensorSource? {
        val step = StepSensorSource(this, stepLengthMeters()) { delta -> onDistance(delta) }
        if (!step.available) {
            notifyMessage(getString(R.string.sensor_no_step_counter))
            return null
        }
        if (notifyFallback && step.isUsingAccelerometer()) {
            notifyMessage(getString(R.string.sensor_accelerometer_fallback))
        }
        return step
    }

    private fun startBleAuto() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val address = prefs.getString(PREF_BLE_ADDRESS, null)
        val name = prefs.getString(PREF_BLE_NAME, address)
        if (address.isNullOrEmpty()) {
            stopAndFinish()
            return
        }
        startBleDevice(address, name ?: address)
    }

    private fun startBleDevice(address: String, name: String) {
        if (!loadTrackIfNeeded()) {
            stopAndFinish()
            return
        }
        // Если измерение уже идёт, выбранный датчик перехватывает его с
        // сохранением расстояния, а не запускает отсчёт с нуля.
        val running = currentTracker
        if (running?.state == TrackPositionTracker.State.RUNNING) {
            switchToBleDevice(running, address, name)
            return
        }
        stopActiveSensor()
        releaseWakeLock()
        ensureTracker()
        val t = currentTracker ?: return
        t.start()
        progress = progress.copy(
            distance = 0.0,
            state = TrackPositionTracker.State.RUNNING,
            source = SensorSource.BLE,
            sensorDistance = 0.0,
        )
        rememberBleDevice(address, name)
        val sensor = createBleSensor(address, name, notifyDisconnect = true)
        if (sensor == null) {
            // BLE не поддерживается: возвращаем IDLE, не трогая source
            // (повторный вызов stopAndFinish перетёр бы его на дефолтный).
            t.stop()
            progress = progress.copy(state = TrackPositionTracker.State.IDLE)
            persist()
            dispatchProgress()
            stopForegroundCompat()
            stopSelf()
            return
        }
        sensor.start()
        enterForeground()
        dispatchProgress()
        persist()
    }

    /**
     * Перевод идущего измерения на другой датчик без сброса расстояния:
     * прежний источник останавливается, позиция/расстояние сохраняются,
     * запускается новый. Если измерения нет (IDLE/PAUSED) — просто запуск
     * выбранного источника через [startStep]/[startBleDevice].
     */
    private fun switchRunningSource(source: SensorSource, address: String? = null, name: String? = null) {
        if (!restoreIfNeeded()) return
        val t = currentTracker ?: return
        if (t.state != TrackPositionTracker.State.RUNNING) {
            when (source) {
                SensorSource.STEP -> startStep()
                SensorSource.BLE -> if (address != null) startBleDevice(address, name ?: address) else startBleAuto()
            }
            return
        }
        when (source) {
            SensorSource.STEP -> if (progress.source != SensorSource.STEP) switchToStep(t)
            SensorSource.BLE -> {
                val addr = address ?: savedBleAddress()
                if (!addr.isNullOrEmpty()) {
                    // Уже идёт на сам этот датчик — ничего не переподключаем.
                    val sameBle = progress.source == SensorSource.BLE &&
                        activeSensor is BleCscSensor &&
                        addr.equals(savedBleAddress(), ignoreCase = true)
                    if (!sameBle) switchToBleDevice(t, addr, name ?: addr)
                }
            }
        }
    }

    private fun savedBleAddress(): String? =
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(PREF_BLE_ADDRESS, null)
            ?.takeIf { it.isNotEmpty() }

    private fun switchToStep(t: TrackPositionTracker) {
        releaseSensor()
        releaseWakeLock()
        val step = createStepSensor(notifyFallback = true)
        if (step == null) {
            pauseInternal()
            dispatchProgress()
            return
        }
        activeSensor = step
        progress = progress.copy(
            distance = t.distance,
            state = TrackPositionTracker.State.RUNNING,
            source = SensorSource.STEP,
            sensorDistance = t.sensorDistance,
        )
        persist()
        step.start()
        // Тип foreground-сервиса зависит от источника: пересоздаём уведомление.
        stopForegroundCompat()
        enterForeground()
        acquireWakeLock()
        dispatchProgress()
    }

    private fun switchToBleDevice(t: TrackPositionTracker, address: String, name: String) {
        // Сначала останавливаем прежний датчик, чтобы его приращения не
        // попали в трек, пока подключаемся к новому.
        releaseSensor()
        releaseWakeLock()
        progress = progress.copy(
            distance = t.distance,
            state = TrackPositionTracker.State.RUNNING,
            source = SensorSource.BLE,
            sensorDistance = t.sensorDistance,
        )
        persist()
        dispatchProgress()
        // Запоминаем датчик до connect(): «Продолжить»/автоподключение
        // должны взять именно его.
        rememberBleDevice(address, name)
        val sensor = createBleSensor(address, name, notifyDisconnect = true)
        if (sensor == null) {
            pauseInternal()
            return
        }
        sensor.start()
        stopForegroundCompat()
        enterForeground()
        dispatchProgress()
    }

    private fun pause() {
        // Если сервис пересоздан после паузы, трекера в памяти нет —
        // поднимаем сохранённое состояние, чтобы «Пауза» не терялась.
        if (currentTracker == null) restoreIfNeeded()
        pauseInternal()
    }

    private fun pauseInternal() {
        val t = currentTracker ?: return
        if (t.state != TrackPositionTracker.State.RUNNING) return
        t.pause()
        // Останавливаем сам датчик, а не только помечаем трекер: иначе
        // на паузе приращения могли бы продолжаться в фоне.
        releaseSensor()
        progress = progress.copy(distance = t.distance, state = t.state, sensorDistance = t.sensorDistance)
        persist()
        dispatchProgress()
        // На паузе сервис можно остановить: состояние сохранено и будет
        // восстановлено при возврате/возобновлении.
        releaseWakeLock()
        stopForegroundCompat()
        stopSelf()
    }

    private fun resume() {
        if (currentTracker == null && !restoreIfNeeded()) {
            stopForegroundCompat()
            stopSelf()
            return
        }
        val t = currentTracker ?: return
        if (t.state != TrackPositionTracker.State.PAUSED) return
        val wasBle = progress.source == SensorSource.BLE
        val bleAddress = if (wasBle) {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(PREF_BLE_ADDRESS, null)
        } else {
            null
        }
        // BLE без привязанного датчика продолжить нельзя — подсказываем
        // выбрать датчик и не даём «Продолжить» молча перейти на шагомер.
        if (wasBle && bleAddress.isNullOrEmpty()) {
            progress = progress.copy(state = TrackPositionTracker.State.PAUSED, source = SensorSource.STEP)
            persist()
            dispatchProgress()
            notifyMessage(getString(R.string.sensor_ble_reconnect_hint))
            return
        }
        // Для BLE с привязанным датчиком переподключаемся заново: старое
        // соединение могло остаться от прежнего датчика/запуска.
        if (wasBle) {
            releaseSensor()
        }
        progress = progress.copy(
            distance = t.distance,
            state = TrackPositionTracker.State.RUNNING,
            sensorDistance = t.sensorDistance,
        )
        enterForeground()
        ensureSensor()
        val sensor = activeSensor
        if (sensor == null) {
            progress = progress.copy(state = TrackPositionTracker.State.PAUSED)
            persist()
            dispatchProgress()
            notifyMessage(
                getString(
                    if (wasBle) R.string.sensor_ble_reconnect_hint
                    else R.string.sensor_no_step_counter,
                ),
            )
            stopForegroundCompat()
            stopSelf()
            return
        }
        t.resume()
        progress = progress.copy(distance = t.distance, state = t.state, sensorDistance = t.sensorDistance)
        // Шагомер уже запущен в ensureSensor(); для BLE сбрасываем базу
        // оборотов, чтобы пройденное за паузу не попало в трек.
        if (sensor is BleCscSensor) {
            bleConnected = false
            sensor.start()
        }
        acquireWakeLock()
        dispatchProgress()
        persist()
    }

    /**
     * Синхронизирует прогресс между сервисом и SharedPreferences. Вызывается
     * Activity после [onCreate] (сервис в том же процессе — простой доступ),
     * чтобы получить актуальное состояние и показать его.
     */
    fun fetchProgress(): MeasurementProgress {
        if (currentTracker == null) {
            val saved = MeasurementProgress.fromJson(
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(PREF_MEASUREMENT, null),
            )
            // «RUNNING» в prefs после перезапуска процесса означает, что датчик
            // вместе с процессом пропал: показываем паузу, чтобы пользователь
            // сам решил, продолжать ли с сохранённого места.
            progress = if (saved.state == TrackPositionTracker.State.RUNNING) {
                saved.copy(state = TrackPositionTracker.State.PAUSED)
            } else {
                saved
            }
        }
        return progress
    }


    /**
     * Создаёт датчик по типу источника ([source], по умолчанию текущий), если
     * его ещё нет в памяти, и запускает его (подписка на сенсор/анонсы GATT).
     * Тип foreground-уведомления соответствует источнику.
     */
    private fun ensureSensor(source: SensorSource = progress.source) {
        if (activeSensor != null) return
        when (source) {
            SensorSource.STEP -> {
                val step = StepSensorSource(this, stepLengthMeters()) { delta -> onDistance(delta) }
                if (step.available) {
                    activeSensor = step
                    step.start()
                }
                // Тип foreground зависит от источника: уведомление
                // пересоздаём под новый тип.
                if (foregroundStarted) {
                    stopForegroundCompat()
                    enterForeground()
                }
            }
            SensorSource.BLE -> {
                val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                val address = prefs.getString(PREF_BLE_ADDRESS, null) ?: return
                val name = prefs.getString(PREF_BLE_NAME, address) ?: address
                createBleSensor(address, name)
            }
        }
    }

    /**
     * Создаёт и подключает BLE-датчик; null — если BLE не поддерживается.
     * [notifyDisconnect] — сообщать о потере связи (только для активного BLE).
     */
    private fun createBleSensor(
        address: String,
        name: String,
        notifyDisconnect: Boolean = false,
    ): BleCscSensor? {
        // Сбрасываем возможное старое BLE-соединение прошлого запуска.
        stopActiveSensor()
        val sensor = BleCscSensor(
            context = this,
            wheelCircumferenceMeters = wheelCircumferenceMeters(),
            onDistance = { delta -> onDistance(delta) },
            onConnected = { connectedName ->
                rememberBleDevice(address, connectedName)
                bleConnected = true
                updateNotification()
            },
            onDisconnected = {
                if (notifyDisconnect && progress.state == TrackPositionTracker.State.RUNNING) {
                    notifyMessage(getString(R.string.sensor_ble_reconnecting))
                    updateNotification()
                }
            },
            onError = { },
            onReconnectFailed = {
                if (progress.state == TrackPositionTracker.State.RUNNING &&
                    progress.source == SensorSource.BLE &&
                    activeSensor is BleCscSensor
                ) {
                    notifyMessage(getString(R.string.sensor_ble_error))
                    pauseInternal()
                }
            },
        )
        if (!sensor.supported) {
            notifyMessage(getString(R.string.sensor_no_ble_support))
            return null
        }
        activeSensor = sensor
        sensor.connect(address, name)
        return sensor
    }

    /**
     * Переносит указатель на позицию [distance] (метры от начала трека) во
     * время измерения. Дальнейшие приращения датчиков продолжаются от этой
     * позиции; расстояние по датчикам сохраняется. Если сервис ещё не держит
     * трек (только что пересоздан после поворота), он восстанавливается с
     * текущей позиции из SharedPreferences.
     */
    private fun movePointerTo(distance: Double) {
        if (!restoreIfNeeded()) return
        ensureTracker()
        // На паузе трекер не пересоздаём (stop при паузе его оставил), но
        // если его всё же нет — идти некуда. В IDLE перенос игнорируем.
        val t = currentTracker ?: return
        if (t.state == TrackPositionTracker.State.IDLE) return
        t.moveToDistance(distance, t.sensorDistance)
        progress = progress.copy(distance = t.distance, sensorDistance = t.sensorDistance)
        persist()
        dispatchProgress()
    }

    private fun stopAndFinish() {
        stopActiveSensor()
        releaseWakeLock()
        currentTracker?.stop()
        progress = progress.copy(distance = 0.0, state = TrackPositionTracker.State.IDLE, sensorDistance = 0.0)
        persist()
        dispatchProgress()
        stopForegroundCompat()
        stopSelf()
    }

    // ------------------------------------------------------------------
    // Сенсор
    // ------------------------------------------------------------------

    private fun onDistance(deltaMeters: Double) {
        mainHandler.post {
            val t = currentTracker ?: return@post
            if (t.state != TrackPositionTracker.State.RUNNING) return@post
            t.addDistance(deltaMeters)
            progress = progress.copy(distance = t.distance, state = t.state, sensorDistance = t.sensorDistance)
            listener?.onProgressChanged(t.distance, t.state, progress.source, t.sensorDistance)
            persist()
            // Уведомление обновляем не чаще раза в секунду (шаги приходят
            // часто, а перерисовка шторки на каждый шаг не нужна).
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastNotificationAt >= NOTIFICATION_THROTTLE_MS) {
                lastNotificationAt = now
                updateNotification()
            }
        }
    }

    private fun releaseSensor() {
        val sensor = activeSensor
        activeSensor = null
        bleConnected = false
        bleWatchdog?.let { mainHandler.removeCallbacks(it) }
        bleWatchdog = null
        if (sensor is BleCscSensor) {
            sensor.disconnect()
        } else {
            sensor?.stop()
        }
    }

    private fun stopActiveSensor() {
        releaseSensor()
    }

    /**
     * Держит CPU awake, пока измерение идёт по шагомеру/акселерометру. Без
     * PARTIAL_WAKE_LOCK при выключенном экране система уходит в suspend,
     * а non-wake-up акселерометр (и, на части устройств, аппаратный шагомер)
     * перестаёт присылать события. Для BLE блокировка не нужна: BLE-стек
     * сам держит устройство проснувшимся на время событий.
     */
    private fun acquireWakeLock() {
        if (progress.state != TrackPositionTracker.State.RUNNING) return
        if (progress.source != SensorSource.STEP) return
        val existing = wakeLock
        if (existing != null && existing.isHeld) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
        }
        try {
            lock.acquire()
            wakeLock = lock
        } catch (_: RuntimeException) {
            // Нет разрешения WAKE_LOCK или система не дала блокировку —
            // измерение продолжится, но в suspend события шагомера могут теряться.
        }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        wakeLock = null
        try {
            if (lock.isHeld) lock.release()
        } catch (_: RuntimeException) {
        }
    }

    // ------------------------------------------------------------------
    // Трек и настройки
    // ------------------------------------------------------------------

    private fun loadTrackIfNeeded(): Boolean {
        if (track.isNotEmpty()) return true
        val data = GpxStore(this).load() ?: return false
        if (data.track.isEmpty()) return false
        track = data.track
        return true
    }

    /** Восстанавливает прогресс из SharedPreferences (если процесс был убит). */
    private fun restoreIfNeeded(): Boolean {
        if (currentTracker != null) return true
        if (!loadTrackIfNeeded()) return false
        val saved = MeasurementProgress.fromJson(
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(PREF_MEASUREMENT, null),
        )
        if (saved.state == TrackPositionTracker.State.IDLE) return false
        // «RUNNING» в prefs после перезапуска процесса означает, что датчик
        // вместе с процессом пропал: восстанавливаем как паузу, иначе
        // resume() увидит RUNNING и не запустит датчик/foreground.
        val state = if (saved.state == TrackPositionTracker.State.RUNNING) {
            TrackPositionTracker.State.PAUSED
        } else {
            saved.state
        }
        progress = saved.copy(state = state)
        val t = TrackPositionTracker(track)
        t.restore(saved.distance, state, saved.sensorDistance)
        currentTracker = t
        return true
    }

    private fun persist() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(PREF_MEASUREMENT, progress.toJson())
            .apply()
    }

    private fun dispatchProgress() {
        listener?.onProgressChanged(progress.distance, progress.state, progress.source, progress.sensorDistance)
        updateNotification()
    }

    private fun rememberBleDevice(address: String, name: String) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(PREF_BLE_ADDRESS, address)
            .putString(PREF_BLE_NAME, name)
            .apply()
    }

    private fun wheelCircumferenceMeters(): Double {
        val mm = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getInt(PREF_WHEEL_MM, 0)
        return if (mm > 0) mm / 1000.0 else TrackGeometry.WHEEL_CIRCUMFERENCE_METERS
    }

    private fun stepLengthMeters(): Double {
        val meters = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getFloat(PREF_STEP_METERS, 0f).toDouble()
        return if (meters > 0.0) meters else TrackGeometry.STEP_METERS
    }

    // ------------------------------------------------------------------
    // Уведомление
    // ------------------------------------------------------------------

    private fun enterForeground() {
        createChannel()
        val notification = buildNotification()
        val type = foregroundServiceTypeFor(progress.source)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, type)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundStarted = true
        } catch (_: RuntimeException) {
            // Не удалось стать foreground-сервисом: без уведомления Android 9+
            // перестаёт выдавать события сенсоров в фоне, поэтому сообщаем
            // пользователю, а не делаем вид, что измерение идёт в фоне.
            foregroundStarted = false
            notifyMessage(getString(R.string.notification_foreground_failed))
        }
    }

    /**
     * Тип foreground-сервиса по источнику движения: для шагомера/акселерометра
     * — health (требование Android 14+ для фитнес-трекинга), для BLE-датчика —
     * connectedDevice (взаимодействие с внешним устройством по Bluetooth).
     */
    private fun foregroundServiceTypeFor(source: SensorSource): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        return when (source) {
            SensorSource.STEP -> ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
            SensorSource.BLE -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Throwable) {
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            pendingFlags(0),
        )
        val stateText = getString(
            when (progress.state) {
                TrackPositionTracker.State.RUNNING -> R.string.notification_running
                TrackPositionTracker.State.PAUSED -> R.string.notification_paused
                TrackPositionTracker.State.IDLE -> R.string.notification_idle
            },
        )
        val text = getString(
            R.string.notification_distance,
            String.format(java.util.Locale.US, "%.1f", progress.sensorDistance),
            stateText,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        when (progress.state) {
            TrackPositionTracker.State.RUNNING -> builder.addAction(
                0,
                getString(R.string.notification_action_pause),
                servicePendingIntent(ACTION_PAUSE, 101),
            )
            TrackPositionTracker.State.PAUSED -> {
                builder.addAction(
                    0,
                    getString(R.string.notification_action_resume),
                    servicePendingIntent(ACTION_RESUME, 102),
                )
                builder.addAction(
                    0,
                    getString(R.string.notification_action_stop),
                    servicePendingIntent(ACTION_STOP, 103),
                )
            }
            TrackPositionTracker.State.IDLE -> Unit
        }
        return builder.build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, MeasurementService::class.java).setAction(action)
        return PendingIntent.getService(this, requestCode, intent, pendingFlags(requestCode))
    }

    private fun pendingFlags(requestCode: Int): Int {
        val immutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE
        } else {
            0
        }
        return PendingIntent.FLAG_UPDATE_CURRENT or immutable
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun stopForegroundCompat() {
        if (!foregroundStarted) return
        foregroundStarted = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    /** Короткое уведомление-ошибка/подсказка. */
    private fun notifyMessage(message: String) {
        val l = listener
        if (l != null) {
            l.onMessage(message)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        createChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(this).notify(MESSAGE_NOTIFICATION_ID, notification)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------
    // Запуск из Activity
    // ------------------------------------------------------------------

    companion object {
        const val ACTION_START_STEP = "com.turmaps.navigator.action.START_STEP"
        const val ACTION_START_BLE_AUTO = "com.turmaps.navigator.action.START_BLE_AUTO"
        const val ACTION_START_BLE_DEVICE = "com.turmaps.navigator.action.START_BLE_DEVICE"
        const val ACTION_SWITCH_STEP = "com.turmaps.navigator.action.SWITCH_STEP"
        const val ACTION_SWITCH_BLE_AUTO = "com.turmaps.navigator.action.SWITCH_BLE_AUTO"
        const val ACTION_SWITCH_BLE_DEVICE = "com.turmaps.navigator.action.SWITCH_BLE_DEVICE"
        const val ACTION_PAUSE = "com.turmaps.navigator.action.PAUSE"
        const val ACTION_RESUME = "com.turmaps.navigator.action.RESUME"
        const val ACTION_STOP = "com.turmaps.navigator.action.STOP"
        const val ACTION_MOVE_TO = "com.turmaps.navigator.action.MOVE_TO"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_NAME = "name"
        const val EXTRA_DISTANCE = "distance"

        const val PREFS_NAME = "turmaps_prefs"
        const val PREF_MEASUREMENT = "measurement"
        const val PREF_WHEEL_MM = "wheel_mm"
        const val PREF_STEP_METERS = "step_meters"
        const val PREF_BLE_ADDRESS = "ble_address"
        const val PREF_BLE_NAME = "ble_name"

        const val CHANNEL_ID = "measurement"
        const val NOTIFICATION_ID = 1001
        const val MESSAGE_NOTIFICATION_ID = 1002
        private const val NOTIFICATION_THROTTLE_MS = 1000L
        private const val RECONNECT_FALLBACK_MS = 8_000L
        private const val WAKE_LOCK_TAG = "turmaps:measurement"

        /** Запускает действие сервиса (foreground на API 26+). */
        fun sendAction(context: Context, intent: Intent) {
            intent.setClass(context, MeasurementService::class.java)
            // PAUSE/STOP не переводят сервис в foreground: для них нельзя
            // использовать startForegroundService (система требует
            // startForeground за 5 с и убивает приложение).
            val needsForeground = intent.action == ACTION_START_STEP ||
                intent.action == ACTION_START_BLE_AUTO ||
                intent.action == ACTION_START_BLE_DEVICE ||
                intent.action == ACTION_SWITCH_STEP ||
                intent.action == ACTION_SWITCH_BLE_AUTO ||
                intent.action == ACTION_SWITCH_BLE_DEVICE ||
                intent.action == ACTION_RESUME
            try {
                if (needsForeground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Throwable) {
                // Например, запрет фонового запуска (Android 12+), если сервис
                // уже не жив; состояние в prefs осталось в паузе — повторить
                // можно из приложения (оно на переднем плане).
            }
        }

        fun startStep(context: Context) {
            sendAction(context, Intent().setAction(ACTION_START_STEP))
        }

        fun startBleAuto(context: Context) {
            sendAction(context, Intent().setAction(ACTION_START_BLE_AUTO))
        }

        fun startBleDevice(context: Context, address: String, name: String) {
            sendAction(
                context,
                Intent().setAction(ACTION_START_BLE_DEVICE)
                    .putExtra(EXTRA_ADDRESS, address)
                    .putExtra(EXTRA_NAME, name),
            )
        }

        /** Переводит идущее измерение на шагомер (расстояние сохраняется). */
        fun switchToStep(context: Context) {
            sendAction(context, Intent().setAction(ACTION_SWITCH_STEP))
        }

        /** Переводит идущее измерение на привязанный BLE-датчик. */
        fun switchToBleAuto(context: Context) {
            sendAction(context, Intent().setAction(ACTION_SWITCH_BLE_AUTO))
        }

        /** Переводит идущее измерение на BLE-датчик [address]. */
        fun switchToBleDevice(context: Context, address: String, name: String) {
            sendAction(
                context,
                Intent().setAction(ACTION_SWITCH_BLE_DEVICE)
                    .putExtra(EXTRA_ADDRESS, address)
                    .putExtra(EXTRA_NAME, name),
            )
        }

        fun pause(context: Context) {
            sendAction(context, Intent().setAction(ACTION_PAUSE))
        }

        fun resume(context: Context) {
            sendAction(context, Intent().setAction(ACTION_RESUME))
        }

        fun stop(context: Context) {
            sendAction(context, Intent().setAction(ACTION_STOP))
        }

        /** Перенос указателя на [distance] метров от начала трека. */
        fun moveTo(context: Context, distance: Double) {
            sendAction(
                context,
                Intent().setAction(ACTION_MOVE_TO).putExtra(EXTRA_DISTANCE, distance),
            )
        }

        fun savedProgress(context: Context): MeasurementProgress =
            MeasurementProgress.fromJson(
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(PREF_MEASUREMENT, null),
            )

        fun saveProgress(context: Context, progress: MeasurementProgress) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(PREF_MEASUREMENT, progress.toJson())
                .apply()
        }
    }
}
