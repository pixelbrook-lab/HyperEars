package dev.hyperears.runtime

import dev.hyperears.integration.NoiseMode
import dev.hyperears.integration.OppoEncoFree4Adapter
import dev.hyperears.protocol.oppo.OppoWireCodec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupActionsTest {
    @Test
    fun firstRealReopenAlwaysPassesAndDebounceDoesNotExtendOnDuplicates() {
        for (start in listOf(0L, 10L, 40_000L, 9_000_000_000L)) {
            val gate = ConnectedLidGate()
            assertTrue(gate.accept(start))
            assertFalse(gate.accept(start + 1))
            assertFalse(gate.accept(start + 1_499))
            assertTrue(gate.accept(start + 1_500))
            assertTrue(ConnectedLidGate().accept(start + 1_501))
        }
    }

    @Test
    fun preConnectTapSurvivesHandshakeButRetriesNeverExtendExpiry() {
        val queue = PopupNoiseQueue()
        val tap = queue.offer("a", NoiseMode.OFF, 1_000, null)
        assertSame(tap, queue.current("a", 1_001, null))
        assertSame(tap, queue.current("a", 25_999, "first"))
        assertNull(queue.current("a", 26_000, "first"))
        assertFalse(queue.restoreIfEmpty("a", tap, 26_000))
    }

    @Test
    fun olderTimeoutOrCompletionCannotClearANewerSelection() {
        val queue = PopupNoiseQueue()
        val older = queue.offer("a", NoiseMode.OFF, 500, "one")
        val latest = queue.offer("a", NoiseMode.ANC, 500, "one")
        assertFalse(queue.restoreIfEmpty("a", older, 600))
        queue.remove("a", older)
        assertSame(latest, queue.current("a", 600, "one"))
        queue.remove("a", latest)
        assertNull(queue.current("a", 600, "one"))
    }

    @Test
    fun queuedSelectionCannotCrossDevicesSessionsOrPause() {
        val queue = PopupNoiseQueue()
        queue.offer("a", NoiseMode.ANC, 5, "one")
        val other = queue.offer("b", NoiseMode.OFF, 5, null)
        assertNull(queue.current("a", 6, "two"))
        assertSame(other, queue.current("b", 6, "two"))
        queue.clear()
        assertNull(queue.current("b", 7, "two"))
    }

    @Test
    fun free4ReopenEventsReachTheSessionGateEvenWhenThereIsNoBatteryChange() {
        val adapter = OppoEncoFree4Adapter()
        val gate = ConnectedLidGate()
        fun report(value: Byte, now: Long): Boolean {
            val frame = OppoWireCodec.packet(
                OppoWireCodec.ACTIVE_REPORT, sequence = 0xFF, payload = byteArrayOf(2, 1, 3, value),
            )
            val result = adapter.receive(frame)
            assertTrue(result.unknownFrames.isEmpty())
            assertTrue(result.batteryObservations.isEmpty())
            return result.caseLidOpened && gate.accept(now)
        }
        assertFalse(report(4, 1_000))
        assertFalse(report(0, 1_100))
        assertTrue(report(4, 1_200))
        assertFalse(report(4, 1_300))
        assertFalse(report(0, 1_400))
        assertFalse(report(4, 1_500))
        assertFalse(report(0, 2_600))
        assertTrue(report(4, 2_700))
    }
}
