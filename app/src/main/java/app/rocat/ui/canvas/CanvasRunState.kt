package app.rocat.ui.canvas

/**
 * Pure run-state machine for one script Canvas (no Android/coroutine deps, so
 * it is unit-testable on the JVM). [ScriptCanvasViewModel] owns the actual
 * [kotlinx.coroutines.Job]; this class owns *what the UI may claim* about it.
 *
 * The invariant the old boolean `executing` flag broke: a run is only IDLE
 * once its job has actually finished. Pressing Batal moves RUNNING ->
 * CANCELLING (the engine may still be unwinding: QuickJS interrupt, an
 * in-flight fetch being cancelled, a parked `waitForUser` resolving), and
 * only [finish] for that exact [runId] moves CANCELLING -> IDLE. While busy
 * (RUNNING or CANCELLING) a new handler run is rejected instead of being
 * silently swallowed by a job guard behind an already-enabled button, and a
 * stale completion (superseded/cancelled run reporting late) can never
 * overwrite the state of the run that replaced it.
 *
 * A run's [CanvasRunState.kind] is explicit (never inferred from the
 * function name — a button handler may literally be named `onLaunch`):
 * an automatic render may supersede only a previous [CanvasRunKind.ON_LAUNCH]
 * render, never a [CanvasRunKind.HANDLER] run. That asymmetry is the fix
 * for handlers being cancelled by re-renders; see [CanvasLaunchGate].
 */
enum class CanvasRunPhase { IDLE, RUNNING, CANCELLING }

enum class CanvasRunOutcome { SUCCEEDED, FAILED, CANCELLED }

/** Automatic canvas render vs user-triggered button/grid handler. */
enum class CanvasRunKind { ON_LAUNCH, HANDLER }

data class CanvasRunState(
    val phase: CanvasRunPhase = CanvasRunPhase.IDLE,
    /** Id of the current (or last finished) run; 0 = no run yet. */
    val runId: Long = 0L,
    /** JS function of the current run (`onLaunch` or a button handler). */
    val functionName: String? = null,
    /** Kind of the current run; `null` while idle. */
    val kind: CanvasRunKind? = null,
    /** Final output/error text shown in the Output card. */
    val output: String = "",
    val lastOutcome: CanvasRunOutcome? = null,
) {
    val isBusy: Boolean get() = phase != CanvasRunPhase.IDLE

    /** A button/grid handler is running or still cancelling. */
    val isHandlerBusy: Boolean get() = isBusy && kind == CanvasRunKind.HANDLER

    /** An automatic `onLaunch` render is running or still cancelling. */
    val isOnLaunchBusy: Boolean get() = isBusy && kind == CanvasRunKind.ON_LAUNCH

    /**
     * Starts a run from idle. Returns `null` when a run is already busy
     * (running *or still cancelling*) — the caller must not launch a second
     * execution, and the UI keeps buttons disabled so the tap is not lost
     * silently.
     */
    fun start(
        runId: Long,
        functionName: String,
        kind: CanvasRunKind = CanvasRunKind.HANDLER,
    ): CanvasRunState? =
        if (isBusy) {
            null
        } else {
            CanvasRunState(
                phase = CanvasRunPhase.RUNNING,
                runId = runId,
                functionName = functionName,
                kind = kind,
                output = "",
                lastOutcome = null,
            )
        }

    /**
     * Starts an `onLaunch` render replacing a still-running previous
     * `onLaunch` render (source changed again mid-render). Returns `null`
     * when a handler run is busy — a render must never cancel a handler;
     * the caller parks/ignores it instead ([CanvasLaunchGate]). From idle
     * this is equivalent to [start] with [CanvasRunKind.ON_LAUNCH]. The
     * caller cancels the replaced job; its late completion carries the old
     * [runId] and is ignored by [finish].
     */
    fun supersedeOnLaunch(runId: Long, functionName: String): CanvasRunState? =
        if (isHandlerBusy) {
            null
        } else {
            CanvasRunState(
                phase = CanvasRunPhase.RUNNING,
                runId = runId,
                functionName = functionName,
                kind = CanvasRunKind.ON_LAUNCH,
                output = "",
                lastOutcome = null,
            )
        }

    /**
     * Batal pressed: RUNNING -> CANCELLING. Returns `null` when there is
     * nothing to cancel (idle, or already cancelling — a second press is a
     * no-op, not a second cancel).
     */
    fun requestCancel(): CanvasRunState? =
        if (phase == CanvasRunPhase.RUNNING) {
            copy(phase = CanvasRunPhase.CANCELLING)
        } else {
            null
        }

    /**
     * The job for [runId] has actually ended with [outcome]. Returns `null`
     * for a stale run (superseded, or already finished) so its result/error
     * never overwrites newer state. Cancellation wins over whatever result
     * the engine still produced while unwinding: a run cancelled from
     * CANCELLING always lands as [CanvasRunOutcome.CANCELLED].
     *
     * [message] is the success value for SUCCEEDED (null/undefined/blank
     * flatten to empty) and the already-formatted error text for FAILED;
     * it is ignored for CANCELLED.
     */
    fun finish(runId: Long, outcome: CanvasRunOutcome, message: String): CanvasRunState? {
        if (!isBusy || runId != this.runId) return null
        val effective = if (phase == CanvasRunPhase.CANCELLING) {
            CanvasRunOutcome.CANCELLED
        } else {
            outcome
        }
        return copy(
            phase = CanvasRunPhase.IDLE,
            functionName = null,
            kind = null,
            output = when (effective) {
                CanvasRunOutcome.SUCCEEDED -> normalizeOutput(message)
                CanvasRunOutcome.FAILED -> message
                CanvasRunOutcome.CANCELLED -> listOf(output, "Run dibatalkan.")
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
            },
            lastOutcome = effective,
        )
    }

    companion object {
        fun normalizeOutput(value: String): String = when {
            value.isBlank() || value == "null" || value == "undefined" -> ""
            else -> value
        }
    }
}
