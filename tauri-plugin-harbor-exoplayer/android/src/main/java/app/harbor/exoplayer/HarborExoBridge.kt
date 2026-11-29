package app.harbor.exoplayer

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.media3.common.MimeTypes
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * WebView side of Harbor's native Media3/ExoPlayer backend, exposed to the
 * web layer as the `HarborExo` JavaScript interface. Playback itself lives
 * in [HarborPlayerActivity] — a dedicated full-screen activity (build #26,
 * the Nuvio pattern) — because the stage-1 shape, a PlayerView inserted
 * behind the WebView in this activity, was painted over by the app page on
 * device. This bridge is now the launch and control channel:
 *
 * - `load()` parses the payload, stashes it in [HarborPlayerSession] and
 *   launches the player activity with only the session id in the Intent.
 * - Transport commands (play/pause/seek/speed/volume/mute/resize/
 *   brightness) forward to the running activity through the session's
 *   registered transport; with no player up they are honest no-ops.
 * - `stop()` finishes the player activity (or drops a stashed request
 *   that was never launched).
 * - State comes back through the session's event sink — this bridge's
 *   `evaluateJavascript` path — as `window.__HARBOR_EXO_EVENT__(<json>)`
 *   envelopes: `{type:"state", snapshot}`, `{type:"error", code, message}`,
 *   `{type:"ended"}` and the terminal `{type:"closed", positionSec,
 *   durationSec}` the activity emits as it finishes.
 *
 * Contract (implemented on the TS side by `src/lib/player/exoplayer.ts`):
 * every `@JavascriptInterface` method takes strings (a JSON payload for
 * `load`, stringified primitives elsewhere) and returns `"ok"` or
 * `"error:<message>"`; `getState` returns the latest snapshot JSON the
 * player activity published (an idle snapshot before the first load).
 *
 * `@JavascriptInterface` methods run on a WebView worker thread; activity
 * interactions are posted to the main thread (see [post]).
 */
