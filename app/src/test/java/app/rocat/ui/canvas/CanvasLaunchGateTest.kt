package app.rocat.ui.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM sequence test for the render gate behind the "Buat Akun handler was
 * replaced by repeated onLaunch supersedes" phone bug. A tiny harness
 * mirrors ScriptCanvasViewModel's decision wiring (gate -> run state ->
 * CanvasRunLog lines) so the exact log sequence is asserted without
 * Android/coroutines: opening renders once, re-emissions and rebuilds
 * during a handler never cancel it, and only an onLaunch render may be
 * superseded by another onLaunch render.
 */
class CanvasLaunchGateTest {

    private val keyA = CanvasLaunchKey("manus", "main.js", "source-a")
    private val keyB = CanvasLaunchKey("manus", "main.js", "source-b")

    /** Mirrors the ViewModel: gate decision, run-state transition, log line. */
    private class Harness {
        val gate = CanvasLaunchGate()
        var run = CanvasRunState()
        var nextRunId = 0L
        val logs = mutableListOf<String>()

        fun autoEmission(key: CanvasLaunchKey) {
            when (val decision = gate.decide(CanvasLaunchTrigger.AUTO, key, run)) {
                CanvasLaunchDecision.RENDER -> startOnLaunch(supersede = false)
                CanvasLaunchDecision.SUPERSEDE_ON_LAUNCH -> startOnLaunch(supersede = true)
                else -> logs += CanvasRunLog.onLaunchIgnored(key.scriptId, decision, run)
            }
        }

        fun rebuild(key: CanvasLaunchKey) {
            when (gate.decide(CanvasLaunchTrigger.MANUAL_REBUILD, key, run)) {
                CanvasLaunchDecision.RENDER -> startOnLaunch(supersede = false)
                else -> logs += CanvasRunLog.rebuildIgnored(key.scriptId, run)
            }
        }

        fun handler(name: String) {
            val started = run.start(nextRunId + 1, name, CanvasRunKind.HANDLER)
            if (started == null) {
                logs += CanvasRunLog.handlerRejectedBusy("manus", name, run)
                return
            }
            run = started
            nextRunId = started.runId
            logs += CanvasRunLog.runStarted("manus", name, started.runId, CanvasRunKind.HANDLER)
        }

        fun finish(runId: Long, handler: String, outcome: CanvasRunOutcome, durationMs: Long) {
            val finished = run.finish(runId, outcome, "")
            if (finished == null) {
                logs += CanvasRunLog.runFinishedStale("manus", handler, runId, outcome, durationMs)
                return
            }
            run = finished
            logs += CanvasRunLog.runFinished(
                "manus",
                handler,
                runId,
                finished.lastOutcome ?: outcome,
                durationMs,
            )
            // ViewModel: a render parked while a handler was busy runs now.
            if (gate.consumePending(run) != null) {
                logs += CanvasRunLog.pendingOnLaunch("manus")
                startOnLaunch(supersede = false)
            }
        }

        private fun startOnLaunch(supersede: Boolean) {
            val old = run
            val started = if (supersede) {
                run.supersedeOnLaunch(nextRunId + 1, "onLaunch")
            } else {
                run.start(nextRunId + 1, "onLaunch", CanvasRunKind.ON_LAUNCH)
            }
            check(started != null) { "gate allowed a render the run state refused" }
            if (supersede && old.isBusy) {
                logs += CanvasRunLog.superseded("manus", "onLaunch", old.runId, started.runId)
            }
            run = started
            nextRunId = started.runId
            logs += CanvasRunLog.runStarted(
                "manus",
                "onLaunch",
                started.runId,
                CanvasRunKind.ON_LAUNCH,
            )
        }
    }

