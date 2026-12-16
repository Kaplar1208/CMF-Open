package dev.cmfcompanion.watch

import kotlin.test.Test
import kotlin.test.assertEquals

class ProbeStatsTest {
    // Real clocks are never 0, which ProbeStats uses as "not started".
    private val t0 = 1_700_000_000_000L

    @Test
    fun countsTicksPausesAndButtons() {
        val p = ProbeStats(pauseMs = 75_000)
        p.onServiceStart(t0)
        p.tick(t0 + 30_000)
        p.tick(t0 + 60_000)
        p.tick(t0 + 200_000) // 140 s gap: frozen
        assertEquals(1, p.press("next"))
        assertEquals(2, p.press("next"))
        val s = p.snapshot()
        assertEquals(3, s.ticks)
        assertEquals(1, s.pauses)
        assertEquals(140_000, s.maxGapMs)
        assertEquals(mapOf("next" to 2L), s.buttons)
        assertEquals(3, s.minutes(t0 + 200_000))
    }

    @Test
    fun aRestartKeepsTheRunAndCountsTheGap() {
        val p = ProbeStats()
        p.onServiceStart(t0)
        p.tick(t0 + 30_000)
        val saved = p.snapshot()

        val after = ProbeStats().apply { restore(saved) }
        after.onServiceStart(t0 + 500_000)
        after.tick(t0 + 500_000)
        val s = after.snapshot()
        assertEquals(1, s.restarts)
        assertEquals(1, s.pauses)
        assertEquals(t0, s.startedAt)
    }
}

class BackoffTest {
    @Test
    fun growsThenStaysAtTheLastStepAndResets() {
        val b = Backoff(listOf(1, 2, 3))
        assertEquals(listOf(1L, 2L, 3L, 3L), List(4) { b.next() })
        assertEquals(4, b.failures)
        b.reset()
        assertEquals(1, b.next())
    }
}
