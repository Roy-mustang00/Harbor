package app.harbor.exoplayer

import android.content.Context
import android.content.SharedPreferences
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Date
import java.util.concurrent.atomic.AtomicLong

/**
 * Plugin-level hand-off point between the WebView bridge ([HarborExoBridge])
 * and [HarborPlayerActivity] (build #26, the Nuvio pattern: playback gets
 * its own top-level window instead of a view inserted into the WebView's
 * activity).
 *
 * The bridge cannot pass the load payload through the launch Intent —
 * header maps and subtitle lists are awkward as extras — so it stashes a
 * [LoadRequest] here and puts only the request id in the Intent; the
 * activity takes the request for its id in `onCreate`. The reverse channel
 * is this object too: the activity publishes state snapshots and event
 * envelopes through the sink the bridge registered (its
 * `evaluateJavascript` path into `window.__HARBOR_EXO_EVENT__`), and
 * registers a [Transport] plus a finish action while it is alive so the
 * bridge's commands and `stop()` keep working across the activity
 * boundary.
 *
 * Everything here is main-thread confined except the `@Volatile` fields,
 * which the bridge also reads from its WebView worker thread.
 */
object HarborPlayerSession {

    /** One load-time sidecar subtitle, already parsed from the load payload. */
    data class SubtitleSpec(
        val url: String,
        val lang: String,
        val label: String,
        val mime: String,
    )

    /** A playback request stashed by the bridge for the player activity. */
    data class LoadRequest(
        val id: Long,
        val url: String,
        val title: String,
        val startPositionMs: Long,
        val speed: Float,
        val startPaused: Boolean,
        val headers: Map<String, String>,
        val subtitles: List<SubtitleSpec>,
    )

    /**
     * Transport controls the player activity registers while it is alive.
     * All methods are called on the main thread.
     */
    interface Transport {
        fun play()
        fun pause()
        fun seekTo(positionMs: Long)
        fun setSpeed(rate: Float)
        fun setVolume(volume: Float)
        fun setMuted(muted: Boolean)
        fun setResize(mode: String)
        fun setWindowBrightness(value: Float)
    }

    private val idCounter = AtomicLong(0L)

    @Volatile
    private var pending: LoadRequest? = null

    /** Id of the request the player activity is currently showing, 0 = none. */
    @Volatile
    var activeId: Long = 0L
        private set

    /** Latest state snapshot JSON published by the player activity. */
    @Volatile
    var latestSnapshotJson: String? = null
        private set

    @Volatile
    private var eventSink: ((String) -> Unit)? = null

    @Volatile
    var transport: Transport? = null
        private set

    @Volatile
    private var finishAction: (() -> Unit)? = null

    fun nextId(): Long = idCounter.incrementAndGet()

    /** Wire the bridge's event channel into the session (null on teardown). */
    fun setEventSink(sink: ((String) -> Unit)?) {
        eventSink = sink
    }

    fun stash(request: LoadRequest) {
        pending = request
    }

    /** Drop a stashed request that was never launched (stop before launch). */
    fun clearPending() {
        pending = null
    }

    /** Take the stashed request for [id]; consumed exactly once. */
    fun takePending(id: Long): LoadRequest? {
        val request = pending
        if (request == null || request.id != id) return null
        pending = null
        return request
    }

    fun onActivityCreated(id: Long, transport: Transport, finish: () -> Unit) {
        activeId = id
        this.transport = transport
        finishAction = finish
    }

    fun onActivityDestroyed(id: Long) {
        if (activeId == id) {
            activeId = 0L
            transport = null
            finishAction = null
        }
    }

    /** Ask the running player activity to finish (the bridge's stop()). */
    fun requestFinish() {
        finishAction?.invoke()
    }

    /**
     * Publish a state snapshot: stored for the bridge's `getState()` and
     * pushed to the web layer as a `{type:"state", snapshot}` event. While
     * the player activity is up this is also the periodic position report
     * the web layer keeps for resume.
     */
    fun publishSnapshot(snapshotJson: String) {
        latestSnapshotJson = snapshotJson
        emitEvent("""{"type":"state","snapshot":$snapshotJson}""")
    }

    /** Push one event envelope (`{type:"error"|"ended"|"closed", ...}`). */
    fun emitEvent(payload: String) {
        eventSink?.invoke(payload)
    }

    // ---- Diagnostics (build #27) ------------------------------------------
    //
    // Build #26 exited to the launcher on device the moment playback
    // started, with no error surface and no crash dialog — the failure
    // left no trace the user could show. These helpers persist playback
    // milestones and crash traces to SharedPreferences (synchronous
    // commit(), so they survive process death); the bridge exposes the
    // stored report to the web layer, which renders it in the stream
    // sheet and the player error surface for the user to screenshot.
    // Every helper swallows its own failures: diagnostics must never
    // break playback.

    @Volatile
    private var diagContext: Context? = null

    /** Hand the session an application context for the diagnostics store. */
    fun installDiag(context: Context) {
        diagContext = context.applicationContext
    }

    private fun diagPrefs(): SharedPreferences? = try {
        diagContext?.getSharedPreferences(DIAG_PREFS, Context.MODE_PRIVATE)
    } catch (e: Exception) {
        null
    }

    /** Append one timestamped step to the persisted milestone trail. */
    fun diagMilestone(step: String) {
        try {
            val prefs = diagPrefs() ?: return
            val stamp = android.text.format.DateFormat.format("HH:mm:ss", Date())
            val prev = prefs.getString(DIAG_KEY_LOG, "") ?: ""
            val lines = (prev.split("\n").filter { it.isNotEmpty() } + "$stamp $step")
                .takeLast(DIAG_MAX_LINES)
            prefs.edit().putString(DIAG_KEY_LOG, lines.joinToString("\n")).commit()
        } catch (e: Exception) {
            // Diagnostics must never break playback.
        }
    }

    /** Persist a crash trace (class, message, top frames) for the report. */
    fun diagCrash(where: String, throwable: Throwable) {
        try {
            val prefs = diagPrefs()
            if (prefs != null) {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val trace = sw.toString().take(DIAG_MAX_TRACE_CHARS)
                prefs.edit().putString(DIAG_KEY_CRASH, "$where\n$trace").commit()
            }
        } catch (e: Exception) {
            // Diagnostics must never break playback.
        }
        diagMilestone("crash:$where:${throwable.javaClass.simpleName}")
    }

    /** The stored report (crash trace first, then the milestone trail). */
    fun diagReport(): String {
        val prefs = diagPrefs() ?: return ""
        val crash = prefs.getString(DIAG_KEY_CRASH, "") ?: ""
        val log = prefs.getString(DIAG_KEY_LOG, "") ?: ""
        if (crash.isEmpty() && log.isEmpty()) return ""
        return buildString {
            if (crash.isNotEmpty()) append("CRASH:\n").append(crash).append("\n")
            if (log.isNotEmpty()) append("STEPS:\n").append(log)
        }
    }

    /** Drop the stored report (the web layer's Clear button). */
    fun diagClear() {
        try {
            diagPrefs()?.edit()?.clear()?.commit()
        } catch (e: Exception) {
            // Diagnostics must never break playback.
        }
    }

    private const val DIAG_PREFS = "harbor_exo_diag"
    private const val DIAG_KEY_LOG = "log"
    private const val DIAG_KEY_CRASH = "crash"
    private const val DIAG_MAX_LINES = 40
    private const val DIAG_MAX_TRACE_CHARS = 6000
}
