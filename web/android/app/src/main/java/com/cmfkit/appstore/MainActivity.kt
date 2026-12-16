package com.cmfkit.appstore

import android.os.Build
import android.os.Bundle
import android.webkit.WebView
import com.getcapacitor.BridgeActivity

class MainActivity : BridgeActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        registerPlugin(SyncPlugin::class.java)
        registerPlugin(KeepAlivePlugin::class.java)
        super.onCreate(savedInstanceState)
        // The WebView renderer is a separate process. By default Android lowers its priority
        // when the app is not visible, and HyperOS then freezes it, so watch apps stop
        // running with the screen off even though the foreground service keeps the main
        // process alive. Keep the renderer important while not visible.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            bridge?.webView?.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }
    }

    override fun onPause() {
        super.onPause()
        keepWebViewRunning()
    }

    override fun onStop() {
        super.onStop()
        keepWebViewRunning()
    }

    /** While a watch is connected, undo the WebView pause so watch apps keep ticking. */
    private fun keepWebViewRunning() {
        if (!KeepAliveService.running) return
        bridge?.webView?.let {
            it.onResume()
            it.resumeTimers()
        }
    }
}
