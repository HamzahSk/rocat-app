package app.rocat.scripting

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM tests for the overlay outcome a challenge-polling script reads via
 * `RoCat.browser.lastUserWaitOutcome()`: recorded on Selesai/Batalkan
 * tunggu, cleared when a new popup shows, sequence never reused. Plus the
 * host-only URL rendering used by every ScriptBrowser log line.
 */
class UserWaitOutcomeTrackerTest {

    @Test
    fun `outcome recorded with sequence and timestamp`() {
        val tracker = UserWaitOutcomeTracker()
        assertEquals(
            "{\"seq\":0,\"outcome\":\"\",\"atMs\":0}",
            tracker.toJson(),
        )

        val done = tracker.record("done", nowMs = 1_730_000_000_000)
        assertEquals(1L, done.seq)
        assertEquals(
            "{\"seq\":1,\"outcome\":\"done\",\"atMs\":1730000000000}",
            tracker.toJson(),
        )

        val cancelled = tracker.record("cancelled", nowMs = 1_730_000_005_000)
        assertEquals(2L, cancelled.seq)
        assertEquals("cancelled", tracker.current().outcome)
    }

    @Test
    fun `show reset clears outcome but keeps sequence monotonic`() {
        val tracker = UserWaitOutcomeTracker()
        tracker.record("done", nowMs = 100)

        // New popup: the previous outcome must not read as the new one,
        // but seq stays so a poller can tell outcomes apart across shows.
        tracker.resetForShow()
        assertEquals(
            "{\"seq\":1,\"outcome\":\"\",\"atMs\":0}",
            tracker.toJson(),
        )

        val next = tracker.record("cancelled", nowMs = 200)
        assertEquals(2L, next.seq)
        assertEquals(
            "{\"seq\":2,\"outcome\":\"cancelled\",\"atMs\":200}",
            tracker.toJson(),
        )
    }

    @Test
    fun `url host for log drops scheme path query fragment and userinfo`() {
        assertEquals(
            "manus.im",
            urlHostForLog("https://manus.im/login?token=rahasia&next=/dash#x"),
        )
        assertEquals(
            "tempmail.example",
            urlHostForLog("https://user:pass@tempmail.example/inbox/abc?otp=123456"),
        )
        assertEquals("-", urlHostForLog(""))
        assertEquals("-", urlHostForLog(null))
        assertEquals("-", urlHostForLog("bukan url sama sekali"))
    }
}
