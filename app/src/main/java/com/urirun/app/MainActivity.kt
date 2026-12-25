package com.urirun.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * WebView 로 assets/www/index.html(저스트 런)을 띄우고,
 * - 녹음/측정용 포그라운드 GPS 서비스
 * - Health Connect(삼성헬스) 권한/읽기/쓰기
 * - 런타임 권한(위치·알림·카메라), 파일 선택(카메라/앨범), 인증샷 저장
 * 을 JS 브리지(window.AndroidHealth)와 window.__urirunNative 콜백으로 연결합니다.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private lateinit var assetLoader: WebViewAssetLoader
    private lateinit var healthManager: HealthConnectManager

    @Volatile
    private var healthGranted: Set<String> = emptySet()

    @Volatile
    private var healthStatusChecked: Boolean = false

    private var pageReady: Boolean = false

    // 한국어 TTS (보급 음성 안내 — AndroidBridge.speak)
    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var pendingTtsText: String? = null

    // v1.0.10: TTS 발화 중 미디어 볼륨 자동 낮춤(오디오 포커스 더킹)
    private val duckHandler = Handler(Looper.getMainLooper())
    private var audioManager: AudioManager? = null
    private var duckFocusRequest: AudioFocusRequest? = null
    private var duckFocusHeld: Boolean = false
    private val duckTimeoutRunnable = Runnable { releaseDuck() }

    // 런타임 권한 처리 상태
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null
    private var pendingGeoOrigin: String? = null
    private var pendingStartTracking: Boolean = false
    private var pendingCameraChooser: Boolean = false

    // 파일 선택(인증샷) 처리 상태
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingCameraUri: Uri? = null
    private var pendingCameraFile: File? = null

    /* ───────────── ActivityResult 런처 ───────────── */

    /** Health Connect 권한 요청 런처 (PermissionController 계약) */
    private val healthPermissionLauncher: ActivityResultLauncher<Set<String>> =
        registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
            healthGranted = granted
            healthStatusChecked = true
            val status = buildHealthStatusJson()
            callJs("window.__urirunNative && window.__urirunNative.onHealthStatus($status)")
            callJs("window.__urirunNative && window.__urirunNative.onHealthPermissions($status)")
        }

    /** 위치·알림·카메라 런타임 권한 런처 */
    private val runtimePermissionLauncher: ActivityResultLauncher<Array<String>> =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val geoCallback = pendingGeoCallback
            if (geoCallback != null) {
                pendingGeoCallback = null
                val origin = pendingGeoOrigin ?: ""
                pendingGeoOrigin = null
                geoCallback.invoke(origin, hasLocationPermission(), false)
            }

            if (pendingStartTracking) {
                pendingStartTracking = false
                if (hasLocationPermission()) {
                    startTrackingService()
                } else {
                    callJs(
                        "window.__urirunNative && window.__urirunNative.onTrackingState(" +
                            "{running:false, granted:false, message:'GPS 측정을 하려면 위치 권한을 허용해 주세요.'})"
                    )
                }
            }

            if (pendingCameraChooser) {
                pendingCameraChooser = false
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    launchCameraCapture()
                } else {
                    val cb = filePathCallback
                    filePathCallback = null
                    cb?.onReceiveValue(null)
                    Toast.makeText(this, "카메라 권한이 필요해요.", Toast.LENGTH_SHORT).show()
                }
            }
        }

    /** 카메라 촬영 / 앨범 선택 결과 런처 */
    private val fileChooserLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val cb = filePathCallback
            if (cb == null) {
                cleanupCameraFile()
                return@registerForActivityResult
            }
            filePathCallback = null
            val cameraUri = pendingCameraUri
            pendingCameraUri = null
            if (result.resultCode != RESULT_OK) {
                cleanupCameraFile()
                pendingCameraFile = null
                cb.onReceiveValue(null)
                return@registerForActivityResult
            }
            val data = result.data
            val uris: Array<Uri>? = when {
                data?.clipData != null && data.clipData!!.itemCount > 0 -> {
                    val clip = data.clipData!!
                    Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
                }
                data?.data != null -> arrayOf(data.data!!)
                cameraUri != null && pendingCameraFile?.exists() == true -> arrayOf(cameraUri)
                else -> null
            }
            pendingCameraFile = null
            if (uris == null) {
                cleanupCameraFile()
                cb.onReceiveValue(null)
            } else {
                cb.onReceiveValue(uris)
            }
        }

    /* ───────────── 생명주기 ───────────── */

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        progressBar = findViewById(R.id.progressBar)
        healthManager = HealthConnectManager(applicationContext)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        initTts()

        RunningForegroundService.onLocation = { payload ->
            callJs("window.__urirunNative && window.__urirunNative.onLocation($payload)")
        }
        RunningForegroundService.onTrackUpdate = { payload ->
            callJs("window.__urirunNative && window.__urirunNative.onTrackUpdate($payload)")
        }
        RunningForegroundService.onServiceStateChanged = { running ->
            val message = if (!running && !hasLocationPermission()) "위치 권한이 필요해요." else ""
            val messageJson = JSONObject.quote(message)
            callJs(
                "window.__urirunNative && window.__urirunNative.onTrackingState(" +
                    "{running:$running, granted:${hasLocationPermission()}, message:$messageJson})"
            )
        }

        setupWebView()
        setupBackHandling()
        refreshHealthStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshHealthStatus()
        val messageJson = JSONObject.quote("")
        callJs(
            "window.__urirunNative && window.__urirunNative.onTrackingState(" +
                "{running:${RunningForegroundService.isRunning}, granted:${hasLocationPermission()}, message:$messageJson})"
        )
        // 앱으로 돌아오면 서비스가 누적한 진행 중 세션/완료 세션과 배터리 최적화 상태를 즉시 동기화
        val stateJson = RunningForegroundService.currentStateJson(this)
        callJs("window.__urirunNative && window.__urirunNative.onTrackingSync($stateJson)")
        callJs("window.__urirunNative && window.__urirunNative.onBatteryStatus(${buildBatteryStatusJson()})")
    }

    /* ───────────── 한국어 TTS (보급 음성 안내) ───────────── */

    /** TextToSpeech 엔진을 초기화하고 한국어(Locale.KOREA)를 설정합니다. */
    private fun initTts() {
        if (tts != null) return
        try {
            tts = TextToSpeech(this) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val engine = tts
                    val langResult = engine?.setLanguage(Locale.KOREA) ?: TextToSpeech.LANG_NOT_SUPPORTED
                    ttsReady = langResult != TextToSpeech.LANG_MISSING_DATA &&
                        langResult != TextToSpeech.LANG_NOT_SUPPORTED
                    if (ttsReady) {
                        // 원래의 밝은 기본 톤 (속도 1.0 · 피치 1.0)
                        engine?.setSpeechRate(1.0f)
                        engine?.setPitch(1.0f)
                        try {
                            engine?.setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build()
                            )
                        } catch (_: Exception) {
                        }
                        try {
                            engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) {}
                                override fun onDone(utteranceId: String?) { releaseDuck() }
                                @Deprecated("Deprecated in Java")
                                override fun onError(utteranceId: String?) { releaseDuck() }
                                override fun onError(utteranceId: String?, errorCode: Int) { releaseDuck() }
                                override fun onStop(utteranceId: String?, interrupted: Boolean) { releaseDuck() }
                            })
                        } catch (_: Exception) {
                        }
                        val pending = pendingTtsText
                        pendingTtsText = null
                        if (!pending.isNullOrBlank()) speakNow(pending)
                    } else {
                        Log.w(TAG, "Korean TTS language is not available: $langResult")
                    }
                } else {
                    Log.w(TAG, "TextToSpeech initialization failed: $status")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "TextToSpeech init error", e)
            tts = null
        }
    }

    /** TTS 엔진으로 문장을 읽어 줍니다. 엔진이 준비 중이면 준비되는 대로 읽습니다. */
    private fun speakWithTts(text: String) {
        val msg = text.trim()
        if (msg.isEmpty()) return
        if (tts == null) initTts()
        val engine = tts
        if (engine != null && ttsReady) {
            speakNow(msg)
        } else {
            pendingTtsText = msg
        }
    }

    private fun speakNow(text: String) {
        try {
            requestDuckForSpeech(text)
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "urirun_tts_${System.currentTimeMillis()}")
        } catch (e: Exception) {
            releaseDuck()
            Log.w(TAG, "TextToSpeech speak failed", e)
        }
    }

    /* ───────────── v1.0.10: 음성 안내 중 미디어 볼륨 자동 낮춤(오디오 포커스 더킹) ───────────── */

    private fun requestDuckForSpeech(text: String) {
        try {
            val am = audioManager ?: (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.also { audioManager = it } ?: return
            if (!duckFocusHeld && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = duckFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener { }
                    .build()
                    .also { duckFocusRequest = it }
                duckFocusHeld = am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
            duckHandler.removeCallbacks(duckTimeoutRunnable)
            val timeout = (4000L + text.length * 180L).coerceAtMost(15_000L)
            duckHandler.postDelayed(duckTimeoutRunnable, timeout)
        } catch (_: Exception) {
        }
    }

    private fun releaseDuck() {
        try {
            duckHandler.removeCallbacks(duckTimeoutRunnable)
            if (duckFocusHeld && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val am = audioManager
                val req = duckFocusRequest
                if (am != null && req != null) am.abandonAudioFocusRequest(req)
            }
        } catch (_: Exception) {
        } finally {
            duckFocusHeld = false
        }
    }

    override fun onDestroy() {
        // 측정 중인 GPS 서비스는 앱 화면이 사라져도 계속 유지합니다.
        // (화면 꺼짐·다른 앱 실행·장시간 백그라운드에서도 기록 유지 — 종료는 알림 또는 앱의 STOP 버튼으로 함)
        RunningForegroundService.onLocation = null
        RunningForegroundService.onTrackUpdate = null
        RunningForegroundService.onServiceStateChanged = null
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        releaseDuck()
        tts = null
        ttsReady = false
        pendingTtsText = null
        try {
            webView.removeJavascriptInterface("AndroidHealth")
        } catch (_: Exception) {
        }
        webView.destroy()
        super.onDestroy()
    }

    /* ───────────── WebView 설정 ───────────── */

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        WebView.setWebContentsDebuggingEnabled(debuggable)

        webView.setBackgroundColor(Color.parseColor("#0E1116"))
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = "$userAgentString UriRunAndroid/1.0"
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidHealth")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url ?: return null
                return assetLoader.shouldInterceptRequest(url)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return false
                // 앱 내부 자산(appassets.androidplatform.net)만 WebView 에서 열고, 외부 링크는 기본 브라우저로 보냅니다.
                if (url.scheme.equals("https", ignoreCase = true) &&
                    url.host == WebViewAssetLoader.DEFAULT_DOMAIN
                ) {
                    return false
                }
                openExternal(url)
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageReady = true
                progressBar.visibility = View.GONE
                // 첫 로드가 끝나면 진행 중 세션과 배터리 상태를 바로 전달
                val stateJson = RunningForegroundService.currentStateJson(this@MainActivity)
                callJs("window.__urirunNative && window.__urirunNative.onTrackingSync($stateJson)")
                callJs("window.__urirunNative && window.__urirunNative.onBatteryStatus(${buildBatteryStatusJson()})")
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String,
                callback: GeolocationPermissions.Callback
            ) {
                // 브라우저 geolocation 폴백용 (앱에서는 네이티브 GPS 서비스를 우선 사용합니다)
                if (hasLocationPermission()) {
                    callback.invoke(origin, true, false)
                } else {
                    pendingGeoOrigin = origin
                    pendingGeoCallback = callback
                    runtimePermissionLauncher.launch(locationPermissions())
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val capture = fileChooserParams?.isCaptureEnabled == true
                if (capture) {
                    if (ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.CAMERA
                        ) == PackageManager.PERMISSION_GRANTED
                    ) {
                        launchCameraCapture()
                    } else {
                        pendingCameraChooser = true
                        runtimePermissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                    }
                    return true
                }

                return try {
                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "image/*"
                        if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                    }
                    fileChooserLauncher.launch(Intent.createChooser(intent, "사진 선택"))
                    true
                } catch (e: Exception) {
                    Log.w(TAG, "File chooser failed", e)
                    this@MainActivity.filePathCallback = null
                    filePathCallback.onReceiveValue(null)
                    false
                }
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                Log.d(TAG, "WebView: ${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})")
                return true
            }
        }

        webView.loadUrl("https://${WebViewAssetLoader.DEFAULT_DOMAIN}/assets/www/index.html")
    }

    private fun setupBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!pageReady) {
                    finish()
                    return
                }
                // 웹 앱의 뒤로가기 처리 (예: 다른 탭 → 코스 탭으로 이동)
                webView.evaluateJavascript(
                    "(typeof window.__urirunHandleBack === 'function' && window.__urirunHandleBack()) ? '1' : '0'"
                ) { result ->
                    if (result == "\"1\"" || result == "1") {
                        return@evaluateJavascript
                    }
                    if (webView.canGoBack()) {
                        webView.goBack()
                    } else if (RunningForegroundService.isRunning) {
                        Toast.makeText(
                            this@MainActivity,
                            "GPS 측정 중이에요. 알림을 누르면 앱으로 돌아와요.",
                            Toast.LENGTH_SHORT
                        ).show()
                        moveTaskToBack(true)
                    } else {
                        finish()
                    }
                }
            }
        })
    }

    /* ───────────── 권한 · 서비스 ───────────── */

    private fun locationPermissions(): Array<String> {
        val list = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun startTrackingService() {
        try {
            ContextCompat.startForegroundService(this, RunningForegroundService.startIntent(this))
        } catch (e: Exception) {
            Log.w(TAG, "startForegroundService failed", e)
            val msg = JSONObject.quote("GPS 측정 서비스를 시작하지 못했어요.")
            callJs(
                "window.__urirunNative && window.__urirunNative.onTrackingState(" +
                    "{running:false, granted:${hasLocationPermission()}, message:$msg})"
            )
        }
    }

    private fun stopTrackingService() {
        if (!RunningForegroundService.isRunning) return
        try {
            startService(RunningForegroundService.stopIntent(this))
        } catch (e: Exception) {
            Log.w(TAG, "stop service failed", e)
        }
    }

    private fun openExternal(uri: Uri) {
        val scheme = (uri.scheme ?: "").lowercase()
        if (scheme != "http" && scheme != "https" && scheme != "tel" && scheme != "mailto") return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "이 링크를 열 수 있는 앱이 없어요.", Toast.LENGTH_SHORT).show()
        }
    }

    /* ───────────── 파일 선택(인증샷) ───────────── */

    private fun launchCameraCapture() {
        val cb = filePathCallback
        if (cb == null) {
            Log.w(TAG, "launchCameraCapture: filePathCallback is null")
            return
        }
        try {
            val dir = File(cacheDir, "captures").apply { if (!exists()) mkdirs() }
            val file = File(dir, "urirun_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            pendingCameraFile = file
            pendingCameraUri = uri
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            fileChooserLauncher.launch(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Camera launch failed", e)
            cleanupCameraFile()
            filePathCallback = null
            cb.onReceiveValue(null)
            Toast.makeText(this, "카메라를 열지 못했어요.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun cleanupCameraFile() {
        try {
            pendingCameraFile?.let { if (it.exists()) it.delete() }
        } catch (_: Exception) {
        }
        pendingCameraFile = null
    }

    /** 인증샷(데이터 URL)을 갤러리(Android 10+) 또는 앱 사진 폴더(Android 8~9)에 저장 */
    private fun saveImageToGallery(fileName: String, dataUrl: String): JSONObject {
        return try {
            val comma = dataUrl.indexOf(',')
            if (comma < 0) throw IllegalArgumentException("이미지 데이터가 올바르지 않아요.")
            val header = dataUrl.substring(0, comma)
            val mime = if (header.contains("png", ignoreCase = true)) "image/png" else "image/jpeg"
            val bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT)
            val ext = if (mime == "image/png") ".png" else ".jpg"
            val baseName = (fileName.ifBlank { "오운완_${System.currentTimeMillis()}" })
                .replace(Regex("[/\\\\:*?\"<>|]"), "_")
            val safeName = if (baseName.endsWith(".jpg", true) || baseName.endsWith(".png", true)) baseName else baseName + ext
            val uri: Uri
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                    put(MediaStore.Images.Media.MIME_TYPE, mime)
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/저스트 런")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = contentResolver
                uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("갤러리에 저장할 위치를 만들지 못했어요.")
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: throw IllegalStateException("이미지 파일을 쓰지 못했어요.")
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } else {
                val baseDir = getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: filesDir
                val dir = File(baseDir, "인증샷").apply { if (!exists()) mkdirs() }
                val file = File(dir, safeName)
                file.writeBytes(bytes)
                uri = Uri.fromFile(file)
            }
            JSONObject()
                .put("ok", true)
                .put("uri", uri.toString())
                .put("message", "인증샷을 Pictures/저스트 런 폴더에 저장했어요.")
        } catch (e: Exception) {
            JSONObject()
                .put("ok", false)
                .put("message", e.message ?: "이미지 저장에 실패했어요.")
        }
    }

    /* ───────────── 배터리 최적화 제외 (백그라운드 GPS 유지) ───────────── */

    private fun isIgnoringBatteryOptimizations(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.isIgnoringBatteryOptimizations(packageName)
            } catch (_: Exception) {
                false
            }
        } else {
            true
        }
    }

    private fun buildBatteryStatusJson(): String = JSONObject()
        .put("ignoring", isIgnoringBatteryOptimizations())
        .put("sdk", Build.VERSION.SDK_INT)
        .put("native", true)
        .toString()

    private fun requestIgnoreBatteryOptimization() {
        val status = buildBatteryStatusJson()
        if (isIgnoringBatteryOptimizations()) {
            callJs("window.__urirunNative && window.__urirunNative.onBatteryStatus($status)")
            Toast.makeText(this, "이미 배터리 최적화에서 제외되어 있어요.", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                try {
                    startActivity(direct)
                } catch (_: Exception) {
                    // 일부 기기에서 바로 요청 화면이 막히면 배터리 최적화 목록 화면으로 이동
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            } catch (e: Exception) {
                Log.w(TAG, "battery optimization settings launch failed", e)
                Toast.makeText(this, "배터리 최적화 설정 화면을 열 수 없어요.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /* ───────────── Health Connect 상태 ───────────── */

    private fun buildHealthStatusJson(): String {
        val statusCode = healthManager.sdkStatus()
        val available = statusCode == HealthConnectClient.SDK_AVAILABLE
        val required = HealthConnectManager.REQUIRED_PERMISSIONS
        val grantedCount = required.count { healthGranted.contains(it) }
        val hasAll = available && healthGranted.containsAll(required)
        return JSONObject().apply {
            put("available", available)
            put("statusCode", statusCode)
            put("statusText", healthManager.statusLabel(statusCode))
            put("checked", healthStatusChecked)
            put("grantedCount", grantedCount)
            put("totalCount", required.size)
            put("hasPermissions", hasAll)
            put("granted", JSONArray(healthGranted.toList()))
        }.toString()
    }

    private fun refreshHealthStatus() {
        lifecycleScope.launch {
            healthGranted = if (healthManager.isAvailable()) {
                runCatching { healthManager.getGrantedPermissions() }.getOrDefault(emptySet())
            } else {
                emptySet()
            }
            healthStatusChecked = true
            val status = buildHealthStatusJson()
            callJs("window.__urirunNative && window.__urirunNative.onHealthStatus($status)")
        }
    }

    private fun callJs(script: String) {
        if (!::webView.isInitialized) return
        webView.post {
            try {
                webView.evaluateJavascript(script, null)
            } catch (e: Exception) {
                Log.w(TAG, "evaluateJavascript failed", e)
            }
        }
    }

    /* ───────────── JS 브리지 (window.AndroidHealth) ───────────── */

    private inner class AndroidBridge {

        /** 동기 상태 스냅샷 (SDK 가용성 + 마지막으로 확인된 권한 캐시) */
        @JavascriptInterface
        fun getStatus(): String = buildHealthStatusJson()

        /** Health Connect 권한 상태를 새로 읽어 onHealthStatus 콜백으로 전달 */
        @JavascriptInterface
        fun refreshStatus() {
            refreshHealthStatus()
        }

        /** Health Connect 권한 요청 화면을 띄움 */
        @JavascriptInterface
        fun requestHealthPermissions() {
            runOnUiThread {
                val status = healthManager.sdkStatus()
                if (status != HealthConnectClient.SDK_AVAILABLE) {
                    val errorStatus = buildHealthStatusJson()
                    callJs("window.__urirunNative && window.__urirunNative.onHealthPermissions($errorStatus)")
                    return@runOnUiThread
                }
                try {
                    healthPermissionLauncher.launch(HealthConnectManager.REQUIRED_PERMISSIONS)
                } catch (e: Exception) {
                    Log.w(TAG, "Health permission launch failed", e)
                    val errorStatus = buildHealthStatusJson()
                    callJs("window.__urirunNative && window.__urirunNative.onHealthPermissions($errorStatus)")
                }
            }
        }

        /** GPS 러닝 기록을 Health Connect(삼성헬스)로 저장 */
        @JavascriptInterface
        fun writeRun(payloadJson: String) {
            lifecycleScope.launch {
                val result = healthManager.writeRun(payloadJson)
                callJs("window.__urirunNative && window.__urirunNative.onHealthWriteResult(${result.toJson()})")
            }
        }

        /** 최근 N일(최대 30일) Health Connect 러닝 기록 읽기 */
        @JavascriptInterface
        fun readRecentRuns(days: Int) {
            lifecycleScope.launch {
                val result = healthManager.readRecentRuns(days)
                callJs("window.__urirunNative && window.__urirunNative.onHealthRecentRuns(${result.toJson()})")
            }
        }

        /** Health Connect 설정 화면 열기 (미설치/업데이트 필요 시 플레이 스토어로 이동) */
        @JavascriptInterface
        fun openHealthConnectSettings() {
            runOnUiThread {
                val status = healthManager.sdkStatus()
                if (status == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED) {
                    openPlayStoreForHealthConnect()
                    return@runOnUiThread
                }
                try {
                    startActivity(healthManager.settingsIntent())
                } catch (e: Exception) {
                    Log.w(TAG, "Health Connect settings launch failed", e)
                    openPlayStoreForHealthConnect()
                }
            }
        }

        /** 포그라운드 GPS 측정 시작 (위치 권한이 없으면 먼저 요청) */
        @JavascriptInterface
        fun startTracking() {
            runOnUiThread {
                if (!hasLocationPermission()) {
                    pendingStartTracking = true
                    runtimePermissionLauncher.launch(locationPermissions())
                } else {
                    startTrackingService()
                }
            }
        }

        /** 포그라운드 GPS 측정 중지 */
        @JavascriptInterface
        fun stopTracking() {
            runOnUiThread {
                if (RunningForegroundService.isRunning) {
                    stopTrackingService()
                } else {
                    callJs("window.__urirunNative && window.__urirunNative.onTrackingState({running:false, granted:${hasLocationPermission()}, message:''})")
                }
            }
        }

        /** 일시정지 (일시정지 구간은 경과시간·페이스 계산에서 제외) */
        @JavascriptInterface
        fun pauseTracking() {
            runOnUiThread {
                if (RunningForegroundService.isRunning) {
                    try {
                        startService(RunningForegroundService.pauseIntent(this@MainActivity))
                    } catch (e: Exception) {
                        Log.w(TAG, "pause service failed", e)
                    }
                }
            }
        }

        /** 재개 */
        @JavascriptInterface
        fun resumeTracking() {
            runOnUiThread {
                if (RunningForegroundService.isRunning) {
                    try {
                        startService(RunningForegroundService.resumeIntent(this@MainActivity))
                    } catch (e: Exception) {
                        Log.w(TAG, "resume service failed", e)
                    }
                }
            }
        }

        /** 서비스가 누적한 현재/마지막 세션 상태 JSON (WebView 복귀 시 즉시 동기화용) */
        @JavascriptInterface
        fun getTrackingState(): String = RunningForegroundService.currentStateJson(this@MainActivity)

        /** 서비스가 WebView 없이 끝낸 러닝(알림 종료 등) JSON — 없으면 빈 문자열 */
        @JavascriptInterface
        fun getPendingRun(): String = RunningForegroundService.pendingRunJson(this@MainActivity)

        @JavascriptInterface
        fun clearPendingRun() {
            RunningForegroundService.clearPendingRun(this@MainActivity)
        }

        /** 음성 설정(구간 TTS on/off · 젤/급수 트리거 · 착용 러닝화)을 서비스에 전달 */
        @JavascriptInterface
        fun setVoiceConfig(json: String) {
            RunningForegroundService.setVoiceConfig(applicationContext, json)
        }

        @JavascriptInterface
        fun setSplitTts(enabled: Boolean) {
            RunningForegroundService.setSplitTts(applicationContext, enabled)
        }

        /** v1.0.9: 시작 전 GPS 상태 자동 점검용 — 앱의 위치 권한 보유 여부 */
        @JavascriptInterface
        fun hasLocationPermission(): Boolean = this@MainActivity.hasLocationPermission()

        /** 배터리 최적화 제외 상태 */
        @JavascriptInterface
        fun getBatteryStatus(): String = buildBatteryStatusJson()

        /** 배터리 최적화 제외 설정 화면 열기 */
        @JavascriptInterface
        fun requestBatteryOptimization() {
            runOnUiThread { requestIgnoreBatteryOptimization() }
        }

        @JavascriptInterface
        fun isIgnoringBatteryOptimizationsBridge(): Boolean = isIgnoringBatteryOptimizations()

        @JavascriptInterface
        fun isTracking(): Boolean = RunningForegroundService.isRunning

        /** 인증샷 이미지(데이터 URL)를 갤러리에 저장 */
        @JavascriptInterface
        fun saveImage(fileName: String, dataUrl: String) {
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) { saveImageToGallery(fileName, dataUrl) }
                callJs("window.__urirunNative && window.__urirunNative.onImageSaved(${result.toString()})")
                runOnUiThread {
                    Toast.makeText(this@MainActivity, result.optString("message"), Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun toast(message: String) {
            runOnUiThread {
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
            }
        }

        /** 음성 안내 문장을 한국어 TTS로 읽어 줌 (발화 중에는 미디어 볼륨을 자동으로 낮춤) */
        @JavascriptInterface
        fun speak(text: String) {
            runOnUiThread { speakWithTts(text) }
        }
    }

    private fun openPlayStoreForHealthConnect() {
        try {
            startActivity(healthManager.playStoreIntent())
        } catch (e: Exception) {
            try {
                startActivity(healthManager.playStoreWebIntent())
            } catch (e2: Exception) {
                Toast.makeText(this, "플레이 스토어를 열 수 없어요. Health Connect 앱을 설치해 주세요.", Toast.LENGTH_LONG).show()
            }
        }
    }

    companion object {
        private const val TAG = "UriRun"
    }
}