class HarborExoBridge(
    private val activity: Activity,
    private val webView: WebView,
) {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var stateJson: String = emptyStateJson()

    init {
        // The player activity reports through the session; route its
        // events into the WebView from the moment the bridge exists.
        HarborPlayerSession.setEventSink { payload -> emitEvent(payload) }
    }

    // ---- JS contract ------------------------------------------------------

    /** Availability probe for the TS side: the plugin is loaded and wired. */
    @JavascriptInterface
    fun init(): String {
        HarborPlayerSession.setEventSink { payload -> emitEvent(payload) }
        return "ok"
    }

    /**
     * Load and play a stream in the player activity. Payload JSON:
     * `{url, title?, startSec?, speed?, startPaused?, headers?: {name: value},
     *   subs?: [{url, lang?, label?, mime?}]}`.
     * Media3 infers HLS/DASH/progressive from the URL via its factories.
     */
    @JavascriptInterface
    fun load(json: String): String {
        val opts: JSONObject
        val url: String
        val title: String
        try {
            opts = JSONObject(json)
            url = opts.getString("url")
            title = opts.optString("title")
        } catch (e: Exception) {
            return "error:invalid load payload: ${e.message}"
        }
        val startSec = opts.optDouble("startSec", 0.0)
        val speed = opts.optDouble("speed", 1.0)
        val startPaused = opts.optBoolean("startPaused", false)
        val headers = parseHeaders(opts.optJSONObject("headers"))
        val subSpecs = try {
            buildSubSpecs(opts.optJSONArray("subs"))
        } catch (e: Exception) {
            return "error:cannot build media item: ${e.message}"
        }

        return post {
            val id = HarborPlayerSession.nextId()
            val request = HarborPlayerSession.LoadRequest(
                id = id,
                url = url,
                title = title,
                startPositionMs = (startSec * 1000).toLong(),
                speed = speed.toFloat(),
                startPaused = startPaused,
                headers = headers,
                subtitles = subSpecs,
            )
            // One player at a time: a new load replaces any running session
            // (its activity finishes; the close it reports belongs to the
            // old session and the session singleton arbitrates it).
            if (HarborPlayerSession.activeId != 0L) {
                HarborPlayerSession.requestFinish()
            }
            HarborPlayerSession.stash(request)
            HarborPlayerSession.diagMilestone("bridge:launch")
            try {
                activity.startActivity(HarborPlayerActivity.createIntent(activity, id))
            } catch (e: Exception) {
                HarborPlayerSession.diagCrash("bridge.startActivity", e)
                throw e
            }
        }
    }

    @JavascriptInterface
    fun play(): String = post { HarborPlayerSession.transport?.play() }

    @JavascriptInterface
    fun pause(): String = post { HarborPlayerSession.transport?.pause() }

    /**
     * Stop playback: finish the player activity if one is up (its close
     * event follows from its onDestroy), or drop a stashed request that
     * was never launched. Idempotent — the bridge's detach path and
     * [shutdown] both land here.
     */
    @JavascriptInterface
    fun stop(): String = post {
        HarborPlayerSession.clearPending()
        HarborPlayerSession.requestFinish()
    }

    @JavascriptInterface
    fun seek(seconds: String): String {
        val sec = seconds.toDoubleOrNull() ?: return "error:bad seconds"
        return post { HarborPlayerSession.transport?.seekTo((sec * 1000).toLong()) }
    }

    @JavascriptInterface
    fun setSpeed(rate: String): String {
        val r = rate.toFloatOrNull() ?: return "error:bad rate"
        return post { HarborPlayerSession.transport?.setSpeed(r) }
    }

    @JavascriptInterface
    fun setVolume(value: String): String {
        val v = value.toFloatOrNull()?.coerceIn(0f, 1f) ?: return "error:bad volume"
        return post { HarborPlayerSession.transport?.setVolume(v) }
    }

    @JavascriptInterface
    fun setMuted(value: String): String {
        val m = value.equals("true", ignoreCase = true)
        return post { HarborPlayerSession.transport?.setMuted(m) }
    }

    /**
     * Kept for the TS contract; there is no in-window surface to show or
     * hide any more — the player activity's visibility is its lifecycle.
     */
    @JavascriptInterface
    fun setVisible(value: String): String = "ok"

    @JavascriptInterface
    fun setResize(mode: String): String = post {
        HarborPlayerSession.transport?.setResize(mode)
    }

    /**
     * Window brightness actuator (the WebView cannot reach it). Applies to
     * the player activity's window while it is up, else to this activity's.
     * -1 restores the system level.
     */
    @JavascriptInterface
    fun setWindowBrightness(value: String): String {
        val v = value.toFloatOrNull() ?: return "error:bad brightness"
        return post {
            val transport = HarborPlayerSession.transport
            if (transport != null) {
                transport.setWindowBrightness(v)
            } else {
                val attrs = activity.window.attributes
                attrs.screenBrightness = if (v < 0f) {
                    WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                } else {
                    v.coerceIn(0f, 1f)
                }
                activity.window.attributes = attrs
            }
        }
    }

    /** Synchronous snapshot pull (used at attach and after any missed event). */
    @JavascriptInterface
    fun getState(): String = HarborPlayerSession.latestSnapshotJson ?: stateJson

    /**
     * Build #27 diagnostics: the persisted player report (crash trace +
     * milestone trail) that survives process death, or "" when empty.
     */
    @JavascriptInterface
    fun getDiagReport(): String = HarborPlayerSession.diagReport()

    /** Drop the persisted diagnostics report (the sheet's Clear button). */
    @JavascriptInterface
    fun clearDiagReport(): String {
        HarborPlayerSession.diagClear()
        return "ok"
    }

    // ---- Lifecycle (called from the plugin, main thread) -------------------

    /**
     * Tear the channel down with the app activity: unwire the event sink
     * and finish any running player, so playback cannot outlive the app
     * screen that owns it.
     */
    fun shutdown() {
        mainHandler.post {
            HarborPlayerSession.setEventSink(null)
            HarborPlayerSession.clearPending()
            HarborPlayerSession.requestFinish()
        }
    }

    // ---- Internals -----------------------------------------------------------

    private fun emitEvent(payload: String) {
        // JSONObject.quote produces a valid JS string literal for the payload.
        val js = "window.__HARBOR_EXO_EVENT__ && " +
            "window.__HARBOR_EXO_EVENT__(${JSONObject.quote(payload)})"
        mainHandler.post {
            try {
                webView.evaluateJavascript(js, null)
            } catch (e: Exception) {
                // The WebView is already gone; events simply stop arriving.
            }
        }
    }

    /**
     * Run [block] on the main thread and report its outcome as the JS return
     * value ("ok" / "error:<message>"). Bridge methods arrive on a WebView
     * worker thread; activity calls are main-thread only.
     */
    private fun post(block: () -> Unit): String {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return try {
                block()
                "ok"
            } catch (e: Exception) {
                "error:${e.message}"
            }
        }
        val latch = CountDownLatch(1)
        var failure: String? = null
        mainHandler.post {
            try {
                block()
            } catch (e: Exception) {
                failure = e.message
            } finally {
                latch.countDown()
            }
        }
        return try {
            if (latch.await(POST_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                failure?.let { "error:$it" } ?: "ok"
            } else {
                "error:timeout"
            }
        } catch (e: InterruptedException) {
            "error:interrupted"
        }
    }

    private fun parseHeaders(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = HashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            out[key] = obj.optString(key)
        }
        return out
    }

    private fun buildSubSpecs(
        arr: JSONArray?,
    ): List<HarborPlayerSession.SubtitleSpec> {
        if (arr == null) return emptyList()
        val out = ArrayList<HarborPlayerSession.SubtitleSpec>()
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            val subUrl = entry.optString("url")
            if (subUrl.isEmpty()) continue
            val mime = entry.optString("mime").ifEmpty { guessSubMime(subUrl) }
            out.add(
                HarborPlayerSession.SubtitleSpec(
                    url = subUrl,
                    lang = entry.optString("lang"),
                    label = entry.optString("label"),
                    mime = mime,
                ),
            )
        }
        return out
    }

    private fun guessSubMime(url: String): String {
        val clean = url.substringBefore('?').lowercase()
        return when {
            clean.endsWith(".vtt") -> MimeTypes.TEXT_VTT
            clean.endsWith(".ass") || clean.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            clean.endsWith(".ttml") || clean.endsWith(".dfxp") -> MimeTypes.APPLICATION_TTML
            else -> MimeTypes.APPLICATION_SUBRIP
        }
    }

    private fun emptyStateJson(): String {
        val state = JSONObject()
        state.put("status", "idle")
        state.put("positionSec", 0.0)
        state.put("durationSec", 0.0)
        state.put("bufferedSec", 0.0)
        state.put("buffering", false)
        state.put("firstFrameReady", false)
        state.put("volume", 1.0)
        state.put("muted", false)
        state.put("rate", 1.0)
        state.put("videoWidth", 0)
        state.put("videoHeight", 0)
        return state.toString()
    }

    companion object {
        private const val POST_TIMEOUT_SEC = 10L
    }
}
