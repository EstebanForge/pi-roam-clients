package xyz.actitud.piroamshell

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import tsbridge.Tsbridge
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.concurrent.thread

// Pi Roam Android shell: one Activity, one WebView. The server address and
// tunnel settings live in Android/data/xyz.actitud.piroamshell/files/config.json
// and are editable in the in-app settings screen too.
class MainActivity : Activity() {

    private val prefs by lazy { getSharedPreferences("pi-roam", Context.MODE_PRIVATE) }

    private var web: WebView? = null
    private var webRoot: FrameLayout? = null
    private var signedOutBar: View? = null
    private var tunnelStatus: TextView? = null

    // Configured server origin (https://host:port) and the origin the
    // WebView actually renders (loopback proxy in embedded mode).
    private var serverUrl: String? = null
    private var appOrigin: String? = null

    private var pendingSignInUrl: String? = null
    private var tunnelGen = 0
    private var lastConfigMtime = 0L
    private var showingSetup = false

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val fileReq = 7001
    private var pendingWebMic: PermissionRequest? = null
    private val micWebReq = 7003

    private val probeHandler = Handler(Looper.getMainLooper())
    private val probeExecutor = Executors.newSingleThreadExecutor()
    private var probeGen = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppConfigStore.ensureTemplate(this)
        lastConfigMtime = AppConfigStore.file(this).lastModified()
        var config = AppConfigStore.load(this)

        val link = signInLinkFrom(intent)
        if (link != null) {
            pendingSignInUrl = link
            val origin = NavGuard.originOf(link)
            if (origin != null && origin != config.serverUrl) {
                config = config.copy(serverUrl = origin)
                AppConfigStore.save(this, config)
                lastConfigMtime = AppConfigStore.file(this).lastModified()
            }
        }

