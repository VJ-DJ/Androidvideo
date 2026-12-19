package com.example.carvideo

import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.MediaDrm
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import java.util.UUID
import android.view.WindowManager

class PlayerActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var topBar: View
    private lateinit var fullscreenContainer: FrameLayout
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
	private var previousSystemUiVisibility = 0
	private var wasFullscreenBeforeVideo = false

    private val widevineUuid = UUID(-0x121074568629b532L, -0x5c37d8232ae2de13L)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        webView = findViewById(R.id.webView)
        topBar = findViewById(R.id.topBar)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)

        // Hide our own Back button if Android Auto already supplies back/close controls
        val carDisplay = packageManager.hasSystemFeature("android.software.car.display_compatibility")
        findViewById<Button>(R.id.btnBack).visibility = if (carDisplay) View.GONE else View.VISIBLE

        findViewById<Button>(R.id.btnBack).setOnClickListener { goBack() }
        findViewById<Button>(R.id.btnReload).setOnClickListener { webView.reload() }
        findViewById<Button>(R.id.btnNetflix).setOnClickListener { webView.loadUrl("https://www.netflix.com/") }
        findViewById<Button>(R.id.btnYoutube).setOnClickListener { webView.loadUrl("https://www.youtube.com/") }

        findViewById<TextView>(R.id.drmInfo).text = widevineInfo()
        setupWebView()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })

        webView.loadUrl(savedInstanceState?.getString("url") ?: "https://www.netflix.com/")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        WebView.setWebContentsDebuggingEnabled(true) // chrome://inspect for debugging
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // Build a desktop UA from the real WebView UA so the Chrome version stays current
            userAgentString = userAgentString
                .replace(Regex("\\(Linux; Android[^)]*\\)"), "(X11; Linux x86_64)")
                .replace(" Mobile", "")
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                // Keep navigation inside the app; refuse non-http(s) schemes (e.g. intent://)
                return request.url.scheme !in listOf("http", "https")
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            // EME / Widevine: sites request PROTECTED_MEDIA_ID before starting DRM playback.
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val allowed = request.resources.filter {
                        it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                    }.toTypedArray()
                    if (allowed.isNotEmpty()) request.grant(allowed) else request.deny()
                }
            }

            override fun onShowCustomView(
				view: View,
				callback: WebChromeClient.CustomViewCallback
			) {
				if (customView != null) {
					callback.onCustomViewHidden()
					return
				}

				customView = view
				customViewCallback = callback

				// Save the existing window configuration
				previousSystemUiVisibility =
					window.decorView.systemUiVisibility

				wasFullscreenBeforeVideo =
					window.attributes.flags and
					WindowManager.LayoutParams.FLAG_FULLSCREEN != 0

				// Hide status bar
				window.addFlags(
					WindowManager.LayoutParams.FLAG_FULLSCREEN
				)

				// Hide navigation bar for immersive playback
				window.decorView.systemUiVisibility =
					(View.SYSTEM_UI_FLAG_FULLSCREEN
					or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
					or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)

				// Display video across available screen area
				fullscreenContainer.addView(
					view,
					FrameLayout.LayoutParams(
						ViewGroup.LayoutParams.MATCH_PARENT,
						ViewGroup.LayoutParams.MATCH_PARENT
					)
				)

				fullscreenContainer.visibility = View.VISIBLE
			}

            override fun onHideCustomView() {

				customView?.let {
					fullscreenContainer.removeView(it)
				}

				fullscreenContainer.visibility = View.GONE

				// Restore previous window configuration
				if (!wasFullscreenBeforeVideo) {
					window.clearFlags(
						WindowManager.LayoutParams.FLAG_FULLSCREEN
					)
				}

				window.decorView.systemUiVisibility =
					previousSystemUiVisibility

				customViewCallback?.onCustomViewHidden()

				customView = null
				customViewCallback = null
			}
        }
    }

    private fun goBack() {
        when {
            customView != null -> webView.webChromeClient?.onHideCustomView()
            webView.canGoBack() -> webView.goBack()
            else -> finish()
        }
    }

    /** Reports whether Widevine is present and at which security level (L1/L3). */
    private fun widevineInfo(): String = try {
        if (!MediaDrm.isCryptoSchemeSupported(widevineUuid)) {
            "Widevine: no"
        } else {
            val drm = MediaDrm(widevineUuid)
            val level = drm.getPropertyString("securityLevel")
            drm.close()
            "Widevine $level"
        }
    } catch (e: Exception) {
        "Widevine: error"
    }

    // Pause playback whenever the car display goes away (driving, disconnect, app switch)
    override fun onStop() {
        webView.evaluateJavascript(
            "document.querySelectorAll('video,audio').forEach(m=>m.pause());", null
        )
        webView.onPause()
        webView.pauseTimers()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        webView.onResume()
        webView.resumeTimers()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("url", webView.url)
    }

    override fun onDestroy() {
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }
}
