package dev.cmfcompanion.core

import dev.cmfcompanion.core.protocol.MusicButtons
import dev.cmfcompanion.core.protocol.Ops
import dev.cmfcompanion.core.sim.SimWatch
import dev.cmfcompanion.core.watchface.PhotoDial
import dev.cmfcompanion.core.watchface.Rgba
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Port of the session part of web/src/lib/session.test.ts. */
class SessionTest {
    private suspend fun connected(): Triple<SimWatch, Session, ByteArray> {
        val sim = SimWatch()
        sim.connect()
        val session = Session(sim, 2000)
        val authkey = session.pair()
        return Triple(sim, session, authkey)
    }

    @Test
    fun pairsReconnectsWithTheStoredKeyAndQueriesTheWatch() = runTest {
        val (sim, session, authkey) = connected()
        assertEquals("1.0.0.77", session.firmwareVersion())
        assertEquals(87, session.battery().level)
        assertEquals("SIM001", session.serialNumber())

        sim.connect()
        val again = Session(sim, 2000)
        again.login(authkey)
        again.notify("Hello", "again")
        assertEquals("Hello", sim.display.notifications[0].title)
        assertEquals("again", sim.display.notifications[0].body)
    }

    @Test
    fun fallsBackToPairingAfterAStaleKeyIsRejected() = runTest {
        val sim = SimWatch()
        sim.connect()
        val s = Session(sim, 500)
        assertFailsWith<Exception> { s.login(ByteArray(16) { 9 }) }
        s.pair()
        assertEquals("1.0.0.77", s.firmwareVersion())
    }

    @Test
    fun deliversWatchButtonPressesToListeners() = runTest {
        val (sim, session) = connected()
        val got = mutableListOf<String?>()
        session.onMessage { if (it.op == Ops.MUSIC_BUTTON) got += MusicButtons.decode(it.payload) }
        sim.press("next")
        sim.press("play")
        sim.press("prev")
        assertEquals(listOf<String?>("next", "play", "prev"), got)
    }

    @Test
    fun uploadsAPhotoWatchfaceThroughTheChunkedDataChannel() = runTest {
        val (sim, session) = connected()
        val blob = PhotoDial.build(Rgba.solid(PhotoDial.SCREEN, 200), Rgba.solid(PhotoDial.THUMB, 200))
        val seen = mutableListOf<Int>()
        assertTrue(session.uploadPhotoDial(blob, progress = { done, _ -> seen += done }))
        assertEquals(blob.size, seen.last())
        assertEquals(466, sim.display.dial?.width)
    }

    @Test
    fun runsShellCommandsAndDrivesTheMusicScreen() = runTest {
        val (sim, session) = connected()
        assertEquals(3921, session.batteryVoltage())
        session.vibrate(30)
        assertEquals(1, sim.display.buzzes)
        session.setMusic("Pesca", "3 capturas")
        assertEquals("Pesca", sim.display.track)
        assertEquals("3 capturas", sim.display.artist)
    }
}
