package app.rocat.scripting

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebViewClient
import android.widget.FrameLayout
import app.rocat.core.common.log.AppLog
import app.rocat.core.common.util.WebViewUtil
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Snapshot of the shared WebView's visible-overlay state, observed by the
 * canvas UI. [visible] drives the overlay; [waitingForUser] is true while a
 * script thread is parked in `waitForUser`; [url]/[title] feed the overlay
 * header.
 */
data class VisibleBrowserState(
    val visible: Boolean = false,
    val waitingForUser: Boolean = false,
    val url: String = "",
    val title: String = "",
)

/**
 * Manages a single **headless** [WebView] (Tahap 23: dual-mode scraping engine) that
 * backs the script-facing `RoCatPage` global.
 *
 * WebView is Android main-thread bound, while the Rhino engine runs scripts on a
 * background thread. Every public method therefore marshals its work onto the main
 * looper via [Handler] and blocks the calling thread with a [CountDownLatch] until a
 * result is ready. The main UI thread is never blocked — only the script thread parks.
 *
 * The WebView is created lazily on first use, attached to a transparent 1x1 host when
 * an Activity is available, and torn down by [close].
 *
 * The same WebView doubles as the **visible browser**: [show] flips
 * [browserState] and the canvas reparents this exact view into an overlay
 * ([attachToOverlay] / [detachFromOverlay]) so the user can solve a captcha
 * or finish a login manually, then [waitForUser] resumes the script.
 * Showing/hiding never reloads the page — DOM, history and the cookie jar
 * (shared with OkHttp via `AndroidCookieJar`) are identical in both modes.
 * That sharing is also the isolation limit: cookies are app-wide, not
 * per-script; scripts only ever see cookies for the current page URL.
 */
