package dev.cmfcompanion.watch

/** A frozen copy of [ProbeStats] for the UI and for storage. */
data class ProbeSnapshot(
    val startedAt: Long = 0,
    val lastTick: Long = 0,
    val ticks: Long = 0,
    val pauses: Long = 0,
    val maxGapMs: Long = 0,
    val restarts: Long = 0,
    val buttons: Map<String, Long> = emptyMap(),
) {
    fun minutes(now: Long): Long = if (startedAt == 0L) 0 else (now - startedAt) / 60_000
}

/**
 * Phase 2 screen-off probe. The service ticks every [tickMs]; a gap longer than [pauseMs]
 * means the process was frozen or killed. Button presses are counted per button.
 * Survives process restarts through [snapshot]/[restore].
 */
class ProbeStats(private val pauseMs: Long = 75_000) {
    private var s = ProbeSnapshot()

    fun restore(saved: ProbeSnapshot) {
        s = saved
    }

    /** Called when the service (re)starts. Counts a restart if a run was already in progress. */
    fun onServiceStart(now: Long) {
        s = if (s.startedAt == 0L) s.copy(startedAt = now, lastTick = now) else s.copy(restarts = s.restarts + 1)
    }

    /** Records a tick and returns the gap since the previous one. */
    fun tick(now: Long): Long {
        val gap = if (s.lastTick == 0L) 0 else now - s.lastTick
        s = s.copy(
            startedAt = if (s.startedAt == 0L) now else s.startedAt,
            lastTick = now,
            ticks = s.ticks + 1,
            pauses = s.pauses + if (gap > pauseMs) 1 else 0,
            maxGapMs = maxOf(s.maxGapMs, gap),
        )
        return gap
    }

    /** Records a button press and returns how many times that button has been pressed. */
    fun press(button: String): Long {
        val n = (s.buttons[button] ?: 0) + 1
        s = s.copy(buttons = s.buttons + (button to n))
        return n
    }

    fun reset(now: Long) {
        s = ProbeSnapshot(startedAt = now, lastTick = now)
    }

    fun snapshot(): ProbeSnapshot = s
}
