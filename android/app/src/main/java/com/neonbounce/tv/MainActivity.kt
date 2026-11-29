package com.neonbounce.tv

import android.annotation.SuppressLint
import android.os.Bundle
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

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var connectScreen: LinearLayout
    private lateinit var serverInput: EditText
    private lateinit var connectBtn: Button
    private lateinit var connectError: TextView
    private lateinit var connectLoading: TextView
    private val prefs by lazy { getSharedPreferences("neonbounce", MODE_PRIVATE) }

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
        connectError = findViewById(R.id.connect_error)
        connectLoading = findViewById(R.id.connect_loading)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
        }
        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun changeServer() {
                runOnUiThread { showConnectScreen(null) }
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
                    showConnectScreen(msg ?: "Could not load the page. Check the server address and that both devices are on the same Wi-Fi.")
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

        connectBtn.setOnClickListener { connect() }
        serverInput.setOnEditorActionListener { _, _, _ ->
            connect()
            true
        }

        val saved = intent.getStringExtra("url") ?: prefs.getString("url", null)
        if (saved.isNullOrEmpty()) {
            serverInput.setText(getString(R.string.default_url))
            showConnectScreen(null)
        } else {
            loadUrl(saved)
        }
    }

    private fun connect() {
        val raw = serverInput.text.toString().trim().removeSuffix("/")
        if (raw.isEmpty()) {
            showConnectScreen("Enter the server address, e.g. 192.168.1.10:8080")
            return
        }
        val url = if (raw.startsWith("http")) raw else "http://$raw"
        prefs.edit().putString("url", url).apply()
        connectError.text = ""
        loadUrl(url)
    }

    private fun loadUrl(url: String) {
        connectScreen.visibility = View.GONE
        connectLoading.visibility = View.VISIBLE
        webView.loadUrl(url)
    }

    private fun showConnectScreen(message: String?) {
        connectLoading.visibility = View.GONE
        connectError.text = message ?: ""
        val saved = prefs.getString("url", null)
        if (!saved.isNullOrEmpty()) serverInput.setText(saved)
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
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }
}
