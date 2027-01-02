package app.rocat.ui.canvas

/**
 * Pure gate deciding whether an automatic `onLaunch` render (or a manual
 * canvas rebuild) may start, so a re-emission / recomposition / refresh tap
 * can never cancel a button/grid handler that is already running.
 *
 * The bug this closes: the canvas ViewModel collected the script repository
 * flow and re-rendered (superseding — i.e. cancelling — whatever run was in
 * flight) whenever the source string differed, and the refresh icon /
 * empty-canvas hint did the same unconditionally. On the user's phone a
 * long "Buat Akun" handler was replaced by repeated `onLaunch` supersedes
 * and never got to run.
 *
 * Rules (one gate instance per canvas ViewModel, i.e. per canvas opening):
 *  - Automatic `onLaunch` runs at most once per [CanvasLaunchKey]
 *    (scriptId + entryPath + source + package files). A re-emission with
 *    the same key is ignored (`source-sama`), even while a handler runs.
 *  - A changed key while a *handler* is busy never cancels it: the render
 *    is parked as pending and [consumePending] releases it once the run
 *    finishes, so an edit/import mid-run still lands afterwards.
 *  - A changed key while a previous `onLaunch` render is still running may
 *    supersede that render (fast source changes) — the only supersede left.
 *  - A manual rebuild while *any* run is busy is ignored (logged by the
 *    caller), never queued and never cancelling; while idle it always
 *    re-renders, even for the same key (that is what the button is for).
 *  - [reset] (script deleted / canvas ViewModel recreated) forgets the key,
 *    so the next opening renders again.
 *
 * No Android/coroutine deps: the exact decision + log-line sequence is
 * unit-tested on the JVM (CanvasLaunchGateTest), and the ViewModel only
 * executes the decision and writes the formatted line to AppLog.
 */

/** Identity of one automatic render: same key = same script, same code. */
data class CanvasLaunchKey(
    val scriptId: String,
    val entryPath: String,
    val source: String,
    /** Package text files (empty for single-file scripts). */
    val files: Map<String, String> = emptyMap(),
)

enum class CanvasLaunchTrigger { AUTO, MANUAL_REBUILD }

enum class CanvasLaunchDecision {
    /** Start the render; nothing was running. */
    RENDER,

    /** Start the render, replacing a still-running previous `onLaunch`. */
    SUPERSEDE_ON_LAUNCH,

    /** Automatic render for a key that already launched: do nothing. */
    IGNORED_SOURCE_SAME,

    /** A run is busy and must not be cancelled: do nothing (auto renders
     *  with a changed key are parked as pending instead). */
    IGNORED_RUN_ACTIVE,
}

class CanvasLaunchGate {

    /** Key of the last automatic/manual render that was allowed to start. */
    var launchedKey: CanvasLaunchKey? = null
        private set

    /** Changed key seen while a handler was busy; renders after it ends. */
    var pendingKey: CanvasLaunchKey? = null
        private set

    fun decide(
        trigger: CanvasLaunchTrigger,
        key: CanvasLaunchKey,
        run: CanvasRunState,
    ): CanvasLaunchDecision = when (trigger) {
        CanvasLaunchTrigger.AUTO -> when {
            key == launchedKey -> {
                if (pendingKey == key) pendingKey = null
                CanvasLaunchDecision.IGNORED_SOURCE_SAME
            }
            run.isHandlerBusy -> {
                pendingKey = key
                CanvasLaunchDecision.IGNORED_RUN_ACTIVE
            }
            run.isOnLaunchBusy -> {
                launchedKey = key
                pendingKey = null
                CanvasLaunchDecision.SUPERSEDE_ON_LAUNCH
            }
            else -> {
                launchedKey = key
                pendingKey = null
                CanvasLaunchDecision.RENDER
            }
        }

        CanvasLaunchTrigger.MANUAL_REBUILD -> if (run.isBusy) {
            CanvasLaunchDecision.IGNORED_RUN_ACTIVE
        } else {
            launchedKey = key
            pendingKey = null
            CanvasLaunchDecision.RENDER
        }
    }

    /**
     * After a run finished: returns the parked key when the canvas is idle
     * and it still differs from what last launched (the caller then renders
     * it). Returns `null` when there is nothing parked or a run is busy.
     */
    fun consumePending(run: CanvasRunState): CanvasLaunchKey? {
        val pending = pendingKey ?: return null
        if (run.isBusy) return null
        pendingKey = null
        if (pending == launchedKey) return null
        launchedKey = pending
        return pending
    }

    /** Script gone / canvas reopened from scratch: forget every key. */
    fun reset() {
        launchedKey = null
        pendingKey = null
    }
}

/**
 * Exact `ScriptRun` log lines, formatted in one place so the ViewModel and
 * the JVM sequence test can never drift apart. Never include script inputs,
 * cookies, passwords or OTPs — ids, handler names, run ids and durations
 * only.
 */
object CanvasRunLog {

    fun runStarted(scriptId: String, handler: String, runId: Long, kind: CanvasRunKind): String =
        "run mulai scriptId=$scriptId handler=$handler runId=$runId kind=$kind"

    fun runFinished(
        scriptId: String,
        handler: String,
        runId: Long,
        outcome: CanvasRunOutcome,
        durationMs: Long,
    ): String {
        val verb = when (outcome) {
            CanvasRunOutcome.SUCCEEDED -> "selesai"
            CanvasRunOutcome.FAILED -> "gagal"
            CanvasRunOutcome.CANCELLED -> "dibatalkan"
        }
        return "run $verb scriptId=$scriptId handler=$handler runId=$runId durasiMs=$durationMs"
    }

    /** A superseded run reporting late; its result is dropped. */
    fun runFinishedStale(
        scriptId: String,
        handler: String,
        runId: Long,
        outcome: CanvasRunOutcome,
        durationMs: Long,
    ): String =
        "run berakhir stale diabaikan scriptId=$scriptId handler=$handler " +
            "runId=$runId outcome=$outcome durasiMs=$durationMs"

    fun handlerRejectedBusy(scriptId: String, handler: String, active: CanvasRunState): String =
        "handler ditolak busy scriptId=$scriptId handler=$handler " +
            "runAktif=${active.functionName} runIdAktif=${active.runId} kindAktif=${active.kind}"

    fun onLaunchIgnored(
        scriptId: String,
        decision: CanvasLaunchDecision,
        active: CanvasRunState,
    ): String {
        val reason = when (decision) {
            CanvasLaunchDecision.IGNORED_SOURCE_SAME -> "source-sama"
            CanvasLaunchDecision.IGNORED_RUN_ACTIVE -> "run-aktif"
            else -> decision.name
        }
        return "onLaunch diabaikan scriptId=$scriptId alasan=$reason " +
            "runAktif=${active.functionName} runIdAktif=${active.runId}"
    }

    fun rebuildIgnored(scriptId: String, active: CanvasRunState): String =
        "rebuild diabaikan scriptId=$scriptId alasan=run-aktif " +
            "runAktif=${active.functionName} runIdAktif=${active.runId} kindAktif=${active.kind}"

    fun superseded(scriptId: String, handler: String, oldRunId: Long, newRunId: Long): String =
        "run digantikan (supersede) scriptId=$scriptId handler=$handler " +
            "runIdLama=$oldRunId runIdBaru=$newRunId"

    fun pendingOnLaunch(scriptId: String): String =
        "onLaunch tertunda dijalankan scriptId=$scriptId alasan=source-berubah-saat-handler"
}
