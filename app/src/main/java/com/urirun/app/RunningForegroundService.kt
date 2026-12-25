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
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
    // v1.0.10: 거리·고도 필터 상태
    private var fixElapsedMs = 0L          // 마지막으로 거리 누적에 채택한 위치의 elapsedRealtimeNanos(ms)
    private var lastGpsFixRealtime = 0L    // 마지막 GPS_PROVIDER 위치 수신 시각(elapsedRealtime)
    private var altSmooth: Double? = null  // 고도 EMA
    private var altRef: Double? = null     // dead-band 기준 고도
    private var smoothLat = 0.0             // 거리 누적용 α-β 필터 좌표
    private var smoothLng = 0.0
    private var hasSmooth = false
    private var velLat = 0.0                // 필터 속도 성분(위치/스텝)
    private var velLng = 0.0
    private var velReady = false
    // v1.0.10: 음성 안내·목표 설정
    private var guideDistOn = true
    private var guideDistKm = 1
    private var guideDistItems = listOf("dist", "pace")
    private var guideTimeOn = false
    private var guideTimeMin = 10
    private var guideTimeItems = listOf("time", "dist", "pace")
    private var guideKmDone = 0
    private var guideTimeSecDone = 0L
    private var goalDistKm = 0.0
    private var goalTimeMin = 0
    private var goalAutoStop = false
    // v1.0.11: 보급·커스텀 음성 트리거 (JS setVoiceConfig JSON의 triggers)
    private var supplyTriggers: List<SupplyTrigger> = emptyList()
    // v1.0.10: TTS 발화 중 미디어 볼륨 더킹
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focusHeld = false
    private val duckTimeoutRunnable = Runnable { releaseDuck() }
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

    private data class SplitPoint(val km: Int, val distKm: Double, val splitSec: Int, val paceSec: Int, val elapsedSec: Int, val elapsedMs: Long = 0L, val splitMs: Long = 0L)

    private data class SupplyTrigger(val key: String, val km: Double, val timeSec: Double, val text: String)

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
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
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
        hasSmooth = false
        velLat = 0.0
        velLng = 0.0
        velReady = false
        lastFixAtRealtime = 0L
        lastFixWall = 0L
        lastAcc = 0.0
        lastProvider = ""
        fixCount = 0
        fixElapsedMs = 0L
        lastGpsFixRealtime = 0L
        altSmooth = null
        altRef = null
        guideKmDone = 0
        guideTimeSecDone = 0L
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
            guideKmDone = o.optInt("guideKm", 0)
            guideTimeSecDone = o.optLong("guideTimeSec", 0L)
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
                    splits.add(SplitPoint(s.optInt("km"), s.optDouble("distKm", 1.0), s.optInt("splitSec"), s.optInt("paceSec"), s.optInt("elapsedSec"), s.optLong("elapsedMs", 0L), s.optLong("splitMs", 0L)))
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

    private fun finishSession(savePending: Boolean, delayStopMs: Long = 0L) {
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
        if (delayStopMs > 0L) {
            handler.postDelayed({ stopForegroundAndStopSelf() }, delayStopMs)
        } else {
            stopForegroundAndStopSelf()
        }
    }

    private fun stopForegroundAndStopSelf() {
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
        val provider = location.provider ?: ""
        // v1.0.10: GPS 위치가 최근 10초 안에 들어왔으면 정확도가 낮은 네트워크 위치는 거리 누적에서 제외
        if (provider == LocationManager.NETWORK_PROVIDER && lastGpsFixRealtime > 0L && nowRealtime - lastGpsFixRealtime < GPS_FIX_FRESH_MS) {
            return
        }
        if (provider == LocationManager.GPS_PROVIDER) lastGpsFixRealtime = nowRealtime
        lastAcc = accuracy
        lastFixWall = nowWall
        lastProvider = provider
        fixCount += 1

        // 위치 자체의 시각(elapsedRealtimeNanos)으로 dt 계산 — 화면 꺼짐으로 위치가 몰려서 도착해도
        // 실제 이동 시간으로 속도를 판정해 정상 이동이 점프로 버려지지 않게 합니다.
        val fixMs = location.elapsedRealtimeNanos / 1_000_000L
        val prevLat = lastLat
        val prevLng = lastLng
        var moved = false
        var splitPrevDistM = distM
        var splitPrevElapsedMs = activeElapsedMs()

        if (prevLat == null || prevLng == null) {
            lastLat = lat
            lastLng = lng
            smoothLat = lat
            smoothLng = lng
            hasSmooth = true
            velLat = 0.0
            velLng = 0.0
            velReady = false
            fixElapsedMs = fixMs
            lastFixAtRealtime = nowRealtime
            appendTrack(lat, lng)
        } else if (paused) {
            // 일시정지 중에는 거리를 더하지 않고 현재 위치만 앵커로 갱신 (재개하면 여기서부터 이어서 측정)
            lastLat = lat
            lastLng = lng
            smoothLat = lat
            smoothLng = lng
            hasSmooth = true
            velLat = 0.0
            velLng = 0.0
            velReady = false
            fixElapsedMs = fixMs
            lastFixAtRealtime = nowRealtime
            altSmooth = null
            altRef = null
            lastAlt = null
        } else if (fixMs > fixElapsedMs && accuracy <= MAX_ACC_M) {
            val dtRaw = (fixMs - fixElapsedMs) / 1000.0
            val dt = maxOf(DT_MIN_S, dtRaw)
            val step = haversineM(prevLat, prevLng, lat, lng)
            val minStep = maxOf(MIN_STEP_M, accuracy * 0.1)
            if (step < minStep) {
                // 미세한 흔들림: 앵커·시각 유지 → 다음 실제 이동의 dt가 경과 시간을 그대로 반영
            } else if (step / dt > MAX_SPEED_MPS) {
                // 비정상 점프: 앵커를 옮기지 않아 다음 정상 위치에서 이어서 누적 (구간 통째 손실 방지)
            } else {
                // 거리 누적은 정확도에 따라 좌표를 가볍게 α-β(위치+속도) 필터로 다듬은 경로로(1Hz 흔들림 억제, 일정 속도에서 지연 없음),
                // 점프·최소 이동 판정은 원시 위치(앵커) 기준으로 해 필터 지연이 점프로 오판되지 않게 함
                val alpha = if (accuracy <= 10.0) EMA_STRONG else if (accuracy <= 25.0) EMA_MID else EMA_WEAK
                val baseLat = if (hasSmooth) smoothLat else prevLat
                val baseLng = if (hasSmooth) smoothLng else prevLng
                var sLat: Double
                var sLng: Double
                if (!velReady) {
                    // 두 번째 채택 위치: 첫 구간을 온전히 반영하고 속도 성분을 초기화
                    sLat = lat
                    sLng = lng
                    velLat = lat - baseLat
                    velLng = lng - baseLng
                    velReady = true
                } else {
                    val predLat = baseLat + velLat
                    val predLng = baseLng + velLng
                    sLat = predLat + alpha * (lat - predLat)
                    sLng = predLng + alpha * (lng - predLng)
                    velLat = sLat - baseLat
                    velLng = sLng - baseLng
                }
                val sStep = haversineM(baseLat, baseLng, sLat, sLng)
                splitPrevDistM = distM
                splitPrevElapsedMs = maxOf(0L, activeElapsedMs() - (fixMs - fixElapsedMs))
                distM += sStep
                smoothLat = sLat
                smoothLng = sLng
                hasSmooth = true
                lastLat = lat
                lastLng = lng
                fixElapsedMs = fixMs
                lastFixAtRealtime = nowRealtime
                appendTrack(lat, lng)
                moved = true
            }
        }
        if (moved) recordSplits(splitPrevDistM, splitPrevElapsedMs)

        applyAltitude(location, accuracy)
        checkVoiceTriggers()
        emitLocation(lat, lng, accuracy, nowWall, location)
        emitState(false)
        val now2 = SystemClock.elapsedRealtime()
        if (now2 - lastPersistRealtime >= PERSIST_INTERVAL_MS) {
            lastPersistRealtime = now2
            persistSession()
            updateNotification()
        }
    }

    /** v1.0.10: 고도 필터 — 정확도 기준 + 점프 필터 + EMA 스무딩 + dead-band(상승 5m 이상만 누적) */
    private fun applyAltitude(location: Location, accuracy: Double) {
        if (!location.hasAltitude()) return
        if (accuracy > ALT_MAX_ACC_M) return
        if (location.hasVerticalAccuracy() && location.verticalAccuracyMeters > ALT_MAX_VERT_ACC_M) return
        val alt = location.altitude
        if (!alt.isFinite()) return
        val smooth = altSmooth
        if (smooth == null) {
            altSmooth = alt
            altRef = alt
            lastAlt = alt
            hasAlt = true
            minAlt = if (minAlt == null) alt else minOf(minAlt!!, alt)
            maxAlt = if (maxAlt == null) alt else maxOf(maxAlt!!, alt)
            if (alts.size < MAX_ALT_SAMPLES) alts.add(Math.round(alt * 10) / 10.0)
            return
        }
        if (Math.abs(alt - smooth) > ALT_JUMP_M) return // 비현실적 고도 점프는 버림
        val next = smooth + ALT_SMOOTH_ALPHA * (alt - smooth)
        altSmooth = next
        val ref = altRef ?: next
        val d = next - ref
        if (d >= ALT_DEADBAND_M) {
            gainM += d
            altRef = next
        } else if (d <= -ALT_DEADBAND_M) {
            altRef = next
        }
        lastAlt = next
        hasAlt = true
        minAlt = if (minAlt == null) next else minOf(minAlt!!, next)
        maxAlt = if (maxAlt == null) next else maxOf(maxAlt!!, next)
        if (alts.size < MAX_ALT_SAMPLES) alts.add(Math.round(next * 10) / 10.0)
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

    private fun recordSplits(prevDistM: Double, prevElapsedMs: Long) {
        val kmNow = (distM / 1000.0).toInt()
        if (kmNow <= lastSplitKm) return
        val curElapsedMs = activeElapsedMs()
        while (lastSplitKm < kmNow) {
            lastSplitKm += 1
            val targetM = lastSplitKm * 1000.0
            var crossMs = curElapsedMs.toDouble()
            // v1.0.10: 직전 양호 위치와 이번 위치 사이에서 1km 지점을 선형 보간해 통과 시각을 계산
            if (distM > prevDistM && targetM >= prevDistM && targetM <= distM) {
                crossMs = prevElapsedMs + ((targetM - prevDistM) / (distM - prevDistM)) * (curElapsedMs - prevElapsedMs)
            }
            crossMs = maxOf(1.0, crossMs)
            val prevSplit = splits.lastOrNull()
            val lastMs = prevSplit?.let { if (it.elapsedMs > 0L) it.elapsedMs else it.elapsedSec * 1000L } ?: 0L
            val splitMs = maxOf(1.0, crossMs - lastMs)
            val elapsedSec = maxOf(1, Math.round(crossMs / 1000.0).toInt())
            val splitSec = maxOf(1, Math.round(splitMs / 1000.0).toInt())
            splits.add(SplitPoint(lastSplitKm, 1.0, splitSec, splitSec, elapsedSec, Math.round(crossMs), Math.round(splitMs)))
            lastSplitElapsedMs = Math.round(crossMs)
            // v1.0.10: 1km 구간 발화는 checkVoiceTriggers()의 거리별 음성 안내가 담당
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
            resetGuideAndGoalToDefault()
            return
        }
        try {
            val o = JSONObject(raw)
            voiceConfig = o
            shoeId = o.optString("shoeId", shoeId)
            shoeName = o.optString("shoeName", shoeName)
            applyGuideAndGoalFromConfig(o)
        } catch (_: Exception) {
            voiceConfig = null
            resetGuideAndGoalToDefault()
        }
    }

    private fun resetGuideAndGoalToDefault() {
        guideDistOn = true
        guideDistKm = 1
        guideDistItems = listOf("dist", "pace")
        guideTimeOn = false
        guideTimeMin = 10
        guideTimeItems = listOf("time", "dist", "pace")
        goalDistKm = 0.0
        goalTimeMin = 0
        goalAutoStop = false
        supplyTriggers = emptyList()
    }

    private fun readSupplyTriggers(arr: JSONArray?): List<SupplyTrigger> {
        val out = ArrayList<SupplyTrigger>()
        if (arr == null) return out
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val key = t.optString("key", "")
            if (key.isEmpty()) continue
            val km = t.optDouble("km", 0.0)
            val timeSec = t.optDouble("timeSec", 0.0)
            val text = t.optString("text", "")
            if (text.isBlank()) continue
            val safeKm = if (km.isNaN() || km < 0.0) 0.0 else km
            val safeSec = if (timeSec.isNaN() || timeSec < 0.0) 0.0 else timeSec
            if (safeKm <= 0.0 && safeSec <= 0.0) continue
            out.add(SupplyTrigger(key, safeKm, safeSec, text))
        }
        return out
    }

    private fun readItemList(arr: JSONArray?): List<String> {
        val out = ArrayList<String>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val v = arr.optString(i, "")
                if (v.isNotEmpty() && !out.contains(v)) out.add(v)
            }
        }
        return out
    }

    private fun applyGuideAndGoalFromConfig(o: JSONObject) {
        val g = o.optJSONObject("guide")
        if (g != null) {
            guideDistOn = g.optBoolean("distOn", true)
            guideDistKm = g.optInt("distKm", 1).coerceIn(1, 50)
            guideDistItems = if (g.has("distItems")) readItemList(g.optJSONArray("distItems")) else listOf("dist", "pace")
            guideTimeOn = g.optBoolean("timeOn", false)
            guideTimeMin = g.optInt("timeMin", 10).coerceIn(1, 600)
            guideTimeItems = if (g.has("timeItems")) readItemList(g.optJSONArray("timeItems")) else listOf("time", "dist", "pace")
        } else {
            guideDistOn = true
            guideDistKm = 1
            guideDistItems = listOf("dist", "pace")
            guideTimeOn = false
            guideTimeMin = 10
            guideTimeItems = listOf("time", "dist", "pace")
        }
        val goal = o.optJSONObject("goal")
        if (goal != null) {
            val d = goal.optDouble("distKm", 0.0)
            goalDistKm = if (d.isNaN() || d <= 0.0) 0.0 else minOf(d, 100.0)
            goalTimeMin = goal.optInt("timeMin", 0).coerceIn(0, 6000)
            goalAutoStop = goal.optBoolean("autoStop", false)
        } else {
            goalDistKm = 0.0
            goalTimeMin = 0
            goalAutoStop = false
        }
        // v1.0.11: 보급·커스텀 음성 트리거 (기본값 OFF면 JS가 빈 배열을 보냄)
        supplyTriggers = readSupplyTriggers(o.optJSONArray("triggers"))
    }

    private fun applyVoiceConfigJson(json: String?) {
        if (json.isNullOrBlank()) return
        try {
            prefs().edit().putString(KEY_VOICE_CONFIG, json).apply()
            val o = JSONObject(json)
            voiceConfig = o
            shoeId = o.optString("shoeId", shoeId)
            shoeName = o.optString("shoeName", shoeName)
            applyGuideAndGoalFromConfig(o)
        } catch (_: Exception) {
        }
    }

    private fun splitTtsEnabled(): Boolean = voiceConfig?.optBoolean("splitTts", true) ?: true

    private fun voiceDurSpeech(sec: Double): String {
        val s = maxOf(0, Math.round(sec).toInt())
        val h = s / 3600
        val m = (s % 3600) / 60
        val r = s % 60
        val parts = ArrayList<String>()
        if (h > 0) parts.add("${h}시간")
        if (m > 0 || h == 0) parts.add("${m}분")
        if (r > 0 && h == 0) parts.add("${r}초")
        return parts.joinToString(" ")
    }

    private fun guideDistText(km: Int, elapsedSec: Double, paceSec: Double, splitSec: Double): String {
        val parts = ArrayList<String>()
        if (guideDistItems.contains("dist")) parts.add("${km}킬로미터.")
        if (guideDistItems.contains("time")) parts.add("누적 시간은 ${voiceDurSpeech(elapsedSec)}입니다.")
        if (guideDistItems.contains("pace") && paceSec > 0) parts.add("현재 평균 페이스는 ${paceSpeech(paceSec)}입니다.")
        if (guideDistItems.contains("split") && splitSec > 0) parts.add("구간 페이스는 ${paceSpeech(splitSec)}입니다.")
        if (guideDistItems.contains("elev")) parts.add("획득 고도는 ${Math.round(gainM)}미터입니다.")
        return parts.joinToString(" ")
    }

    private fun guideTimeText(min: Int, elapsedSec: Double, distKm: Double, paceSec: Double): String {
        val parts = ArrayList<String>()
        if (guideTimeItems.contains("time")) parts.add("${min}분 경과.")
        if (guideTimeItems.contains("dist")) parts.add("현재 거리는 ${String.format(Locale.US, "%.2f", distKm)}킬로미터입니다.")
        if (guideTimeItems.contains("pace") && paceSec > 0) parts.add("현재 평균 페이스는 ${paceSpeech(paceSec)}입니다.")
        if (guideTimeItems.contains("elev")) parts.add("획득 고도는 ${Math.round(gainM)}미터입니다.")
        return parts.joinToString(" ")
    }

    private fun fmtGoalKm(v: Double): String {
        // v1.0.11: 소수 둘째 자리까지(예: 10.00 -> 10, 21.10 -> 21.1, 42.19 -> 42.19)
        val r = Math.round(v * 100.0) / 100.0
        if (Math.abs(r - Math.round(r)) < 1e-9) return Math.round(r).toString()
        return String.format(Locale.US, "%.2f", r).trimEnd('0').trimEnd('.')
    }

    private fun checkVoiceTriggers() {
        if (!running || paused) return
        if (!splitTtsEnabled()) return
        val elapsedMs = activeElapsedMs()
        val elapsedSec = elapsedMs / 1000.0
        val distKm = distM / 1000.0
        // v1.0.10: 거리별·시간별 음성 안내 (보급 젤·급수 트리거는 제거)
        if (guideDistOn && guideDistKm > 0) {
            while (distKm >= (guideKmDone + guideDistKm).toDouble()) {
                guideKmDone += guideDistKm
                val km = guideKmDone
                val paceSec = if (km > 0) elapsedSec / km else 0.0
                val lastSplit = splits.lastOrNull()
                val splitSec = if (lastSplit != null && lastSplit.km == km) lastSplit.splitSec.toDouble() else 0.0
                val text = guideDistText(km, elapsedSec, paceSec, splitSec)
                if (text.isNotBlank()) speakTts(text)
            }
        }
        if (guideTimeOn && guideTimeMin > 0) {
            val stepSec = guideTimeMin * 60L
            while (elapsedMs >= (guideTimeSecDone + stepSec) * 1000L) {
                guideTimeSecDone += stepSec
                val min = Math.round(guideTimeSecDone / 60.0).toInt()
                val paceSec = if (distKm > 0) elapsedSec / distKm else 0.0
                val text = guideTimeText(min, elapsedSec, distKm, paceSec)
                if (text.isNotBlank()) speakTts(text)
            }
        }
        // v1.0.11: 보급·커스텀 음성 트리거 — 거리(km) 또는 시간(분) 도달 시 1회 발화 (splitTts=0이면 위에서 이미 반환)
        for (t in supplyTriggers) {
            if (firedTriggers.contains(t.key)) continue
            val reachedKm = t.km > 0.0 && distKm >= t.km
            val reachedTime = t.timeSec > 0.0 && elapsedSec >= t.timeSec
            if (!reachedKm && !reachedTime) continue
            firedTriggers.add(t.key)
            if (t.text.isNotBlank()) speakTts(t.text)
        }
        checkGoalReached(elapsedSec)
    }

    /** v1.0.10: 목표 거리·시간 도달 감지 — 음성 안내 후 autoStop 이면 자동 종료·저장 */
    private fun checkGoalReached(elapsedSec: Double) {
        var reached: String? = null
        if (goalDistKm > 0.0 && !firedTriggers.contains("goal:dist") && distM >= goalDistKm * 1000.0) {
            firedTriggers.add("goal:dist")
            reached = "목표 거리 ${fmtGoalKm(goalDistKm)}킬로미터를 달성했습니다."
        } else if (goalTimeMin > 0 && !firedTriggers.contains("goal:time") && elapsedSec >= goalTimeMin * 60.0) {
            firedTriggers.add("goal:time")
            reached = "목표 시간 ${goalTimeMin}분을 달성했습니다."
        }
        if (reached == null) return
        val line = if (goalAutoStop) "$reached 기록을 종료합니다." else "$reached 계속 달려볼게요."
        speakTts(line)
        if (goalAutoStop) {
            // 자동 종료: pending_run 으로 저장돼 앱 복귀 시 기록에 반영. 발화가 끝날 시간을 둔 뒤 서비스를 멈춥니다.
            finishSession(savePending = true, delayStopMs = AUTO_STOP_STOP_DELAY_MS)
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
                requestDuckForSpeech(msg)
                engine.speak(msg, TextToSpeech.QUEUE_ADD, null, "urirun_svc_tts_${System.currentTimeMillis()}")
            } catch (e: Exception) {
                releaseDuck()
                Log.w(TAG, "TextToSpeech speak failed", e)
            }
        } else {
            pendingSpeech = msg
        }
    }

    /* ───────────── v1.0.10: 음성 안내 중 미디어 볼륨 자동 낮춤(오디오 포커스 더킹) ───────────── */

    private fun requestDuckForSpeech(text: String) {
        try {
            val am = audioManager ?: (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.also { audioManager = it } ?: return
            if (!focusHeld) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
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
                        .also { focusRequest = it }
                    val res = am.requestAudioFocus(req)
                    focusHeld = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                }
            }
            handler.removeCallbacks(duckTimeoutRunnable)
            // 문장 길이에 맞춘 안전 타임아웃(최소 4초, 최대 15초) — 콜백이 끝내 오지 않아도 볼륨을 원복
            val timeout = (4000L + text.length * 180L).coerceAtMost(AUTO_DUCK_TIMEOUT_MS)
            handler.postDelayed(duckTimeoutRunnable, timeout)
        } catch (_: Exception) {
        }
    }

    private fun releaseDuck() {
        try {
            handler.removeCallbacks(duckTimeoutRunnable)
            if (focusHeld && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val am = audioManager
                val req = focusRequest
                if (am != null && req != null) am.abandonAudioFocusRequest(req)
            }
        } catch (_: Exception) {
        } finally {
            focusHeld = false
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
        root.put("guideKm", guideKmDone)
        root.put("guideTimeSec", guideTimeSecDone)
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
                put("elapsedMs", s.elapsedMs)
                put("splitMs", s.splitMs)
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

    private fun emitLocation(lat: Double, lng: Double, acc: Double, wall: Long, location: Location) {
        val payload = JSONObject().apply {
            put("lat", lat)
            put("lng", lng)
            put("hasAlt", hasAlt)
            put("alt", if (hasAlt && lastAlt != null) lastAlt else JSONObject.NULL)
            put("vertAcc", if (location.hasVerticalAccuracy()) location.verticalAccuracyMeters.toDouble() else JSONObject.NULL)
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
        releaseDuck()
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
        // v1.0.10: GPS 거리·고도 필터 (JS GPS_FILTER 와 동일 규칙)
        private const val MAX_ACC_M = 60.0
        private const val ALT_MAX_ACC_M = 25.0
        private const val ALT_MAX_VERT_ACC_M = 15.0
        private const val MIN_STEP_M = 0.8
        private const val MAX_SPEED_MPS = 12.0
        private const val DT_MIN_S = 0.2
        private const val ALT_SMOOTH_ALPHA = 0.08
        private const val ALT_DEADBAND_M = 5.0
        private const val ALT_JUMP_M = 20.0
        private const val GPS_FIX_FRESH_MS = 10_000L
        private const val AUTO_DUCK_TIMEOUT_MS = 15_000L
        private const val AUTO_STOP_STOP_DELAY_MS = 4_000L
        private const val EMA_STRONG = 0.45
        private const val EMA_MID = 0.3
        private const val EMA_WEAK = 0.2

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

        /** JS가 보낸 음성 설정(구간 TTS on/off, 거리·시간 가이드, 목표, 보급·커스텀 트리거, 착용 러닝화)을 저장하고 진행 중 세션에 반영 */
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
