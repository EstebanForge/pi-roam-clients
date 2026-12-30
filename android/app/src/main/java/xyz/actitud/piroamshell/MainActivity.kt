package xyz.actitud.piroamshell

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.Editable
import android.text.TextWatcher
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
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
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
class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("pi-roam", Context.MODE_PRIVATE) }

    private var web: WebView? = null
    private var webRoot: FrameLayout? = null
    private var signedOutBar: View? = null
    private var tunnelStatus: TextView? = null
    private var tunnelDetail: TextView? = null
    private var tunnelAuth: MaterialButton? = null
    private var tunnelAuthUrl: String? = null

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
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (showingSetup) {
                    if (AppConfigStore.load(this@MainActivity).serverUrl.isNotEmpty()) {
                        leaveSetup()
                    } else {
                        finish()
                    }
                    return
                }
                val w = web
                if (w != null && w.canGoBack()) w.goBack() else finish()
            }
        })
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
    private fun serverDisplay(config: AppConfig): String =
        NavGuard.originOf(config.serverUrl)?.substringAfter("://") ?: config.serverUrl

    private fun startEmbedded(config: AppConfig) {
        val gen = ++tunnelGen
        val host = serverDisplay(config)
        showTunnelScreen(
            getString(R.string.tunnel_starting),
            if (host.isNotEmpty()) getString(R.string.tunnel_starting_host, host)
            else getString(R.string.tunnel_starting_detail)
        )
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
                        setTunnelAuth(url)
                        setTunnelStatus(
                            getString(R.string.tunnel_approve_title),
                            getString(R.string.tunnel_approve_detail)
                        )
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        for (i in 1..90) {
                            if (gen != tunnelGen) return@thread
                            Thread.sleep(2000)
                            st = Tsbridge.state()
                            if (st == "Running") break
                            if (i == 45 && st == "NeedsLogin") {
                                setTunnelStatus(
                                    getString(R.string.tunnel_approve_title),
                                    getString(R.string.tunnel_reissuing)
                                )
                                Tsbridge.stop()
                                File(dir).deleteRecursively()
                                Tsbridge.start(dir, deviceHostname(config), config.serverUrl, config.localPort.toLong())
                                val u2 = Tsbridge.loginURL()
                                if (u2.isNotEmpty()) {
                                    setTunnelAuth(u2)
                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u2)))
                                }
                            }
                        }
                    }
                }
                setTunnelAuth(null)
                st = Tsbridge.state()
                if (st != "Running") {
                    setTunnelStatus(
                        getString(R.string.tunnel_starting),
                        if (host.isNotEmpty()) getString(R.string.tunnel_finishing_detail, host)
                        else getString(R.string.tunnel_finishing_generic)
                    )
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
                        setTunnelStatus(
                            getString(R.string.tunnel_error_title),
                            getString(R.string.tunnel_no_proxy)
                        )
                        return@thread
                    }
                    appOrigin = proxy.trimEnd('/')
                    runOnUiThread {
                        if (gen == tunnelGen) attachWeb(appOrigin!!, pendingSignInUrl)
                    }
                } else {
                    Log.w("PiRoam", "tunnel stuck in state $st")
                    setTunnelStatus(
                        getString(R.string.tunnel_stuck_title),
                        getString(R.string.tunnel_stuck_detail)
                    )
                }
            } catch (e: Exception) {
                setTunnelStatus(
                    getString(R.string.tunnel_error_title),
                    e.message ?: "unknown"
                )
            }
        }
    }

    private fun setTunnelStatus(title: String, detail: String) {
        runOnUiThread {
            tunnelStatus?.text = title
            tunnelDetail?.text = detail
        }
    }

    private fun setTunnelAuth(url: String?) {
        tunnelAuthUrl = url
        runOnUiThread {
            tunnelAuth?.visibility = if (url.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun showTunnelScreen(title: String, detail: String) {
        showingSetup = false
        val view = layoutInflater.inflate(R.layout.screen_tunnel, null)
        val status = view.findViewById<TextView>(R.id.tunnel_status)
        status.text = title
        tunnelStatus = status
        val detailView = view.findViewById<TextView>(R.id.tunnel_detail)
        detailView.text = detail
        tunnelDetail = detailView
        // Only reveal the hint if this same screen is still showing after 15 s.
        val slow = view.findViewById<TextView>(R.id.tunnel_slow)
        Handler(Looper.getMainLooper()).postDelayed(
            { if (tunnelStatus === status) slow.visibility = View.VISIBLE },
            15_000
        )
        val auth = view.findViewById<MaterialButton>(R.id.tunnel_auth)
        tunnelAuth = auth
        auth.visibility = View.GONE
        tunnelAuthUrl = null
        auth.setOnClickListener {
            tunnelAuthUrl?.let { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it))) }
        }
        view.findViewById<MaterialButton>(R.id.tunnel_stop).setOnClickListener {
            tunnelGen++
            thread { Tsbridge.stop() }
            TsnetService.stop(this)
            tunnelStatus = null
            tunnelDetail = null
            tunnelAuth = null
            tunnelAuthUrl = null
            showSetup(null, canCancel = true)
        }
        view.findViewById<MaterialButton>(R.id.tunnel_settings).setOnClickListener {
            showSetup(null, canCancel = true)
        }
        fitSystemBars(view)
        setContentView(view)
    }

    private fun showSetup(pendingLink: String?, canCancel: Boolean) {
        showingSetup = true
        val cfg = AppConfigStore.load(this)
        val view = layoutInflater.inflate(R.layout.screen_setup, null)

        val toolbar = view.findViewById<MaterialToolbar>(R.id.setup_toolbar)
        toolbar.title = if (canCancel) getString(R.string.settings) else getString(R.string.setup_title)
        if (canCancel) {
            toolbar.setNavigationOnClickListener { leaveSetup() }
        } else {
            toolbar.navigationIcon = null
        }

        val serverLayout = view.findViewById<TextInputLayout>(R.id.server_layout)
        val input = view.findViewById<TextInputEditText>(R.id.server_input)
        input.setText(pendingLink?.let { NavGuard.originOf(it) } ?: cfg.serverUrl)
        clearErrorOnEdit(input, serverLayout)

        val embedded = view.findViewById<MaterialSwitch>(R.id.embedded_switch)
        embedded.isChecked = cfg.useEmbeddedTailnet

        val advancedToggle = view.findViewById<MaterialButton>(R.id.advanced_toggle)
        val advancedBox = view.findViewById<View>(R.id.advanced_box)
        advancedToggle.setOnClickListener {
            val show = advancedBox.visibility != View.VISIBLE
            advancedBox.visibility = if (show) View.VISIBLE else View.GONE
            advancedToggle.setIconResource(if (show) R.drawable.ic_expand_less else R.drawable.ic_expand_more)
        }

        val portInput = view.findViewById<TextInputEditText>(R.id.port_input)
        portInput.setText(cfg.localPort.toString())
        val deviceInput = view.findViewById<TextInputEditText>(R.id.device_input)
        deviceInput.setText(cfg.deviceName)

        val signinLayout = view.findViewById<TextInputLayout>(R.id.signin_layout)
        val signInInput = view.findViewById<TextInputEditText>(R.id.signin_input)
        signInInput.setText(pendingLink ?: "")
        clearErrorOnEdit(signInInput, signinLayout)
        signinLayout.setEndIconOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                signInInput.setText(text)
                NavGuard.originOf(text)?.let { origin ->
                    if (input.text.isNullOrBlank()) input.setText(origin)
                }
            }
        }

        val connect = view.findViewById<MaterialButton>(R.id.connect_button)
        connect.setOnClickListener {
            val rawLink = signInInput.text.toString().trim()
            var urlText = input.text.toString().trim()
            if (rawLink.isNotEmpty()) {
                val linkOrigin = NavGuard.originOf(rawLink)
                if (linkOrigin == null) {
                    signinLayout.error = getString(R.string.signin_link_error)
                    return@setOnClickListener
                }
                if (urlText.isEmpty() || NavGuard.originOf(urlText) != linkOrigin) {
                    urlText = linkOrigin
                    input.setText(linkOrigin)
                }
            }
            val url = normalizeServerUrl(urlText)
            if (url == null) {
                serverLayout.error = getString(R.string.bad_url)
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

        val cancel = view.findViewById<MaterialButton>(R.id.cancel_button)
        if (canCancel) {
            cancel.visibility = View.VISIBLE
            cancel.setOnClickListener { leaveSetup() }
        }

        view.findViewById<MaterialButton>(R.id.forget_button).setOnClickListener {
            tunnelGen++
            thread {
                Tsbridge.signOut(filesDir.absolutePath + "/tsnet")
            }
            TsnetService.stop(this)
            showSetup(null, canCancel)
        }
        view.findViewById<MaterialButton>(R.id.desktop_button).setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/EstebanForge/pi-roam-clients")))
        }
        view.findViewById<TextView>(R.id.config_path).text =
            getString(R.string.config_file, AppConfigStore.file(this).absolutePath)

        fitSystemBars(view)
        setContentView(view)
    }

    private fun clearErrorOnEdit(input: TextInputEditText, layout: TextInputLayout) {
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (layout.error != null) layout.error = null
            }
        })
    }

    private fun leaveSetup() {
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
        val bar = layoutInflater.inflate(R.layout.bar_signed_out, root, false)
        bar.visibility = View.GONE
        bar.findViewById<MaterialButton>(R.id.signed_out_signin).setOnClickListener { showSignInDialog() }
        bar.findViewById<MaterialButton>(R.id.signed_out_settings).setOnClickListener {
            showSetup(null, canCancel = true)
        }
        signedOutBar = bar
        root.addView(bar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM,
        ))
        webRoot = root
        fitSystemBars(root)
        setContentView(root)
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
        val dialogView = layoutInflater.inflate(R.layout.dialog_sign_in, null)
        val layout = dialogView.findViewById<TextInputLayout>(R.id.dialog_signin_layout)
        val input = dialogView.findViewById<TextInputEditText>(R.id.dialog_signin_input)
        if (clip.contains("/_pi-roam/")) input.setText(clip)
        clearErrorOnEdit(input, layout)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.open_signin_title)
            .setMessage(R.string.open_signin_message)
            .setView(dialogView)
            .setPositiveButton(R.string.open, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val link = input.text.toString().trim()
                if (link.isEmpty()) {
                    layout.error = getString(R.string.signin_link_error)
                    return@setOnClickListener
                }
                dialog.dismiss()
                handleSignInLink(link)
            }
        }
        dialog.show()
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
                checkSignedOut(view)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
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
