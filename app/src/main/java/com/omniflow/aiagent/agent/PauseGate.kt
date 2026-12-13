package com.omniflow.aiagent.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/**
 * Pause switch for a running workflow. Every automated gesture (and each step / watch / error loop) waits here while
 * paused, so the user can use the target app freely; nothing is tapped until Resume.
 */
object PauseGate {
    private val _paused = MutableStateFlow(false)
    val paused: StateFlow<Boolean> = _paused

    /** Total time spent paused (updated on resume), so time limits can leave it out. */
    @Volatile var pausedTotalMs = 0L
        private set
    @Volatile private var since = 0L

    val isPaused: Boolean get() = _paused.value

    fun pause() {
        if (_paused.value) return
        since = System.currentTimeMillis()
        _paused.value = true
    }

    /** @return how long it was paused (0 if it wasn't). */
    fun resume(): Long {
        if (!_paused.value) return 0L
        val d = System.currentTimeMillis() - since
        pausedTotalMs += d
        _paused.value = false
        return d
    }

    /** Suspends while paused. @return ms spent waiting (0 = was not paused). */
    suspend fun await(): Long {
        if (!_paused.value) return 0L
        val t0 = System.currentTimeMillis()
        _paused.first { !it }
        return System.currentTimeMillis() - t0
    }
}
