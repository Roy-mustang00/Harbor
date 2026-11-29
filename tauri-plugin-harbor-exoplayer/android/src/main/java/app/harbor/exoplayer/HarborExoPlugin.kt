package app.harbor.exoplayer

import android.app.Activity
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Plugin

/**
 * Tauri plugin shell for Harbor's native Android player. The bridge
 * ([HarborExoBridge]) is attached to the WebView when Tauri loads the
 * plugin (the `load` hook runs as the WebView is created, so
 * `window.HarborExo` exists before the web UI can ask for it); playback
 * itself lives in [HarborPlayerActivity], which the bridge launches.
 * The bridge is torn down with the activity so playback cannot outlive
 * the app screen.
 */
@TauriPlugin
class HarborExoPlugin(private val activity: Activity) : Plugin(activity) {

    private var bridge: HarborExoBridge? = null

    override fun load(webView: WebView) {
        super.load(webView)
        // Build #27 diagnostics: give the session its persistent store and
        // record uncaught crashes before chaining to the previous handler,
        // so a process death like build #26's leaves a report behind.
        HarborPlayerSession.installDiag(activity.applicationContext)
        installCrashRecorder()
        val created = HarborExoBridge(activity, webView)
        bridge = created
        webView.addJavascriptInterface(created, "HarborExo")
    }

    override fun onDestroy(activity: AppCompatActivity) {
        bridge?.shutdown()
        bridge = null
    }

    private fun installCrashRecorder() {
        if (crashRecorderInstalled) return
        crashRecorderInstalled = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                HarborPlayerSession.diagCrash("uncaught:${thread.name}", throwable)
            } catch (e: Exception) {
                // Recording must never mask the original crash.
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private companion object {
        @Volatile
        private var crashRecorderInstalled = false
    }
}
