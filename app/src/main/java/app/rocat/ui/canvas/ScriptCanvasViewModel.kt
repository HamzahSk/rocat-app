package app.rocat.ui.canvas

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import app.rocat.core.common.injekt.Injekt
import app.rocat.core.common.log.AppLog
import app.rocat.core.viewmodel.StateViewModel
import app.rocat.data.script.ScriptManager
import app.rocat.domain.script.ExecuteScript
import app.rocat.domain.script.GetScripts
import app.rocat.scripting.ScriptSettingsManager
import app.rocat.scripting.HeadlessWebViewManager
import app.rocat.scripting.VisibleBrowserState
import app.rocat.scripting.api.ScriptResult
import app.rocat.scripting.api.ScriptBrowserBridge
import app.rocat.scripting.api.ScriptUiBridge
import app.rocat.scripting.api.baseUrlFromMatches
import app.rocat.scripting.api.effectiveMediaHeaders
import app.rocat.scripting.api.model.Script
import app.rocat.storage.StorageManager
import app.rocat.ui.components.ScriptUIComponent
import app.rocat.ui.components.fieldValue
import app.rocat.ui.components.normalizeButtonIcon
import app.rocat.ui.components.normalizeButtonVariant
import app.rocat.ui.components.normalizeButtonWidth
import app.rocat.ui.components.parseBadgeGroup
import app.rocat.ui.components.parseComponents
import app.rocat.ui.components.parseGrid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * The engine behind the [ScriptCanvasScreen]: a per-script, mihon-like "extension tab".
 *
 * Unlike the removed shared Playground picker, this screen owns exactly one script. When it loads
 * it clears the canvas and invokes the script's `onLaunch()` function once per script key
 * (again only when the source changes while no handler is running — see [CanvasLaunchGate];
 * a render never cancels a handler), letting the script draw its own initial UI through the
 * global `RoCatUI` object. From then on every tap/branch is script-driven:
 *
 *  - `RoCatUI.addInput`/`addButton` rebuild search forms; pressing a button forwards the
 *    collected inputs to the named JS function.
 *  - `RoCatUI.addGrid` renders a (mihon-style) media grid whose tiles call back into JS
 *    (JSON payload as a string) — the script then "navigates" by calling `RoCatUI.clear()`
 *    and redrawing, e.g. a Search list -> Manga Detail flow.
 *  - Tahap 35: rich controls (`checkbox`/`toggle`/`dropdown`/`number`/`colorpicker`/
 *    `textarea`/`autocomplete`) and flexible layouts (`layout` row/column/grid, `group`)
 *    are collected/updated recursively (also inside nested containers).
 *
 * Bridge callbacks are marshalled to the main thread and guarded by a session token so a
 * stale render can never wipe a newer one. Returns of `null`/`undefined` handlers are
 * flattened to empty so the console only shows real output/errors.
 */
