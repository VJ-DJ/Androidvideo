package com.example.carvideo

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.LocationListener
import android.location.LocationManager
import android.media.MediaDrm
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.net.URLEncoder
import java.util.UUID

class PlayerActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var topBar: View
    private lateinit var handle: View
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var lockView: TextView
    private lateinit var micButton: Button
    private var recognizer: SpeechRecognizer? = null
    private lateinit var statusView: TextView
    private var crashRecovered = false

    // Safe-area margins in dp. If the head unit clips the app window (right side cut off),
    // raise safeRightDp (and the others if needed). Everything, including the mic button,
    // the status line and the lock screen, moves inside these margins.
    private val safeLeftDp = 0
    private val safeTopDp = 0
    private val safeRightDp = 0
    private val safeBottomDp = 0

    private lateinit var locationManager: LocationManager
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    // ---- Speed lock state ----
    private val ui = Handler(Looper.getMainLooper())
    private var moving = false                // opens normally without waiting for GPS
    private var resumeUrl: String? = null
    private val lockSpeedMs = 22.22f          // ~80 km/h: lock above this (m/s)
    private val unlockSpeedMs = 19.44f        // ~70 km/h: unlock below this (m/s)

    private val locationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startLocation()
        }

    private val locListener = LocationListener { loc ->
        if (!loc.hasSpeed() && loc.provider != LocationManager.GPS_PROVIDER) return@LocationListener
        val speed = if (loc.hasSpeed()) loc.speed else 0f
        if (!moving && speed > lockSpeedMs) {
            applyLock("Vehicle is moving\nVideo is locked until you slow down.")
        } else if (moving && speed < unlockSpeedMs) {
            releaseLock()
        }
    }

    private val widevineUuid = UUID(-0x121074568629b532L, -0x5c37d8232ae2de13L)
    private val hideBar = Runnable { setBarVisible(false) }

    // Hides YouTube's Ambient / Cinematic lighting glow that shrinks the player
    private val cleanupJs = """
        (function(){
          if (document.getElementById('__cv')) return;
          var s = document.createElement('style'); s.id = '__cv';
          s.textContent = '#cinematics,#cinematics-container{display:none!important}';
          (document.head || document.documentElement).appendChild(s);
        })();
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager

        // Keep the page and every overlay inside the visible area of the head unit
        val d = resources.displayMetrics.density
        ViewCompat.setOnApplyWindowInsetsListener(findViewById<ViewGroup>(android.R.id.content)) { v, insets ->
            val b = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(
                b.left + (safeLeftDp * d).toInt(),
                b.top + (safeTopDp * d).toInt(),
                b.right + (safeRightDp * d).toInt(),
                b.bottom + (safeBottomDp * d).toInt()
            )
            insets
        }

        webView = findViewById(R.id.webView)
        topBar = findViewById(R.id.topBar)
        handle = findViewById(R.id.handle)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)

        handle.setOnClickListener { setBarVisible(true) }
        findViewById<Button>(R.id.btnBack).setOnClickListener { goBack(); setBarVisible(false) }
        findViewById<Button>(R.id.btnReload).setOnClickListener { webView.reload(); setBarVisible(false) }
        findViewById<Button>(R.id.btnNetflix).setOnClickListener {
            webView.loadUrl("https://www.netflix.com/"); setBarVisible(false)
        }
        findViewById<Button>(R.id.btnYoutube).setOnClickListener {
            webView.loadUrl("https://www.youtube.com/"); setBarVisible(false)
        }
        findViewById<Button>(R.id.btnPrime).setOnClickListener {
            webView.loadUrl("https://www.primevideo.com/"); setBarVisible(false)
        }
        findViewById<Button>(R.id.btnFull).setOnClickListener {
            setBarVisible(false)
            sendFullscreenHotkey()
        }
        findViewById<TextView>(R.id.drmInfo).text = widevineInfo()

        setupWebView()
        setupLockOverlay()
        setupMic()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })

        // Open the app normally right away; speed lock triggers only if speed > 80 km/h
        resumeUrl = savedInstanceState?.getString("url") ?: "https://www.youtube.com/"
        releaseLock()
        startLocation()
    }

    // ---------- Speed lock ----------
    private fun setupLockOverlay() {
        lockView = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#B00020"))
            setTextColor(Color.WHITE)
            textSize = 28f
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            isClickable = true            // swallows every touch while locked
            elevation = 100f
            visibility = View.GONE
        }
        addContentView(
            lockView,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        statusView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#99000000"))
            setPadding(16, 8, 16, 8)
            elevation = 40f
        }
        addContentView(
            statusView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            )
        )
    }

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            locationPermission.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            return
        }
        val recent = listOf(LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { runCatching { locationManager.getLastKnownLocation(it) }.getOrNull() }
            .filter { it.hasSpeed() && System.currentTimeMillis() - it.time < 30_000 }
            .maxByOrNull { it.time }
        if (recent != null) locListener.onLocationChanged(recent)

        runCatching {
            locationManager.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 1000L, 0f, locListener)
        }
        locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locListener)
    }

    private fun applyLock(message: String) {
        moving = true
        lockView.text = message
        lockView.visibility = View.VISIBLE
        micButton.visibility = View.GONE
        recognizer?.cancel()
        if (customView != null) webView.webChromeClient?.onHideCustomView()
        webView.url?.takeIf { it != "about:blank" }?.let { resumeUrl = it }
        webView.evaluateJavascript("document.querySelectorAll('video,audio').forEach(m=>m.pause());", null)
    }

    private fun releaseLock() {
        moving = false
        lockView.visibility = View.GONE
        micButton.visibility = View.VISIBLE
        setStatus("Unlocked, page: ${webView.url ?: "none yet, loading..."}")
        val cur = webView.url
        if (cur == null || cur == "about:blank") webView.loadUrl(resumeUrl ?: "https://www.youtube.com/")
    }

    // ---------- Voice commands ----------
    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startListening()
            else Toast.makeText(this, "Microphone permission needed", Toast.LENGTH_LONG).show()
        }

    private fun setupMic() {
        micButton = Button(this).apply {
            text = "\uD83C\uDFA4 Voice"
            textSize = 20f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#E50914"))
            setPadding(48, 24, 48, 24)
            elevation = 50f                 // below the lock overlay (100f)
            visibility = View.VISIBLE
            setOnClickListener { if (!moving) startListening() }
        }
        addContentView(
            micButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply { setMargins(0, 0, 48, 48) }
        )
    }

    private fun startListening() {
        if (moving) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech recognition not available on this phone", Toast.LENGTH_LONG).show()
            return
        }
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) { micButton.text = "Listening..." }
                override fun onResults(results: Bundle?) {
                    micButton.text = "\uD83C\uDFA4 Voice"
                    val said = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.lowercase()
                    if (said != null) handleCommand(said)
                }
                override fun onError(error: Int) {
                    micButton.text = "\uD83C\uDFA4 Voice"
                    Toast.makeText(this@PlayerActivity, "Didn't catch that, try again", Toast.LENGTH_SHORT).show()
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        }
        recognizer?.startListening(intent)
    }

    private fun handleCommand(said: String) {
        if (moving) return
        Toast.makeText(this, "Heard: $said", Toast.LENGTH_SHORT).show()
        when {
            said.startsWith("search ") || said.startsWith("play ") -> {
                val q = said.substringAfter(" ").trim()
                webView.loadUrl("https://www.youtube.com/results?search_query=" + URLEncoder.encode(q, "UTF-8"))
            }
            "netflix" in said -> webView.loadUrl("https://www.netflix.com/")
            "youtube" in said -> webView.loadUrl("https://www.youtube.com/")
            "prime" in said -> webView.loadUrl("https://www.primevideo.com/")
            "back" in said -> goBack()
            "reload" in said || "refresh" in said -> webView.reload()
            "full" in said -> sendFullscreenHotkey()
            else -> Toast.makeText(this, "Try: YouTube, Netflix, search ..., back, fullscreen", Toast.LENGTH_LONG).show()
        }
    }

    private fun setStatus(text: String) {
        if (::statusView.isInitialized) {
            val size = "${window.decorView.width}x${window.decorView.height}px"
            statusView.text = (if (moving) "LOCKED | " else "OK | ") + size + " | " + text
        }
    }

    private fun setBarVisible(visible: Boolean) {
        topBar.removeCallbacks(hideBar)
        topBar.visibility = if (visible) View.VISIBLE else View.GONE
        handle.visibility = if (visible) View.GONE else View.VISIBLE
        if (visible) topBar.postDelayed(hideBar, 5000)
    }

    /** A real key event counts as a user gesture, so the page allows the fullscreen request. */
    private fun sendFullscreenHotkey() {
        if (moving) return
        webView.requestFocus()
        val t = SystemClock.uptimeMillis()
        webView.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F, 0))
        webView.dispatchKeyEvent(KeyEvent(t, t + 40, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F, 0))
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        WebView.setWebContentsDebuggingEnabled(true)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            userAgentString = userAgentString
                .replace(Regex("\\(Linux; Android[^)]*\\)"), "(X11; Linux x86_64)")
                .replace(" Mobile", "")
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.scheme !in listOf("http", "https")

            override fun onReceivedError(
                view: WebView, request: WebResourceRequest, error: WebResourceError
            ) {
                if (request.isForMainFrame)
                    setStatus("Load error: ${error.description} (${request.url.host})")
            }

            // A crashed WebView renderer leaves a blank white page; recover once instead of staying blank
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                setStatus("Page process crashed (crashed=${detail.didCrash()})")
                if (!crashRecovered) {
                    crashRecovered = true
                    Toast.makeText(this@PlayerActivity, "Page crashed, restarting...", Toast.LENGTH_LONG).show()
                    ui.post { recreate() }
                }
                return true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                setStatus("Loaded: ${url ?: ""}")
                view.evaluateJavascript(cleanupJs, null)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                view.evaluateJavascript(cleanupJs, null) // YouTube navigates without full page loads
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (newProgress < 100) setStatus("Loading $newProgress%: ${view.url ?: ""}")
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val allowed = request.resources.filter {
                        it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                    }.toTypedArray()
                    if (allowed.isNotEmpty()) request.grant(allowed) else request.deny()
                }
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null || moving) {
                    callback.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                micButton.visibility = View.GONE
                topBar.visibility = View.GONE
                handle.visibility = View.GONE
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
                customView?.let { fullscreenContainer.removeView(it) }
                fullscreenContainer.visibility = View.GONE
                customViewCallback?.onCustomViewHidden()
                customView = null
                customViewCallback = null
                handle.visibility = View.VISIBLE
                if (!moving) micButton.visibility = View.VISIBLE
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
        outState.putString("url", webView.url?.takeIf { it != "about:blank" } ?: resumeUrl)
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        locationManager.removeUpdates(locListener)
        topBar.removeCallbacks(hideBar)
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }
}
