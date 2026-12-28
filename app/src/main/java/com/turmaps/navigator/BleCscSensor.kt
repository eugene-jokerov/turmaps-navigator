package com.turmaps.navigator

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.UUID

/**
 * BLE-датчик скорости велосипеда по стандартному профилю Cycling Speed and
 * Cadence (CSC Service 0x1816, CSC Measurement 0x2A5B).
 *
 * Разбирает поле Wheel Revolution Data (cumulative revolutions + last wheel
 * event time) и каждое изменение числа оборотов переводит в расстояние:
 * оборот × [wheelCircumferenceMeters].
 *
 * Поддерживает переподключение при обрыве связи и реконнект при первой
 * попытке подключения к известному датчику.
 */
@SuppressLint("MissingPermission")
class BleCscSensor(
    context: Context,
    private val wheelCircumferenceMeters: Double = TrackGeometry.WHEEL_CIRCUMFERENCE_METERS,
    private val onDistance: (Double) -> Unit,
    private val onConnected: (name: String) -> Unit,
    private val onDisconnected: () -> Unit,
    private val onError: () -> Unit,
    private val onReconnectFailed: () -> Unit = {},
) : DistanceSensor {

    private val appContext = context.applicationContext
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? = bluetoothManager?.adapter

    /** BluetoothLE поддерживается на устройстве. */
    val supported: Boolean
        get() = adapter != null

    /** Bluetooth включён. */
    fun isEnabled(): Boolean = adapter?.isEnabled == true

    private var gatt: BluetoothGatt? = null
    private var connectedName: String = ""
    private var connectedAddress: String = ""
    private var previousRevolutions: Long? = null
    private var active: Boolean = false
    private var connected: Boolean = false
    private var reconnectAttempts: Int = 0
    private var reconnectScheduled: Boolean = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingDistances = ArrayDeque<Double>()

    private val reconnectRunnable = Runnable {
        reconnectScheduled = false
        val address = connectedAddress
        if (address.isNotEmpty() && active && !connected) {
            if (reconnectAttempts > MAX_RECONNECT_ATTEMPTS) {
                active = false
                onReconnectFailed()
                return@Runnable
            }
            openConnection(address)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            mainHandler.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    connected = true
                    reconnectAttempts = 0
                    g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val wasConnected = connected
                    connected = false
                    closeGatt()
                    onDisconnected()
                    if (wasConnected && active) {
                        scheduleReconnect()
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failAndDisconnect()
                return
            }
            val measurement = g.getService(CSC_SERVICE_UUID)
                ?.getCharacteristic(CSC_MEASUREMENT_UUID)
            if (measurement == null) {
                failAndDisconnect()
                return
            }
            g.setCharacteristicNotification(measurement, true)
            val descriptor = measurement.getDescriptor(CCCD_UUID)
            if (descriptor != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(descriptor)
                }
            }
            mainHandler.post { onConnected(connectedName) }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            handleMeasurement(value)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            handleMeasurement(value)
        }
    }

    private fun failAndDisconnect() {
        mainHandler.post {
            closeGatt()
            onError()
            onDisconnected()
        }
    }

    /** Принудительно разорвать связь и отменить переподключение. */
    fun disconnect() {
        active = false
        connected = false
        reconnectScheduled = false
        mainHandler.removeCallbacks(reconnectRunnable)
        closeGatt()
    }

    /** Подключается к BLE-устройству по адресу [address]. */
    fun connect(address: String, name: String) {
        connectedAddress = address
        connectedName = name
        previousRevolutions = null
        connected = false
        active = true
        reconnectAttempts = 0
        reconnectScheduled = false
        mainHandler.removeCallbacks(reconnectRunnable)
        closeGatt()
        openConnection(address)
    }

    private fun openConnection(address: String) {
        val bluetoothAdapter = adapter ?: return
        val device = bluetoothAdapter.getRemoteDevice(address)
        gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    /** Плановая попытка переподключения (с нарастающей задержкой). */
    private fun scheduleReconnect() {
        if (reconnectScheduled) return
        reconnectAttempts++
        if (reconnectAttempts > MAX_RECONNECT_ATTEMPTS) {
            active = false
            onReconnectFailed()
            return
        }
        reconnectScheduled = true
        val delay = (RECONNECT_BASE_DELAY_MS * reconnectAttempts).coerceAtMost(RECONNECT_MAX_DELAY_MS)
        mainHandler.postDelayed(reconnectRunnable, delay)
    }

    override fun start() {
        active = true
        mainHandler.post {
            if (active) flushPending()
        }
        if (!connected && connectedAddress.isNotEmpty() && !reconnectScheduled) {
            openConnection(connectedAddress)
        }
    }

    override fun stop() {
        // На паузе подписку на уведомления не снимаем, чтобы соединение не
        // разрывалось: просто копим приращения, пока измерение не возобновят.
        active = false
    }

    private fun closeGatt() {
        val current = gatt ?: return
        gatt = null
        try {
            current.disconnect()
        } catch (_: Throwable) {
        }
        try {
            current.close()
        } catch (_: Throwable) {
        }
    }

    /**
     * Разбор CSC Measurement (0x2A5B):
     *   flags (1 байт)
     *   если flags & 1 (Wheel Revolution Data):
     *       Cumulative Wheel Revolutions (uint32 LE)
     *       Last Wheel Event Time (uint16, 1/1024 c)
     * Расстояние считаем только по увеличению счётчика оборотов.
     */
    private fun handleMeasurement(value: ByteArray) {
        if (value.isEmpty()) return
        val flags = value[0].toInt() and 0xFF
        if (flags and FLAG_WHEEL_REVOLUTION_DATA == 0) return
        if (value.size < 7) return
        val revolutions = readUInt32LE(value, 1)
        val previous = previousRevolutions
        previousRevolutions = revolutions
        if (previous == null) return
        if (revolutions <= previous) return
        val meters = (revolutions - previous).toDouble() * wheelCircumferenceMeters
        mainHandler.post {
            if (active) {
                flushPending()
                onDistance(meters)
            } else {
                pendingDistances.addLast(meters)
            }
        }
    }

    private fun flushPending() {
        while (pendingDistances.isNotEmpty()) {
            onDistance(pendingDistances.removeFirst())
        }
    }

    private fun readUInt32LE(value: ByteArray, offset: Int): Long {
        return (value[offset].toLong() and 0xFF) or
            ((value[offset + 1].toLong() and 0xFF) shl 8) or
            ((value[offset + 2].toLong() and 0xFF) shl 16) or
            ((value[offset + 3].toLong() and 0xFF) shl 24)
    }

    companion object {
        val CSC_SERVICE_UUID: UUID = UUID.fromString("00001816-0000-1000-8000-00805f9b34fb")
        val CSC_MEASUREMENT_UUID: UUID = UUID.fromString("00002a5b-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val FLAG_WHEEL_REVOLUTION_DATA = 1
        private const val RECONNECT_BASE_DELAY_MS = 2_000L
        private const val RECONNECT_MAX_DELAY_MS = 15_000L
        private const val MAX_RECONNECT_ATTEMPTS = 8

        /** Разобрать CSC Measurement; вернуть приращение оборотов или 0. */
        fun parseWheelRevolutionsDelta(
            flags: Int,
            previousRevolutions: Long?,
            revolutions: Long,
        ): Long {
            if (flags and FLAG_WHEEL_REVOLUTION_DATA == 0) return 0
            if (previousRevolutions == null) return 0
            if (revolutions <= previousRevolutions) return 0
            return revolutions - previousRevolutions
        }
    }
}
