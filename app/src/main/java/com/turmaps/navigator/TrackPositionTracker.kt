package com.turmaps.navigator

/**
 * Состояние движения указателя по треку: пройденное расстояние (метры) и
 * режим (ожидание / идёт / пауза).
 *
 * Чистая логика без Android-зависимостей, тестируется на JVM.
 */
class TrackPositionTracker(points: List<GpxPoint>) {

    val geometry: TrackGeometry = TrackGeometry(points)

    /**
     * Пройденное расстояние от начала трека (метры) — позиция на треке.
     * Ограничено длиной трека и меняется при перетаскивании указателя.
     */
    var distance: Double = 0.0
        private set

    /**
     * Пройденное расстояние по датчикам движения (метры, без ограничения
     * длиной трека и без влияния перетаскивания указателя).
     */
    var sensorDistance: Double = 0.0
        private set

    /** Режим движения. */
    var state: State = State.IDLE
        private set

    /** Текущая позиция указателя на треке. */
    val currentPosition: GeoPos
        get() = geometry.pointAt(distance)

    /** Прибавить приращение расстояния датчиков, если движение активно. */
    fun addDistance(deltaMeters: Double) {
        if (state != State.RUNNING || deltaMeters <= 0.0) return
        sensorDistance += deltaMeters
        distance = (distance + deltaMeters).coerceIn(0.0, geometry.totalLength)
    }

    /** Старт с начала трека (сброс). */
    fun start() {
        distance = 0.0
        sensorDistance = 0.0
        state = State.RUNNING
    }

    /** Старт с сохранённой позиции (восстановление после поворота экрана). */
    fun restore(distance: Double, state: State, sensorDistance: Double = distance) {
        this.distance = distance.coerceIn(0.0, geometry.totalLength)
        this.sensorDistance = if (sensorDistance.isFinite() && sensorDistance > 0.0) {
            sensorDistance
        } else {
            0.0
        }
        this.state = state
    }

    fun pause() {
        if (state == State.RUNNING) state = State.PAUSED
    }

    fun resume() {
        if (state == State.PAUSED) state = State.RUNNING
    }

    fun stop() {
        distance = 0.0
        sensorDistance = 0.0
        state = State.IDLE
    }

    /**
     * Перетаскивание указателя: переместить на ближайшую точку трека к
     * [point]. Следующие приращения датчиков продолжаются от новой позиции.
     */
    fun moveTo(point: GpxPoint) {
        val nearest = geometry.nearestOnTrack(point)
        distance = nearest.distanceAlong.coerceIn(0.0, geometry.totalLength)
    }

    /**
     * Переместить указатель на [newDistance] (в пределах трека) от внешнего
     * источника (сервис измерения во время движения). [sensorDistance] —
     * актуальное расстояние по датчикам, сохраняется как есть.
     */
    fun moveToDistance(newDistance: Double, sensorDistance: Double) {
        if (!newDistance.isFinite() || newDistance < 0.0) return
        distance = newDistance.coerceIn(0.0, geometry.totalLength)
        if (sensorDistance.isFinite() && sensorDistance >= 0.0) {
            this.sensorDistance = sensorDistance
        }
    }

    enum class State { IDLE, RUNNING, PAUSED }
}
