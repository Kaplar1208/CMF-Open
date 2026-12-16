package dev.cmfcompanion.watch

/** Reconnection delays: grows on each failure, resets after a good connection. */
class Backoff(private val stepsMs: List<Long> = listOf(2_000, 5_000, 15_000, 30_000, 60_000, 120_000, 300_000)) {
    private var attempt = 0

    /** Delay before the next attempt; stays at the last step once reached. */
    fun next(): Long = stepsMs[minOf(attempt++, stepsMs.lastIndex)]

    val failures: Int get() = attempt

    fun reset() {
        attempt = 0
    }
}
