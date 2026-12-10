package app.mixtape.data

import kotlinx.coroutines.delay

/** When a play counts towards your charts: after 30 seconds of actually playing it. */
object PlayCounting {
    const val MIN_PLAYED_MS = 30_000L

    /**
     * Waits until something has really played for 30 seconds (paused time doesn't count). For
     * anything shorter than that (a short clip, a Short), playing almost all of it counts.
     * Call from the main thread, since it asks the player. Cancel it when the song / video changes.
     */
    suspend fun awaitCounted(isPlaying: () -> Boolean, durationMs: () -> Long) {
        var played = 0L
        while (true) {
            delay(1_000)
            if (isPlaying()) played += 1_000
            val d = durationMs()
            val need = if (d in 1 until MIN_PLAYED_MS) (d * 9 / 10).coerceAtLeast(1_000) else MIN_PLAYED_MS
            if (played >= need) return
        }
    }
}
