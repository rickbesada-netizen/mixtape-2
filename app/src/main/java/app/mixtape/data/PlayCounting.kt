package app.mixtape.data

import kotlinx.coroutines.delay

/** When a play counts towards your charts: after 30 seconds of actually playing it. */
object PlayCounting {
    const val MIN_PLAYED_MS = 30_000L

    /**
     * Waits until something has really played for at least 30 seconds (paused time doesn't count).
     * No exceptions: anything shorter than 30 seconds, or skipped before then, never counts.
     * Call from the main thread, since it asks the player. Cancel it when the song / video changes.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun awaitCounted(isPlaying: () -> Boolean, durationMs: () -> Long = { 0L }) {
        var played = 0L
        while (played < MIN_PLAYED_MS) {
            delay(1_000)
            if (isPlaying()) played += 1_000
        }
    }
}
