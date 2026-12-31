package com.example.myits_portal // Keep your own "package ..." line above this comment

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File
import java.io.IOException

class MainActivity : ComponentActivity() {
    private lateinit var root: FrameLayout
    private val windows = mutableListOf<WebView>() // first = main page, rest = popups
    private var fullscreen: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var fileChooserInFlight = false
    private val permissionQueue = ArrayDeque<Pair<Array<String>, () -> Unit>>()
    private var permissionRequestInFlight = false
    private val activeWebPermissionRequests = mutableSetOf<PermissionRequest>()
    private val pendingGeoCallbacks = mutableSetOf<Pair<String, GeolocationPermissions.Callback>>()
    private var photoFile: File? = null
    private var photoUri: Uri? = null
    private var errorDialog: AlertDialog? = null
    private lateinit var progress: ProgressBar
    private var topInsetPx = 0

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            permissionRequestInFlight = false
            val current = if (permissionQueue.isNotEmpty()) permissionQueue.removeFirst() else null
            if (!isFinishing && !isDestroyed) {
                current?.second?.invoke()
            }
            drainPermissionQueue()
        }

    private val filePicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = fileCallback
            val capturedFile = photoFile
            val capturedUri = photoUri
            clearFileChooserState(cancelCallback = false)
            if (callback == null) return@registerForActivityResult

            val clip = result.data?.clipData
            val files = if (result.resultCode == RESULT_OK && clip != null) {
                Array(clip.itemCount) { clip.getItemAt(it).uri }
            } else if (result.resultCode == RESULT_OK && result.data?.data == null &&
                (capturedFile?.length() ?: 0L) > 0L
            ) {
                capturedUri?.let { arrayOf(it) }
            } else {
                WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            }
            callback.onReceiveValue(files)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#181A1D"))
        }
        setContentView(root)

        WindowInsetsControllerCompat(window, root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        val main = newWebView()
        windows.add(main)
        root.addView(
            main,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(
            progress,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            topInsetPx = maxOf(systemBars.top, cutout.top)
            val leftInset = maxOf(systemBars.left, cutout.left)
            val rightInset = maxOf(systemBars.right, cutout.right)

            // Keep top/side padding so the portal header isn't clipped by the cutout;
            // leave bottom at 0 so the WebView fills behind the bottom gesture bar.
            v.setPadding(leftInset, topInsetPx, rightInset, 0)
            progress.translationY = 0f
            insets
        }

        main.loadUrl("https://portal.its.ac.id")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val web = windows.last()
                when {
                    fullscreen != null -> chrome.onHideCustomView()
                    web.canGoBack() -> web.goBack()
                    windows.size > 1 -> close(web)
                    else -> finish()
                }
            }
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun newWebView(): WebView = WebView(this).apply {
        val web = this
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(this, true)
        webViewClient = client
        webChromeClient = chrome

        setDownloadListener { url, userAgent, disposition, mime, _ ->
            if (!url.startsWith("https://")) {
                toast("This type of download isn't supported")
                return@setDownloadListener
            }
            val name = URLUtil.guessFileName(url, disposition, mime)
            val request = DownloadManager.Request(Uri.parse(url))
                .setMimeType(mime)
                .addRequestHeader("User-Agent", userAgent)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            val cookies = CookieManager.getInstance().getCookie(url)
            if (!cookies.isNullOrEmpty()) {
                request.addRequestHeader("Cookie", cookies)
            } else {
                Log.w("WebViewDownload", "No cookies available for DownloadManager on ${Uri.parse(url).host}")
            }
            if (Build.VERSION.SDK_INT >= 29) {
                request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            } else {
                request.setDestinationInExternalFilesDir(this@MainActivity, Environment.DIRECTORY_DOWNLOADS, name)
            }
            getSystemService(DownloadManager::class.java).enqueue(request)
            toast("Downloading $name")
            // Close a popup that was opened only to start this download
            if (web.copyBackForwardList().size == 0) web.post { close(web) }
        }
    }

    private val client = object : WebViewClient() {
        override fun onPageFinished(view: WebView, url: String) {
            super.onPageFinished(view, url)
            CookieManager.getInstance().flush()
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse
        ) {
            super.onReceivedHttpError(view, request, errorResponse)
            val host = request.url.host
            if (host != null && (host == "its.ac.id" || host.endsWith(".its.ac.id"))) {
                Log.w("WebViewHTTP", "${errorResponse.statusCode} on $host${request.url.encodedPath ?: ""}")
            }
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            Log.w("WebViewSSL", "Primary error=${error.primaryError} on ${error.url}")
            handler.cancel()
            toast("Blocked an insecure connection")
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            if (isFinishing || isDestroyed) return
            val targetUrl = request.url?.toString() ?: view.url ?: return
            errorDialog?.dismiss()
            errorDialog = AlertDialog.Builder(this@MainActivity)
                .setMessage("Couldn't load the page: ${error.description}")
                .setPositiveButton("Retry") { _, _ -> view.loadUrl(targetUrl) }
                .setNegativeButton("Close", null)
                .show()
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url
            if (url.scheme !in listOf("mailto", "tel", "sms", "geo", "whatsapp")) return false
            try {
                startActivity(Intent(Intent.ACTION_VIEW, url))
            } catch (e: ActivityNotFoundException) {
                toast("No app can open this link")
            }
            return true
        }
    }

    private val chrome: WebChromeClient = object : WebChromeClient() {
        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
            Log.d(
                "WebViewJS",
                "${consoleMessage.message()} @ ${consoleMessage.sourceId()}:${consoleMessage.lineNumber()}"
            )
            return super.onConsoleMessage(consoleMessage)
        }

        // Camera and microphone
        override fun onPermissionRequest(request: PermissionRequest) {
            val wanted = request.resources.mapNotNull {
                when (it) {
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE -> it to Manifest.permission.CAMERA
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE -> it to Manifest.permission.RECORD_AUDIO
                    else -> null
                }
            }
            if (!trusted(request.origin) || wanted.isEmpty()) {
                request.deny()
                return
            }
            activeWebPermissionRequests.add(request)
            ask(*wanted.map { it.second }.toTypedArray()) {
                if (!activeWebPermissionRequests.remove(request)) return@ask
                if (isFinishing || isDestroyed) {
                    request.deny()
                    return@ask
                }
                val granted = wanted.filter { has(it.second) }.map { it.first }
                if (granted.isEmpty()) request.deny() else request.grant(granted.toTypedArray())
            }
        }

        // Location
        override fun onGeolocationPermissionsShowPrompt(
            origin: String,
            callback: GeolocationPermissions.Callback
        ) {
            if (!trusted(Uri.parse(origin))) {
                callback.invoke(origin, false, false)
                return
            }
            val entry = origin to callback
            pendingGeoCallbacks.add(entry)
            ask(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION) {
                if (!pendingGeoCallbacks.remove(entry)) return@ask
                if (isFinishing || isDestroyed) {
                    callback.invoke(origin, false, false)
                    return@ask
                }
                val ok = has(Manifest.permission.ACCESS_FINE_LOCATION) ||
                        has(Manifest.permission.ACCESS_COARSE_LOCATION)
                callback.invoke(origin, ok, false)
            }
        }

        // File uploads
        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            params: FileChooserParams
        ): Boolean {
            if (fileChooserInFlight || fileCallback != null) {
                filePathCallback.onReceiveValue(null)
                return true
            }
            fileChooserInFlight = true
            fileCallback = filePathCallback
            val wantsImage = params.acceptTypes.any {
                it.isBlank() || "image" in it || it in listOf(".jpg", ".jpeg", ".png")
            }
            if (wantsImage && !has(Manifest.permission.CAMERA)) {
                ask(Manifest.permission.CAMERA) { openChooser(params, offerCamera = has(Manifest.permission.CAMERA)) }
            } else {
                openChooser(params, offerCamera = wantsImage && has(Manifest.permission.CAMERA))
            }
            return true
        }

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            progress.progress = newProgress
            progress.visibility = if (newProgress < 100) View.VISIBLE else View.GONE
            progress.translationY = 0f
            progress.bringToFront()
        }

        // Popups and new-tab links
        override fun onCreateWindow(
            view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message
        ): Boolean {
            val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
            val child = newWebView()
            windows.add(child)
            root.addView(
                child,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            progress.translationY = 0f
            progress.bringToFront()
            transport.webView = child
            resultMsg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) = close(window)

        // Full-screen video
        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            fullscreen = view
            fullscreenCallback = callback
            view.setBackgroundColor(Color.BLACK)
            root.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }

        override fun onHideCustomView() {
            fullscreen?.let { root.removeView(it) }
            fullscreen = null
            val callback = fullscreenCallback
            fullscreenCallback = null
            callback?.onCustomViewHidden()
        }
    }

    private fun openChooser(params: WebChromeClient.FileChooserParams, offerCamera: Boolean) {
        val pick = params.createIntent()
        if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
            pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        val chooser = Intent.createChooser(pick, "Choose a file")
        photoFile = null
        photoUri = null
        try {
            if (offerCamera && has(Manifest.permission.CAMERA)) {
                val file = File.createTempFile("photo", ".jpg", cacheDir)
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                val camera = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                    .putExtra(MediaStore.EXTRA_OUTPUT, uri)
                    .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                camera.clipData = ClipData.newRawUri(null, uri)
                chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(camera))
                photoFile = file
                photoUri = uri
            }
            filePicker.launch(chooser)
        } catch (e: ActivityNotFoundException) {
            clearFileChooserState(cancelCallback = true)
        } catch (e: IOException) {
            Log.w("WebViewUpload", "Failed creating camera temp file", e)
            clearFileChooserState(cancelCallback = true)
        } catch (e: IllegalArgumentException) {
            Log.w("WebViewUpload", "FileProvider authority mismatch", e)
            clearFileChooserState(cancelCallback = true)
        }
    }

    private fun clearFileChooserState(cancelCallback: Boolean) {
        val callback = fileCallback
        fileCallback = null
        fileChooserInFlight = false
        photoFile = null
        photoUri = null
        if (cancelCallback) {
            callback?.onReceiveValue(null)
        }
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        errorDialog?.dismiss()
        errorDialog = null
        clearFileChooserState(cancelCallback = true)
        permissionQueue.clear()
        permissionRequestInFlight = false
        activeWebPermissionRequests.toList().forEach { req ->
            runCatching { req.deny() }
        }
        activeWebPermissionRequests.clear()
        pendingGeoCallbacks.toList().forEach { (origin, cb) ->
            runCatching { cb.invoke(origin, false, false) }
        }
        pendingGeoCallbacks.clear()
        windows.toList().forEach { web ->
            root.removeView(web)
            web.stopLoading()
            web.destroy()
        }
        windows.clear()
        super.onDestroy()
    }

    // Only ITS pages may use camera, microphone or location
    private fun trusted(uri: Uri) = uri.scheme == "https" &&
            (uri.host == "its.ac.id" || uri.host?.endsWith(".its.ac.id") == true)

    private fun has(permission: String) =
        checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun ask(vararg permissions: String, then: () -> Unit) {
        val perms = arrayOf(*permissions)
        if (perms.all { has(it) }) {
            then()
        } else {
            permissionQueue.addLast(perms to then)
            drainPermissionQueue()
        }
    }

    private fun drainPermissionQueue() {
        if (permissionRequestInFlight || permissionQueue.isEmpty() || isFinishing || isDestroyed) return
        val next = permissionQueue.first()
        permissionRequestInFlight = true
        permissionLauncher.launch(next.first)
    }

    private fun close(web: WebView) {
        val wasTop = web == windows.lastOrNull()
        if (web != windows.firstOrNull() && windows.remove(web)) {
            if (wasTop && fileChooserInFlight) {
                clearFileChooserState(cancelCallback = true)
            }
            root.removeView(web)
            web.stopLoading()
            web.destroy()
        }
    }

    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}