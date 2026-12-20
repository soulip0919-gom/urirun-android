package com.urirun.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import org.json.JSONObject
import java.util.concurrent.Executor

/**
 * 화면이 꺼져도 GPS 측정이 끊기지 않도록 유지하는 포그라운드 서비스.
 *
 * - 위치는 사용자가 'GPS 러닝 시작'을 누른 뒤에만 수집합니다.
 * - LocationManager(GPS + NETWORK) 로 위치를 받아 MainActivity 의 WebView(JS)로 전달합니다.
 * - 알림의 '기록 종료' 버튼으로도 측정을 멈출 수 있습니다.
 */
class RunningForegroundService : Service() {

    private lateinit var locationManager: LocationManager
    private lateinit var executor: Executor
    private var wakeLock: PowerManager.WakeLock? = null

    private val locationListener = object : LocationListenerCompat {
        override fun onLocationChanged(location: Location) {
            val hasAlt = location.hasAltitude()
            val payload = JSONObject().apply {
                put("lat", location.latitude)
                put("lng", location.longitude)
                put("hasAlt", hasAlt)
                put("alt", if (hasAlt) location.altitude else JSONObject.NULL)
                put("acc", if (location.hasAccuracy()) location.accuracy.toDouble() else 999.0)
                put("time", System.currentTimeMillis())
                put("provider", location.provider ?: "")
            }.toString()
            onLocation?.invoke(payload)
        }

        override fun onProviderEnabled(provider: String) {
            // 실외로 나가 GPS 가 켜지면 자동으로 위치가 들어옵니다.
        }

        override fun onProviderDisabled(provider: String) {
            // GPS 가 꺼져도 NETWORK 위치는 계속 시도합니다.
        }
    }

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        executor = ContextCompat.getMainExecutor(this)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopTracking()
            return START_NOT_STICKY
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
            notifyState(false)
            stopSelf()
            return START_NOT_STICKY
        }

        acquireWakeLock()
        isRunning = true
        notifyState(true)
        startLocationUpdates()
        return START_NOT_STICKY
    }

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

    private fun stopTracking() {
        try {
            LocationManagerCompat.removeUpdates(locationManager, locationListener)
        } catch (_: Exception) {
        }
        releaseWakeLock()
        val wasRunning = isRunning
        isRunning = false
        if (wasRunning) notifyState(false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        try {
            LocationManagerCompat.removeUpdates(locationManager, locationListener)
        } catch (_: Exception) {
        }
        releaseWakeLock()
        val wasRunning = isRunning
        isRunning = false
        if (wasRunning) notifyState(false)
        super.onDestroy()
    }

    private fun notifyState(running: Boolean) {
        onServiceStateChanged?.invoke(running)
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UriRun:gpsTracking").apply {
                    setReferenceCounted(false)
                    acquire(WAKE_LOCK_TIMEOUT_MS)
                }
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
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_run)
            .setContentTitle("GPS 러닝 측정 중")
            .setContentText("화면을 꺼도 거리와 경로를 이어서 기록해요.")
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(R.drawable.ic_notification_run, "기록 종료", stopIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "com.urirun.app.action.START_TRACKING"
        const val ACTION_STOP = "com.urirun.app.action.STOP_TRACKING"
        private const val CHANNEL_ID = "urirun_tracking"
        private const val NOTIFICATION_ID = 1001
        private const val LOCATION_INTERVAL_MS = 1000L
        private const val WAKE_LOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L

        @Volatile
        var isRunning: Boolean = false
            private set

        /** 위치가 들어올 때마다 JSON 문자열을 MainActivity 로 전달하는 콜백 */
        @Volatile
        var onLocation: ((String) -> Unit)? = null

        /** 서비스 시작(true)/종료(false) 상태를 알리는 콜백 */
        @Volatile
        var onServiceStateChanged: ((Boolean) -> Unit)? = null

        fun startIntent(context: Context): Intent =
            Intent(context, RunningForegroundService::class.java).setAction(ACTION_START)

        fun stopIntent(context: Context): Intent =
            Intent(context, RunningForegroundService::class.java).setAction(ACTION_STOP)
    }
}
