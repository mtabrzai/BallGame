package com.neonbounce.tv

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var connectScreen: LinearLayout
    private lateinit var serverInput: EditText
    private lateinit var connectBtn: Button
    private lateinit var findBtn: Button
    private lateinit var discoveryStatus: TextView
    private lateinit var connectError: TextView
    private lateinit var connectLoading: TextView
    private val prefs by lazy { getSharedPreferences("neonbounce", MODE_PRIVATE) }
    private val tvMode by lazy { resources.getBoolean(R.bool.tv_mode) }
    private var server: MiniServer? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var sensorManager: SensorManager? = null
    private var lastTiltMs = 0L
    private var tiltX = 0f
    private var tiltZ = 0f
    private var controlAxis = "horizontal" // "horizontal" = 1P left/right, "vertical" = 2P up/down
    private val mainHandler = Handler(Looper.getMainLooper())

    private val tiltListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            if (tvMode || e.sensor.type != Sensor.TYPE_ACCELEROMETER) return
            tiltX = tiltX * 0.8f + e.values[0] * 0.2f
            tiltZ = tiltZ * 0.8f + e.values[2] * 0.2f
            val now = System.currentTimeMillis()
            if (now - lastTiltMs < 33) return
            lastTiltMs = now
            // gamma = left/right tilt (1P), beta = forward/back tilt (2P up/down)
            val gamma = Math.toDegrees(Math.asin((tiltX / 9.81f).toDouble().coerceIn(-1.0, 1.0)))
            val beta = Math.toDegrees(Math.asin((tiltZ / 9.81f).toDouble().coerceIn(-1.0, 1.0)))
            val angle = if (controlAxis == "vertical") beta else gamma
            val g = if (Math.abs(angle) < 1.0) 0.0 else angle
            val js = String.format(Locale.US, "%.2f", g)
            mainHandler.post {
                webView.evaluateJavascript("window.__nbTilt && window.__nbTilt($js)", null)
            }
        }

        override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
    }

    private fun assetSource() = MiniServer.AssetSource { path ->
        assets.open("web$path").use { it.readBytes() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.web)
        connectScreen = findViewById(R.id.connect_screen)
        serverInput = findViewById(R.id.server_input)
        connectBtn = findViewById(R.id.connect_btn)
        findBtn = findViewById(R.id.find_btn)
        discoveryStatus = findViewById(R.id.discovery_status)
        connectError = findViewById(R.id.connect_error)
        connectLoading = findViewById(R.id.connect_loading)

        findBtn.visibility = if (tvMode) View.GONE else View.VISIBLE

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
        }
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun changeServer() {
                runOnUiThread { showConnectScreen(null) }
            }

            @JavascriptInterface
            fun tiltSupported(): Boolean {
                return !tvMode && sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
            }

            @JavascriptInterface
            fun setControlAxis(axis: String) {
                controlAxis = axis
            }
        }, "Android")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                connectLoading.visibility = View.GONE
                injectServerButton()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    val msg = error?.description?.toString()
                    showConnectScreen(msg ?: "Could not load the page. Check the address and that both devices are on the same Wi-Fi.")
                }
            }
        }
        webView.webChromeClient = WebChromeClient()
        webView.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_BACK) {
                if (connectScreen.visibility == View.VISIBLE) {
                    finish()
                } else if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
                true
            } else {
                false
            }
        }

        connectBtn.setOnClickListener {
            if (tvMode) startTvServer() else connectRemote()
        }
        serverInput.setOnEditorActionListener { _, _, _ ->
            if (tvMode) startTvServer() else connectRemote()
            true
        }
        findBtn.setOnClickListener { findTv() }

        if (tvMode) {
            startTvServer()
        } else {
            val saved = intent.getStringExtra("url") ?: prefs.getString("url", null)
            if (!saved.isNullOrEmpty()) {
                serverInput.setText(saved)
            } else {
                val d = getString(R.string.default_url)
                if (d.isNotEmpty()) serverInput.setText(d)
            }
            showConnectScreen(null)
        }
    }

    // ---------- Fire TV mode: the game server runs inside this app ----------

    private fun startTvServer() {
        val existing = server
        if (existing != null) {
            loadUrl("http://127.0.0.1:${existing.port}/")
            return
        }
        connectLoading.visibility = View.VISIBLE
        connectError.text = getString(R.string.starting_server)
        thread {
            try {
                val s = MiniServer(assetSource())
                val port = try {
                    s.start(MiniServer.DEFAULT_HTTP_PORT)
                } catch (e: java.net.BindException) {
                    s.start(0)
                }
                server = s
                runOnUiThread { loadUrl("http://127.0.0.1:$port/") }
            } catch (e: Exception) {
                runOnUiThread {
                    connectLoading.visibility = View.GONE
                    showConnectScreen("Could not start the game server on this TV: ${e.message}. Tap CONNECT to retry.")
                }
            }
        }
    }

    // ---------- phone remote mode: discover the TV, then load its /remote page ----------

    private fun connectRemote() {
        var raw = serverInput.text.toString().trim().removeSuffix("/")
        if (raw.isEmpty()) {
            showConnectScreen("Tap FIND TV to discover the Fire TV, or enter its address (IP:8080).")
            return
        }
        if (!raw.startsWith("http")) raw = "http://$raw"
        if (!raw.contains("/remote")) raw = "$raw/remote"
        prefs.edit().putString("url", raw).apply()
        connectError.text = ""
        loadUrl(raw)
    }

    private fun findTv() {
        findBtn.isEnabled = false
        discoveryStatus.text = getString(R.string.searching)
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wifi?.createMulticastLock("neonbounce-discovery")
            lock?.setReferenceCounted(false)
            lock?.acquire()
            multicastLock = lock
        } catch (e: Exception) {
            multicastLock = null
        }
        thread {
            val tvs = try {
                Discovery.probe(1600)
            } catch (e: Exception) {
                emptyList()
            } finally {
                try {
                    multicastLock?.let { if (it.isHeld) it.release() }
                    multicastLock = null
                } catch (e: Exception) { }
            }
            runOnUiThread {
                findBtn.isEnabled = true
                if (tvs.isEmpty()) {
                    discoveryStatus.text = "No TV found on this Wi-Fi — enter the TV's address manually (IP:8080)."
                } else {
                    discoveryStatus.text = tvs.joinToString("\n") { it.toString() }
                    serverInput.setText("${tvs[0].ip}:${tvs[0].port}")
                }
            }
        }
    }

    // ---------- shared ----------

    private fun loadUrl(url: String) {
        connectScreen.visibility = View.GONE
        connectLoading.visibility = View.VISIBLE
        webView.loadUrl(url)
    }

    private fun showConnectScreen(message: String?) {
        connectLoading.visibility = View.GONE
        connectError.text = message ?: ""
        if (!tvMode) {
            val saved = prefs.getString("url", null)
            if (!saved.isNullOrEmpty()) serverInput.setText(saved)
        }
        connectScreen.visibility = View.VISIBLE
        serverInput.requestFocus()
    }

    private fun injectServerButton() {
        webView.evaluateJavascript(
            """
            (function () {
              if (window.__nbServerBtn) return;
              window.__nbServerBtn = true;
              var b = document.createElement('button');
              b.textContent = '\\u2699';
              b.title = 'Change server address';
              b.style.cssText = 'position:fixed;top:12px;right:12px;z-index:2147483647;' +
                'width:44px;height:44px;border-radius:22px;border:1px solid rgba(34,211,238,.6);' +
                'background:rgba(5,1,15,.75);color:#22d3ee;font-size:22px;cursor:pointer;';
              b.addEventListener('click', function (e) { e.preventDefault(); Android.changeServer(); });
              document.body.appendChild(b);
            })();
            """.trimIndent(),
            null
        )
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            showConnectScreen(null)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onPause() {
        super.onPause()
        if (!tvMode) sensorManager?.unregisterListener(tiltListener)
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (!tvMode) {
            sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                sensorManager?.registerListener(tiltListener, it, SensorManager.SENSOR_DELAY_GAME)
            }
        }
        webView.onResume()
    }

    override fun onDestroy() {
        server?.stop()
        webView.destroy()
        super.onDestroy()
    }
}
