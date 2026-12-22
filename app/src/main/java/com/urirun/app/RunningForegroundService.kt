package com.urirun.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.media.AudioAttributes
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executor

/**
 * 화면이 꺼지거나 잠겨도, 다른 앱을 쓰거나 장시간 백그라운드에 있어도 GPS 기록이 끊기지 않도록
 * 누적/저장/음성 안내를 서비스가 직접 담당하는 포그라운드 서비스 (v1.0.6).
 *
 * - PARTIAL_WAKE_LOCK + foregroundServiceType="location" + START_STICKY
 * - 위치 좌표·거리·일시정지 제외 경과 시간·1km splits 를 네이티브에서 직접 누적하고
 *   SharedPreferences 에 백업합니다. WebView(JS)가 스로틀되거나 종료돼도 기록이 유지되고,
 *   앱으로 돌아오면 getTrackingState()/onTrackUpdate 로 즉시 동기화됩니다.
 * - 알림에서 '기록 종료'로 멈춘 기록은 pending_run 으로 저장돼 앱 복귀 시 JS가 기록에 반영합니다.
 * - 1km 구간 안내와 대회준비 보급(에너지젤·급수) 안내를 서비스의 한국어 TTS(rate 1.0 / pitch 1.0)로
 *   직접 발화합니다.
 */
class RunningForegroundService : Service() {