    @Test
    fun `handler survives re-emissions and rebuilds, exact log sequence`() {
        val h = Harness()

        // Open Canvas: onLaunch exactly once.
        h.autoEmission(keyA)
        h.finish(runId = 1, handler = "onLaunch", CanvasRunOutcome.SUCCEEDED, durationMs = 120)

        // Buat Akun handler starts (async, long-running).
        h.handler("buatAkun")

        // Repository re-emissions with the same source, recompositions and
        // refresh taps while the handler runs: none may cancel it, and
        // onLaunch must not run again.
        repeat(3) { h.autoEmission(keyA) }
        repeat(2) { h.rebuild(keyA) }
        h.handler("buatAkun") // second tap while busy: rejected clearly

        // The handler finishes normally.
        h.finish(runId = 2, handler = "buatAkun", CanvasRunOutcome.SUCCEEDED, durationMs = 45_000)

        // Manual rebuild while idle renders again.
        h.rebuild(keyA)
        h.finish(runId = 3, handler = "onLaunch", CanvasRunOutcome.SUCCEEDED, durationMs = 90)

        assertEquals(
            listOf(
                "run mulai scriptId=manus handler=onLaunch runId=1 kind=ON_LAUNCH",
                "run selesai scriptId=manus handler=onLaunch runId=1 durasiMs=120",
                "run mulai scriptId=manus handler=buatAkun runId=2 kind=HANDLER",
                "onLaunch diabaikan scriptId=manus alasan=source-sama " +
                    "runAktif=buatAkun runIdAktif=2",
                "onLaunch diabaikan scriptId=manus alasan=source-sama " +
                    "runAktif=buatAkun runIdAktif=2",
                "onLaunch diabaikan scriptId=manus alasan=source-sama " +
                    "runAktif=buatAkun runIdAktif=2",
                "rebuild diabaikan scriptId=manus alasan=run-aktif " +
                    "runAktif=buatAkun runIdAktif=2 kindAktif=HANDLER",
                "rebuild diabaikan scriptId=manus alasan=run-aktif " +
                    "runAktif=buatAkun runIdAktif=2 kindAktif=HANDLER",
                "handler ditolak busy scriptId=manus handler=buatAkun " +
                    "runAktif=buatAkun runIdAktif=2 kindAktif=HANDLER",
                "run selesai scriptId=manus handler=buatAkun runId=2 durasiMs=45000",
                "run mulai scriptId=manus handler=onLaunch runId=3 kind=ON_LAUNCH",
                "run selesai scriptId=manus handler=onLaunch runId=3 durasiMs=90",
            ),
            h.logs,
        )
    }

    @Test
    fun `source change during handler renders after it finishes, never cancels it`() {
        val h = Harness()
        h.autoEmission(keyA)
        h.finish(1, "onLaunch", CanvasRunOutcome.SUCCEEDED, 100)
        h.handler("buatAkun")

        // Source edited/imported mid-handler: parked, handler untouched.
        h.autoEmission(keyB)
        h.autoEmission(keyB)
        assertEquals("buatAkun", h.run.functionName)

        h.finish(2, "buatAkun", CanvasRunOutcome.SUCCEEDED, 30_000)
        // Pending render started right after the handler finished.
        assertEquals(CanvasRunKind.ON_LAUNCH, h.run.kind)
        h.finish(3, "onLaunch", CanvasRunOutcome.SUCCEEDED, 80)

        // Same key again: already launched, ignored.
        h.autoEmission(keyB)

        assertEquals(
            listOf(
                "run mulai scriptId=manus handler=onLaunch runId=1 kind=ON_LAUNCH",
                "run selesai scriptId=manus handler=onLaunch runId=1 durasiMs=100",
                "run mulai scriptId=manus handler=buatAkun runId=2 kind=HANDLER",
                "onLaunch diabaikan scriptId=manus alasan=run-aktif " +
                    "runAktif=buatAkun runIdAktif=2",
                "onLaunch diabaikan scriptId=manus alasan=run-aktif " +
                    "runAktif=buatAkun runIdAktif=2",
                "run selesai scriptId=manus handler=buatAkun runId=2 durasiMs=30000",
                "onLaunch tertunda dijalankan scriptId=manus " +
                    "alasan=source-berubah-saat-handler",
                "run mulai scriptId=manus handler=onLaunch runId=3 kind=ON_LAUNCH",
                "run selesai scriptId=manus handler=onLaunch runId=3 durasiMs=80",
                "onLaunch diabaikan scriptId=manus alasan=source-sama " +
                    "runAktif=null runIdAktif=3",
            ),
            h.logs,
        )
    }

