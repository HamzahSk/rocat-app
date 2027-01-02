package app.rocat.scripting

import java.net.URI

/**
 * Records how the last visible-browser user wait ended, so a script that
 * polls a challenge probe itself (instead of parking in `waitForUser`,
 * which would serialize-block its `evaluate` polls) can still learn that
 * the user pressed Selesai ("done") or Batalkan tunggu ("cancelled") in
 * the overlay. Read by scripts through
 * `RoCat.browser.lastUserWaitOutcome()` / `page.lastUserWaitOutcome()`.
 *
 * Contract:
 *  - [record] is called only from the overlay buttons / run cancellation,
 *    never from a script-driven `hide()` (auto-close after a solved
 *    challenge is not a user outcome).
 *  - [resetForShow] runs when the overlay transitions hidden -> visible,
 *    so an outcome from a previous popup is never read as the new one.
 *    The sequence number is *not* reset: it increases on every [record],
 *    letting a poller distinguish "no outcome yet" from a fresh one even
 *    across shows.
 *  - [toJson] is the wire shape: `{"seq":3,"outcome":"done","atMs":...}`,
 *    with `outcome:""` / `atMs:0` when nothing is recorded.
 *
 * Pure JVM (no Android deps) so record/reset/sequence are unit-tested;
 * [HeadlessWebViewManager] owns the single instance. Thread-safe: overlay
 * buttons run on the main thread, scripts read from their own thread.
 */
class UserWaitOutcomeTracker {

    data class Outcome(val seq: Long, val outcome: String, val atMs: Long)

    private var seq: Long = 0L
    private var outcome: String = ""
    private var atMs: Long = 0L

    @Synchronized
    fun record(outcome: String, nowMs: Long = System.currentTimeMillis()): Outcome {
        seq++
        this.outcome = outcome
        atMs = nowMs
        return Outcome(seq, outcome, atMs)
    }

    /** Overlay is about to appear: forget the previous popup's outcome. */
    @Synchronized
    fun resetForShow() {
        outcome = ""
        atMs = 0L
    }

    @Synchronized
    fun current(): Outcome = Outcome(seq, outcome, atMs)

    /** JSON wire shape; [outcome] is only ever "done"/"cancelled"/"". */
    fun toJson(): String {
        val current = current()
        return "{\"seq\":${current.seq},\"outcome\":\"${current.outcome}\"," +
            "\"atMs\":${current.atMs}}"
    }
}

/**
 * Host-only rendering of a URL for logs: scheme, path, query, fragment and
 * userinfo are dropped so tokens in a URL never reach the log file.
 * Returns `"-"` for blank/unparseable input.
 */
fun urlHostForLog(url: String?): String {
    if (url.isNullOrBlank()) return "-"
    return runCatching { URI(url.trim()).host }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: "-"
}
