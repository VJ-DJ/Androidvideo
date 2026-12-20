package com.example.carvideo

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.LocationListener
import android.location.LocationManager
import android.media.MediaDrm
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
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
import android.webkit.GeolocationPermissions
import android.net.Uri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.webkit.WebResourceError
import android.webkit.RenderProcessGoneDetail
import android.webkit.CookieManager
import android.widget.Toast
import android.content.Intent
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.net.URLEncoder
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.UUID

class PlayerActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var topBar: View
    private lateinit var handle: View
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var lockView: TextView
    private lateinit var micButton: Button
    private var recognizer: SpeechRecognizer? = null
    private lateinit var overrideButton: Button
    private lateinit var edgeHandle: Button
    private lateinit var navButton: Button
    private lateinit var logButton: Button
    private var panelOpen = false
    private val panelHide = Runnable { panelOpen = false; refreshPanel() }
    private val logLines = ArrayDeque<String>()   // shown only in the Logs menu, never on screen
    private lateinit var mapsButton: Button
    private var videoUrl: String? = null           // page to return to when leaving Maps
    private var clearHistoryPending = false
    private var crashRecovered = false

    // Safe-area margins in dp. If the head unit clips the app window (right side cut off),
    // raise safeRightDp (and the others if needed). Everything, including the mic button,
    // the status line and the lock screen, moves inside these margins.
    private val safeLeftDp = 0
    private val safeTopDp = 0
    private val safeRightDp = 0
    private val safeBottomDp = 0
    private var manualParked = false          // user confirmed "parked" while there is no GPS data
    private var noGpsLock = false             // current lock is only because GPS data is missing
    private val showOverride = Runnable {
        if (moving && noGpsLock && !onMapsPage(webView.url)) overrideButton.visibility = View.VISIBLE
    }
    private lateinit var locationManager: LocationManager
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    // ---- Speed lock state ----
    private val ui = Handler(Looper.getMainLooper())
    private var moving = true                 // fail safe: locked until we know the car is parked
    private var lastFixMs = 0L
    private var resumeUrl: String? = null
    private val lockSpeedMs = 22.22f            // ~7 km/h: lock above this (m/s)
    private val unlockSpeedMs = 19.44f          // ~3.6 km/h: unlock below this (m/s)

    private val locationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) { applyLock("Waiting for GPS fix..."); startLocation() }
            else applyLock("Location permission needed\nAllow it so the app can tell you are parked.")
        }

    private val locListener = LocationListener { loc ->
        // Network/passive fixes often have no speed: don't trust them to unlock
        if (!loc.hasSpeed() && loc.provider != LocationManager.GPS_PROVIDER) return@LocationListener
        lastFixMs = System.currentTimeMillis()
        manualParked = false
        val speed = if (loc.hasSpeed()) loc.speed else 0f
        if (!moving && speed > lockSpeedMs) applyLock("Vehicle is moving\nVideo is locked until you park.")
        else if (moving && speed < unlockSpeedMs) releaseLock()
    }

    // If GPS goes silent, stay safe and lock
    private val watchdog = object : Runnable {
        override fun run() {
            if (!moving && !manualParked && System.currentTimeMillis() - lastFixMs > 30_000)
                applyLock("GPS signal lost\nVideo is locked.")
            ui.postDelayed(this, 3000)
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
            if (!moving) webView.loadUrl("https://www.netflix.com/"); setBarVisible(false)
        }
        findViewById<Button>(R.id.btnYoutube).setOnClickListener {
            if (!moving) webView.loadUrl("https://www.youtube.com/"); setBarVisible(false)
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

        // Nothing loads until the car is confirmed parked
        resumeUrl = savedInstanceState?.getString("url") ?: "https://www.youtube.com/"
        applyLock("Waiting for GPS fix...")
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
        }
        addContentView(
            lockView,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        mapsButton = Button(this).apply {
            text = "\uD83D\uDDFA Maps"
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#1A73E8"))
            setPadding(40, 20, 40, 20)
            elevation = 150f                 // above the lock overlay, so Maps stays reachable while moving
            visibility = View.GONE           // appears only when the side panel is open
            setOnClickListener { if (onMapsPage(webView.url)) leaveMaps() else openMaps() }
        }
        addContentView(
            mapsButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply { setMargins(0, 0, 48, 220) }
        )

        logButton = Button(this).apply {
            text = "Logs"
            textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#55555F"))
            setPadding(40, 16, 40, 16)
            elevation = 150f
            visibility = View.GONE
            setOnClickListener { showLogs() }
        }
        addContentView(
            logButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply { setMargins(0, 0, 48, 352) }
        )

        navButton = Button(this).apply {
            text = "\u25B6 Navigate"
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#0F9D58"))
            setPadding(40, 20, 40, 20)
            elevation = 150f
            visibility = View.GONE              // only when a Maps route is on screen
            setOnClickListener { startNavigation() }
        }
        addContentView(
            navButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply { setMargins(0, 0, 48, 504) }
        )

        edgeHandle = Button(this).apply {
            text = "\u25C2"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#99000000"))
            minWidth = 0
            minimumWidth = 0
            setPadding(12, 48, 12, 48)
            elevation = 150f
            setOnClickListener { togglePanel() }
        }
        addContentView(
            edgeHandle,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
        )

        overrideButton = Button(this).apply {
            text = "I'm parked - continue"
            textSize = 22f
            setTextColor(Color.parseColor("#B00020"))
            setBackgroundColor(Color.WHITE)
            setPadding(64, 32, 64, 32)
            elevation = 150f                // above the lock overlay (100f)
            visibility = View.GONE
            setOnClickListener {
                manualParked = true         // valid only until the next real GPS fix
                releaseLock()
            }
        }
        addContentView(
            overrideButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { setMargins(0, 0, 0, 96) }
        )
    }

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            applyLock("Location permission needed\nAllow it so the app can tell you are parked.")
            locationPermission.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            return
        }
        // Fast start 1: reuse a fresh fix (e.g. from Google Maps) if it shows we are parked
        val recent = listOf(LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { runCatching { locationManager.getLastKnownLocation(it) }.getOrNull() }
            .filter { it.hasSpeed() && System.currentTimeMillis() - it.time < 30_000 }
            .maxByOrNull { it.time }
        if (recent != null) locListener.onLocationChanged(recent)

        // Fast start 2: also listen passively, so fixes requested by Maps reach us instantly
        runCatching {
            locationManager.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 1000L, 0f, locListener)
        }
        locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locListener)
        ui.removeCallbacks(watchdog)
        ui.postDelayed(watchdog, 3000)
    }

    private fun applyLock(message: String) {
        moving = true
        noGpsLock = message.startsWith("Waiting for GPS") || message.startsWith("GPS signal lost")
        ui.removeCallbacks(showOverride)
        overrideButton.visibility = View.GONE
        if (noGpsLock) ui.postDelayed(showOverride, 5_000)    // offered after 5s with no GPS
        lockView.text = message
        lockView.visibility = if (onMapsPage(webView.url)) View.GONE else View.VISIBLE
        refreshPanel()
        recognizer?.cancel()
        if (customView != null) webView.webChromeClient?.onHideCustomView()
        webView.url?.takeIf { it != "about:blank" }?.let { resumeUrl = it }
        webView.evaluateJavascript("document.querySelectorAll('video,audio').forEach(m=>m.pause());", null)
        // No page reload here: the opaque red overlay covers the page and blocks touches,
        // and media is already paused. Reloading on every lock/unlock caused the white screen.
    }

    private fun releaseLock() {
        moving = false
        lockView.visibility = View.GONE
        refreshPanel()
        ui.removeCallbacks(showOverride)
        overrideButton.visibility = View.GONE
        setStatus("Unlocked, page: ${webView.url ?: "none yet, loading..."}")
        val cur = webView.url
        if (cur == null || cur == "about:blank") webView.loadUrl(resumeUrl ?: "https://www.youtube.com/")
    }

    // ---------- Voice commands (parked only) ----------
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
            visibility = View.GONE          // shown only once parked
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
        if (moving) return                  // same speed lock applies to voice
        Toast.makeText(this, "Heard: $said", Toast.LENGTH_SHORT).show()
        when {
            said.startsWith("search ") || said.startsWith("play ") -> {
                val q = said.substringAfter(" ").trim()
                webView.loadUrl("https://www.youtube.com/results?search_query=" + URLEncoder.encode(q, "UTF-8"))
            }
            "netflix" in said -> webView.loadUrl("https://www.netflix.com/")
            "youtube" in said -> webView.loadUrl("https://www.youtube.com/")
            "back" in said -> goBack()
            "reload" in said || "refresh" in said -> webView.reload()
            "full" in said -> sendFullscreenHotkey()
            else -> Toast.makeText(this, "Try: YouTube, Netflix, search ..., back, fullscreen", Toast.LENGTH_LONG).show()
        }
    }

    // ---------- Google Maps mode (allowed while moving; video is not) ----------
    private fun isMapsUrl(u: Uri): Boolean {
        val h = u.host ?: return false
        val p = u.path ?: ""
        return h == "maps.google.com" || h == "maps.app.goo.gl" || h == "consent.google.com" ||
            (h.contains("google.") && p.startsWith("/maps"))
    }

    private fun onMapsPage(url: String?): Boolean = url != null && isMapsUrl(Uri.parse(url))

    /** While moving: show the red screen on every page except Maps. */
    private fun updateLockVisibility(url: String?) {
        refreshPanel()
        if (!moving || !::lockView.isInitialized) return
        val maps = onMapsPage(url)
        lockView.visibility = if (maps) View.GONE else View.VISIBLE
        if (!maps) webView.evaluateJavascript("document.querySelectorAll('video,audio').forEach(m=>m.pause());", null)
    }

    private fun openMaps() {
        videoUrl = webView.url?.takeIf { it != "about:blank" && !onMapsPage(it) } ?: videoUrl
        webView.evaluateJavascript("document.querySelectorAll('video,audio').forEach(m=>m.pause());", null)
        clearHistoryPending = true
        webView.loadUrl("https://www.google.com/maps")
    }

    private fun leaveMaps() {
        clearHistoryPending = false
        if (moving) {
            // Never start a video page while moving: park on a blank page, restore it when parked
            resumeUrl = videoUrl ?: resumeUrl
            webView.loadUrl("about:blank")
        } else {
            webView.loadUrl(videoUrl ?: "https://www.youtube.com/")
        }
    }

    // ---------- Side panel (slides in from the right edge, hides itself) ----------
    private fun refreshPanel() {
        if (!::micButton.isInitialized || !::mapsButton.isInitialized || !::edgeHandle.isInitialized ||
            !::navButton.isInitialized || !::logButton.isInitialized) return
        val full = customView != null                       // hide everything in fullscreen video
        val u = webView.url
        val dir = u != null && onMapsPage(u) && u.contains("/maps/dir/")
        val show = panelOpen && !full
        edgeHandle.visibility = if (full) View.GONE else View.VISIBLE
        edgeHandle.text = if (panelOpen) "\u25B8" else "\u25C2"
        mapsButton.visibility = if (show) View.VISIBLE else View.GONE
        logButton.visibility = if (show) View.VISIBLE else View.GONE
        navButton.visibility = if (show && dir) View.VISIBLE else View.GONE
        micButton.visibility = if (show && !moving) View.VISIBLE else View.GONE
    }

    private fun togglePanel() {
        panelOpen = !panelOpen
        ui.removeCallbacks(panelHide)
        if (panelOpen) ui.postDelayed(panelHide, 5000)      // auto-hide after 5 seconds
        refreshPanel()
    }

    /** Hands the route to the real Google Maps app, which has the Start / turn-by-turn navigation. */
    private fun startNavigation() {
        val segs = Uri.parse(webView.url ?: return).pathSegments
        val i = segs.indexOf("dir")
        val stops = if (i >= 0) segs.drop(i + 1)
            .filter { it.isNotBlank() && !it.startsWith("@") && !it.startsWith("data=") } else emptyList()
        val dest = stops.lastOrNull()?.replace('+', ' ')
        if (dest == null) {
            Toast.makeText(this, "Pick a destination first", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(dest)))
                    .setPackage("com.google.android.apps.maps")
            )
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't open the Google Maps app", Toast.LENGTH_LONG).show()
        }
    }

    private fun showLogs() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Logs")
            .setMessage(if (logLines.isEmpty()) "No logs yet" else logLines.joinToString("\n"))
            .setPositiveButton("Close", null)
            .show()
    }

    private fun setStatus(text: String) {
        if (text.startsWith("Loading")) return               // skip noisy progress lines
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val size = "${window.decorView.width}x${window.decorView.height}px"
        logLines.addLast("$t ${if (moving) "LOCKED" else "OK"} $size $text")
        while (logLines.size > 80) logLines.removeFirst()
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
            setGeolocationEnabled(true)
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
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.url.scheme !in listOf("http", "https")) return true
                if (moving && !isMapsUrl(request.url)) {   // while moving, only Maps pages may load
                    Toast.makeText(this@PlayerActivity, "Only Maps is available while moving", Toast.LENGTH_SHORT).show()
                    return true
                }
                return false
            }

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
                if (clearHistoryPending && onMapsPage(url)) {
                    view.clearHistory()          // Back can't return to a video page while moving
                    clearHistoryPending = false
                }
                if (::mapsButton.isInitialized)
                    mapsButton.text = if (onMapsPage(url)) "\u2715 Exit Maps" else "\uD83D\uDDFA Maps"
                updateLockVisibility(url)
                view.evaluateJavascript(cleanupJs, null)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                view.evaluateJavascript(cleanupJs, null) // YouTube navigates without full page loads
                updateLockVisibility(url)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            // Let Google Maps read the phone's location (only Google origins)
            override fun onGeolocationPermissionsShowPrompt(
                origin: String, callback: GeolocationPermissions.Callback
            ) {
                callback.invoke(origin, origin.contains("google."), false)
            }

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
                refreshPanel()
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
                refreshPanel()
            }
        }
    }

    private fun goBack() {
        when {
            customView != null -> webView.webChromeClient?.onHideCustomView()
            webView.canGoBack() -> webView.goBack()
            onMapsPage(webView.url) -> leaveMaps()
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
