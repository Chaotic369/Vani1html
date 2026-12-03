package com.vani.app.ui

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.vani.app.BuildConfig
import com.vani.app.VaniApp
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import java.io.File

/** Hosts the HTML UI (assets/ui/index.html, or a custom file pushed to the app's files/ui folder) and the native bridge. */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    lateinit var web: WebView
    private lateinit var bridge: WebBridge

    val permLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { bridge.emit("resume", JsonNull) }
    val ppnLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) bridge.onPpn(u) }
    val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { u -> if (u != null) bridge.onExport(u) }
    val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) bridge.onImport(u) }

    val customUi: File get() = File(getExternalFilesDir("ui"), "index.html")
    val isDark: Boolean get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)   // chrome://inspect to edit the UI live
        val bg = if (isDark) Color.parseColor("#050505") else Color.parseColor("#F6F3F4")
        window.decorView.setBackgroundColor(bg)
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !isDark
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars = !isDark
        web = WebView(this).apply {
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true; settings.allowFileAccess = true
            setBackgroundColor(bg); overScrollMode = WebView.OVER_SCROLL_NEVER
            webViewClient = WebViewClient(); webChromeClient = WebChromeClient()
        }
        bridge = WebBridge(this)
        web.addJavascriptInterface(bridge, "VaniNative")
        setContentView(web)
        ViewCompat.setOnApplyWindowInsetsListener(web) { v, i ->
            val b = i.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom); i
        }
        loadUi()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(window.__back&&window.__back())===true") { r ->
                    if (r != "true") { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
                }
            }
        })
        val app = VaniApp.get(this)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { app.controller.state.map { bridge.assistantJson(it) }.distinctUntilChanged().collect { bridge.emit("assistant", it) } }
                launch { app.recorder.review.collect { pkg -> if (pkg != null) { bridge.emit("recording", bridge.recordingJson(pkg)); app.recorder.review.value = null } } }
            }
        }
        handleIntent(intent)
    }

    fun loadUi() { if (customUi.exists()) web.loadUrl("file://" + customUi.absolutePath) else web.loadUrl("file:///android_asset/ui/index.html") }
    override fun onResume() { super.onResume(); if (::bridge.isInitialized) bridge.emit("resume", JsonNull) }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleIntent(intent) }
    private fun handleIntent(i: Intent?) { i?.getStringExtra("listen")?.let { src -> window.decorView.post { VaniApp.get(this).controller.startListening(src) } } }
    override fun onDestroy() { web.removeJavascriptInterface("VaniNative"); web.destroy(); super.onDestroy() }
}