class ScriptCanvasViewModel(
    private val scriptId: String,
    activityContext: Context? = null,
    private val getScripts: GetScripts = Injekt.get(),
    private val scriptManager: ScriptManager = Injekt.get(),
    private val storageManager: StorageManager = Injekt.get(),
    private val browserBridge: ScriptBrowserBridge = Injekt.get(),
    private val settingsManager: ScriptSettingsManager = Injekt.get(),
    private val headlessWebViewManager: HeadlessWebViewManager = Injekt.get(),
) : StateViewModel<ScriptCanvasViewModel.State>(State()) {

    init {
        headlessWebViewManager.bindActivity(activityContext)
    }

    data class State(
        val script: Script? = null,
        val loaded: Boolean = false,
        /** Run lifecycle (idle/running/cancelling + final output); see [CanvasRunState]. */
        val run: CanvasRunState = CanvasRunState(),
    ) {
        /** True while a run is running *or still cancelling* — buttons stay disabled. */
        val executing: Boolean get() = run.isBusy
        val cancelling: Boolean get() = run.phase == CanvasRunPhase.CANCELLING
        val executingFunction: String? get() = run.functionName
        val output: String get() = run.output
    }

    /** The ordered, script-driven list of components rendered by the canvas. */
    val uiComponents: SnapshotStateList<ScriptUIComponent> = mutableStateListOf()

    /** History suggestions (historyKey -> values) for autocomplete inputs. */
    val historyState: SnapshotStateMap<String, List<String>> = mutableStateMapOf()

    private val historyLoaded = mutableSetOf<String>()

    /** Incremented whenever the script calls `RoCat.openSettings()`; the screen observes
     *  this and navigates to the per-script settings page. */
    private val _openSettingsRequest = MutableStateFlow(0L)
    val openSettingsRequest: StateFlow<Long> = _openSettingsRequest.asStateFlow()

    /**
     * Visible-browser overlay state of the shared WebView. The screen
     * renders the overlay (reparenting the manager's WebView) whenever
     * [VisibleBrowserState.visible] is true.
     */
    val browserState: StateFlow<VisibleBrowserState> = headlessWebViewManager.browserState

    /** Overlay Selesai (true) / Batal (false): resolves a parked waitForUser. */
    fun completeUserWait(done: Boolean) = headlessWebViewManager.completeUserWait(done)

    /** Reparents the shared WebView into the overlay host (idempotent). */
    fun attachBrowserOverlay(parent: android.widget.FrameLayout): Boolean =
        headlessWebViewManager.attachToOverlay(parent)

    /** Returns the shared WebView to its headless host when the overlay leaves. */
    fun detachBrowserOverlay() = headlessWebViewManager.detachFromOverlay()

    /**
     * The currently running script execution (onLaunch render or a button /
     * grid handler), if any — the job [cancelRun] cancels. All run-state
     * transitions happen on the main thread (UI taps, [viewModelScope]
     * completions), so this and [nextRunId] need no synchronization; the
     * script itself runs on the engine's dispatcher.
     */
    private var executionJob: Job? = null

    private var nextRunId: Long = 0L

    val isRunning: Boolean get() = state.value.run.isBusy

    /**
     * Cancels the running script: the phase becomes CANCELLING (not idle —
     * the job may still be unwinding), queued UI updates from the cancelled
     * run are dropped, a parked `waitForUser` resolves as "cancelled" so
     * the script thread unblocks and the overlay hides, and the coroutine
     * is cancelled — QuickJS interrupts evaluation and cancels in-flight
     * async host calls (fetchAsync's OkHttp call, timers); Rhino is
     * best-effort and stops at its next bridge/instruction boundary. The
     * state only returns to idle, with "Run dibatalkan." as the final
     * output, when the job actually ends ([finishRun]); progress logs
     * already drawn stay on the canvas. A second press while cancelling
     * is a no-op.
     */
    fun cancelRun() {
        val cancelling = state.value.run.requestCancel() ?: return
        AppLog.i(
            "ScriptRun",
            "run dibatalkan user scriptId=$scriptId " +
                "scriptName=${state.value.script?.name} handler=${cancelling.functionName} " +
                "runId=${cancelling.runId} kind=${cancelling.kind}",
        )
        mutableState.update { it.copy(run = cancelling) }
        // Drop bridge updates the cancelled run already queued on the main
        // thread, so no orphan log/component lands after the cancel. The
        // next run reads the new session when it calls the bridge.
        uiSession++
        headlessWebViewManager.cancelUserWait()
        executionJob?.cancel()
    }

    /** Start time + handler per in-flight runId, for finish-duration logs
     *  (including a superseded run reporting stale). Main thread only. */
    private val runStartedAtMs = mutableMapOf<Long, Pair<String, Long>>()

    /**
     * Single launch path for every run (onLaunch render, button handler,
     * grid handler) so cancel/finish wiring cannot diverge per entry point.
     * Returns false without launching (and logs why) when the run is
     * rejected because another run is busy. [supersedeOnLaunch] is only for
     * an automatic render replacing a still-running previous render — it
     * can never replace a handler ([CanvasRunState.supersedeOnLaunch]
     * returns null then, and [CanvasLaunchGate] never asks it to).
     *
     * Whatever the engine returns or throws, the run is finished exactly
     * once through [finishRun]: success, formatted failure, or cancelled —
     * including an engine that converts the interrupt into a Failure result
     * or a script that catches it and returns normally after Batal.
     */
    private fun launchRun(
        functionName: String,
        kind: CanvasRunKind,
        supersedeOnLaunch: Boolean = false,
        formatFailure: (String) -> String,
        successMessage: (String) -> String,
        block: suspend () -> ScriptResult,
    ): Boolean {
        val current = state.value.run
        val runId = nextRunId + 1
        val started = if (supersedeOnLaunch) {
            current.supersedeOnLaunch(runId, functionName)
        } else {
            current.start(runId, functionName, kind)
        }
        if (started == null) {
            AppLog.i(
                "ScriptRun",
                if (kind == CanvasRunKind.HANDLER) {
                    CanvasRunLog.handlerRejectedBusy(scriptId, functionName, current)
                } else {
                    CanvasRunLog.onLaunchIgnored(
                        scriptId,
                        CanvasLaunchDecision.IGNORED_RUN_ACTIVE,
                        current,
                    )
                },
            )
            return false
        }
        nextRunId = runId
        if (supersedeOnLaunch && current.isBusy) {
            // The replaced render's late completion carries its old runId
            // and is ignored by finishRun; unblock a parked waitForUser
            // first so its script thread can actually unwind.
            headlessWebViewManager.cancelUserWait()
            executionJob?.cancel()
            AppLog.i(
                "ScriptRun",
                CanvasRunLog.superseded(scriptId, functionName, current.runId, runId),
            )
        }
        runStartedAtMs[runId] = functionName to System.currentTimeMillis()
        mutableState.update { it.copy(run = started) }
        AppLog.i("ScriptRun", CanvasRunLog.runStarted(scriptId, functionName, runId, kind))
        executionJob = viewModelScope.launch {
            try {
                val result = block()
                if (!currentCoroutineContext().isActive) {
                    finishRun(runId, CanvasRunOutcome.CANCELLED, "")
                } else {
                    when (result) {
                        is ScriptResult.Success ->
                            finishRun(runId, CanvasRunOutcome.SUCCEEDED, successMessage(result.value))
                        is ScriptResult.Failure -> {
                            val formatted = formatFailure(result.error)
                            // Blank = deliberately suppressed (e.g. a script
                            // without onLaunch is a blank canvas, not an
                            // error); only real failures hit the error log.
                            if (formatted.isNotBlank()) {
                                AppLog.e(
                                    "ScriptRun",
                                    "run gagal scriptId=$scriptId " +
                                        "scriptName=${state.value.script?.name} " +
                                        "handler=$functionName error=${result.error}",
                                )
                            }
                            finishRun(runId, CanvasRunOutcome.FAILED, formatted)
                        }
                    }
                }
            } catch (e: CancellationException) {
                finishRun(runId, CanvasRunOutcome.CANCELLED, "")
                throw e
            } catch (e: Throwable) {
                if (!currentCoroutineContext().isActive) {
                    finishRun(runId, CanvasRunOutcome.CANCELLED, "")
                } else {
                    AppLog.e(
                        "ScriptRun",
                        "run exception scriptId=$scriptId " +
                            "scriptName=${state.value.script?.name} handler=$functionName",
                        e,
                    )
                    finishRun(
                        runId,
                        CanvasRunOutcome.FAILED,
                        formatFailure(e.message ?: e.javaClass.simpleName),
                    )
                }
            }
        }
        return true
    }

    /**
     * Lands a finished run in the state, unless it is stale (superseded).
     * Only then is [executionJob] released, so a new run can start exactly
     * when the previous one is truly over — never while it is cancelling.
     * After an applied finish, a render parked by [launchGate] (source
     * changed while a handler was busy) starts now that the canvas is idle.
     */
    private fun finishRun(runId: Long, outcome: CanvasRunOutcome, message: String) {
        val (handler, startedAtMs) = runStartedAtMs.remove(runId) ?: ("" to 0L)
        val durationMs = if (startedAtMs > 0) System.currentTimeMillis() - startedAtMs else 0L
        var applied = false
        var effectiveOutcome = outcome
        mutableState.update { current ->
            val finished = current.run.finish(runId, outcome, message)
            if (finished == null) {
                current
            } else {
                applied = true
                effectiveOutcome = finished.lastOutcome ?: outcome
                current.copy(run = finished)
            }
        }
        if (!applied) {
            AppLog.i(
                "ScriptRun",
                CanvasRunLog.runFinishedStale(scriptId, handler, runId, outcome, durationMs),
            )
            return
        }
        executionJob = null
        AppLog.i(
            "ScriptRun",
            CanvasRunLog.runFinished(scriptId, handler, runId, effectiveOutcome, durationMs),
        )
        val pendingKey = launchGate.consumePending(state.value.run) ?: return
        val script = state.value.script ?: return
        if (launchKeyOf(script) != pendingKey) return
        AppLog.i("ScriptRun", CanvasRunLog.pendingOnLaunch(scriptId))
        renderOnLaunch(script, supersedeOnLaunch = false)
    }

    /**
     * Monotonic session id. Incremented whenever a fresh render starts (a new `onLaunch()`
     * draw or a script source change) so queued bridge updates from an older render are
     * discarded on the main thread.
     */
    @Volatile
    private var uiSession: Long = 0

    /**
     * Decides whether an automatic render / manual rebuild may start.
     * One gate per ViewModel = one automatic `onLaunch` per script key per
     * canvas opening; a handler run is never cancelled by a render (see
     * [CanvasLaunchGate]). This ViewModel is activity-scoped
     * (`viewModel(key = "canvas_<id>")`), so navigating away and back
     * reuses it and does not re-render — same as the old `lastSource`
     * check; only a recreated ViewModel (process death, activity finish)
     * or a changed source while idle renders again.
     */
    private val launchGate = CanvasLaunchGate()

    private fun launchKeyOf(script: Script): CanvasLaunchKey = CanvasLaunchKey(
        scriptId = script.id,
        entryPath = script.entryPath,
        source = script.source,
        files = script.files,
    )

    /** The per-script scrape folder inside `[MainDirectory]/Scrapes/`, created lazily. */
    @Volatile
    private var scrapeFolder: androidx.documentfile.provider.DocumentFile? = null

    /**
     * Creates (or reuses) the scrape output folder for this script. Tahap 15.2: every
     * scrape writes into `[MainDirectory]/Scrapes/<scriptId>/` so results are isolated.
     */
    fun scrapeFolder(): androidx.documentfile.provider.DocumentFile? {
        val current = scrapeFolder ?: state.value.script?.let { storageManager.createScrapeFolder(it.id) }
        scrapeFolder = current
        return current
    }

    /**
     * Resolves the effective HTTP headers for a media URL (Tahap 24.1): headers supplied
     * by the script win; a missing `Referer` is auto-filled from the script metadata
     * `@match`/`@include` base URL (or the media URL's own origin as a last resort).
     */
    private fun resolveHeaders(headers: Map<String, String>, url: String): Map<String, String> =
        effectiveMediaHeaders(url, headers, scriptBaseUrl())

    /** Best-effort origin of the first `@match`/`@include` pattern of the running script. */
    private fun scriptBaseUrl(): String? =
        state.value.script?.matches?.let { baseUrlFromMatches(it) }

    private val uiBridge = object : ScriptUiBridge {
        override fun addInput(id: String, hint: String) = postUi(uiSession) { addOrReplaceInput(id, hint) }
        override fun addButton(label: String, functionName: String) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Button(label, functionName))
        }
        override fun addButton(label: String, functionName: String, variant: String, icon: String, width: String) = postUi(uiSession) {
            uiComponents.add(
                ScriptUIComponent.Button(
                    label = label,
                    functionName = functionName,
                    variant = normalizeButtonVariant(variant),
                    icon = normalizeButtonIcon(icon),
                    width = normalizeButtonWidth(width),
                ),
            )
        }
        override fun thumbnailPreview(url: String) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Image(url = url, headers = resolveHeaders(emptyMap(), url)))
        }
        override fun videoPreview(url: String) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Video(url, "", false, true, resolveHeaders(emptyMap(), url)))
        }
        override fun addImage(url: String, title: String, allowDownload: Boolean, headers: Map<String, String>) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Image(url, title, allowDownload, resolveHeaders(headers, url)))
        }
        override fun addImage(url: String, title: String, allowDownload: Boolean, headers: Map<String, String>, seamless: Boolean) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Image(url, title, allowDownload, resolveHeaders(headers, url), seamless))
        }
        override fun addVideo(url: String, title: String, isStreamHls: Boolean, allowDownload: Boolean, headers: Map<String, String>) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Video(url, title, isStreamHls, allowDownload, resolveHeaders(headers, url)))
        }
        override fun addJsonLog(dataJson: String, title: String, allowCopy: Boolean) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.JsonLog(dataJson, title, allowCopy))
        }
        override fun addHtmlPreview(htmlContent: String, title: String) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.HtmlPreview(htmlContent, title))
        }
        override fun addAudio(url: String, title: String, allowDownload: Boolean, headers: Map<String, String>) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Audio(url, title, allowDownload, resolveHeaders(headers, url)))
        }
        override fun addAlert(message: String, type: String) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Alert(message, type))
        }
        override fun addBadgeGroup(badgesJson: String) = postUi(uiSession) {
            parseBadgeGroup(badgesJson)?.let { uiComponents.add(it) }
        }
        override fun clear() = postUi(uiSession) { uiComponents.clear() }
        override fun addGrid(columns: Int, itemsJsonString: String, onClickFunction: String, headers: Map<String, String>) = postUi(uiSession) {
            parseGrid(columns, itemsJsonString, onClickFunction, headers)?.let { grid ->
                uiComponents.add(
                    grid.copy(
                        items = grid.items.map { item ->
                            item.copy(headers = resolveHeaders(headers, item.imageUrl))
                        },
                    ),
                )
            }
        }
        override fun log(text: String) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.LogText(text))
        }
        override fun saveFile(fileName: String, content: String, mimeType: String): String {
            val folder = scrapeFolder()
            return runBlocking {
                runCatching {
                    storageManager.saveFileToScrapeFolder(
                        folder = folder,
                        fileName = fileName,
                        mimeType = mimeType,
                        content = content.toByteArray(Charsets.UTF_8),
                    )
                }.getOrNull()?.toString().orEmpty()
            }
        }
        override fun decodeBase64(input: String): String {
            val cleaned = input.trim().filterNot { it.isWhitespace() }
            if (cleaned.isEmpty()) return ""
            return try {
                val padded = if (cleaned.length % 4 != 0) {
                    cleaned + "=".repeat(4 - (cleaned.length % 4))
                } else {
                    cleaned
                }
                String(android.util.Base64.decode(padded, android.util.Base64.DEFAULT), Charsets.UTF_8)
            } catch (e: Exception) {
                ""
            }
        }

        // --- Tahap 35: flexible layouts & rich input controls ---
        override fun addText(content: String, style: String) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Text(content, style))
        }
        override fun addDivider(thickness: Int, color: String) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Divider(thickness, color))
        }
        override fun addCheckbox(id: String, label: String, checked: Boolean) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Checkbox(id, label, checked))
        }
        override fun addToggle(id: String, label: String, checked: Boolean) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Toggle(id, label, checked))
        }
        override fun addDropdown(id: String, options: List<String>, selected: String, label: String) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Dropdown(id, label, options, selected))
        }
        override fun addNumber(id: String, value: Double?, min: Double?, max: Double?, step: Double?, label: String) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Number(id, label, value, min, max, step))
        }
        override fun addColorPicker(id: String, color: String, label: String) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.ColorPicker(id, label, color))
        }
        override fun addTextArea(id: String, hint: String, rows: Int, value: String) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.TextArea(id, hint, value, rows))
        }
        override fun addAutocomplete(
            id: String,
            hint: String,
            suggestions: List<String>,
            historyKey: String,
            maxHistory: Int,
            showHistory: Boolean,
            showClearHistory: Boolean,
            value: String,
        ) = postUi(uiSession) {
            uiComponents.add(
                ScriptUIComponent.Autocomplete(id, hint, value, suggestions, historyKey, maxHistory, showHistory, showClearHistory),
            )
        }
        override fun addGroup(title: String, collapsed: Boolean, childrenJson: String) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Group(title, collapsed, parseComponents(childrenJson)))
        }
        override fun addLayout(
            layout: String,
            columns: Int,
            padding: Int,
            divider: Boolean,
            childrenJson: String,
            flex: Int?,
        ) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Layout(layout, columns, padding, divider, flex, parseComponents(childrenJson)))
        }
        override fun addLayoutOptions(layout: String, columns: Int, padding: Int, divider: Boolean, childrenJson: String, flex: Int?, margin: Int, spacing: Int, align: String) = postUi(uiSession) {
            uiComponents.add(ScriptUIComponent.Layout(layout, columns, padding, divider, flex, parseComponents(childrenJson), margin, spacing, align))
        }
    }

    /** Builds a fresh engine/environment pair per call. The per-script settings bridge
     *  is attached so scripts get `RoCat.settings` + history (Tahap 35). */
    private fun executeWith(script: Script): ExecuteScript =
        ExecuteScript(
            engine = scriptManager.engine(),
            environment = scriptManager.createEnvironment(
                ui = uiBridge,
                browser = browserBridge,
                settings = settingsManager.bridgeFor(script),
            ),
        )

    override fun onCleared() {
        executionJob?.cancel()
        headlessWebViewManager.cancelUserWait()
        super.onCleared()
        browserBridge.close()
    }

    init {
        viewModelScope.launch {
            getScripts.subscribe().collect { list ->
                val script = list.firstOrNull { it.id == scriptId }
                mutableState.update { it.copy(script = script, loaded = true) }
                if (script == null) {
                    // Deleted (or repository still loading): forget the
                    // launched key so a re-import renders again. A handler
                    // in flight is untouched.
                    launchGate.reset()
                } else {
                    // Every repository emission lands here (any script
                    // upsert/delete/enable-toggle re-emits the whole list);
                    // the gate renders only for a changed key while no
                    // handler is busy, and logs every ignored emission.
                    val decision = launchGate.decide(
                        CanvasLaunchTrigger.AUTO,
                        launchKeyOf(script),
                        state.value.run,
                    )
                    when (decision) {
                        CanvasLaunchDecision.RENDER ->
                            renderOnLaunch(script, supersedeOnLaunch = false)
                        CanvasLaunchDecision.SUPERSEDE_ON_LAUNCH ->
                            renderOnLaunch(script, supersedeOnLaunch = true)
                        CanvasLaunchDecision.IGNORED_SOURCE_SAME,
                        CanvasLaunchDecision.IGNORED_RUN_ACTIVE,
                        -> AppLog.i(
                            "ScriptRun",
                            CanvasRunLog.onLaunchIgnored(scriptId, decision, state.value.run),
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            settingsManager.settingsOpenRequests().collect { requestedId ->
                if (requestedId == scriptId) _openSettingsRequest.value++
            }
        }
    }

    /**
     * Starts a fresh canvas render: clears the previous components and invokes the
     * script's `onLaunch()` function which repopulates the UI via `RoCatUI.*`.
     * Callers must already hold a [CanvasLaunchGate] RENDER/SUPERSEDE decision;
     * [supersedeOnLaunch] replaces only a still-running previous render,
     * never a handler. The canvas is cleared only after that check, so a
     * refused render cannot wipe a running handler's UI.
     */
    private fun renderOnLaunch(script: Script, supersedeOnLaunch: Boolean) {
        val run = state.value.run
        if (run.isHandlerBusy || (run.isBusy && !supersedeOnLaunch)) {
            AppLog.i(
                "ScriptRun",
                CanvasRunLog.onLaunchIgnored(
                    scriptId,
                    CanvasLaunchDecision.IGNORED_RUN_ACTIVE,
                    run,
                ),
            )
            return
        }
        // Bump the session first so the replaced render's queued bridge
        // updates are dropped instead of landing on the fresh canvas.
        uiSession++
        val session = uiSession
        postUi(session) { uiComponents.clear() }
        historyState.clear()
        historyLoaded.clear()
        launchRun(
            functionName = ON_LAUNCH_FUNCTION,
            kind = CanvasRunKind.ON_LAUNCH,
            supersedeOnLaunch = supersedeOnLaunch,
            // A script without onLaunch is a blank canvas, not an error.
            formatFailure = { error ->
                if (error.contains("no function")) "" else "onLaunch error: $error"
            },
            // onLaunch draws the UI; its return value is not console output.
            successMessage = { "" },
        ) {
            executeWith(script).invoke(script, ON_LAUNCH_FUNCTION)
        }
    }

    // ---- Field value updates (recursive, also inside group/layout containers) ----

    /** Updates any text-ish field ([Input], [ScriptUIComponent.TextArea], autocomplete,
     *  dropdown, number, color picker) identified by [id]. */
    fun updateFieldValue(id: String, value: String) {
        replaceInTree(uiComponents, id) { field ->
            when (field) {
                is ScriptUIComponent.Input -> field.copy(value = value)
                is ScriptUIComponent.TextArea -> field.copy(value = value)
                is ScriptUIComponent.Autocomplete -> field.copy(value = value)
                is ScriptUIComponent.Dropdown -> field.copy(selected = value)
                is ScriptUIComponent.Number -> field.copy(value = value.toDoubleOrNull())
                is ScriptUIComponent.ColorPicker -> field.copy(color = value)
                else -> field
            }
        }
    }

    /** Updates the checked state of a checkbox/toggle identified by [id]. */
    fun updateChecked(id: String, checked: Boolean) {
        replaceInTree(uiComponents, id) { field ->
            when (field) {
                is ScriptUIComponent.Checkbox -> field.copy(checked = checked)
                is ScriptUIComponent.Toggle -> field.copy(checked = checked)
                else -> field
            }
        }
    }

    /** Steps a [ScriptUIComponent.Number] field by ±[step] (clamped to min/max). */
    fun stepNumber(id: String, delta: Double) {
        replaceInTree(uiComponents, id) { field ->
            if (field is ScriptUIComponent.Number) {
                val step = field.step ?: 1.0
                val current = field.value ?: (field.min ?: 0.0)
                var next = current + delta * step
                field.min?.let { if (next < it) next = it }
                field.max?.let { if (next > it) next = it }
                field.copy(value = next)
            } else {
                field
            }
        }
    }

    /** Depth-first replace of the field with [id] using [transform]. Returns true when
     *  found, so nested children only get copied along the matched path. */
    private fun replaceInTree(
        items: MutableList<ScriptUIComponent>,
        id: String,
        transform: (ScriptUIComponent.Field) -> ScriptUIComponent.Field,
    ): Boolean {
        for (i in items.indices) {
            val component = items[i]
            when {
                component is ScriptUIComponent.Field && component.id == id -> {
                    items[i] = transform(component)
                    return true
                }
                component is ScriptUIComponent.Group -> {
                    val children = component.children.toMutableList()
                    if (replaceInTree(children, id, transform)) {
                        items[i] = component.copy(children = children)
                        return true
                    }
                }
                component is ScriptUIComponent.Layout -> {
                    val children = component.children.toMutableList()
                    if (replaceInTree(children, id, transform)) {
                        items[i] = component.copy(children = children)
                        return true
                    }
                }
            }
        }
        return false
    }

    /** Collects every field value (recursively) as `id -> string value`. Blank text-ish
     *  fields are skipped (backward compatible); structured fields always contribute. */
    private fun collectFields(root: List<ScriptUIComponent>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        fun walk(items: List<ScriptUIComponent>) {
            items.forEach { component ->
                when (component) {
                    is ScriptUIComponent.Field -> component.fieldValue()?.let { result[component.id] = it }
                    is ScriptUIComponent.Group -> walk(component.children)
                    is ScriptUIComponent.Layout -> walk(component.children)
                    else -> Unit
                }
            }
        }
        walk(root)
        return result
    }

    // ---- History (autocomplete) support ----

    /** Loads (once) the history bucket [historyKey] so autocomplete inputs can suggest it. */
    fun loadHistory(historyKey: String) {
        if (historyKey.isBlank()) return
        if (!historyLoaded.add(historyKey)) return
        val script = state.value.script ?: return
        viewModelScope.launch {
            historyState[historyKey] = settingsManager.history(script.id, historyKey, 50)
        }
    }

    /** Clears the history bucket [historyKey] (autocomplete "clear history" action). */
    fun clearHistory(historyKey: String) {
        if (historyKey.isBlank()) return
        val script = state.value.script ?: return
        viewModelScope.launch {
            settingsManager.clearHistory(script.id, historyKey)
            historyState[historyKey] = emptyList()
        }
    }

    private fun saveAutocompleteHistory(script: Script) {
        fun walk(items: List<ScriptUIComponent>) {
            items.forEach { component ->
                when (component) {
                    is ScriptUIComponent.Autocomplete ->
                        if (component.historyKey.isNotBlank() && component.value.isNotBlank()) {
                            viewModelScope.launch {
                                settingsManager.saveHistory(script.id, component.historyKey, component.value)
                            }
                        }
                    is ScriptUIComponent.Group -> walk(component.children)
                    is ScriptUIComponent.Layout -> walk(component.children)
                    else -> Unit
                }
            }
        }
        walk(uiComponents.toList())
    }

    /**
     * Pressing a `RoCatUI.Button`: gathers every field value (recursively) into a
     * `Map<id, value>` and invokes the named JS function with that object as one argument.
     */
    fun onScriptButton(functionName: String) {
        val script = state.value.script ?: return
        val inputs = collectFields(uiComponents.toList())
        saveAutocompleteHistory(script)
        execute(script, functionName, inputs = inputs, args = emptyList())
    }

    /**
     * Tapping a tile of a `RoCatUI` grid: forwards the tile's raw JSON payload as a
     * string argument (`openDetail(itemJson)`) so the script can render its detail page.
     */
    fun onGridItemClick(functionName: String, payload: String) {
        val script = state.value.script ?: return
        execute(script, functionName, inputs = emptyMap(), args = listOf(payload))
    }

    /**
     * Manual rebuild (refresh icon / empty-canvas hint): re-runs `onLaunch()`
     * only while idle. While any run is busy it is ignored and logged —
     * never queued, and it never cancels a handler the way it used to.
     */
    fun rebuildCanvas() {
        val script = state.value.script ?: return
        val decision = launchGate.decide(
            CanvasLaunchTrigger.MANUAL_REBUILD,
            launchKeyOf(script),
            state.value.run,
        )
        when (decision) {
            CanvasLaunchDecision.RENDER ->
                renderOnLaunch(script, supersedeOnLaunch = false)
            else -> AppLog.i(
                "ScriptRun",
                CanvasRunLog.rebuildIgnored(scriptId, state.value.run),
            )
        }
    }

    private fun execute(
        script: Script,
        functionName: String,
        inputs: Map<String, String>,
        args: List<String>,
    ) {
        // One run at a time: while a run is running or still cancelling the
        // buttons are disabled, and launchRun rejects (and logs) a second
        // execution instead of queueing a duplicate on the shared WebView.
        val started = launchRun(
            functionName = functionName,
            kind = CanvasRunKind.HANDLER,
            formatFailure = { error -> "Error: $error" },
            successMessage = { value -> value },
        ) {
            if (args.isNotEmpty()) {
                executeWith(script).invoke(script, functionName, args = args)
            } else {
                executeWith(script).invoke(script, functionName, inputs = inputs)
            }
        }
        // Warm the scrape folder only for a run that actually started;
        // launchRun's coroutine body runs after this main-thread call.
        if (started) scrapeFolder()
    }

    /** Remembers the id and refreshes its hint when the script re-declares the same id. */
    private fun addOrReplaceInput(id: String, hint: String) {
        val index = uiComponents.indexOfFirst {
            it is ScriptUIComponent.Input && (it as ScriptUIComponent.Input).id == id
        }
        if (index >= 0) {
            val current = uiComponents[index] as ScriptUIComponent.Input
            if (current.hint != hint) uiComponents[index] = current.copy(hint = hint)
        } else {
            uiComponents.add(ScriptUIComponent.Input(id, hint))
        }
    }

    /** Marshals a UI mutation to the main thread and drops it if it is a stale render. */
    private fun postUi(session: Long, block: () -> Unit) {
        viewModelScope.launch {
            if (session != uiSession) return@launch
            block()
        }
    }

    private companion object {
        const val ON_LAUNCH_FUNCTION = "onLaunch"
    }

    /**
     * Builds a [ScriptCanvasViewModel] for a specific [scriptId]. Because this ViewModel
     * takes a constructor argument, it cannot go through the reflection-based default
     * factory; the factory closes over the id instead (mirrors ScriptDetailScreen).
     */
    class Factory(
        private val scriptId: String,
        private val activityContext: Context? = null,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            ScriptCanvasViewModel(scriptId, activityContext) as T
    }
}
