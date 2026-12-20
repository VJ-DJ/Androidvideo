package com.example.carvideo

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.MediaDrm
import android.net.Uri
import android.os.Build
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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class PlayerActivity : AppCompatActivity() {

    private companion object {
        const val HOME_URL = "https://www.youtube.com/"
        const val NETFLIX_URL = "https://www.netflix.com/"
        const val PREFS = "player"

        const val LOCK_SPEED_MS = 22.22f          // ~7 km/h: lock above this (m/s)
        const val UNLOCK_SPEED_MS = 19.44f        // ~3.6 km/h: unlock below this (m/s)
        const val GPS_SILENCE_MS = 30_000L      // no fix for this long -> lock again
        const val FRESH_FIX_MS = 30_000L        // a last-known fix younger than this may unlock at start
        const val CRASH_RECOVERY_WINDOW_MS = 60_000L
        const val MAX_LOG_LINES = 80

        const val MSG_WAITING = "Waiting for GPS fix..."
        const val MSG_MOVING = "Vehicle is moving\nVideo is locked until you park."
        const val MSG_LOST = "GPS signal lost\nVideo is locked."
        const val MSG_PERMISSION =
            "Location permission needed\nAllow it in phone Settings > Apps > Car Video > Permissions."
        const val MSG_LOCATION_OFF = "Location is turned off\nTurn it on in your phone's settings."
    }

    // ---------------- Views ----------------
    private lateinit var webView: WebView
    private lateinit var topBar: View
    private lateinit var handle: View
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var lockView: TextView
    private lateinit var micButton: Button
    private lateinit var logButton: Button
    private lateinit var edgeHandle: Button
    private lateinit var overrideButton: Button

    // ---------------- State ----------------
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var locationManager: LocationManager
    private var recognizer: SpeechRecognizer? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var panelOpen = false
    private var resumeUrl: String? = null
    private val logLines = ArrayDeque<String>()   // shown only in the Logs menu, never on screen

    // Speed lock
    private var moving = true                  // fail safe: locked until we know the car is parked
    private var lastFixMs = 0L
    private var manualParked = false           // user confirmed "parked" while there is no GPS data
    private var noGpsLock = false              // current lock is only because GPS data is missing
    private var askedLocationPermission = false

    // Safe-area margins in dp. If the head unit clips the app window (right side cut off),
    // raise safeRightDp (and the others if needed). Overlays and the page stay inside them.
    private val safeLeftDp = 0
    private val safeTopDp = 0
    private val safeRightDp = 0
    private val safeBottomDp = 0

    private val widevineUuid = UUID(-0x121074568629b532L, -0x5c37d8232ae2de13L)

    // ---------------- Scripts ----------------
    // Hides YouTube's Ambient / Cinematic lighting glow that shrinks the player
    private val cleanupJs = """
        (function(){
          if (document.getElementById('__cv')) return;
          var s = document.createElement('style'); s.id = '__cv';
          s.textContent = '#cinematics,#cinematics-container{display:none!important}';
          (document.head || document.documentElement).appendChild(s);
        })();
    """.trimIndent()

    // Pauses everything, but first remembers (inside the page) whether something was playing
    private val pauseJs = """
        (function(){
          var els = document.querySelectorAll('video,audio');
          var was = false;
          els.forEach(function(m){ if (!m.paused && !m.ended) was = true; });
          if (was) window.__wasPlaying = true;
          els.forEach(function(m){ m.pause(); });
        })();
    """.trimIndent()

    // Plays again only if it was playing before the pause
    private val resumeJs = """
        (function(){
          if (!window.__wasPlaying) return;
          window.__wasPlaying = false;
          var m = document.querySelector('video,audio');
          if (m) { var p = m.play(); if (p && p.catch) p.catch(function(){}); }
        })();
    """.trimIndent()

    // ---------------- Runnables ----------------
    private val hideBar = Runnable { setBarVisible(false) }
    private val panelHide = Runnable { panelOpen = false; refreshPanel() }

    private val showOverride = Runnable {
        if (moving && noGpsLock) overrideButton.visibility = View.VISIBLE
    }

    // If GPS goes silent, stay safe and lock
    private val watchdog = object : Runnable {
        override fun run() {
            if (!moving && !manualParked && System.currentTimeMillis() - lastFixMs > GPS_SILENCE_MS)
                applyLock(MSG_LOST)
            ui.postDelayed(this, 3000)
        }
    }

    private val saveProgress = object : Runnable {
        override fun run() {
            if (!moving) saveProgressNow()
            ui.postDelayed(this, 5000)
        }
    }

    // ---------------- Permissions ----------------
    private val locationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startLocation() else applyLock(MSG_PERMISSION)
        }

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startListening()
            else Toast.makeText(this, "Microphone permission needed", Toast.LENGTH_LONG).show()
        }

    // ---------------- Location ----------------
    // A full object (not a lambda): on Android 10 and older the other callbacks must exist
    private val locListener = object : LocationListener {
        override fun onLocationChanged(location: Location) = handleLocation(location)
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {
            if (provider == LocationManager.GPS_PROVIDER) applyLock(MSG_LOCATION_OFF)
        }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    // =====================================================================
    // Lifecycle
    // =====================================================================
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
        findViewById<Button>(R.id.btnNetflix).setOnClickListener { loadPage(NETFLIX_URL); setBarVisible(false) }
        findViewById<Button>(R.id.btnYoutube).setOnClickListener { loadPage(HOME_URL); setBarVisible(false) }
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
        val lastUrl = savedInstanceState?.getString("url")
            ?: getSharedPreferences(PREFS, MODE_PRIVATE).getString("url", null)
        resumeUrl = withSavedPosition(lastUrl) ?: HOME_URL
        applyLock(MSG_WAITING)
    }

    override fun onStart() {
        super.onStart()
        webView.onResume()
        webView.resumeTimers()
        // Coming back after a while: treat the car as moving until a fresh fix says otherwise
        if (!moving && !manualParked) applyLock(MSG_WAITING)
        startLocation()
        resumeIfWasPlaying()                     // plays again only if it was playing, and only when parked
        ui.removeCallbacks(saveProgress)
        ui.postDelayed(saveProgress, 5000)
    }

    override fun onStop() {
        ui.removeCallbacks(saveProgress)
        if (!moving) saveProgressNow()           // remember where you were, before pausing
        webView.evaluateJavascript(pauseJs, null)
        stopLocation()                           // no GPS drain while the app is in the background
        recognizer?.cancel()
        webView.onPause()
        webView.pauseTimers()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("url", webView.url?.takeIf { it != "about:blank" } ?: resumeUrl)
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        recognizer = null
        stopLocation()
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }

    // =====================================================================
    // Speed lock
    // =====================================================================
    private fun handleLocation(loc: Location) {
        // Network/passive fixes often have no speed: don't trust them to unlock
        if (!loc.hasSpeed() && loc.provider != LocationManager.GPS_PROVIDER) return
        lastFixMs = System.currentTimeMillis()
        manualParked = false
        val speed = if (loc.hasSpeed()) loc.speed else 0f
        if (!moving && speed > LOCK_SPEED_MS) applyLock(MSG_MOVING)
        else if (moving && speed < UNLOCK_SPEED_MS) releaseLock()
    }

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            applyLock(MSG_PERMISSION)
            if (!askedLocationPermission) {          // ask once per launch, never nag
                askedLocationPermission = true
                locationPermission.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            return
        }

        if (!isGpsEnabled()) {
            applyLock(MSG_LOCATION_OFF)
        } else {
            // Fast start: reuse a fresh fix (e.g. from another app) if it shows we are parked
            val recent = listOf(LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
                .mapNotNull { runCatching { locationManager.getLastKnownLocation(it) }.getOrNull() }
                .filter { it.hasSpeed() && System.currentTimeMillis() - it.time < FRESH_FIX_MS }
                .maxByOrNull { it.time }
            if (recent != null) handleLocation(recent)
        }

        // Also listen passively, so fixes requested by other apps reach us instantly
        runCatching {
            locationManager.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 1000L, 0f, locListener)
        }
        runCatching {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locListener)
        }.onFailure { log("GPS updates failed: ${it.message}") }

        ui.removeCallbacks(watchdog)
        ui.postDelayed(watchdog, 3000)
    }

    private fun stopLocation() {
        ui.removeCallbacks(watchdog)
        runCatching { locationManager.removeUpdates(locListener) }
    }

    private fun isGpsEnabled(): Boolean =
        runCatching { locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)

    private fun applyLock(message: String) {
        moving = true
        // The "I'm parked" button is offered only when GPS data is missing, never when permission is
        // refused or location is switched off, otherwise the lock could be dodged by turning GPS off
        noGpsLock = message == MSG_WAITING || message == MSG_LOST
        ui.removeCallbacks(showOverride)
        overrideButton.visibility = View.GONE
        if (noGpsLock) ui.postDelayed(showOverride, 5_000)
        lockView.text = message
        lockView.visibility = View.VISIBLE
        refreshPanel()
        recognizer?.cancel()
        if (customView != null) webView.webChromeClient?.onHideCustomView()
        webView.url?.takeIf { it != "about:blank" }?.let { resumeUrl = it }
        webView.evaluateJavascript(pauseJs, null)
        // No page reload: the opaque red overlay covers the page and blocks touches,
        // and media is paused. Reloading on every lock/unlock caused a white screen.
    }

    private fun releaseLock() {
        moving = false
        lockView.visibility = View.GONE
        refreshPanel()
        ui.removeCallbacks(showOverride)
        overrideButton.visibility = View.GONE
        log("Unlocked, page: ${webView.url ?: "none yet, loading..."}")
        val cur = webView.url
        if (cur == null || cur == "about:blank") webView.loadUrl(resumeUrl ?: HOME_URL)
        else resumeIfWasPlaying()
    }

    /** While moving: keep media paused on whatever page loads behind the red screen. */
    private fun enforceLockIfMoving() {
        if (!moving || !::lockView.isInitialized) return
        lockView.visibility = View.VISIBLE
        webView.evaluateJavascript(pauseJs, null)
    }

    private fun loadPage(url: String) {
        if (!moving) webView.loadUrl(url)
    }

    private fun resumeIfWasPlaying() {
        if (moving) return                       // never resume while the car is moving
        ui.postDelayed({ if (!moving) webView.evaluateJavascript(resumeJs, null) }, 300)
    }

    // =====================================================================
    // Overlays: lock screen, side panel, "I'm parked" button
    // =====================================================================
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
            ).apply { setMargins(0, 0, 48, 220) }
        )

        edgeHandle = Button(this).apply {
            text = "\u25C2"
            contentDescription = "Open menu"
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

    private fun refreshPanel() {
        if (!::micButton.isInitialized || !::edgeHandle.isInitialized || !::logButton.isInitialized) return
        val full = customView != null                       // hide everything in fullscreen video
        val show = panelOpen && !full
        edgeHandle.visibility = if (full) View.GONE else View.VISIBLE
        edgeHandle.text = if (panelOpen) "\u25B8" else "\u25C2"
        logButton.visibility = if (show) View.VISIBLE else View.GONE
        micButton.visibility = if (show && !moving) View.VISIBLE else View.GONE
    }

    private fun togglePanel() {
        panelOpen = !panelOpen
        ui.removeCallbacks(panelHide)
        if (panelOpen) ui.postDelayed(panelHide, 5000)      // auto-hide after 5 seconds
        refreshPanel()
    }

    private fun setBarVisible(visible: Boolean) {
        topBar.removeCallbacks(hideBar)
        topBar.visibility = if (visible) View.VISIBLE else View.GONE
        handle.visibility = if (visible) View.GONE else View.VISIBLE
        if (visible) topBar.postDelayed(hideBar, 5000)
    }

    private fun showLogs() {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("Logs")
            .setMessage(if (logLines.isEmpty()) "No logs yet" else logLines.joinToString("\n"))
            .setPositiveButton("Close", null)
            .show()
    }

    private fun log(text: String) {
        val t = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val size = "${window.decorView.width}x${window.decorView.height}px"
        logLines.addLast("$t ${if (moving) "LOCKED" else "OK"} $size $text")
        while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
    }

    // =====================================================================
    // Voice commands (parked only)
    // =====================================================================
    private fun setupMic() {
        micButton = Button(this).apply {
            text = "\uD83C\uDFA4 Voice"
            textSize = 20f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#E50914"))
            setPadding(48, 24, 48, 24)
            elevation = 50f                 // below the lock overlay (100f)
            visibility = View.GONE          // shown only when the side panel is open and the car is parked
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
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch that, try again"
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Voice needs an internet connection"
                        else -> "Voice unavailable (code $error)"
                    }
                    Toast.makeText(this@PlayerActivity, msg, Toast.LENGTH_SHORT).show()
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
                loadPage("https://www.youtube.com/results?search_query=" + URLEncoder.encode(q, "UTF-8"))
            }
            "netflix" in said -> loadPage(NETFLIX_URL)
            "youtube" in said -> loadPage(HOME_URL)
            "back" in said -> goBack()
            "reload" in said || "refresh" in said -> webView.reload()
            "full" in said -> sendFullscreenHotkey()
            else -> Toast.makeText(this, "Try: YouTube, Netflix, search ..., back, fullscreen", Toast.LENGTH_LONG).show()
        }
    }

    // =====================================================================
    // WebView
    // =====================================================================
    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        // Remote debugging only in debug builds
        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        WebView.setWebContentsDebuggingEnabled(debuggable)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            userAgentString = userAgentString
                .replace(Regex("\\(Linux; Android[^)]*\\)"), "(X11; Linux x86_64)")
                .replace(" Mobile", "")
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.scheme !in listOf("http", "https")

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) log("Load error: ${error.description} (${request.url.host})")
            }

            // A crashed WebView renderer leaves a blank white page: restart once, but never loop
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                log("Page process crashed (crashed=${detail.didCrash()})")
                val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                val now = System.currentTimeMillis()
                if (now - prefs.getLong("lastCrashRecovery", 0L) > CRASH_RECOVERY_WINDOW_MS) {
                    prefs.edit().putLong("lastCrashRecovery", now).apply()
                    Toast.makeText(this@PlayerActivity, "Page crashed, restarting...", Toast.LENGTH_LONG).show()
                    ui.post { recreate() }
                } else {
                    Toast.makeText(this@PlayerActivity, "Page keeps crashing. Close and reopen the app.", Toast.LENGTH_LONG).show()
                }
                return true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                log("Loaded: ${url ?: ""}")
                view.evaluateJavascript(cleanupJs, null)
                enforceLockIfMoving()
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                view.evaluateJavascript(cleanupJs, null) // YouTube navigates without full page loads
                enforceLockIfMoving()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            // Only DRM (protected media) requests are granted; camera, microphone etc. are refused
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
            else -> finish()
        }
    }

    /** A real key event counts as a user gesture, so the page allows the fullscreen request. */
    private fun sendFullscreenHotkey() {
        if (moving) return
        webView.requestFocus()
        val t = SystemClock.uptimeMillis()
        webView.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F, 0))
        webView.dispatchKeyEvent(KeyEvent(t, t + 40, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F, 0))
    }

    // =====================================================================
    // Remembered position (YouTube)
    // =====================================================================
    /** Saves the YouTube video and the second you are at, so a restart can continue from there. */
    private fun saveProgressNow() {
        val url = webView.url ?: return
        if (!url.contains("youtube.com/watch")) return
        webView.evaluateJavascript(
            "(function(){var v=document.querySelector('video');" +
                "return (v && isFinite(v.currentTime)) ? Math.floor(v.currentTime) : -1;})()"
        ) { r ->
            val s = r?.toIntOrNull() ?: -1
            if (s >= 0) getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("url", url).putInt("pos", s).apply()
        }
    }

    /** Adds &t=<seconds>s to the saved YouTube video so it opens where you left off. */
    private fun withSavedPosition(url: String?): String? {
        if (url == null) return null
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val savedUrl = prefs.getString("url", null)
        val pos = prefs.getInt("pos", 0)
        val u = Uri.parse(url)
        if (pos <= 5 || !url.contains("youtube.com/watch") || savedUrl == null ||
            u.getQueryParameter("v") != Uri.parse(savedUrl).getQueryParameter("v")
        ) return url
        val b = u.buildUpon().clearQuery()
        for (k in u.queryParameterNames) {
            if (k != "t" && k != "start") u.getQueryParameters(k).forEach { b.appendQueryParameter(k, it) }
        }
        b.appendQueryParameter("t", "${pos}s")
        return b.build().toString()
    }

    // =====================================================================
    // DRM info
    // =====================================================================
    @Suppress("DEPRECATION")
    private fun widevineInfo(): String = try {
        if (!MediaDrm.isCryptoSchemeSupported(widevineUuid)) {
            "Widevine: no"
        } else {
            val drm = MediaDrm(widevineUuid)
            val level = drm.getPropertyString("securityLevel")
            if (Build.VERSION.SDK_INT >= 28) drm.close() else drm.release()
            "Widevine $level"
        }
    } catch (e: Exception) {
        "Widevine: error"
    }
}
