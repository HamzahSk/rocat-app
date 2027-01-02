package app.rocat.ui.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the Canvas run-state machine behind the Batal/Running UI:
 * a run is idle only once its job actually finished, cancel passes through
 * CANCELLING, and stale completions never overwrite newer state.
 */
class CanvasRunStateTest {

    @Test
    fun `handler run starts running and rejects a second run`() {
        val running = CanvasRunState().start(runId = 1, functionName = "buatAkun")!!
        assertEquals(CanvasRunPhase.RUNNING, running.phase)
        assertEquals("buatAkun", running.functionName)
        assertEquals("", running.output)
        assertTrue(running.isBusy)

        assertNull(running.start(runId = 2, functionName = "buatAkun"))
    }

    @Test
    fun `cancel moves to cancelling, not idle, and blocks restart until finish`() {
        val running = CanvasRunState().start(runId = 1, functionName = "buatAkun")!!
        val cancelling = running.requestCancel()!!
        assertEquals(CanvasRunPhase.CANCELLING, cancelling.phase)
        assertTrue(cancelling.isBusy)

        // Still busy while the job unwinds: no silent-swallowed restart,
        // and a second Batal press is a no-op.
        assertNull(cancelling.start(runId = 2, functionName = "buatAkun"))
        assertNull(cancelling.requestCancel())

        val finished = cancelling.finish(1, CanvasRunOutcome.CANCELLED, "")!!
        assertEquals(CanvasRunPhase.IDLE, finished.phase)
        assertEquals(CanvasRunOutcome.CANCELLED, finished.lastOutcome)
        assertEquals("Run dibatalkan.", finished.output)
        assertNull(finished.functionName)

        // Only now can the handler run again.
        val restarted = finished.start(runId = 2, functionName = "buatAkun")!!
        assertEquals(CanvasRunPhase.RUNNING, restarted.phase)
        assertEquals("", restarted.output)
        assertNull(restarted.lastOutcome)
    }

    @Test
    fun `result produced while cancelling still lands as cancelled`() {
        val cancelling = CanvasRunState()
            .start(runId = 1, functionName = "buatAkun")!!
            .requestCancel()!!

        // Engine converted the interrupt into a Failure, or the script
        // caught it and returned: cancellation wins either way.
        val fromFailure = cancelling.finish(1, CanvasRunOutcome.FAILED, "Error: interrupted")!!
        assertEquals(CanvasRunOutcome.CANCELLED, fromFailure.lastOutcome)
        assertEquals("Run dibatalkan.", fromFailure.output)

        val fromSuccess = cancelling.finish(1, CanvasRunOutcome.SUCCEEDED, "selesai")!!
        assertEquals(CanvasRunOutcome.CANCELLED, fromSuccess.lastOutcome)
        assertEquals("Run dibatalkan.", fromSuccess.output)
    }

    @Test
    fun `failure is a final idle state with the error as output`() {
        val running = CanvasRunState().start(runId = 1, functionName = "buatAkun")!!
        val failed = running.finish(1, CanvasRunOutcome.FAILED, "Error: OTP timeout")!!
        assertEquals(CanvasRunPhase.IDLE, failed.phase)
        assertFalse(failed.isBusy)
        assertEquals(CanvasRunOutcome.FAILED, failed.lastOutcome)
        assertEquals("Error: OTP timeout", failed.output)
    }

    @Test
    fun `success flattens null undefined and blank output`() {
        val running = CanvasRunState().start(runId = 1, functionName = "buatAkun")!!
        assertEquals(
            "akun jadi",
            running.finish(1, CanvasRunOutcome.SUCCEEDED, "akun jadi")!!.output,
        )
        assertEquals("", running.finish(1, CanvasRunOutcome.SUCCEEDED, "null")!!.output)
        assertEquals("", running.finish(1, CanvasRunOutcome.SUCCEEDED, "undefined")!!.output)
        assertEquals("", running.finish(1, CanvasRunOutcome.SUCCEEDED, "  ")!!.output)
    }

    @Test
    fun `stale finish from a superseded run is ignored`() {
        val first = CanvasRunState().start(runId = 1, functionName = "buatAkun")!!
        val rebuilt = first.supersede(runId = 2, functionName = "onLaunch")
        assertEquals(CanvasRunPhase.RUNNING, rebuilt.phase)
        assertEquals(2L, rebuilt.runId)

        // The replaced run reporting late must not touch the new run.
        assertNull(rebuilt.finish(1, CanvasRunOutcome.FAILED, "Error: lama"))
        assertNull(rebuilt.finish(1, CanvasRunOutcome.CANCELLED, ""))

        val finished = rebuilt.finish(2, CanvasRunOutcome.SUCCEEDED, "")!!
        assertEquals(CanvasRunPhase.IDLE, finished.phase)
        // Finishing twice is stale too.
        assertNull(finished.finish(2, CanvasRunOutcome.FAILED, "Error: dobel"))
    }

    @Test
    fun `supersede replaces a cancelling run`() {
        val cancelling = CanvasRunState()
            .start(runId = 1, functionName = "buatAkun")!!
            .requestCancel()!!
        val rebuilt = cancelling.supersede(runId = 2, functionName = "onLaunch")
        assertEquals(CanvasRunPhase.RUNNING, rebuilt.phase)
        assertEquals("onLaunch", rebuilt.functionName)
        assertNull(rebuilt.finish(1, CanvasRunOutcome.CANCELLED, ""))
    }

    @Test
    fun `cancel with no run is a no-op`() {
        assertNull(CanvasRunState().requestCancel())
    }
}