    @Test
    fun `source change while idle re-renders and onLaunch may supersede onLaunch`() {
        val h = Harness()
        h.autoEmission(keyA)
        h.finish(1, "onLaunch", CanvasRunOutcome.SUCCEEDED, 100)

        // Idle + changed source: render again.
        h.autoEmission(keyB)
        // Changed again while that render is still running: the one
        // allowed supersede (onLaunch by onLaunch).
        h.autoEmission(keyA)
        // The replaced render reports late: stale, dropped.
        h.finish(2, "onLaunch", CanvasRunOutcome.CANCELLED, 40)
        h.finish(3, "onLaunch", CanvasRunOutcome.SUCCEEDED, 110)

        assertEquals(
            listOf(
                "run mulai scriptId=manus handler=onLaunch runId=1 kind=ON_LAUNCH",
                "run selesai scriptId=manus handler=onLaunch runId=1 durasiMs=100",
                "run mulai scriptId=manus handler=onLaunch runId=2 kind=ON_LAUNCH",
                "run digantikan (supersede) scriptId=manus handler=onLaunch " +
                    "runIdLama=2 runIdBaru=3",
                "run mulai scriptId=manus handler=onLaunch runId=3 kind=ON_LAUNCH",
                "run berakhir stale diabaikan scriptId=manus handler=onLaunch " +
                    "runId=2 outcome=CANCELLED durasiMs=40",
                "run selesai scriptId=manus handler=onLaunch runId=3 durasiMs=110",
            ),
            h.logs,
        )
    }

    @Test
    fun `key covers entry and package files, reset reopens the gate`() {
        val gate = CanvasLaunchGate()
        val idle = CanvasRunState()
        val pkg = CanvasLaunchKey("manus", "main.js", "src", mapOf("lib/a.js" to "1"))
        val pkgChanged = pkg.copy(files = mapOf("lib/a.js" to "2"))
        val entryChanged = pkg.copy(entryPath = "other.js")

        assertEquals(
            CanvasLaunchDecision.RENDER,
            gate.decide(CanvasLaunchTrigger.AUTO, pkg, idle),
        )
        assertEquals(
            CanvasLaunchDecision.IGNORED_SOURCE_SAME,
            gate.decide(CanvasLaunchTrigger.AUTO, pkg, idle),
        )
        // A non-entry package file changed: new key, renders while idle.
        assertEquals(
            CanvasLaunchDecision.RENDER,
            gate.decide(CanvasLaunchTrigger.AUTO, pkgChanged, idle),
        )
        assertEquals(
            CanvasLaunchDecision.RENDER,
            gate.decide(CanvasLaunchTrigger.AUTO, entryChanged, idle),
        )
        // Manual rebuild while idle renders even for the launched key.
        assertEquals(
            CanvasLaunchDecision.RENDER,
            gate.decide(CanvasLaunchTrigger.MANUAL_REBUILD, entryChanged, idle),
        )
        // Script deleted / canvas reopened: same key renders again.
        gate.reset()
        assertNull(gate.launchedKey)
        assertEquals(
            CanvasLaunchDecision.RENDER,
            gate.decide(CanvasLaunchTrigger.AUTO, entryChanged, idle),
        )
    }

    @Test
    fun `rebuild during onLaunch render is ignored, not a supersede`() {
        val gate = CanvasLaunchGate()
        val rendering = CanvasRunState()
            .start(1, "onLaunch", CanvasRunKind.ON_LAUNCH)!!
        assertEquals(
            CanvasLaunchDecision.RENDER,
            gate.decide(CanvasLaunchTrigger.AUTO, keyA, CanvasRunState()),
        )
        assertEquals(
            CanvasLaunchDecision.IGNORED_RUN_ACTIVE,
            gate.decide(CanvasLaunchTrigger.MANUAL_REBUILD, keyA, rendering),
        )
        // And a same-source emission during the render does not restart it.
        assertEquals(
            CanvasLaunchDecision.IGNORED_SOURCE_SAME,
            gate.decide(CanvasLaunchTrigger.AUTO, keyA, rendering),
        )
    }
}
