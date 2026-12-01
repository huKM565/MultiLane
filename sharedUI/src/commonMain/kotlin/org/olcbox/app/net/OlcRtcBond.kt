package org.olcbox.app.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext

interface OlcRtcBondRuntime {
    fun start()
    suspend fun waitReady(timeoutMillis: Int)
    suspend fun stop(timeoutMillis: Int)
    fun isRunning(): Boolean
    fun requestOccupancy()
    fun requestRoomState() = Unit
    fun setDNS(servers: String) = Unit
}

class OlcRtcBond(private val runtimes: List<OlcRtcBondRuntime>) {
    private data class RoomAttempt(val initial: Boolean, val error: Exception?)

    private val lifecycle = Mutex()
    private val roomLocks = runtimes.map { Mutex() }
    private val ready = MutableStateFlow<Set<Int>>(emptySet())
    private val parkedRooms = MutableStateFlow<Set<Int>>(emptySet())
    val readyRooms = ready.asStateFlow()
    val roomCount: Int
        get() = runtimes.size
    private var workers: Job? = null

    init {
        require(runtimes.isNotEmpty()) { "an olcRTC bond requires a runtime" }
    }

    suspend fun start(
        scope: CoroutineScope,
        timeoutMillis: Int,
        stopTimeoutMillis: Int = 5_000,
    ): List<Int> {
        val attempts = Channel<RoomAttempt>(Channel.UNLIMITED)
        lifecycle.withLock {
            check(workers == null) { "olcRTC bond is already started" }
            workers = scope.launch {
                runtimes.indices.forEach { index ->
                    launch { maintainRoom(index, attempts, timeoutMillis, stopTimeoutMillis) }
                }
            }.also { it.invokeOnCompletion { attempts.close(it) } }
        }

        try {
            var lastError: Throwable? = null
            var initialRooms = 0
            while (initialRooms < runtimes.size) {
                val attempt = attempts.receive()
                if (attempt.initial) initialRooms++
                lastError = attempt.error ?: lastError
                val active = activeIndexes()
                if (active.isNotEmpty()) return active
            }
            throw lastError ?: IllegalStateException("no olcRTC rooms are ready")
        } catch (error: Throwable) {
            withContext(NonCancellable) { runCatching { stop(stopTimeoutMillis) } }
            throw error
        } finally {
            attempts.close()
        }
    }

    private suspend fun maintainRoom(
        index: Int,
        attempts: Channel<RoomAttempt>,
        timeoutMillis: Int,
        stopTimeoutMillis: Int,
    ) {
        val runtime = runtimes[index]
        var firstAttempt = true
        var retryDelayMillis = 1_000L
        while (coroutineContext.isActive) {
            if (index in parkedRooms.value) {
                ready.update { it - index }
                parkedRooms.first { index !in it }
                retryDelayMillis = 1_000L
                continue
            }
            val failure = try {
                val started = roomLocks[index].withLock {
                    coroutineContext.ensureActive()
                    if (index in parkedRooms.value) {
                        false
                    } else {
                        runtime.start()
                        true
                    }
                }
                if (!started) continue
                runtime.waitReady(timeoutMillis)
                coroutineContext.ensureActive()
                if (index in parkedRooms.value) {
                    roomLocks[index].withLock { runCatching { runtime.stop(stopTimeoutMillis) } }
                    continue
                }
                ready.update { it + index }
                null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                error
            }

            if (firstAttempt || failure == null) attempts.trySend(RoomAttempt(firstAttempt, failure))
            firstAttempt = false
            if (failure == null) {
                retryDelayMillis = 1_000L
                while (runtime.isRunning() && index !in parkedRooms.value) {
                    withTimeoutOrNull(ROOM_POLL_INTERVAL_MS) {
                        parkedRooms.first { index in it }
                    }
                }
                ready.update { it - index }
                if (index in parkedRooms.value) continue
            } else {
                roomLocks[index].withLock { runCatching { runtime.stop(stopTimeoutMillis) } }
                if (index in parkedRooms.value) continue
            }
            withTimeoutOrNull(retryDelayMillis) {
                parkedRooms.first { index in it }
            }
            if (index in parkedRooms.value) continue
            retryDelayMillis = (retryDelayMillis * 2).coerceAtMost(15_000L)
        }
    }

    suspend fun setStandby(
        enabled: Boolean,
        keepCount: Int = 2,
        stopTimeoutMillis: Int = 5_000,
    ): List<Int> = withContext(NonCancellable) {
        lifecycle.withLock {
            if (workers == null) return@withLock emptyList()
            if (!enabled) {
                parkedRooms.value = emptySet()
                return@withLock activeIndexes()
            }
            val targetKeep = keepCount.coerceAtLeast(1)
            if (runtimes.size <= targetKeep) return@withLock activeIndexes()
            val kept = buildList {
                activeIndexes().forEach { idx ->
                    if (size < targetKeep) add(idx)
                }
                runtimes.indices.forEach { idx ->
                    if (size < targetKeep && idx !in this) add(idx)
                }
            }.sorted()
            val toPark = runtimes.indices.toSet() - kept.toSet()
            parkedRooms.value = toPark
            ready.update { it - toPark }
            coroutineScope {
                toPark.map { index ->
                    async {
                        roomLocks[index].withLock { runCatching { runtimes[index].stop(stopTimeoutMillis) } }
                    }
                }.awaitAll()
            }
            kept
        }
    }

    fun activeIndexes(): List<Int> = ready.value.filter { runtimes[it].isRunning() }.sorted()

    fun requestOccupancy() {
        activeIndexes().forEach { index ->
            runtimes[index].requestOccupancy()
            runtimes[index].requestRoomState()
        }
    }

    suspend fun stop(timeoutMillis: Int) = withContext(NonCancellable) {
        lifecycle.withLock {
            val running = workers ?: return@withLock
            running.cancel()
            val results = coroutineScope {
                runtimes.mapIndexed { index, runtime ->
                    async {
                        roomLocks[index].withLock { runCatching { runtime.stop(timeoutMillis) } }
                    }
                }.awaitAll()
            }
            running.join()
            parkedRooms.value = emptySet()
            ready.value = emptySet()
            workers = null
            results.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
        }
    }

    fun needsFullRecovery(): Boolean = activeIndexes().isEmpty()

    fun isRunning(): Boolean = !needsFullRecovery()

    fun setDNS(servers: String) {
        var firstError: Throwable? = null
        runtimes.forEach { runtime ->
            try {
                runtime.setDNS(servers)
            } catch (error: Throwable) {
                if (firstError == null) firstError = error
            }
        }
        firstError?.let { throw it }
    }

    private companion object {
        const val ROOM_POLL_INTERVAL_MS = 2_000L
    }
}