    private lateinit var locationManager: LocationManager
    private lateinit var executor: Executor
    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())

    // ── 서비스 TTS (화면 꺼짐 중에도 끊기지 않는 음성 안내) ──
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: String? = null

    // ── 세션 상태 (서비스가 누적의 단일 기준) ──
    private var running = false
    private var paused = false
    private var sessionId = ""
    private var startedAtWall = 0L
    private var activeBaseMs = 0L
    private var segmentStartRealtime = 0L
    private var pausedTotalMs = 0L
    private var pauseStartRealtime = 0L
    private var distM = 0.0
    private var gainM = 0.0
    private var hasAlt = false
    private var minAlt: Double? = null
    private var maxAlt: Double? = null
    private var lastAlt: Double? = null
    private var lastLat: Double? = null
    private var lastLng: Double? = null
    private var lastFixAtRealtime = 0L
    private var lastFixWall = 0L
    private var lastAcc = 0.0
    private var lastProvider = ""
    private var fixCount = 0
    private var lastSplitKm = 0
    private var lastSplitElapsedMs = 0L
    private val track = ArrayList<DoubleArray>()   // [lat, lng]
    private val alts = ArrayList<Double>()
    private val splits = ArrayList<SplitPoint>()
    private val firedTriggers = HashSet<String>()
    private var voiceConfig: JSONObject? = null
    private var shoeId = ""
    private var shoeName = ""
    private var lastPersistRealtime = 0L

    private data class SplitPoint(val km: Int, val distKm: Double, val splitSec: Int, val paceSec: Int, val elapsedSec: Int)

    private val locationListener = object : LocationListenerCompat {
        override fun onLocationChanged(location: Location) {
            handleLocation(location)
        }

        override fun onProviderEnabled(provider: String) {
            // 실외로 나가 GPS 가 켜지면 자동으로 위치가 들어옵니다.
        }

        override fun onProviderDisabled(provider: String) {
            // GPS 가 꺼져도 NETWORK 위치는 계속 시도합니다.
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            val nowRealtime = SystemClock.elapsedRealtime()
            checkVoiceTriggers()
            if (nowRealtime - lastPersistRealtime >= PERSIST_INTERVAL_MS) {
                lastPersistRealtime = nowRealtime
                persistSession()
                updateNotification()
            }
            handler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        executor = ContextCompat.getMainExecutor(this)
        createNotificationChannel()
        initTts()
        loadVoiceConfig()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // 알림의 '기록 종료' 또는 외부 종료: 유의미한 기록이면 pending_run 으로 남겨 앱 복귀 시 JS가 저장
                finishSession(savePending = true)
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                pauseTracking()
                return if (running) START_STICKY else START_NOT_STICKY
            }
            ACTION_RESUME -> {
                resumeTracking()
                return if (running) START_STICKY else START_NOT_STICKY
            }
        }

        // START_STICKY 재시작(intent == null)이면 저장된 세션을 복원
        if (!running) {
            if (intent == null) {
                if (!restoreSession()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
            } else {
                startNewSession()
            }
        }

        if (!hasLocationPermission()) {
            notifyState(false)
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed", e)
            notifyState(false)
            stopSelf()
            return START_NOT_STICKY
        }

        acquireWakeLock()
        running = true
        isRunning = true
        notifyState(true)
        startLocationUpdates()
        startTicker()
        emitState(true)
        updateNotification()
        return START_STICKY
    }

    /* ───────────── 세션 시작·복원·저장 ───────────── */

    private fun startNewSession() {
        running = true
        paused = false
        sessionId = "run_" + System.currentTimeMillis()
        startedAtWall = System.currentTimeMillis()
        activeBaseMs = 0L
        pausedTotalMs = 0L
        pauseStartRealtime = 0L
        segmentStartRealtime = SystemClock.elapsedRealtime()
        distM = 0.0
        gainM = 0.0
        hasAlt = false
        minAlt = null
        maxAlt = null
        lastAlt = null
        lastLat = null
        lastLng = null
        lastFixAtRealtime = 0L
        lastFixWall = 0L
        lastAcc = 0.0
        lastProvider = ""
        fixCount = 0
        lastSplitKm = 0
        lastSplitElapsedMs = 0L
        track.clear()
        alts.clear()
        splits.clear()
        firedTriggers.clear()
        shoeId = ""
        shoeName = ""
        loadVoiceConfig()
        // v1.0.5 이전의 단일 세션 키를 새 세션으로 덮어씁니다.
        lastPersistRealtime = 0L
    }

    private fun restoreSession(): Boolean {
        val raw = prefs().getString(KEY_SESSION, null) ?: return false
        return try {
            val o = JSONObject(raw)
            if (!o.optBoolean("running", false)) return false
            sessionId = o.optString("sessionId", "run_" + System.currentTimeMillis())
            startedAtWall = o.optLong("startedAt", System.currentTimeMillis())
            activeBaseMs = o.optLong("activeMs", 0L)
            paused = o.optBoolean("paused", false)
            pausedTotalMs = o.optLong("pausedTotalMs", 0L)
            pauseStartRealtime = if (paused) SystemClock.elapsedRealtime() else 0L
            segmentStartRealtime = SystemClock.elapsedRealtime()
            distM = o.optDouble("distM", 0.0)
            gainM = o.optDouble("gainM", 0.0)
            hasAlt = o.optBoolean("hasAlt", false)
            minAlt = if (o.isNull("minAlt")) null else o.optDouble("minAlt")
            maxAlt = if (o.isNull("maxAlt")) null else o.optDouble("maxAlt")
            lastAlt = if (o.isNull("lastAlt")) null else o.optDouble("lastAlt")
            lastLat = if (o.isNull("lastLat")) null else o.optDouble("lastLat")
            lastLng = if (o.isNull("lastLng")) null else o.optDouble("lastLng")
            lastAcc = o.optDouble("lastAcc", 0.0)
            lastFixWall = o.optLong("lastFixWall", 0L)
            fixCount = o.optInt("fixCount", 0)
            lastSplitKm = o.optInt("lastSplitKm", 0)
            shoeId = o.optString("shoeId", "")
            shoeName = o.optString("shoeName", "")
            track.clear()
            o.optJSONArray("track")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONArray(i) ?: continue
                    track.add(doubleArrayOf(p.optDouble(0), p.optDouble(1)))
                }
            }
            alts.clear()
            o.optJSONArray("alts")?.let { arr -> for (i in 0 until arr.length()) alts.add(arr.optDouble(i)) }
            splits.clear()
            o.optJSONArray("splits")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    splits.add(SplitPoint(s.optInt("km"), s.optDouble("distKm", 1.0), s.optInt("splitSec"), s.optInt("paceSec"), s.optInt("elapsedSec")))
                }
            }
            lastSplitElapsedMs = (splits.lastOrNull()?.elapsedSec ?: 0) * 1000L
            firedTriggers.clear()
            o.optJSONArray("firedTriggers")?.let { arr -> for (i in 0 until arr.length()) firedTriggers.add(arr.optString(i)) }
            loadVoiceConfig()
            running = true
            true
        } catch (e: Exception) {
            Log.w(TAG, "restoreSession failed", e)
            false
        }
    }

    private fun persistSession() {
        if (!running) return
        try {
            prefs().edit().putString(KEY_SESSION, buildStateJson(true, false, includeTrack = true)).apply()
        } catch (_: Exception) {
        }
    }

    private fun finishSession(savePending: Boolean) {
        val hadSession = sessionId.isNotEmpty() && (distM > 0.0 || track.isNotEmpty())
        if (hadSession) {
            val finalState = buildStateJson(false, true, includeTrack = true)
            val ed = prefs().edit().putString(KEY_LAST_SESSION, finalState)
            if (savePending && distM >= 50.0) ed.putString(KEY_PENDING_RUN, finalState) else ed.remove(KEY_PENDING_RUN)
            ed.apply()
        }
        handler.removeCallbacks(tickRunnable)
        try {
            LocationManagerCompat.removeUpdates(locationManager, locationListener)
        } catch (_: Exception) {
        }
        releaseWakeLock()
        val wasRunning = running
        running = false
        paused = false
        isRunning = false
        if (wasRunning) notifyState(false)
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    /* ───────────── 위치 누적 (네이티브) ───────────── */

    private fun startLocationUpdates() {
        val request = LocationRequestCompat.Builder(LOCATION_INTERVAL_MS)
            .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)
            .setMinUpdateIntervalMillis(LOCATION_INTERVAL_MS)
            .setMinUpdateDistanceMeters(0f)
            .build()
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        for (provider in providers) {
            try {
                if (locationManager.allProviders.contains(provider)) {
                    LocationManagerCompat.requestLocationUpdates(
                        locationManager,
                        provider,
                        request,
                        executor,
                        locationListener
                    )
                }
            } catch (e: SecurityException) {
                // 위치 권한이 없으면 위치 업데이트를 받지 못합니다.
            } catch (e: IllegalArgumentException) {
                // 이 기기에 해당 provider 가 없는 경우
            }
        }
    }

    private fun handleLocation(location: Location) {
        if (!running) return
        val nowRealtime = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val lat = location.latitude
        val lng = location.longitude
        val acc = if (location.hasAccuracy()) location.accuracy.toDouble() else 999.0
        val accuracy = if (acc.isFinite()) acc else 999.0
        lastAcc = accuracy
        lastFixWall = nowWall
        lastProvider = location.provider ?: ""
        fixCount += 1

        val prevLat = lastLat
        val prevLng = lastLng
        if (prevLat == null || prevLng == null) {
            lastLat = lat
            lastLng = lng
            lastFixAtRealtime = nowRealtime
            appendTrack(lat, lng)
        } else if (paused) {
            // 일시정지 중에는 거리를 더하지 않고 현재 위치만 갱신 (재개하면 여기서부터 이어서 측정)
            lastLat = lat
            lastLng = lng
            lastFixAtRealtime = nowRealtime
        } else if (accuracy <= 80) {
            val step = haversineM(prevLat, prevLng, lat, lng)
            val dt = maxOf(1L, nowRealtime - lastFixAtRealtime) / 1000.0
            if (step < 0.8) {
                lastFixAtRealtime = nowRealtime // 미세한 흔들림은 이동으로 보지 않음
            } else if (step / dt > 12) {
                lastLat = lat
                lastLng = lng
                lastFixAtRealtime = nowRealtime // 비정상 점프는 거리에 더하지 않음
            } else {
                distM += step
                lastLat = lat
                lastLng = lng
                lastFixAtRealtime = nowRealtime
                appendTrack(lat, lng)
                recordSplits()
            }
        }

        if (location.hasAltitude()) {
            val alt = location.altitude
            hasAlt = true
            minAlt = if (minAlt == null) alt else minOf(minAlt!!, alt)
            maxAlt = if (maxAlt == null) alt else maxOf(maxAlt!!, alt)
            val prev = lastAlt
            if (prev != null) {
                val dAlt = alt - prev
                if (dAlt >= 1) {
                    gainM += minOf(dAlt, 20.0)
                    lastAlt = alt
                } else if (dAlt <= -1) {
                    lastAlt = alt
                }
            } else {
                lastAlt = alt
            }
            if (alts.size < MAX_ALT_SAMPLES) alts.add(alt)
        }

        checkVoiceTriggers()
        emitLocation(lat, lng, accuracy, nowWall)
        emitState(false)
        val now2 = SystemClock.elapsedRealtime()
        if (now2 - lastPersistRealtime >= PERSIST_INTERVAL_MS) {
            lastPersistRealtime = now2
            persistSession()
            updateNotification()
        }
    }

    private fun appendTrack(lat: Double, lng: Double) {
        track.add(doubleArrayOf(lat, lng))
        if (track.size > MAX_TRACK_POINTS) {
            // 오래 달려도 저장·전송이 커지지 않도록 절반만 남깁니다.
            val next = ArrayList<DoubleArray>(track.size / 2 + 1)
            var i = 0
            while (i < track.size) {
                next.add(track[i])
                i += 2
            }
            track.clear()
            track.addAll(next)
        }
    }

    private fun recordSplits() {
        val kmNow = (distM / 1000.0).toInt()
        while (lastSplitKm < kmNow) {
            lastSplitKm += 1
            val elapsedMs = activeElapsedMs()
            val elapsedSec = maxOf(1, Math.round(elapsedMs / 1000.0).toInt())
            val prevElapsed = splits.lastOrNull()?.elapsedSec ?: 0
            val splitSec = maxOf(1, elapsedSec - prevElapsed)
            splits.add(SplitPoint(lastSplitKm, 1.0, splitSec, splitSec, elapsedSec))
            lastSplitElapsedMs = elapsedMs
            if (splitTtsEnabled()) {
                val avgPaceSec = elapsedSec.toDouble() / lastSplitKm
                speakTts("${lastSplitKm}킬로미터. 현재 평균 페이스는 ${paceSpeech(avgPaceSec)}입니다.")
            }
        }
    }

    private fun haversineM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
            Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
            Math.sin(dLng / 2) * Math.sin(dLng / 2)
        return 2 * r * Math.asin(minOf(1.0, Math.sqrt(a)))
    }

    private fun paceSpeech(sec: Double): String {
        val s = maxOf(1, Math.round(sec).toInt())
        val m = s / 60
        val r = s % 60
        return if (r > 0) "${m}분 ${r}초" else "${m}분"
    }

    private fun activeElapsedMs(): Long {
        if (!running || paused) return activeBaseMs
        return activeBaseMs + maxOf(0L, SystemClock.elapsedRealtime() - segmentStartRealtime)
    }

    private fun pausedElapsedMs(): Long {
        val current = if (paused && pauseStartRealtime > 0L) maxOf(0L, SystemClock.elapsedRealtime() - pauseStartRealtime) else 0L
        return pausedTotalMs + current
    }

    /* ───────────── 일시정지 / 재개 ───────────── */

    private fun pauseTracking() {
        if (!running || paused) return
        activeBaseMs += maxOf(0L, SystemClock.elapsedRealtime() - segmentStartRealtime)
        paused = true
        pauseStartRealtime = SystemClock.elapsedRealtime()
        persistSession()
        updateNotification()
        emitState(false)
    }

    private fun resumeTracking() {
        if (!running || !paused) return
        if (pauseStartRealtime > 0L) pausedTotalMs += maxOf(0L, SystemClock.elapsedRealtime() - pauseStartRealtime)
        pauseStartRealtime = 0L
        paused = false
        segmentStartRealtime = SystemClock.elapsedRealtime()
        persistSession()
        updateNotification()
        emitState(false)
    }

    /* ───────────── 음성 설정 · TTS ───────────── */

    private fun loadVoiceConfig() {
        val raw = prefs().getString(KEY_VOICE_CONFIG, null)
        if (raw.isNullOrBlank()) {
            voiceConfig = null
            return
        }
        try {
            val o = JSONObject(raw)
            voiceConfig = o
            shoeId = o.optString("shoeId", shoeId)
            shoeName = o.optString("shoeName", shoeName)
        } catch (_: Exception) {
            voiceConfig = null
        }
    }

    private fun applyVoiceConfigJson(json: String?) {
        if (json.isNullOrBlank()) return
        try {
            prefs().edit().putString(KEY_VOICE_CONFIG, json).apply()
            val o = JSONObject(json)
            voiceConfig = o
            shoeId = o.optString("shoeId", shoeId)
            shoeName = o.optString("shoeName", shoeName)
        } catch (_: Exception) {
        }
    }

    private fun splitTtsEnabled(): Boolean = voiceConfig?.optBoolean("splitTts", true) ?: true

    private fun checkVoiceTriggers() {
        if (!running || paused) return
        val cfg = voiceConfig ?: return
        val triggers = cfg.optJSONArray("triggers") ?: return
        if (triggers.length() == 0) return
        val elapsedSec = activeElapsedMs() / 1000.0
        val distKm = distM / 1000.0
        for (i in 0 until triggers.length()) {
            val t = triggers.optJSONObject(i) ?: continue
            val key = t.optString("key")
            if (key.isEmpty() || firedTriggers.contains(key)) continue
            val km = t.optDouble("km", Double.NaN)
            val timeSec = t.optDouble("timeSec", Double.NaN)
            val reachedKm = !km.isNaN() && km > 0 && distKm >= km
            val reachedTime = !timeSec.isNaN() && timeSec > 0 && elapsedSec >= timeSec
            if (!reachedKm && !reachedTime) continue
            firedTriggers.add(key)
            val text = t.optString("text")
            if (text.isNotBlank()) speakTts(text)
        }
    }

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
                        // 원래의 밝은 기본 톤: 속도 1.0 · 피치 1.0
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
                        val pending = pendingSpeech
                        pendingSpeech = null
                        if (!pending.isNullOrBlank()) speakTts(pending)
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

    private fun speakTts(text: String) {
        val msg = text.trim()
        if (msg.isEmpty()) return
        if (tts == null) initTts()
        val engine = tts
        if (engine != null && ttsReady) {
            try {
                engine.speak(msg, TextToSpeech.QUEUE_ADD, null, "urirun_svc_tts_${System.currentTimeMillis()}")
            } catch (e: Exception) {
                Log.w(TAG, "TextToSpeech speak failed", e)
            }
        } else {
            pendingSpeech = msg
        }
    }

    /* ───────────── 상태 직렬화 (JS 동기화) ───────────── */

    private fun buildStateJson(runningFlag: Boolean, finished: Boolean, includeTrack: Boolean): String {
        val root = JSONObject()
        root.put("running", runningFlag)
        root.put("paused", paused)
        root.put("finished", finished)
        root.put("sessionId", sessionId)
        root.put("startedAt", startedAtWall)
        root.put("activeMs", activeElapsedMs())
        root.put("pausedTotalMs", pausedElapsedMs())
        root.put("distM", distM)
        root.put("gainM", gainM)
        root.put("hasAlt", hasAlt)
        root.put("minAlt", minAlt ?: JSONObject.NULL)
        root.put("maxAlt", maxAlt ?: JSONObject.NULL)
        root.put("lastAlt", lastAlt ?: JSONObject.NULL)
        root.put("lastLat", lastLat ?: JSONObject.NULL)
        root.put("lastLng", lastLng ?: JSONObject.NULL)
        root.put("lastAcc", lastAcc)
        root.put("acc", lastAcc)
        root.put("lastFixWall", lastFixWall)
        root.put("fixCount", fixCount)
        root.put("lastSplitKm", lastSplitKm)
        root.put("shoeId", shoeId)
        root.put("shoeName", shoeName)
        root.put("provider", lastProvider)
        val splitsArr = JSONArray()
        splits.forEach { s ->
            splitsArr.put(JSONObject().apply {
                put("km", s.km)
                put("distKm", s.distKm)
                put("splitSec", s.splitSec)
                put("paceSec", s.paceSec)
                put("elapsedSec", s.elapsedSec)
            })
        }
        root.put("splits", splitsArr)
        val firedArr = JSONArray()
        firedTriggers.forEach { firedArr.put(it) }
        root.put("firedTriggers", firedArr)
        if (includeTrack) {
            val tArr = JSONArray()
            val maxPoints = STATE_MAX_TRACK_POINTS
            if (track.size <= maxPoints) {
                track.forEach { p -> tArr.put(JSONArray().put(p[0]).put(p[1])) }
            } else {
                for (i in 0 until maxPoints) {
                    val idx = Math.round(i * (track.size - 1).toDouble() / (maxPoints - 1)).toInt()
                    val p = track[idx]
                    tArr.put(JSONArray().put(p[0]).put(p[1]))
                }
            }
            root.put("track", tArr)
            val aArr = JSONArray()
            alts.forEach { aArr.put(it) }
            root.put("alts", aArr)
        }
        return root.toString()
    }

    private fun emitLocation(lat: Double, lng: Double, acc: Double, wall: Long) {
        val payload = JSONObject().apply {
            put("lat", lat)
            put("lng", lng)
            put("hasAlt", hasAlt)
            put("alt", if (hasAlt && lastAlt != null) lastAlt else JSONObject.NULL)
            put("acc", acc)
            put("time", wall)
            put("provider", lastProvider)
        }.toString()
        onLocation?.invoke(payload)
    }

    private fun emitState(includeTrack: Boolean) {
        if (!running) return
        try {
            onTrackUpdate?.invoke(buildStateJson(true, false, includeTrack))
        } catch (_: Exception) {
        }
    }

    private fun notifyState(runningNow: Boolean) {
        onServiceStateChanged?.invoke(runningNow)
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /* ───────────── WakeLock · 알림 · 생명주기 ───────────── */

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UriRun:gpsTracking").apply {
                    setReferenceCounted(false)
                    // 장시간 러닝에서도 화면 꺼짐 중 GPS 계산이 멈추지 않도록 타임아웃 없이 유지하고,
                    // 기록 종료/서비스 파괴 시 releaseWakeLock() 으로 확실히 해제합니다.
                    acquire()
                }
            } else if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun startTicker() {
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "GPS 러닝 측정",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "GPS 러닝을 측정하는 동안 표시되는 알림"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(channel)
    }

    private fun formatElapsed(sec: Long): String {
        val s = maxOf(0L, sec)
        val h = s / 3600
        val m = (s % 3600) / 60
        val ss = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, ss)
        else String.format(Locale.US, "%02d:%02d", m, ss)
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RunningForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseResumeIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, RunningForegroundService::class.java).setAction(if (paused) ACTION_RESUME else ACTION_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val km = distM / 1000.0
        val timeTxt = formatElapsed(activeElapsedMs() / 1000)
        val text = if (paused) {
            String.format(Locale.US, "일시정지됨 · %.2f km · %s", km, timeTxt)
        } else {
            String.format(Locale.US, "%.2f km · %s · 화면을 꺼도 기록 중", km, timeTxt)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_run)
            .setContentTitle("GPS 러닝 측정 중")
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                R.drawable.ic_notification_run,
                if (paused) "재개" else "일시정지",
                pauseResumeIntent
            )
            .addAction(R.drawable.ic_notification_run, "기록 종료", stopIntent)
            .build()
    }

    private fun updateNotification() {
        if (!running) return
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        try {
            LocationManagerCompat.removeUpdates(locationManager, locationListener)
        } catch (_: Exception) {
        }
        releaseWakeLock()
        val wasRunning = running
        running = false
        paused = false
        isRunning = false
        if (instance === this) instance = null
        if (wasRunning) notifyState(false)
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ttsReady = false
        pendingSpeech = null
        super.onDestroy()
    }

    private fun prefs(): SharedPreferences =
        applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        const val ACTION_START = "com.urirun.app.action.START_TRACKING"
        const val ACTION_STOP = "com.urirun.app.action.STOP_TRACKING"
        const val ACTION_PAUSE = "com.urirun.app.action.PAUSE_TRACKING"
        const val ACTION_RESUME = "com.urirun.app.action.RESUME_TRACKING"
        private const val TAG = "UriRun"
        private const val CHANNEL_ID = "urirun_tracking"
        private const val NOTIFICATION_ID = 1001
        private const val LOCATION_INTERVAL_MS = 1000L
        private const val TICK_INTERVAL_MS = 1000L
        private const val PERSIST_INTERVAL_MS = 5000L
        private const val MAX_TRACK_POINTS = 4000
        private const val MAX_ALT_SAMPLES = 2000
        private const val STATE_MAX_TRACK_POINTS = 600

        private const val PREFS_NAME = "urirun_tracking_v106"
        private const val KEY_SESSION = "session_state"
        private const val KEY_LAST_SESSION = "last_session"
        private const val KEY_PENDING_RUN = "pending_run"
        private const val KEY_VOICE_CONFIG = "voice_config"

        @Volatile
        private var instance: RunningForegroundService? = null

        @Volatile
        var isRunning: Boolean = false
            private set

        /** 위치가 들어올 때마다 JSON 문자열을 MainActivity 로 전달하는 콜백 */
        @Volatile
        var onLocation: ((String) -> Unit)? = null

        /** 서비스가 누적한 세션 상태(거리·경과/일시정지·splits 등)를 MainActivity 로 전달하는 콜백 */
        @Volatile
        var onTrackUpdate: ((String) -> Unit)? = null

        /** 서비스 시작(true)/종료(false) 상태를 알리는 콜백 */
        @Volatile
        var onServiceStateChanged: ((Boolean) -> Unit)? = null

        private fun cx(context: Context): Context = context.applicationContext

        private fun prefsOf(context: Context): SharedPreferences =
            cx(context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun startIntent(context: Context): Intent =
            Intent(context, RunningForegroundService::class.java).setAction(ACTION_START)

        fun stopIntent(context: Context): Intent =
            Intent(context, RunningForegroundService::class.java).setAction(ACTION_STOP)

        fun pauseIntent(context: Context): Intent =
            Intent(context, RunningForegroundService::class.java).setAction(ACTION_PAUSE)

        fun resumeIntent(context: Context): Intent =
            Intent(context, RunningForegroundService::class.java).setAction(ACTION_RESUME)

        /** JS가 보낸 음성 설정(구간 TTS on/off, 젤·급수 트리거, 착용 러닝화)을 저장하고 진행 중 세션에 반영 */
        fun setVoiceConfig(context: Context, json: String) {
            if (json.isBlank()) return
            prefsOf(context).edit().putString(KEY_VOICE_CONFIG, json).apply()
            instance?.applyVoiceConfigJson(json)
        }

        /** 구간 TTS 토글만 갱신 */
        fun setSplitTts(context: Context, enabled: Boolean) {
            val p = prefsOf(context)
            val cur = try {
                JSONObject(p.getString(KEY_VOICE_CONFIG, null) ?: "{}")
            } catch (_: Exception) {
                JSONObject()
            }
            try {
                cur.put("splitTts", enabled)
                val json = cur.toString()
                p.edit().putString(KEY_VOICE_CONFIG, json).apply()
                instance?.applyVoiceConfigJson(json)
            } catch (_: Exception) {
            }
        }

        /** 현재 세션 상태(실행 중) 또는 마지막 종료 세션(완료)을 JSON 문자열로 반환 */
        fun currentStateJson(context: Context): String {
            val inst = instance
            if (inst != null && inst.running) {
                return inst.buildStateJson(true, false, includeTrack = true)
            }
            val last = prefsOf(context).getString(KEY_LAST_SESSION, null)
            if (!last.isNullOrBlank()) return last
            return "{\"running\":false}"
        }

        /** WebView가 종료돼 있는 동안 서비스에서 끝난 러닝(알림 종료 등) */
        fun pendingRunJson(context: Context): String =
            prefsOf(context).getString(KEY_PENDING_RUN, "") ?: ""

        fun clearPendingRun(context: Context) {
            prefsOf(context).edit().remove(KEY_PENDING_RUN).apply()
        }
    }
}
