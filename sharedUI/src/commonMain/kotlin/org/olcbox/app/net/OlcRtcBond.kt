package org.olcbox.app.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
    val readyRooms = ready.asStateFlow()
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
            val failure = try {
                roomLocks[index].withLock {
                    coroutineContext.ensureActive()
                    runtime.start()
                }
                runtime.waitReady(timeoutMillis)
                coroutineContext.ensureActive()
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
                while (runtime.isRunning()) delay(500)
                ready.update { it - index }
            } else {
                roomLocks[index].withLock { runCatching { runtime.stop(stopTimeoutMillis) } }
            }
            delay(retryDelayMillis)
            retryDelayMillis = (retryDelayMillis * 2).coerceAtMost(15_000L)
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
}