class HeadlessWebViewManager(
    private val appContext: Context,
    activityContext: Context? = null,
) {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var activityRef = WeakReference(activityContext as? Activity)

    private var containerView: FrameLayout? = null

    /** Supplies the current UI host without retaining an Activity beyond its lifecycle. */
    fun bindActivity(context: Context?) {
        activityRef = WeakReference(context as? Activity)
    }

    private val _browserState = MutableStateFlow(VisibleBrowserState())

    /** Visible-overlay state for the canvas UI (see [VisibleBrowserState]). */
    val browserState: StateFlow<VisibleBrowserState> = _browserState.asStateFlow()

    /** The script thread currently parked in [waitForUser], if any. */
    private val userWaiter = AtomicReference<UserWaiter?>(null)

    /**
     * Last overlay-button outcome ("done"/"cancelled" + seq + timestamp),
     * readable by scripts via [lastUserWaitOutcome] so a challenge-polling
     * script notices Selesai/Batalkan tunggu without parking in
     * [waitForUser]. Reset on every hidden -> visible [show] transition.
     */
    private val userWaitOutcome = UserWaitOutcomeTracker()

    /** JSON `{"seq","outcome","atMs"}`; see [UserWaitOutcomeTracker]. */
    fun lastUserWaitOutcome(): String = userWaitOutcome.toJson()

    /** Latch of the in-flight [open] navigation, counted down by the client. */
    private val pageLoadLatch = AtomicReference<CountDownLatch?>(null)

    private class UserWaiter {
        val latch = CountDownLatch(1)
        val result = AtomicReference<String?>(null)

        fun resolve(outcome: String) {
            if (result.compareAndSet(null, outcome)) latch.countDown()
        }
    }

    private val interceptedResponses = ConcurrentHashMap<String, String>()
    private val interceptedUrls = ConcurrentLinkedQueue<String>()

    private inner class NetworkResponseBridge {
        @JavascriptInterface
        fun onNetworkResponse(url: String?, body: String?) {
            if (url.isNullOrBlank() || body == null || body.toByteArray(Charsets.UTF_8).size > MAX_RESPONSE_BYTES) return
            if (interceptedResponses.put(url, body) == null) interceptedUrls.offer(url)
            while (interceptedResponses.size > MAX_RESPONSE_ENTRIES) {
                interceptedUrls.poll()?.let(interceptedResponses::remove) ?: break
            }
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    /** Creates the hidden WebView on the main thread if it does not exist yet. */
    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(): WebView? {
        webView?.let { return it }
        val latch = CountDownLatch(1)
        val ref = AtomicReference<WebView?>()
        onMain {
            try {
                enableWholeDocumentDrawing()
                val activity = activityRef.get()?.takeUnless { it.isFinishing || it.isDestroyed }
                val context = activity ?: appContext
                val container = FrameLayout(context).apply {
                    layoutParams = ViewGroup.LayoutParams(HEADLESS_CONTAINER_SIZE, HEADLESS_CONTAINER_SIZE)
                    setBackgroundColor(Color.TRANSPARENT)
                    isClickable = false
                    isFocusable = false
                    translationX = -HEADLESS_CONTAINER_SIZE.toFloat()
                    translationY = -HEADLESS_CONTAINER_SIZE.toFloat()
                }
                val wv = WebView(context)
                WebViewUtil.setDefaultSettings(wv)
                wv.settings.apply {
                    domStorageEnabled = true
                    databaseEnabled = true
                    loadWithOverviewMode = true
                    useWideViewPort = true
                    setSupportZoom(true)
                    builtInZoomControls = true
                    displayZoomControls = false
                    setSupportMultipleWindows(true)
                    javaScriptCanOpenWindowsAutomatically = true
                    mediaPlaybackRequiresUserGesture = false
                }
                wv.setBackgroundColor(Color.TRANSPARENT)
                wv.addJavascriptInterface(NetworkResponseBridge(), NETWORK_BRIDGE_NAME)
                wv.webViewClient = createWebViewClient()
                wv.webChromeClient = object : WebChromeClient() {
                    override fun onReceivedTitle(view: WebView?, title: String?) {
                        if (!title.isNullOrBlank()) {
                            _browserState.update { it.copy(title = title) }
                        }
                    }

                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                        consoleMessage?.let { message ->
                            Log.d(
                                LOG_TAG,
                                "${message.messageLevel()}: ${message.message()} " +
                                    "(${urlHostForLog(message.sourceId())}:${message.lineNumber()})",
                            )
                        }
                        return super.onConsoleMessage(consoleMessage)
                    }
                }
                container.addView(
                    wv,
                    FrameLayout.LayoutParams(DEFAULT_VIEWPORT_WIDTH, DEFAULT_VIEWPORT_HEIGHT),
                )
                activity?.window?.decorView?.let { decor ->
                    (decor as? ViewGroup)?.addView(
                        container,
                        ViewGroup.LayoutParams(HEADLESS_CONTAINER_SIZE, HEADLESS_CONTAINER_SIZE),
                    )
                }
                layoutWebView(wv)
                container.post {
                    wv.onWindowFocusChanged(true)
                    wv.requestFocus()
                    Log.d(LOG_TAG, getDebugInfo())
                }
                containerView = container
                webView = wv
                ref.set(wv)
                Log.d(LOG_TAG, "WebView created; attached=${wv.isAttachedToWindow}")
            } catch (error: Throwable) {
                Log.e(LOG_TAG, "Failed to create WebView", error)
                ref.set(null)
            }
            latch.countDown()
        }
        if (!latch.await(5, TimeUnit.SECONDS)) return null
        return ref.get()
    }

    /**
     * Opens [url] and blocks until `onPageFinished` (or a load error) fires or
     * [timeoutMs] elapses.
     */
    fun open(url: String, timeoutMs: Long): Boolean {
        val host = urlHostForLog(url)
        val startedAtMs = System.currentTimeMillis()
        // visible=false is the background/headless flow (no popup);
        // visible=true means the overlay is already up for the user.
        AppLog.i(
            "ScriptBrowser",
            "browser open mulai host=$host timeoutMs=$timeoutMs " +
                "visible=${_browserState.value.visible}",
        )
        val wv = ensureWebView()
        if (wv == null) {
            AppLog.i(
                "ScriptBrowser",
                "browser open hasil=gagal host=$host alasan=webview-null " +
                    "durasiMs=${System.currentTimeMillis() - startedAtMs}",
            )
            return false
        }
        interceptedResponses.clear()
        interceptedUrls.clear()
        val latch = CountDownLatch(1)
        pageLoadLatch.set(latch)
        onMain {
            try {
                _browserState.update { it.copy(url = url) }
                wv.loadUrl(url)
            } catch (error: Throwable) {
                Log.e(LOG_TAG, "Open failed: host=$host", error)
                latch.countDown()
            }
        }
        return try {
            val loaded = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            AppLog.i(
                "ScriptBrowser",
                "browser open hasil=${if (loaded) "ok" else "timeout"} host=$host " +
                    "durasiMs=${System.currentTimeMillis() - startedAtMs}",
            )
            loaded
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            AppLog.i(
                "ScriptBrowser",
                "browser open hasil=dibatalkan host=$host " +
                    "durasiMs=${System.currentTimeMillis() - startedAtMs}",
            )
            false
        } finally {
            pageLoadLatch.compareAndSet(latch, null)
        }
    }

    /**
     * The one WebViewClient for the shared WebView: feeds the network
     * interceptor, counts down the in-flight [open] latch, and keeps
     * [browserState] url/title current for the overlay header (including
     * manual navigation while visible).
     */
    private fun createWebViewClient(): WebViewClient = object : WebViewClient() {
        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            view?.evaluateJavascript(NETWORK_INTERCEPTOR_JS, null)
            if (!url.isNullOrBlank()) _browserState.update { it.copy(url = url) }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            view?.post {
                // While visible the overlay owns the layout; forcing the
                // headless viewport would shrink the page under the user.
                if (!_browserState.value.visible) layoutWebView(view)
                view.onWindowFocusChanged(true)
                Log.d(LOG_TAG, "Page finished: host=${urlHostForLog(url)}\n${getDebugInfo()}")
            }
            if (!url.isNullOrBlank()) _browserState.update { it.copy(url = url) }
            view?.title?.takeIf { it.isNotBlank() }?.let { title ->
                _browserState.update { it.copy(title = title) }
            }
            pageLoadLatch.getAndSet(null)?.countDown()
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?,
        ) {
            if (request?.isForMainFrame == true) {
                pageLoadLatch.getAndSet(null)?.countDown()
            }
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            if (!url.isNullOrBlank()) _browserState.update { it.copy(url = url) }
        }
    }

    // =====================================================================
    // Visible browser — same WebView, reparented into the canvas overlay
    // =====================================================================

    /** Runs [block] on the main thread and waits for it (inline when already there). */
    private fun runOnMainSync(block: () -> Unit): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return try {
                block()
                true
            } catch (_: Throwable) {
                false
            }
        }
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        mainHandler.post {
            try {
                block()
                ok.set(true)
            } catch (_: Throwable) {
                // A view-hierarchy race must never crash the UI thread.
            } finally {
                latch.countDown()
            }
        }
        return try {
            latch.await(5, TimeUnit.SECONDS) && ok.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /**
     * Shows the shared WebView as a visible overlay. Only the state flips
     * here — the canvas observes [browserState] and reparents the view via
     * [attachToOverlay]. The page is not reloaded.
     */
    fun show(): Boolean {
        val wv = ensureWebView()
        if (wv == null) {
            AppLog.i("ScriptBrowser", "browser show hasil=gagal alasan=webview-null")
            return false
        }
        val wasVisible = _browserState.value.visible
        // A fresh popup must not inherit the previous popup's outcome.
        if (!wasVisible) userWaitOutcome.resetForShow()
        val shown = runOnMainSync {
            wv.setBackgroundColor(Color.WHITE)
            _browserState.update {
                it.copy(
                    visible = true,
                    url = wv.url?.takeIf { u -> u.isNotBlank() } ?: it.url,
                    title = wv.title?.takeIf { t -> t.isNotBlank() } ?: it.title,
                )
            }
        }
        AppLog.i(
            "ScriptBrowser",
            "browser show popup=${if (wasVisible) "sudah-tampil" else "tampil"} " +
                "hasil=$shown host=${urlHostForLog(_browserState.value.url)}",
        )
        return shown
    }

    /** Hides the overlay; the canvas returns the WebView to its headless host. */
    fun hide(): Boolean {
        val wasVisible = _browserState.value.visible
        val hidden = if (webView == null) {
            _browserState.update { it.copy(visible = false) }
            true
        } else {
            runOnMainSync {
                _browserState.update { it.copy(visible = false) }
            }
        }
        // Only the visible -> hidden transition is logged; hide() is also
        // called defensively (wait end, cancel) when already hidden.
        if (wasVisible) {
            AppLog.i(
                "ScriptBrowser",
                "browser hide popup=tutup hasil=$hidden " +
                    "host=${urlHostForLog(_browserState.value.url)}",
            )
        }
        return hidden
    }

    fun isVisible(): Boolean = _browserState.value.visible

    /**
     * Shows the overlay and parks the calling (script) thread until the user
     * presses Selesai/Batal ([completeUserWait]), the run is cancelled
     * ([cancelUserWait] / thread interrupt), or [timeoutMs] elapses
     * (non-positive = [DEFAULT_USER_WAIT_MS]). Returns `"done"`,
     * `"cancelled"` or `"timeout"`; the overlay is hidden again on return.
     * Polling in short slices keeps the wait interruptible without ever
     * blocking the main thread.
     */
    fun waitForUser(timeoutMs: Long): String {
        val startedAtMs = System.currentTimeMillis()
        AppLog.i(
            "ScriptBrowser",
            "browser waitForUser mulai timeoutMs=$timeoutMs " +
                "host=${urlHostForLog(_browserState.value.url)}",
        )
        if (!show()) {
            AppLog.i(
                "ScriptBrowser",
                "browser waitForUser hasil=timeout alasan=show-gagal " +
                    "durasiMs=${System.currentTimeMillis() - startedAtMs}",
            )
            return "timeout"
        }
        val waiter = UserWaiter()
        // A newer wait supersedes an older parked one (should not happen
        // with serialized page calls, but never leave a thread parked).
        userWaiter.getAndSet(waiter)?.resolve("cancelled")
        _browserState.update { it.copy(visible = true, waitingForUser = true) }
        val effectiveTimeout = if (timeoutMs > 0) timeoutMs else DEFAULT_USER_WAIT_MS
        val deadline = System.currentTimeMillis() + effectiveTimeout
        var outcome: String? = null
        while (outcome == null) {
            outcome = waiter.result.get()
            if (outcome != null) break
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            try {
                waiter.latch.await(minOf(remaining, USER_WAIT_POLL_MS), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                outcome = "cancelled"
            }
        }
        val result = outcome ?: waiter.result.get() ?: "timeout"
        userWaiter.compareAndSet(waiter, null)
        _browserState.update { it.copy(waitingForUser = false) }
        hide()
        AppLog.i(
            "ScriptBrowser",
            "browser waitForUser hasil=$result " +
                "durasiMs=${System.currentTimeMillis() - startedAtMs} " +
                "host=${urlHostForLog(_browserState.value.url)}",
        )
        return result
    }

    /**
     * Overlay Selesai/Batal buttons: records the outcome for
     * [lastUserWaitOutcome] pollers, resolves a parked [waitForUser]
     * (if any — a challenge-polling script parks none), and hides.
     */
    fun completeUserWait(done: Boolean) {
        val outcome = if (done) "done" else "cancelled"
        val recorded = userWaitOutcome.record(outcome)
        AppLog.i(
            "ScriptBrowser",
            "browser outcome=$outcome seq=${recorded.seq} sumber=overlay " +
                "host=${urlHostForLog(_browserState.value.url)}",
        )
        userWaiter.get()?.resolve(outcome)
        hide()
    }

    /** Script-run cancellation: unblocks [waitForUser] as `"cancelled"`. */
    fun cancelUserWait() {
        val waiter = userWaiter.get()
        // Record only when a wait/popup was actually in flight, so a
        // defensive cancel with nothing shown cannot fake an outcome.
        if (waiter != null || _browserState.value.visible) {
            val recorded = userWaitOutcome.record("cancelled")
            AppLog.i(
                "ScriptBrowser",
                "browser outcome=cancelled seq=${recorded.seq} sumber=run-dibatalkan " +
                    "host=${urlHostForLog(_browserState.value.url)}",
            )
        }
        waiter?.resolve("cancelled")
        _browserState.update { it.copy(waitingForUser = false) }
        hide()
    }

    /**
     * Reparents the shared WebView into the canvas overlay [parent]
     * (MATCH_PARENT). Idempotent — safe to call on every recomposition.
     * The page, history and cookies are untouched.
     */
    fun attachToOverlay(parent: FrameLayout): Boolean {
        val wv = webView ?: ensureWebView() ?: return false
        // Idempotent per recomposition: already hosted, nothing to log.
        if (wv.parent === parent) return true
        val attached = runOnMainSync {
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.setBackgroundColor(Color.WHITE)
            wv.isFocusable = true
            wv.isFocusableInTouchMode = true
            parent.addView(
                wv,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            wv.requestLayout()
            wv.onResume()
            wv.requestFocus()
        }
        AppLog.i(
            "ScriptBrowser",
            "browser overlay attach hasil=$attached " +
                "host=${urlHostForLog(_browserState.value.url)}",
        )
        return attached
    }

    /**
     * Returns the WebView from the overlay to its transparent 1x1 headless
     * host (creating the host attachment again if the Activity changed).
     * No-op when already headless or after [close].
     */
    fun detachFromOverlay() {
        val wv = webView ?: return
        val wasInOverlay = wv.parent != null && wv.parent !== containerView
        runOnMainSync {
            val parent = wv.parent as? ViewGroup ?: return@runOnMainSync
            val container = containerView
            if (parent === container) return@runOnMainSync
            parent.removeView(wv)
            wv.setBackgroundColor(Color.TRANSPARENT)
            if (container != null && webView === wv) {
                if (container.parent == null) {
                    val activity = activityRef.get()?.takeUnless { it.isFinishing || it.isDestroyed }
                    activity?.window?.decorView?.let { decor ->
                        (decor as? ViewGroup)?.addView(
                            container,
                            ViewGroup.LayoutParams(HEADLESS_CONTAINER_SIZE, HEADLESS_CONTAINER_SIZE),
                        )
                    }
                }
                container.addView(
                    wv,
                    FrameLayout.LayoutParams(DEFAULT_VIEWPORT_WIDTH, DEFAULT_VIEWPORT_HEIGHT),
                )
                layoutWebView(wv)
            }
        }
        if (wasInOverlay) {
            AppLog.i(
                "ScriptBrowser",
                "browser overlay detach host=${urlHostForLog(_browserState.value.url)}",
            )
        }
    }

    /** Fills the element matching [selector] with [text] (React/Vue-friendly events). */
    fun type(selector: String, text: String): Boolean {
        val js = """
            (function() {
                var el = document.querySelector(${jsQuote(selector)});
                if (!el) return false;
                try { el.focus(); } catch (e) {}
                el.value = ${jsQuote(text)};
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
                try { el.dispatchEvent(new Event('blur', { bubbles: true })); } catch (e) {}
                return true;
            })()
        """.trimIndent()
        return evaluateJs(js, DEFAULT_EVAL_TIMEOUT_MS) == "true"
    }

    /**
     * Clicks [selector] with a **native touch sequence** (Tahap 30).
     *
     * A plain JS `element.click()` / `dispatchEvent` produces *untrusted* DOM events
     * (`isTrusted === false`) that modern SPA frameworks (React/Vue) and anti-bot
     * gateways (CapCut signup, hCaptcha, Cloudflare Turnstile, ...) routinely ignore,
     * so the page never reacts. To be treated as a genuine screen interaction the click
     * is dispatched as a real [MotionEvent] pair (`ACTION_DOWN` → `ACTION_UP`) at the
     * element's on-screen center through `WebView.dispatchTouchEvent`, which makes the
     * page observe trusted `touchstart/touchend → pointerdown/pointerup →
     * mousedown/mouseup → click` events exactly like a human tap.
     *
     * The WebView is first laid out to the default viewport (same as [screenshot]) so
     * the element's `getBoundingClientRect` coordinates map onto a real coordinate
     * space, and the element is scrolled into view when it sits outside the viewport.
     * DOM coordinates are **CSS pixels** while a [MotionEvent] lives in the view's
     * physical-pixel space, so the bounding box center is multiplied by the live
     * layout-viewport ratio (`viewWidth / window.innerWidth`) before dispatch —
     * without it a tap misses on any page whose density / viewport differs from 1:1.
     * When the element cannot be located (or the native dispatch is rejected) the
     * previous JS event-sequence fallback is used, so the method never crashes and
     * never reports a false negative.
     */
    fun click(selector: String): Boolean {
        val wv = webView ?: ensureWebView() ?: return false
        measureIfNeeded(wv)
        prepareForInteraction(wv)
        val bounds = elementBounds(wv, selector)
        if (bounds != null) {
            val scale = viewportScale(wv) ?: return clickViaJs(selector)
            val viewportLeft = bounds[0] - bounds[4]
            val viewportTop = bounds[1] - bounds[5]
            val cx = ((viewportLeft + bounds[2] / 2f) * scale[0]).roundToInt()
                .coerceIn(0, (wv.width - 1).coerceAtLeast(0))
            val cy = ((viewportTop + bounds[3] / 2f) * scale[1]).roundToInt()
                .coerceIn(0, (wv.height - 1).coerceAtLeast(0))
            if (dispatchNativeTap(wv, cx, cy)) return true
        }
        return clickViaJs(selector)
    }

    /**
     * Ensures the (never-attached) WebView has a real width/height so element
     * coordinates and touch dispatch work in a genuine coordinate space. Uses the
     * same default viewport as [screenshot]; no-op once the view is laid out.
     */
    private fun measureIfNeeded(wv: WebView) {
        if (wv.width > 0 && wv.height > 0) return
        // Visible: the overlay layout owns the size, never force headless dims.
        if (_browserState.value.visible) return
        val latch = CountDownLatch(1)
        onMain {
            try {
                wv.measure(
                    View.MeasureSpec.makeMeasureSpec(DEFAULT_VIEWPORT_WIDTH, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(DEFAULT_VIEWPORT_HEIGHT, View.MeasureSpec.EXACTLY),
                )
                wv.layout(0, 0, wv.measuredWidth, wv.measuredHeight)
                // Kick the compositor: a detached WebView has no window/choreographer to
                // schedule frames on its own, so force one real frame here (same trick as
                // screenshot()). This makes the renderer apply the fresh 1366×768 size and
                // produce up-to-date hit-test geometry before any touch is dispatched.
                drawCompositorFrame(wv)
            } catch (_: Throwable) {
                // Layout is best-effort; touch fallback still applies below.
            }
            latch.countDown()
        }
        try {
            latch.await(1, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Gives the (never-attached) WebView a real "active view" state. A detached WebView
     * has no window / attach info, so Android treats it as non-focusable and without
     * window focus; some WebView input paths (focus steering, touch-mode handling,
     * selection) behave differently for such views and can swallow or reject a synthetic
     * [MotionEvent]. We explicitly enable, focus and "window-focus" the view before a tap.
     * Every step is best-effort and wrapped — a headless edge case must never crash.
     */
    private fun prepareForInteraction(wv: WebView) {
        val latch = CountDownLatch(1)
        onMain {
            try {
                if (!wv.isEnabled) wv.isEnabled = true
                wv.isFocusable = true
                wv.isFocusableInTouchMode = true
                wv.isClickable = true
                wv.setLongClickable(false)
                wv.onWindowFocusChanged(true)
                wv.requestFocus(View.FOCUS_DOWN)
                wv.requestFocusFromTouch()
                if (!_browserState.value.visible) layoutWebView(wv)
            } catch (_: Throwable) {
                // Best-effort focus hints — native dispatch still applies below.
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(DEFAULT_EVAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Returns the CSS-pixel → view-pixel scale factors `[scaleX, scaleY]` for the live
     * layout viewport, or `null` when the page reports no viewport yet.
     *
     * `getBoundingClientRect()` / `window.innerWidth` are **CSS pixels**, but a
     * [MotionEvent] dispatched to the WebView is in the view's own coordinate space
     * (physical pixels). The WebView maps its layout viewport onto its measured box, so
     * the conversion is exactly `viewWidth / window.innerWidth` (and likewise height).
     * Tahap 30 v1 ignored this ratio and tapped raw CSS coordinates — that only lands on
     * the element when the viewport happens to be 1:1, and misses on every hi-dpi
     * device (`device-width` < view px), pages without a viewport meta (980px default)
     * or any page that zooms. This also polls `window.innerWidth` until it stabilises so
     * the scale is computed after the renderer picks up the freshly-measured viewport
     * size, not from a stale one.
     */
    private fun viewportScale(wv: WebView): FloatArray? {
        var innerW = 0f
        var innerH = 0f
        for (attempt in 0 until VIEWPORT_SETTLE_TRIES) {
            val raw = evaluateJs(
                "JSON.stringify([window.innerWidth || 0, window.innerHeight || 0])",
                DEFAULT_EVAL_TIMEOUT_MS,
            )
            val dims = parseFloatArray(raw)
            if (dims != null && dims[0] > 0f && dims[1] > 0f) {
                if (innerW > 0f && dims[0] == innerW && dims[1] == innerH) {
                    innerW = dims[0]
                    innerH = dims[1]
                    break
                }
                innerW = dims[0]
                innerH = dims[1]
            }
            if (attempt < VIEWPORT_SETTLE_TRIES - 1) sleep(POLL_INTERVAL_MS)
        }
        if (innerW <= 0f || innerH <= 0f) return null
        return floatArrayOf(
            (wv.width.toFloat() / innerW).coerceIn(MIN_TAP_SCALE, MAX_TAP_SCALE),
            (wv.height.toFloat() / innerH).coerceIn(MIN_TAP_SCALE, MAX_TAP_SCALE),
        )
    }

    /** Parses a JSON float array string (`[a, b, c, ...]`) or null on any failure. */
    private fun parseFloatArray(raw: String?): FloatArray? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return null
        return try {
            val arr = JSONArray(trimmed)
            FloatArray(arr.length()) { i -> arr.getDouble(i).toFloat() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Returns document-space bounds as `[left, top, width, height, scrollX, scrollY]`.
     * The page is physically scrolled first, then the geometry is read again after the
     * renderer settles. Keeping document and viewport coordinates separate prevents a
     * scrolled element's Y coordinate from being tapped twice-offset or off-screen.
     */
    private fun elementBounds(wv: WebView, selector: String): FloatArray? {
        val scrollJs = """
            (function() {
                var el = document.querySelector(${jsQuote(selector)});
                if (!el) return false;
                try { el.scrollIntoView({ block: 'center', inline: 'center' }); }
                catch (e) { try { el.scrollIntoView(); } catch (e2) {} }
                return true;
            })()
        """.trimIndent()
        if (evaluateJs(scrollJs, DEFAULT_EVAL_TIMEOUT_MS) != "true") return null
        sleep(TAP_SETTLE_MS)
        forceCompositorFrame(wv)

        val boundsJs = """
            (function() {
                var el = document.querySelector(${jsQuote(selector)});
                if (!el) return null;
                var r = el.getBoundingClientRect();
                if (!r || r.width <= 0 || r.height <= 0) return null;
                var sx = window.scrollX || window.pageXOffset || 0;
                var sy = window.scrollY || window.pageYOffset || 0;
                return [r.left + sx, r.top + sy, r.width, r.height, sx, sy];
            })()
        """.trimIndent()
        val values = parseFloatArray(evaluateJs(boundsJs, DEFAULT_EVAL_TIMEOUT_MS)) ?: return null
        return values.takeIf { it.size >= 6 }
    }

    /**
     * Dispatches a trusted screen tap at `(x, y)` through the Android input pipeline:
     * `ACTION_DOWN` → short gap → `ACTION_UP`, each as a touchscreen-sourced
     * [MotionEvent]. This is what makes the page see `isTrusted: true` events instead
     * of the synthetic (untrusted) DOM events a JS `el.click()` produces.
     */
    private fun dispatchNativeTap(wv: WebView, x: Int, y: Int): Boolean {
        val downTime = SystemClock.uptimeMillis()

        val downLatch = CountDownLatch(1)
        val downRef = AtomicReference(false)
        onMain {
            try {
                val down = MotionEvent.obtain(
                    downTime, downTime, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), 0,
                ).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                val handled = wv.dispatchTouchEvent(down)
                down.recycle()
                downRef.set(handled)
            } catch (_: Throwable) {
                downRef.set(false)
            } finally {
                downLatch.countDown()
            }
        }
        if (!awaitLatch(downLatch)) return false

        // A realistic tap has a few ms between finger-down and finger-up; this also
        // lets the page start its press/ripple handling before the release arrives.
        try {
            Thread.sleep(TAP_GAP_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }

        val upLatch = CountDownLatch(1)
        val upRef = AtomicReference(false)
        onMain {
            try {
                val up = MotionEvent.obtain(
                    downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), 0,
                ).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                val handled = wv.dispatchTouchEvent(up)
                up.recycle()
                upRef.set(handled)
            } catch (_: Throwable) {
                upRef.set(false)
            } finally {
                upLatch.countDown()
            }
        }
        if (!awaitLatch(upLatch)) return downRef.get()
        val handled = downRef.get() || upRef.get()
        if (handled) {
            forceCompositorFrame(wv)
            sleep(POST_TAP_SETTLE_MS)
            forceCompositorFrame(wv)
        }
        return handled
    }

    /** Blocks the calling (script) thread on [latch] until it opens or the timeout hits. */
    private fun awaitLatch(latch: CountDownLatch): Boolean = try {
        latch.await(DEFAULT_EVAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    /** Fallback: the classic synthetic pointer/mouse click sequence, straight to JS. */
    private fun clickViaJs(selector: String): Boolean {
        val js = """
            (function() {
                var el = document.querySelector(${jsQuote(selector)});
                if (!el) return false;
                var opts = { bubbles: true, cancelable: true, view: window };
                try {
                    el.dispatchEvent(new MouseEvent('pointerdown', opts));
                    el.dispatchEvent(new MouseEvent('mousedown', opts));
                    el.dispatchEvent(new MouseEvent('pointerup', opts));
                    el.dispatchEvent(new MouseEvent('mouseup', opts));
                    el.dispatchEvent(new MouseEvent('click', opts));
                } catch (e) {
                    el.click();
                }
                return true;
            })()
        """.trimIndent()
        return evaluateJs(js, DEFAULT_EVAL_TIMEOUT_MS) == "true"
    }

    /** Polls the live DOM until [selector] exists or [timeoutMs] elapses. */
    fun waitForSelector(selector: String, timeoutMs: Long): Boolean {
        val probe = "(document.querySelector(${jsQuote(selector)}) !== null)"
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (evaluateJs(probe, DEFAULT_EVAL_TIMEOUT_MS) == "true") return true
            if (System.currentTimeMillis() >= deadline) return false
            try {
                Thread.sleep(POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return false
            }
        }
    }

    /** Waits until an SPA has mounted meaningful body content. */
    fun waitForRender(timeoutMs: Long = DEFAULT_RENDER_TIMEOUT_MS): Boolean {
        val probe = """
            (function() {
                try {
                    var body = document.body;
                    if (!body) return false;
                    var html = body.innerHTML || '';
                    return html.length >= 100 && body.childElementCount > 0;
                } catch (e) {
                    return false;
                }
            })()
        """.trimIndent()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (evaluateJs(probe, DEFAULT_EVAL_TIMEOUT_MS) == "true") return true
            if (System.currentTimeMillis() >= deadline) return false
            if (!sleep(RENDER_POLL_INTERVAL_MS)) return false
        }
    }

    /** Snapshot used to compare browser UI and script-mode renderer state in Logcat. */
    fun getDebugInfo(): String {
        val wv = webView ?: return "WebView: null"
        val settings = wv.settings
        return """
            WebView Debug Info:
            - Width: ${wv.width}, Height: ${wv.height}
            - Is Attached: ${wv.isAttachedToWindow}
            - Has Window Focus: ${wv.hasWindowFocus()}
            - Is Focusable: ${wv.isFocusable}
            - JS Enabled: ${settings.javaScriptEnabled}
            - DOM Storage: ${settings.domStorageEnabled}
            - UserAgent: ${settings.userAgentString}
            - Load With Overview: ${settings.loadWithOverviewMode}
            - Use Wide Viewport: ${settings.useWideViewPort}
        """.trimIndent()
    }

    /** Returns the newest captured response whose URL contains [urlPattern]. */
    fun interceptedResponse(urlPattern: String): String {
        if (urlPattern.isBlank()) return ""
        return interceptedResponses.entries
            .lastOrNull { (url, _) -> url.contains(urlPattern, ignoreCase = true) }
            ?.value.orEmpty()
    }

    /** Runs [script] in the live page and returns the raw JSON-encoded result. */
    fun evaluate(script: String): String =
        evaluateJs(script, DEFAULT_EVAL_TIMEOUT_MS) ?: "null"

    /** Returns the current fully-rendered HTML (JSON-decoded). */
    fun getHtml(): String {
        val raw = evaluateJs("document.documentElement.outerHTML", DEFAULT_EVAL_TIMEOUT_MS) ?: return ""
        return unquoteJson(raw)
    }

    /** Releases the hidden WebView and frees its memory (safe to call repeatedly). */
    fun close() {
        userWaiter.getAndSet(null)?.resolve("cancelled")
        _browserState.update { VisibleBrowserState() }
        onMain {
            val wv = webView
            webView = null
            containerView?.let { container ->
                try {
                    (container.parent as? ViewGroup)?.removeView(container)
                    container.removeAllViews()
                } catch (_: Throwable) {
                    // The Activity may already have removed its decor hierarchy.
                }
            }
            containerView = null
            wv?.let { view ->
                try {
                    view.stopLoading()
                    view.removeAllViews()
                    view.destroy()
                } catch (_: Throwable) {
                    // Already destroyed — nothing else to free.
                }
            }
        }
    }

    // =====================================================================
    // Tahap 25 — General-purpose automation commands (Playwright-like subset)
    // =====================================================================

    /** Pauses the calling (script) thread for [ms] ms — no main-thread hop needed. */
    fun sleep(ms: Long): Boolean = try {
        Thread.sleep(ms.coerceAtLeast(0))
        true
    } catch (_: InterruptedException) {
        false
    }

    /** Current page URL (via the live DOM), or `""` when no page is open. */
    fun url(): String {
        val raw = evaluateJs("location.href", DEFAULT_EVAL_TIMEOUT_MS) ?: return ""
        return unquoteJson(raw)
    }

    /** Current page title (via the live DOM), or `""` when no page is open. */
    fun title(): String {
        val raw = evaluateJs("document.title", DEFAULT_EVAL_TIMEOUT_MS) ?: return ""
        return unquoteJson(raw)
    }

    /** Navigates the WebView back one history entry. */
    fun goBack(): Boolean = navigate { it.goBack() }

    /** Navigates the WebView forward one history entry. */
    fun goForward(): Boolean = navigate { it.goForward() }

    /** Reloads the current page. */
    fun reload(): Boolean = navigate { it.reload() }

    /** Stops the current page load. */
    fun stop(): Boolean = navigate { it.stopLoading() }

    /**
     * Polls `document.readyState` until it reaches the target for [state] or
     * [timeoutMs] elapses. `"load"`/`"complete"` target `complete`;
     * `"domcontentloaded"`/`"interactive"` target `interactive`.
     */
    fun waitForLoad(state: String, timeoutMs: Long): Boolean {
        val target = when (state.trim().lowercase()) {
            "domcontentloaded", "interactive" -> "interactive"
            else -> "complete"
        }
        val probe = "(document.readyState === ${jsQuote(target)})"
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (evaluateJs(probe, DEFAULT_EVAL_TIMEOUT_MS) == "true") return true
            if (System.currentTimeMillis() >= deadline) return false
            try {
                Thread.sleep(POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return false
            }
        }
    }

    /**
     * Draws the rendered page into a bitmap and writes it as a PNG to [path] (when
     * absolute / non-blank) or a timestamped file under the app cache. Returns the
     * absolute path of the written file, or `""` on any failure.
     */
    fun screenshot(path: String, quality: Int): String {
        val wv = webView ?: return ""
        measureIfNeeded(wv)
        val metrics = parseFloatArray(
            evaluateJs(
                """
                    (function() {
                        var d = document.documentElement, b = document.body;
                        var h = Math.max(d ? d.scrollHeight : 0, d ? d.offsetHeight : 0,
                            b ? b.scrollHeight : 0, b ? b.offsetHeight : 0,
                            window.innerHeight || 0);
                        return [h, window.innerWidth || 0, window.scrollX || 0, window.scrollY || 0];
                    })()
                """.trimIndent(),
                DEFAULT_EVAL_TIMEOUT_MS,
            ),
        )
        val cssHeight = metrics?.getOrNull(0)?.takeIf { it > 0f } ?: DEFAULT_VIEWPORT_HEIGHT.toFloat()
        val cssWidth = metrics?.getOrNull(1)?.takeIf { it > 0f } ?: DEFAULT_VIEWPORT_WIDTH.toFloat()
        val documentScrollX = metrics?.getOrNull(2)?.roundToInt() ?: 0
        val documentScrollY = metrics?.getOrNull(3)?.roundToInt() ?: 0
        val captureWidth = wv.width.takeIf { it > 0 } ?: DEFAULT_VIEWPORT_WIDTH
        val captureHeight = (cssHeight * captureWidth / cssWidth).roundToInt()
            .coerceIn(DEFAULT_VIEWPORT_HEIGHT, MAX_SCREENSHOT_HEIGHT)

        evaluateJs("window.scrollTo(0, 0); true", DEFAULT_EVAL_TIMEOUT_MS)
        val latch = CountDownLatch(1)
        val ref = AtomicReference<Bitmap?>()
        onMain {
            val oldWidth = wv.width.takeIf { it > 0 } ?: DEFAULT_VIEWPORT_WIDTH
            val oldHeight = wv.height.takeIf { it > 0 } ?: DEFAULT_VIEWPORT_HEIGHT
            val oldViewScrollX = wv.scrollX
            val oldViewScrollY = wv.scrollY
            try {
                wv.measure(
                    View.MeasureSpec.makeMeasureSpec(captureWidth, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(captureHeight, View.MeasureSpec.EXACTLY),
                )
                wv.layout(0, 0, captureWidth, captureHeight)
                wv.scrollTo(0, 0)
                wv.invalidate()
                val bitmap = Bitmap.createBitmap(captureWidth, captureHeight, Bitmap.Config.ARGB_8888)
                wv.draw(Canvas(bitmap))
                ref.set(bitmap)
            } catch (_: Throwable) {
                ref.set(null)
            } finally {
                try {
                    wv.measure(
                        View.MeasureSpec.makeMeasureSpec(oldWidth, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(oldHeight, View.MeasureSpec.EXACTLY),
                    )
                    wv.layout(0, 0, oldWidth, oldHeight)
                    wv.scrollTo(oldViewScrollX, oldViewScrollY)
                    wv.requestLayout()
                    wv.invalidate()
                } catch (_: Throwable) {
                    // Preserve the screenshot result even if restoring the detached view fails.
                }
            }
            latch.countDown()
        }
        if (!latch.await(DEFAULT_EVAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return ""
        evaluateJs(
            "window.scrollTo($documentScrollX, $documentScrollY); true",
            DEFAULT_EVAL_TIMEOUT_MS,
        )
        forceCompositorFrame(wv)
        val bitmap = ref.get() ?: return ""
        return try {
            val dir = File(appContext.cacheDir, SCREENSHOT_DIR).apply { mkdirs() }
            val file = if (path.isNotBlank()) {
                File(path).apply { parentFile?.mkdirs() }
            } else {
                File(dir, "shot_${System.currentTimeMillis()}.png")
            }
            FileOutputStream(file).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, quality, out) }
            file.absolutePath
        } catch (_: Throwable) {
            ""
        } finally {
            bitmap.recycle()
        }
    }

    // =====================================================================
    // Tahap 29 — Scrolling (Puppeteer-like): scrollTo / scrollBottom
    // =====================================================================

    /** Scrolls the live page to the absolute viewport coordinates `(x, y)`. */
    fun scrollTo(x: Int, y: Int): Boolean {
        val js = "window.scrollTo($x, $y); true"
        return evaluateJs(js, DEFAULT_EVAL_TIMEOUT_MS) == "true"
    }

    /** Scrolls the live page to the bottom, triggering lazy-load / infinite scroll. */
    fun scrollBottom(): Boolean {
        val js = """
            (function() {
                var max = document.documentElement.scrollHeight - window.innerHeight;
                if (max > 0) { window.scrollTo(0, max); } else { window.scrollTo(0, document.body.scrollHeight); }
                return true;
            })()
        """.trimIndent()
        return evaluateJs(js, DEFAULT_EVAL_TIMEOUT_MS) == "true"
    }

    /** Cookies of the current page as a JSON array string, synced with OkHttp's jar. */
    fun getCookies(): String {
        val pageUrl = url()
        if (pageUrl.isEmpty()) return "[]"
        val cookieHeader = CookieManager.getInstance().getCookie(pageUrl) ?: return "[]"
        val host = runCatching { java.net.URI(pageUrl).host }.getOrNull() ?: ""
        val array = JSONArray()
        cookieHeader.split(";").forEach { part ->
            val separator = part.indexOf('=')
            if (separator > 0) {
                val name = part.substring(0, separator).trim()
                val value = part.substring(separator + 1).trim()
                val entry = JSONObject()
                    .put("name", name)
                    .put("value", value)
                    .put("domain", host)
                    .put("path", "/")
                    .put("url", pageUrl)
                array.put(entry)
            }
        }
        return array.toString()
    }

    /**
     * Sets a cookie from its JSON representation. Accepts either a full object
     * `{ "name", "value", "url"?, "domain"?, "path"? }` or a raw `"name=value"` string.
     * Without an explicit [JSONObject.url] the current page URL is used.
     */
    fun setCookie(cookieJson: String): Boolean {
        if (cookieJson.isBlank()) return false
        val cookie = try {
            val obj = JSONObject(cookieJson)
            val name = obj.optString("name")
            val value = obj.optString("value")
            if (name.isBlank()) return false
            val url = obj.optString("url").ifBlank { url() }
            val cookieString = buildString {
                append(name).append('=').append(value)
                append("; path=").append(obj.optString("path", "/"))
                val domain = obj.optString("domain")
                if (domain.isNotBlank()) append("; domain=").append(domain)
            }
            url to cookieString
        } catch (_: Exception) {
            // Raw "name=value" form falls back to the current page.
            val url = url()
            if (url.isBlank()) return false
            url to cookieJson
        }
        if (cookie.first.isBlank()) return false
        return try {
            CookieManager.getInstance().setCookie(cookie.first, cookie.second)
            CookieManager.getInstance().flush()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Clears every WebView cookie (shared with OkHttp via AndroidCookieJar). */
    fun clearCookies(): Boolean = try {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        true
    } catch (_: Throwable) {
        false
    }

    /** Runs [action] (navigation) on the main thread and returns whether it applied. */
    private fun navigate(action: (WebView) -> Unit): Boolean {
        val wv = webView ?: return false
        val latch = CountDownLatch(1)
        val ref = AtomicReference(false)
        onMain {
            try {
                action(wv)
                ref.set(true)
            } catch (_: Throwable) {
                ref.set(false)
            }
            latch.countDown()
        }
        if (!latch.await(DEFAULT_EVAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return false
        return ref.get()
    }

    /** Forces a frame for the detached WebView so scroll/SPA state reaches Chromium. */
    private fun forceCompositorFrame(wv: WebView) {
        val latch = CountDownLatch(1)
        onMain {
            try {
                wv.invalidate()
                drawCompositorFrame(wv)
            } finally {
                latch.countDown()
            }
        }
        awaitLatch(latch)
    }

    private fun drawCompositorFrame(wv: WebView) {
        if (wv.width <= 0 || wv.height <= 0) return
        var scratch: Bitmap? = null
        try {
            scratch = Bitmap.createBitmap(wv.width, wv.height, Bitmap.Config.ARGB_8888)
            wv.draw(Canvas(scratch))
        } catch (_: Throwable) {
            // Best-effort: invalidation and the following DOM poll can still settle it.
        } finally {
            scratch?.recycle()
        }
    }

    private fun layoutWebView(wv: WebView) {
        wv.measure(
            View.MeasureSpec.makeMeasureSpec(DEFAULT_VIEWPORT_WIDTH, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(DEFAULT_VIEWPORT_HEIGHT, View.MeasureSpec.EXACTLY),
        )
        wv.layout(0, 0, wv.measuredWidth, wv.measuredHeight)
    }

    /** Runs [js] on the main thread and returns the callback value, or null on failure. */
    private fun evaluateJs(js: String, timeoutMs: Long): String? {
        val wv = webView ?: ensureWebView() ?: return null
        val latch = CountDownLatch(1)
        val ref = AtomicReference<String?>()
        onMain {
            try {
                wv.evaluateJavascript(js) { value ->
                    ref.set(value)
                    latch.countDown()
                }
            } catch (_: Throwable) {
                ref.set(null)
                latch.countDown()
            }
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
        return ref.get()
    }

    /** Decodes WebView's JSON-encoded callback string back into a plain string. */
    private fun unquoteJson(value: String): String = try {
        JSONTokener(value).nextValue() as? String ?: value
    } catch (_: Exception) {
        value
    }

    private companion object {
        val wholeDocumentDrawingEnabled = AtomicBoolean(false)
        const val DEFAULT_EVAL_TIMEOUT_MS = 5_000L
        const val DEFAULT_RENDER_TIMEOUT_MS = 10_000L
        const val RENDER_POLL_INTERVAL_MS = 200L
        const val POLL_INTERVAL_MS = 150L
        const val SCREENSHOT_DIR = "browser_screenshots"
        const val DEFAULT_VIEWPORT_WIDTH = 1366
        const val DEFAULT_VIEWPORT_HEIGHT = 768
        const val MAX_SCREENSHOT_HEIGHT = 5_000
        const val TAP_GAP_MS = 80L
        const val TAP_SETTLE_MS = 120L
        const val POST_TAP_SETTLE_MS = 250L
        const val VIEWPORT_SETTLE_TRIES = 3
        const val MIN_TAP_SCALE = 0.1f
        const val MAX_TAP_SCALE = 10f
        const val MAX_RESPONSE_BYTES = 1024 * 1024
        const val MAX_RESPONSE_ENTRIES = 64
        const val NETWORK_BRIDGE_NAME = "RoCatBrowserBridge"
        const val HEADLESS_CONTAINER_SIZE = 1
        const val DEFAULT_USER_WAIT_MS = 5L * 60 * 1000
        const val USER_WAIT_POLL_MS = 100L
        const val LOG_TAG = "HeadlessWebView"

        val NETWORK_INTERCEPTOR_JS = """
            (function() {
                if (window.__rocatNetworkInterceptorInstalled) return;
                window.__rocatNetworkInterceptorInstalled = true;
                var bridge = window.RoCatBrowserBridge;
                function report(url, body) {
                    try {
                        if (!bridge || !bridge.onNetworkResponse || typeof body !== 'string') return;
                        if (new Blob([body]).size > 1048576) return;
                        bridge.onNetworkResponse(String(url || ''), body);
                    } catch (e) {}
                }
                if (window.fetch) {
                    var originalFetch = window.fetch;
                    window.fetch = function() {
                        var requestUrl = arguments[0] && arguments[0].url ? arguments[0].url : arguments[0];
                        return originalFetch.apply(this, arguments).then(function(response) {
                            try {
                                response.clone().text().then(function(body) { report(response.url || requestUrl, body); }, function() {});
                            } catch (e) {}
                            return response;
                        });
                    };
                }
                var originalOpen = XMLHttpRequest.prototype.open;
                var originalSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open = function(method, url) {
                    this.__rocatRequestUrl = url;
                    return originalOpen.apply(this, arguments);
                };
                XMLHttpRequest.prototype.send = function() {
                    this.addEventListener('load', function() {
                        try {
                            if (!this.responseType || this.responseType === 'text' || this.responseType === 'json') {
                                var body = this.responseType === 'json' ? JSON.stringify(this.response) : this.responseText;
                                report(this.responseURL || this.__rocatRequestUrl, body);
                            }
                        } catch (e) {}
                    });
                    return originalSend.apply(this, arguments);
                };
            })();
        """.trimIndent()

        fun enableWholeDocumentDrawing() {
            if (!wholeDocumentDrawingEnabled.compareAndSet(false, true)) return
            try {
                WebView.enableSlowWholeDocumentDraw()
            } catch (_: Throwable) {
                // Must be called before the first WebView; older/already-started providers may reject it.
            }
        }
    }
}

/** Quotes a Kotlin string for safe injection into a JS string literal. */
private fun jsQuote(value: String): String =
    "\"" + value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t") + "\""