        if (intent?.action == ACTION_SETTINGS) {
            showSetup(null, canCancel = config.serverUrl.isNotEmpty())
            return
        }
        if (config.serverUrl.isEmpty()) {
            showSetup(link, canCancel = false)
        } else {
            connect(config, link)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == ACTION_SETTINGS) {
            showSetup(null, canCancel = serverUrl != null)
            return
        }
        val link = signInLinkFrom(intent)
        if (link != null) handleSignInLink(link)
    }

    override fun onResume() {
        super.onResume()
        // Pick up edits to config.json made while the app was backgrounded.
        if (showingSetup || web == null) return
        val mtime = AppConfigStore.file(this).lastModified()
        if (mtime != lastConfigMtime) {
            lastConfigMtime = mtime
            val config = AppConfigStore.load(this)
            if (config.serverUrl.isNotEmpty() && config.serverUrl != serverUrl) {
                connect(config, null)
            }
        }
    }

    private fun signInLinkFrom(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_VIEW) return null
        val data = intent.data ?: return null
        val scheme = data.scheme?.lowercase() ?: return null
        if (scheme != "https" && scheme != "http") return null
        val path = data.path ?: return null
        if (!path.startsWith("/_pi-roam/sign-in/") && !path.startsWith("/_pi-roam/invite/")) return null
        return data.toString()
    }

    private fun normalizeServerUrl(raw: String): String? = NavGuard.normalizeServerUrl(raw)

    private fun connect(config: AppConfig, link: String?) {
        showingSetup = false
        serverUrl = config.serverUrl
        pendingSignInUrl = link
        if (config.useEmbeddedTailnet) {
            startEmbedded(config)
        } else {
            appOrigin = config.serverUrl
            thread {
                Tsbridge.stop()
                TsnetService.stop(this)
            }
            attachWeb(config.serverUrl, link)
        }
    }

    private fun deviceHostname(config: AppConfig): String {
        if (config.deviceName.isNotEmpty()) return config.deviceName
        val model = android.os.Build.MODEL.lowercase().filter { it.isLetterOrDigit() }
        return "pi-roam-" + if (model.isEmpty()) "android" else model.take(16)
    }

    // Embedded tailnet: a foreground service plus a loopback reverse proxy
    // owned by the tsnet AAR. The WebView loads http://127.0.0.1:<port>.
    private fun startEmbedded(config: AppConfig) {
        val gen = ++tunnelGen
        showTunnelScreen("Starting tunnel…")
        val dir = filesDir.absolutePath + "/tsnet"
        TsnetService.start(this)
        thread {
            try {
                Tsbridge.stop()
                Tsbridge.start(dir, deviceHostname(config), config.serverUrl, config.localPort.toLong())
                var st = Tsbridge.state()
                if (st == "NeedsLogin") {
                    var url = ""
                    for (i in 1..15) {
                        if (gen != tunnelGen) return@thread
                        url = Tsbridge.loginURL()
                        if (url.isNotEmpty() || Tsbridge.state() != "NeedsLogin") break
                        Thread.sleep(2000)
                    }
                    if (url.isNotEmpty()) {
                        setTunnelStatus("Waiting for sign-in…")
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        for (i in 1..90) {
                            if (gen != tunnelGen) return@thread
                            Thread.sleep(2000)
                            st = Tsbridge.state()
                            if (st == "Running") break
                            if (i == 45 && st == "NeedsLogin") {
                                setTunnelStatus("Sign-in stalled; reissuing…")
                                Tsbridge.stop()
                                File(dir).deleteRecursively()
                                Tsbridge.start(dir, deviceHostname(config), config.serverUrl, config.localPort.toLong())
                                val u2 = Tsbridge.loginURL()
                                if (u2.isNotEmpty()) {
                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u2)))
                                }
                            }
                        }
                    }
                }
                st = Tsbridge.state()
                if (st != "Running") {
                    setTunnelStatus("Finishing connection…")
                    for (i in 1..120) {
                        if (gen != tunnelGen) return@thread
                        Thread.sleep(5000)
                        st = Tsbridge.state()
                        if (st == "Running") break
                    }
                }
                if (gen != tunnelGen) return@thread
                if (st == "Running") {
                    val proxy = Tsbridge.proxyURL()
                    if (proxy.isNullOrEmpty()) {
                        setTunnelStatus("Tunnel started but no proxy address")
                        return@thread
                    }
                    appOrigin = proxy.trimEnd('/')
                    runOnUiThread {
                        if (gen == tunnelGen) attachWeb(appOrigin!!, pendingSignInUrl)
                    }
                } else {
                    setTunnelStatus("Tunnel stuck in $st — tap Stop and retry")
                }
            } catch (e: Exception) {
                setTunnelStatus("Tunnel error: ${e.message}")
            }
        }
    }

    private fun setTunnelStatus(text: String) {
        runOnUiThread { tunnelStatus?.text = text }
    }

    private fun showTunnelScreen(message: String) {
        showingSetup = false
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(24), dp(28), dp(24))
        }
        content.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_foreground)
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(96))
        })
        content.addView(TextView(this).apply {
            text = "Pi Roam"
            textSize = 20f
            setTextColor(Color.parseColor("#d7deea"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        })
        val status = TextView(this).apply {
            text = message
            textSize = 15f
            setTextColor(Color.parseColor("#62747f"))
            setPadding(dp(8), dp(16), dp(8), dp(8))
        }
        tunnelStatus = status
        content.addView(status)
        val stop = Button(this).apply {
            text = "Stop"
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(16) }
        }
        content.addView(stop)
        stop.setOnClickListener {
            tunnelGen++
            thread { Tsbridge.stop() }
            TsnetService.stop(this)
            tunnelStatus = null
            showSetup(null, canCancel = true)
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0b1c24"))
            isFillViewport = true
        }.also {
            it.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        fitSystemBars(scroll)
        setContentView(scroll)
    }

    private fun showSetup(pendingLink: String?, canCancel: Boolean) {
        showingSetup = true
        val cfg = AppConfigStore.load(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(24), dp(28), dp(24))
        }
        content.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_foreground)
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(96))
        })
        content.addView(TextView(this).apply {
            text = "Pi Roam"
            textSize = 26f
            setTextColor(Color.parseColor("#d7deea"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(16) }
        })
        content.addView(TextView(this).apply {
            text = "Enter your Pi Roam server address, or open a sign-in link. Bare host names get https and port 48444."
            textSize = 15f
            setTextColor(Color.parseColor("#62747f"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        })
        val input = EditText(this).apply {
            hint = "yourbox.your-tailnet.ts.net"
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_GO
            setTextColor(Color.parseColor("#d7deea"))
            setHintTextColor(Color.parseColor("#62747f"))
            textSize = 15f
            setText(pendingLink?.let { NavGuard.originOf(it) } ?: cfg.serverUrl)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#11242e"))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(28) }
        }
        content.addView(input)
        val embedded = CheckBox(this).apply {
            text = "Use the embedded tailnet (joins your tailnet directly)"
            textSize = 14f
            setTextColor(Color.parseColor("#62747f"))
            isChecked = cfg.useEmbeddedTailnet
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) }
        }
        content.addView(embedded)
        val advanced = TextView(this).apply {
            text = "Advanced"
            textSize = 13f
            setTextColor(Color.parseColor("#62747f"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) }
        }
        content.addView(advanced)
        val advancedBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val portRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        portRow.addView(TextView(this).apply {
            text = "Local port"
            textSize = 14f
            setTextColor(Color.parseColor("#62747f"))
        })
        val portInput = EditText(this).apply {
            setText(cfg.localPort.toString())
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setTextColor(Color.parseColor("#d7deea"))
            textSize = 14f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#11242e"))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            }
        }
        portRow.addView(portInput)
        advancedBox.addView(portRow)
        val deviceRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        deviceRow.addView(TextView(this).apply {
            text = "Device name"
            textSize = 14f
            setTextColor(Color.parseColor("#62747f"))
        })
        val deviceInput = EditText(this).apply {
            hint = "pi-roam-<model>"
            setSingleLine(true)
            setText(cfg.deviceName)
            setTextColor(Color.parseColor("#d7deea"))
            setHintTextColor(Color.parseColor("#62747f"))
            textSize = 14f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#11242e"))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            }
        }
        deviceRow.addView(deviceInput)
        advancedBox.addView(deviceRow)
        content.addView(advancedBox)
        advanced.setOnClickListener {
            advancedBox.visibility = if (advancedBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        val signInRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) }
        }
        val signInInput = EditText(this).apply {
            hint = "Sign-in link (optional)"
            setSingleLine(true)
            setTextColor(Color.parseColor("#d7deea"))
            setHintTextColor(Color.parseColor("#62747f"))
            textSize = 14f
            setText(pendingLink ?: "")
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#11242e"))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        signInRow.addView(signInInput)
        val paste = Button(this).apply {
            text = "Paste"
            isAllCaps = false
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) }
        }
        signInRow.addView(paste)
        content.addView(signInRow)
        paste.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                signInInput.setText(text)
                NavGuard.originOf(text)?.let { origin ->
                    if (input.text.isNullOrBlank()) input.setText(origin)
                }
            }
        }
        val connect = Button(this).apply {
            text = getString(R.string.connect)
            isAllCaps = false
            textSize = 16f
            setTextColor(Color.parseColor("#071219"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#409dd4"))
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        }
        content.addView(connect)
        if (canCancel) {
            val cancel = Button(this).apply {
                text = "Cancel"
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6) }
            }
            content.addView(cancel)
            cancel.setOnClickListener {
                showingSetup = false
                val origin = appOrigin
                val link = pendingSignInUrl
                if (web != null && origin != null) {
                    setContentView(webRoot)
                    loadTarget(origin, serverUrl, link)
                } else {
                    val config = AppConfigStore.load(this)
                    if (config.serverUrl.isNotEmpty()) connect(config, null) else showSetup(null, false)
                }
            }
        }
        val forget = TextView(this).apply {
            text = "Forget tailnet device"
            textSize = 13f
            setTextColor(Color.parseColor("#62747f"))
            setPadding(dp(4), dp(16), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        content.addView(forget)
        forget.setOnClickListener {
            tunnelGen++
            thread {
                Tsbridge.signOut(filesDir.absolutePath + "/tsnet")
            }
            TsnetService.stop(this)
            showSetup(null, canCancel)
        }
        val desktop = TextView(this).apply {
            text = "Pi Roam Desktop for computers"
            textSize = 13f
            setTextColor(Color.parseColor("#4d9abf"))
            setPadding(dp(4), dp(16), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        content.addView(desktop)
        desktop.setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/EstebanForge/pi-roam-desktop")))
        }
        content.addView(TextView(this).apply {
            text = "Config file: " + AppConfigStore.file(this@MainActivity).absolutePath
            textSize = 11f
            setTextColor(Color.parseColor("#46545f"))
            setPadding(dp(4), dp(12), dp(4), dp(4))
        })
        connect.setOnClickListener {
            val rawLink = signInInput.text.toString().trim()
            var urlText = input.text.toString().trim()
            if (rawLink.isNotEmpty()) {
                val linkOrigin = NavGuard.originOf(rawLink)
                if (linkOrigin == null) {
                    signInInput.error = "Enter the full https sign-in link"
                    return@setOnClickListener
                }
                if (urlText.isEmpty() || NavGuard.originOf(urlText) != linkOrigin) {
                    urlText = linkOrigin
                    input.setText(linkOrigin)
                }
            }
            val url = normalizeServerUrl(urlText)
            if (url == null) {
                input.error = getString(R.string.bad_url)
                return@setOnClickListener
            }
            val port = portInput.text.toString().trim().toIntOrNull()?.takeIf { it in 1024..65535 }
                ?: AppConfigStore.DEFAULT_PORT
            val newCfg = AppConfig(url, embedded.isChecked, port, deviceInput.text.toString().trim())
            AppConfigStore.save(this, newCfg)
            lastConfigMtime = AppConfigStore.file(this).lastModified()
            connect(newCfg, rawLink.takeIf { it.isNotEmpty() })
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) { connect.performClick(); true } else false
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0b1c24"))
            isFillViewport = true
        }.also {
            it.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        fitSystemBars(scroll)
        setContentView(scroll)
    }

    private fun handleSignInLink(raw: String) {
        val link = raw.trim()
        val origin = NavGuard.originOf(link)
        if (origin == null) {
            showSetup(link, canCancel = serverUrl != null)
            return
        }
        val config = AppConfigStore.load(this)
        val updated = if (config.serverUrl != origin) config.copy(serverUrl = origin) else config
        if (updated !== config) {
            AppConfigStore.save(this, updated)
            lastConfigMtime = AppConfigStore.file(this).lastModified()
        }
        val base = appOrigin
        if (base != null && web != null && serverUrl == origin && Tsbridge.state() == "Running") {
            val target = NavGuard.resolveInApp(base, serverUrl, link)
            if (target != null) {
                showingSetup = false
                setContentView(webRoot)
                web?.loadUrl(target)
                return
            }
        }
        if (!updated.useEmbeddedTailnet && web != null && appOrigin == origin) {
            showingSetup = false
            setContentView(webRoot)
            web?.loadUrl(link)
            return
        }
        connect(updated, link)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun attachWeb(baseUrl: String, link: String?) {
        appOrigin = baseUrl
        val view = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportMultipleWindows(true)
            WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
            webViewClient = safeAreaClient()
            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message,
                ): Boolean {
                    val catcher = WebView(view.context).apply {
                        settings.javaScriptEnabled = false
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                v: WebView,
                                request: WebResourceRequest,
                            ): Boolean {
                                val target = NavGuard.resolveInApp(appOrigin, serverUrl, request.url.toString())
                                if (target != null) {
                                    web?.loadUrl(target)
                                } else {
                                    openExternally(request.url)
                                }
                                v.post { v.destroy() }
                                return true
                            }
                        }
                    }
                    (resultMsg.obj as WebView.WebViewTransport).webView = catcher
                    resultMsg.sendToTarget()
                    return true
                }

                override fun onPermissionRequest(request: PermissionRequest) {
                    val wantsMic = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                    if (!wantsMic) {
                        request.deny()
                        return
                    }
                    runOnUiThread {
                        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                            PackageManager.PERMISSION_GRANTED
                        ) {
                            request.grant(request.resources)
                        } else {
                            pendingWebMic = request
                            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), micWebReq)
                        }
                    }
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    callback: ValueCallback<Array<Uri>>,
                    params: FileChooserParams,
                ): Boolean {
                    fileCallback?.onReceiveValue(null)
                    fileCallback = callback
                    startActivityForResult(params.createIntent(), fileReq)
                    return true
                }
            }
            setBackgroundColor(Color.parseColor("#0f1115"))
        }
        web = view
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0f1115")) }
        root.addView(view, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#11242e"))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
        }
        bar.addView(TextView(this).apply {
            text = "Signed out"
            textSize = 13f
            setTextColor(Color.parseColor("#d7deea"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val signIn = Button(this).apply {
            text = "Sign in"
            isAllCaps = false
            textSize = 13f
        }
        signIn.setOnClickListener { showSignInDialog() }
        bar.addView(signIn)
        val settings = Button(this).apply {
            text = "Settings"
            isAllCaps = false
            textSize = 13f
        }
        settings.setOnClickListener { showSetup(null, canCancel = true) }
        bar.addView(settings)
        signedOutBar = bar
        root.addView(bar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM,
        ))
        webRoot = root
        fitSystemBars(root)
        setContentView(root)
        syncBackInvocation()
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        loadTarget(baseUrl, serverUrl, link)
    }

    private fun loadTarget(baseUrl: String, serverOrigin: String?, link: String?) {
        val target = if (link != null) {
            NavGuard.resolveInApp(baseUrl, serverOrigin, link) ?: baseUrl
        } else {
            baseUrl
        }
        web?.loadUrl(target)
    }

    private fun showSignInDialog() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        val input = EditText(this).apply {
            hint = "https://…/_pi-roam/sign-in/owner/#…"
            setSingleLine(true)
            if (clip.contains("/_pi-roam/")) setText(clip)
        }
        AlertDialog.Builder(this)
            .setTitle("Open sign-in link")
            .setMessage("Paste the sign-in link from your Pi Roam server or another signed-in device.")
            .setView(input)
            .setPositiveButton("Open") { _, _ ->
                val link = input.text.toString().trim()
                if (link.isNotEmpty()) handleSignInLink(link)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // Only the configured origin renders in the bridged WebView. Links to
    // the server itself are rewritten onto the loopback origin; anything
    // else hands off to the browser.
    private fun safeAreaClient(): WebViewClient {
        return object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                if (request.url.scheme == PROBE_SCHEME) {
                    startProbe()
                    return true
                }
                if (request.url.scheme == SETTINGS_SCHEME) {
                    showSetup(null, canCancel = true)
                    return true
                }
                val url = request.url.toString()
                val resolved = NavGuard.resolveInApp(appOrigin, serverUrl, url)
                if (resolved == null) {
                    openExternally(request.url)
                    return true
                }
                if (resolved != url) {
                    view.loadUrl(resolved)
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView, url: String?) {
                syncBackInvocation()
                checkSignedOut(view)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                syncBackInvocation()
            }

            override fun onReceivedError(
                view: WebView,
                req: WebResourceRequest,
                err: WebResourceError,
            ) {
                if (req.isForMainFrame) showError(view, req.url.toString())
            }

            override fun onReceivedHttpError(
                view: WebView,
                req: WebResourceRequest,
                resp: WebResourceResponse,
            ) {
                if (req.isForMainFrame) showError(view, req.url.toString())
            }
        }
    }

    // Android 15+ draws the app edge to edge. Pad the content view by the
    // system bars and the keyboard so the WebView's viewport is the safe
    // area, the same shape a mobile browser gives the page.
    private fun fitSystemBars(view: View) {
        view.setOnApplyWindowInsetsListener { v, wi ->
            val bars = wi.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val gest = wi.getInsets(WindowInsets.Type.systemGestures() or WindowInsets.Type.mandatorySystemGestures())
            val ime = wi.getInsets(WindowInsets.Type.ime())
            val bottom = maxOf(bars.bottom, gest.bottom, ime.bottom)
            v.setPadding(bars.left, bars.top, bars.right, bottom)
            wi
        }
        view.requestApplyInsets()
    }

    private fun checkSignedOut(view: WebView) {
        view.evaluateJavascript(
            "(function(){return document.documentElement.hasAttribute('data-pi-roam-signed-out')?'1':'0'})()"
        ) { value ->
            val signedOut = value?.contains("1") == true
            signedOutBar?.visibility = if (signedOut) View.VISIBLE else View.GONE
        }
    }

    private fun showError(view: WebView, failedUrl: String) {
        Log.i(WEB_TAG, "main frame failed: $failedUrl")
        view.post {
            view.loadDataWithBaseURL(failedUrl, loadErrorHtml(), "text/html", "utf-8", null)
            startProbe()
        }
    }

    private fun startProbe() {
        val url = appOrigin ?: serverUrl ?: return
        probeGen++
        val gen = probeGen
        fun attempt(tries: Int) {
            if (gen != probeGen || tries == 0) return
            probeExecutor.execute {
                val ok = try {
                    val conn = URL(url.trimEnd('/') + "/healthz").openConnection() as HttpURLConnection
                    conn.connectTimeout = 3000
                    conn.readTimeout = 3000
                    conn.instanceFollowRedirects = false
                    val code = conn.responseCode
                    conn.disconnect()
                    code in 200..299
                } catch (_: IOException) {
                    false
                }
                runOnUiThread {
                    if (gen != probeGen) return@runOnUiThread
                    if (ok) {
                        Log.i(WEB_TAG, "probe ok; reloading")
                        setStatus("Loading…")
                        web?.loadUrl(url)
                    } else {
                        setStatus("Still unreachable. Retrying…")
                        probeHandler.postDelayed({ attempt(tries - 1) }, 2000)
                    }
                }
            }
        }
        attempt(900)
    }

    private fun setStatus(text: String) {
        web?.evaluateJavascript(
            "(function(){var s=document.getElementById('s');if(s)s.textContent='$text';})();",
            null,
        )
    }

    private fun openExternally(url: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            // No browser installed: dropping the link beats loading it
            // next to the WebView bridges.
        }
    }

    private fun loadErrorHtml(): String {
        return "<html><body style='background:#0f1115;color:#e5e7eb;" +
            "font-family:sans-serif;display:flex;align-items:center;" +
            "justify-content:center;height:100%;margin:0'>" +
            "<div style='text-align:center'><p>Pi Roam is unreachable.</p>" +
            "<p id='s' style='opacity:0.6;font-size:0.9em'>Reconnecting — check the tailnet.</p>" +
            "<p><button id='b' onclick=\"location.href='" + PROBE_URL + "'\" " +
            "style='margin-top:16px;padding:10px 24px;border-radius:8px;border:0;" +
            "background:#4d9abf;color:#0f1115'>Reload</button></p>" +
            "<p><a onclick=\"location.href='" + SETTINGS_URL + "'\" " +
            "style='color:#4d9abf;cursor:pointer'>Settings</a></p>" +
            "</div></body></html>"
    }

    private var backCallback: OnBackInvokedCallback? = null

    private fun syncBackInvocation() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
        val canBack = web?.canGoBack() ?: false
        val registered = backCallback
        if (canBack && registered == null) {
            val cb = OnBackInvokedCallback {
                val w = web
                if (w != null && w.canGoBack()) {
                    w.goBack()
                } else {
                    finish()
                }
            }
            backCallback = cb
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                cb,
            )
        } else if (!canBack && registered != null) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(registered)
            backCallback = null
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (showingSetup) {
            val config = AppConfigStore.load(this)
            if (config.serverUrl.isNotEmpty()) {
                showingSetup = false
                val origin = appOrigin
                if (web != null && origin != null) {
                    setContentView(webRoot)
                    loadTarget(origin, serverUrl, pendingSignInUrl)
                    return
                }
            }
        }
        val w = web
        if (w != null && w.canGoBack()) {
            w.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != micWebReq) return
        val req = pendingWebMic
        pendingWebMic = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED && req != null) {
            req.grant(req.resources)
        } else {
            req?.deny()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != fileReq) return
        val cb = fileCallback ?: return
        fileCallback = null
        if (resultCode != RESULT_OK || data == null) {
            cb.onReceiveValue(null)
            return
        }
        val uris = mutableListOf<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
        } else if (data.data != null) {
            uris.add(data.data!!)
        }
        cb.onReceiveValue(uris.toTypedArray())
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val ACTION_SETTINGS = "xyz.actitud.piroamshell.action.SETTINGS"
        private const val TAG = "PiRoam"
        private const val WEB_TAG = "PiRoamWeb"
        const val PROBE_SCHEME = "piroam-probe"
        const val PROBE_URL = "piroam-probe://reload"
        const val SETTINGS_SCHEME = "piroam-settings"
        const val SETTINGS_URL = "piroam-settings://open"
    }
}
