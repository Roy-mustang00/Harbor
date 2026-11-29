package app.harbor.exoplayer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONObject

/**
 * Harbor's native player screen (build #26): a dedicated full-screen
 * activity whose ONLY content is a stock Media3 [PlayerView], so the video
 * surface is the topmost surface of its own window and nothing can paint
 * over it. This replaces the stage-1 shape — a PlayerView inserted behind
 * the WebView in the Tauri activity — which the app page kept covering on
 * device (builds #24/#25). The pattern follows Nuvio Mobile's player
 * (its own full-screen player window, stock PlayerView first child);
 * the implementation is Harbor's own.
 *
 * The launch payload never travels in the Intent: [HarborExoBridge.load]
 * stashes a [HarborPlayerSession.LoadRequest] in the plugin singleton and
 * puts only its id in [EXTRA_SESSION_ID]. State flows back the other way
 * through the same singleton: snapshots (listener transitions plus a
 * 500 ms ticker while playing — the ticker doubles as the periodic
 * position report the web layer keeps for resume), an `ended` event at
 * the end of the stream, an `error` event on failure, and a terminal
 * `closed` event carrying the final position when this activity finishes
 * for any reason (user back, bridge stop(), or the error path below).
 *
 * A playback error finishes the activity right after the error event is
 * emitted: the web layer's error surface (with its "Try the web player"
 * fallback) is the place that handles failures, exactly as in stage 1 —
 * the user is never left staring at a dead player window.
 *
 * Controls are Media3's built-in controller for now (the stopgap carried
 * over from stage 1); a custom native control layer is a later stage.
 */
class HarborPlayerActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var sessionId: Long = 0L
    private var player: ExoPlayer? = null
    private var playerView: PlayerView? = null

    // Main-thread confined playback bookkeeping (mirrors the stage-1 bridge).
    private var loadInFlight = false
    private var firstFrameReady = false
    private var endedEmitted = false
    private var closedEmitted = false
    private var currentVolume = 1.0f
    private var muted = false
    private var lastError: String? = null
    private var lastErrorCodeName: String? = null

    private val ticker = object : Runnable {
        override fun run() {
            emitState()
            if (player?.isPlaying == true) {
                mainHandler.postDelayed(this, TICK_MS)
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                loadInFlight = false
            }
            if (playbackState == Player.STATE_ENDED && !endedEmitted) {
                endedEmitted = true
                HarborPlayerSession.emitEvent(JSONObject().put("type", "ended").toString())
            }
            emitState()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) startTicker()
            emitState()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            emitState()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            emitState()
        }

        override fun onRenderedFirstFrame() {
            firstFrameReady = true
            loadInFlight = false
            HarborPlayerSession.diagMilestone("activity:first-frame")
            emitState()
        }

        override fun onPlaybackParametersChanged(parameters: PlaybackParameters) {
            emitState()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            emitState()
        }

        override fun onVolumeChanged(volume: Float) {
            emitState()
        }

        override fun onPlayerError(error: PlaybackException) {
            loadInFlight = false
            lastError = error.message
            lastErrorCodeName = PlaybackException.getErrorCodeName(error.errorCode)
            HarborPlayerSession.diagMilestone("activity:playback-error:$lastErrorCodeName")
            val event = JSONObject()
                .put("type", "error")
                .put("code", lastErrorCodeName)
                .put("message", lastError ?: "playback error")
            HarborPlayerSession.emitEvent(event.toString())
            emitState()
            // The web layer owns failure handling (its error surface offers
            // the web-player fallback); close so it becomes visible.
            finish()
        }
    }

    /** Bridge commands, forwarded through the session while this activity lives. */
    private val transport = object : HarborPlayerSession.Transport {
        override fun play() {
            player?.play()
        }

        override fun pause() {
            player?.pause()
        }

        override fun seekTo(positionMs: Long) {
            player?.seekTo(positionMs)
        }

        override fun setSpeed(rate: Float) {
            player?.setPlaybackParameters(PlaybackParameters(rate.coerceAtLeast(MIN_SPEED)))
        }

        override fun setVolume(volume: Float) {
            currentVolume = volume
            if (!muted) player?.volume = volume
            emitState()
        }

        override fun setMuted(m: Boolean) {
            muted = m
            player?.volume = if (m) 0f else currentVolume
            emitState()
        }

        override fun setResize(mode: String) {
            playerView?.resizeMode = when (mode) {
                "fill" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                "zoom" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
        }

        override fun setWindowBrightness(value: Float) {
            val attrs = window.attributes
            attrs.screenBrightness = if (value < 0f) {
                WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            } else {
                value.coerceIn(0f, 1f)
            }
            window.attributes = attrs
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HarborPlayerSession.diagMilestone("activity:onCreate")
        try {
            onCreateInner()
        } catch (t: Throwable) {
            // Build #27 diagnostics: a startup failure must leave a trace
            // the user can show (build #26 died silently) and must hand
            // failure handling back to the web layer's error surface.
            HarborPlayerSession.diagCrash("player-onCreate", t)
            val event = JSONObject()
                .put("type", "error")
                .put("code", "PLAYER_ACTIVITY_CRASH")
                .put("message", "${t.javaClass.simpleName}: ${t.message}")
            HarborPlayerSession.emitEvent(event.toString())
            finish()
        }
    }

    private fun onCreateInner() {
        val id = intent.getLongExtra(EXTRA_SESSION_ID, 0L)
        val request = if (id != 0L) HarborPlayerSession.takePending(id) else null
        if (request == null) {
            // Nothing stashed for this launch (or the process was recreated
            // and the in-memory payload is gone): never strand the user on
            // a black screen.
            HarborPlayerSession.diagMilestone("activity:no-request")
            finish()
            return
        }
        sessionId = id
        HarborPlayerSession.diagMilestone("activity:request-ok")

        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The orientation lock lives on THIS activity only; the Tauri
        // activity underneath keeps whatever orientation it had and is
        // simply there again when this one finishes.
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        hideSystemBars()

        val view = PlayerView(this)
        view.useController = true
        view.keepScreenOn = true
        view.setBackgroundColor(Color.BLACK)
        playerView = view
        setContentView(view)
        HarborPlayerSession.diagMilestone("activity:view-set")

        HarborPlayerSession.onActivityCreated(id, transport) { finish() }
        buildPlayer(request)
        HarborPlayerSession.diagMilestone("activity:player-built")
        emitState()
    }

    override fun onStop() {
        super.onStop()
        // A newer session replaced this one: never leave audio running in
        // a covered player activity.
        if (sessionId != 0L && HarborPlayerSession.activeId != sessionId) {
            player?.pause()
        }
    }

    override fun onDestroy() {
        HarborPlayerSession.diagMilestone("activity:destroy")
        stopTicker()
        // Capture the final position before releasing: it rides the
        // terminal "closed" event so the web layer can persist resume.
        val p = player
        val finalPositionSec = ((p?.currentPosition ?: 0L).coerceAtLeast(0L)) / 1000.0
        val durationMs = p?.duration ?: C.TIME_UNSET
        val finalDurationSec = if (durationMs == C.TIME_UNSET) 0.0 else durationMs / 1000.0
        emitState()
        p?.release()
        player = null
        playerView?.player = null
        // Only the session's owner reports the close: a replaced activity
        // destroyed late must not close the new session's web overlay or
        // overwrite its snapshots.
        if (sessionId != 0L && HarborPlayerSession.activeId == sessionId) {
            if (!closedEmitted) {
                closedEmitted = true
                val event = JSONObject()
                    .put("type", "closed")
                    .put("positionSec", finalPositionSec)
                    .put("durationSec", finalDurationSec)
                HarborPlayerSession.emitEvent(event.toString())
            }
            HarborPlayerSession.publishSnapshot(idleSnapshotJson())
            HarborPlayerSession.onActivityDestroyed(sessionId)
        }
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    // ---- Player construction (the stage-1 bridge's recipe, unchanged) ----

    private fun buildPlayer(request: HarborPlayerSession.LoadRequest) {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
        if (isLoopback(request.url)) {
            // Loopback sources are the on-device torrent engine (librqbit)
            // or the header proxy: a local HTTP server that can stall for
            // a long time between chunks while pieces arrive, so the
            // default 8 s read timeout kills healthy streams. Nuvio's
            // loopback lesson: give them 65 s.
            httpFactory.setReadTimeoutMs(LOOPBACK_READ_TIMEOUT_MS)
        }
        httpFactory.setDefaultRequestProperties(request.headers)
        val mediaSourceFactory =
            DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory)
        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
        exo.addListener(playerListener)
        player = exo
        playerView?.player = exo

        loadInFlight = true
        val item = MediaItem.Builder()
            .setUri(request.url)
            .setSubtitleConfigurations(buildSubConfigs(request.subtitles))
            .build()
        exo.setMediaItem(item)
        exo.setPlaybackParameters(
            PlaybackParameters(request.speed.coerceAtLeast(MIN_SPEED)),
        )
        if (request.startPositionMs > 0) exo.seekTo(request.startPositionMs)
        exo.prepare()
        exo.playWhenReady = !request.startPaused
    }

    private fun buildSubConfigs(
        specs: List<HarborPlayerSession.SubtitleSpec>,
    ): List<MediaItem.SubtitleConfiguration> {
        val out = ArrayList<MediaItem.SubtitleConfiguration>()
        for (spec in specs) {
            val builder = MediaItem.SubtitleConfiguration.Builder(Uri.parse(spec.url))
                .setMimeType(spec.mime)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            if (spec.lang.isNotEmpty()) builder.setLanguage(spec.lang)
            if (spec.label.isNotEmpty()) builder.setLabel(spec.label)
            out.add(builder.build())
        }
        return out
    }

    private fun isLoopback(url: String): Boolean {
        val host = try {
            Uri.parse(url).host
        } catch (e: Exception) {
            null
        } ?: return false
        val h = host.lowercase()
        return h == "localhost" || h == "127.0.0.1" || h == "::1"
    }

    // ---- System bars --------------------------------------------------------

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.systemBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
    }

    // ---- State reporting ------------------------------------------------------

    private fun startTicker() {
        mainHandler.removeCallbacks(ticker)
        mainHandler.postDelayed(ticker, TICK_MS)
    }

    private fun stopTicker() {
        mainHandler.removeCallbacks(ticker)
    }

    private fun buildStateJson(): JSONObject {
        val p = player
        val playbackState = p?.playbackState ?: Player.STATE_IDLE
        val status = when {
            lastError != null -> "error"
            p == null -> "idle"
            playbackState == Player.STATE_ENDED -> "ended"
            loadInFlight -> "loading"
            p.isPlaying -> "playing"
            playbackState == Player.STATE_BUFFERING ->
                if (p.playWhenReady) "playing" else "paused"
            playbackState == Player.STATE_READY ->
                if (firstFrameReady) "paused" else "ready"
            else -> "idle"
        }
        val durationMs = p?.duration ?: C.TIME_UNSET
        val bufferedMs = p?.bufferedPosition ?: C.TIME_UNSET
        val state = JSONObject()
        state.put("status", status)
        state.put("positionSec", ((p?.currentPosition ?: 0L).coerceAtLeast(0L)) / 1000.0)
        state.put("durationSec", if (durationMs == C.TIME_UNSET) 0.0 else durationMs / 1000.0)
        state.put("bufferedSec", if (bufferedMs == C.TIME_UNSET) 0.0 else bufferedMs / 1000.0)
        state.put("buffering", playbackState == Player.STATE_BUFFERING)
        state.put("firstFrameReady", firstFrameReady)
        state.put("volume", currentVolume.toDouble())
        state.put("muted", muted)
        state.put("rate", (p?.playbackParameters?.speed ?: 1.0f).toDouble())
        state.put("videoWidth", p?.videoSize?.width ?: 0)
        state.put("videoHeight", p?.videoSize?.height ?: 0)
        state.put("errorCodeName", lastErrorCodeName)
        state.put("errorMessage", lastError)
        return state
    }

    private fun emitState() {
        HarborPlayerSession.publishSnapshot(buildStateJson().toString())
    }

    private fun idleSnapshotJson(): String {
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
        private const val EXTRA_SESSION_ID = "app.harbor.exoplayer.SESSION_ID"
        private const val USER_AGENT = "Harbor/1.0 (Android; ExoPlayer)"
        private const val TICK_MS = 500L
        private const val MIN_SPEED = 0.1f
        private const val LOOPBACK_READ_TIMEOUT_MS = 65_000

        fun createIntent(context: Context, sessionId: Long): Intent =
            Intent(context, HarborPlayerActivity::class.java)
                .putExtra(EXTRA_SESSION_ID, sessionId)
    }
}
