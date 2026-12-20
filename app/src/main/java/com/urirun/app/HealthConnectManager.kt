package com.urirun.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * 삼성헬스(Health Connect) 연동 담당.
 *
 * - 쓰기: ExerciseSessionRecord(달리기) + DistanceRecord + TotalCaloriesBurnedRecord
 * - 읽기: 최근 N일(최대 30일) 내 ExerciseSessionRecord 중 달리기 세션과 거리/칼로리
 *
 * Health Connect 는 Android 13 이하에서는 Play 스토어 앱('com.google.android.apps.healthdata')이
 * 설치되어 있어야 하고, Android 14 이상에서는 OS 에 내장되어 있습니다.
 */
class HealthConnectManager(private val context: Context) {

    private fun client(): HealthConnectClient? {
        if (sdkStatus() != HealthConnectClient.SDK_AVAILABLE) return null
        return runCatching { HealthConnectClient.getOrCreate(context) }.getOrNull()
    }

    fun sdkStatus(): Int = HealthConnectClient.getSdkStatus(context)

    fun isAvailable(): Boolean = sdkStatus() == HealthConnectClient.SDK_AVAILABLE

    fun statusLabel(status: Int = sdkStatus()): String = when (status) {
        HealthConnectClient.SDK_AVAILABLE -> "Health Connect 사용 가능"
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED ->
            "Health Connect 앱 설치 또는 업데이트가 필요해요"
        else -> "이 기기에서는 Health Connect를 사용할 수 없어요"
    }

    /** 현재까지 허용된 Health Connect 권한 목록 */
    suspend fun getGrantedPermissions(): Set<String> {
        val c = client() ?: return emptySet()
        return runCatching { c.permissionController.getGrantedPermissions() }.getOrDefault(emptySet())
    }

    /**
     * JS(AndroidHealth.writeRun) 에서 넘어온 JSON 을 Health Connect 레코드로 저장합니다.
     *
     * 입력 JSON:
     * { "clientId": "run_...", "startTime": millis, "endTime": millis,
     *   "distanceMeters": 5234.5, "caloriesKcal": 360, "title": "...", "notes": "..." }
     */
    suspend fun writeRun(payloadJson: String): HealthWriteResult {
        var clientId = ""
        try {
            val payload = JSONObject(payloadJson)
            clientId = payload.optString("clientId", "")
            val c = client() ?: return HealthWriteResult(
                ok = false,
                clientId = clientId,
                errorCode = "unavailable",
                message = statusLabel()
            )

            val granted = c.permissionController.getGrantedPermissions()
            val missing = REQUIRED_PERMISSIONS - granted
            if (missing.isNotEmpty()) {
                return HealthWriteResult(
                    ok = false,
                    clientId = clientId,
                    errorCode = "permission_denied",
                    message = "Health Connect 권한이 필요해요. (누락 ${missing.size}개)"
                )
            }

            val startMs = payload.optLong("startTime", 0L)
            val endMs = payload.optLong("endTime", 0L)
            if (startMs <= 0L || endMs <= startMs) {
                return HealthWriteResult(false, clientId, errorCode = "invalid_time", message = "러닝 시작/종료 시각이 올바르지 않아요.")
            }
            val distanceMeters = payload.optDouble("distanceMeters", 0.0)
            if (!distanceMeters.isFinite() || distanceMeters <= 0.0 || distanceMeters > 1_000_000.0) {
                return HealthWriteResult(false, clientId, errorCode = "invalid_distance", message = "거리 값이 올바르지 않아요.")
            }
            val caloriesKcal = payload.optDouble("caloriesKcal", 0.0)
            val rawTitle = payload.optString("title", "").trim()
            val titleText = (if (rawTitle.isEmpty()) "우리동네 러닝코스 러닝" else rawTitle).take(80)
            val rawNotes = payload.optString("notes", "").trim()
            val notesText = rawNotes.takeIf { it.isNotEmpty() }?.take(300)

            val start = Instant.ofEpochMilli(startMs)
            val end = Instant.ofEpochMilli(endMs)
            val startOffset = ZoneOffset.systemDefault().rules.getOffset(start)
            val endOffset = ZoneOffset.systemDefault().rules.getOffset(end)
            val baseId = "urirun_" + (if (clientId.isNotBlank()) clientId else startMs.toString())
            val phone = Device(type = Device.TYPE_PHONE)

            val records = mutableListOf<Record>()
            records.add(
                ExerciseSessionRecord(
                    startTime = start,
                    startZoneOffset = startOffset,
                    endTime = end,
                    endZoneOffset = endOffset,
                    exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING,
                    title = titleText,
                    notes = notesText,
                    metadata = Metadata.activelyRecorded(
                        device = phone,
                        clientRecordId = baseId,
                        clientRecordVersion = 1L
                    )
                )
            )
            records.add(
                DistanceRecord(
                    startTime = start,
                    startZoneOffset = startOffset,
                    endTime = end,
                    endZoneOffset = endOffset,
                    distance = Length.meters(distanceMeters),
                    metadata = Metadata.activelyRecorded(
                        device = phone,
                        clientRecordId = "${baseId}_dist",
                        clientRecordVersion = 1L
                    )
                )
            )
            if (caloriesKcal.isFinite() && caloriesKcal > 0.0 && caloriesKcal <= 1_000_000.0) {
                records.add(
                    TotalCaloriesBurnedRecord(
                        startTime = start,
                        startZoneOffset = startOffset,
                        endTime = end,
                        endZoneOffset = endOffset,
                        energy = Energy.kilocalories(caloriesKcal),
                        metadata = Metadata.activelyRecorded(
                            device = phone,
                            clientRecordId = "${baseId}_cal",
                            clientRecordVersion = 1L
                        )
                    )
                )
            }

            val response = c.insertRecords(records)
            return HealthWriteResult(
                ok = true,
                clientId = clientId,
                recordId = response.recordIdsList.firstOrNull(),
                message = "삼성헬스(Health Connect)로 기록을 보냈어요."
            )
        } catch (e: SecurityException) {
            return HealthWriteResult(false, clientId, errorCode = "permission_denied", message = "Health Connect 권한이 필요해요.")
        } catch (e: Exception) {
            return HealthWriteResult(false, clientId, errorCode = "write_failed", message = e.message ?: "Health Connect에 기록을 저장하지 못했어요.")
        }
    }

    /**
     * 최근 [days]일(1~30) 동안 Health Connect 에 저장된 달리기 세션을 읽어 옵니다.
     * 삼성헬스가 Health Connect 로 공유한 러닝 기록도 여기에 포함됩니다.
     */
    suspend fun readRecentRuns(days: Int = 30, limit: Int = 20): HealthReadResult {
        val safeDays = days.coerceIn(1, 30)
        try {
            val c = client() ?: return HealthReadResult(
                ok = false,
                runs = JSONArray(),
                errorCode = "unavailable",
                message = statusLabel()
            )
            val granted = c.permissionController.getGrantedPermissions()
            if (!granted.contains(HealthPermission.getReadPermission(ExerciseSessionRecord::class))) {
                return HealthReadResult(
                    ok = false,
                    runs = JSONArray(),
                    errorCode = "permission_denied",
                    message = "Health Connect 읽기 권한이 필요해요."
                )
            }
            val canReadDistance = granted.contains(HealthPermission.getReadPermission(DistanceRecord::class))
            val canReadCalories = granted.contains(HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class))

            val end = Instant.now()
            val start = end.minus(safeDays.toLong(), ChronoUnit.DAYS)
            val sessions = c.readRecords(
                ReadRecordsRequest(
                    recordType = ExerciseSessionRecord::class,
                    timeRangeFilter = TimeRangeFilter.between(start, end),
                    ascendingOrder = false,
                    pageSize = 200
                )
            ).records
                .filter {
                    it.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_RUNNING ||
                        it.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL
                }
                .take(limit)

            val out = JSONArray()
            for (session in sessions) {
                var distanceMeters = 0.0
                var caloriesKcal = 0.0
                if (canReadDistance) {
                    val distances = c.readRecords(
                        ReadRecordsRequest(
                            recordType = DistanceRecord::class,
                            timeRangeFilter = TimeRangeFilter.between(session.startTime, session.endTime),
                            pageSize = 500
                        )
                    ).records
                    distanceMeters = distances.sumOf { it.distance.inMeters }
                }
                if (canReadCalories) {
                    val calories = c.readRecords(
                        ReadRecordsRequest(
                            recordType = TotalCaloriesBurnedRecord::class,
                            timeRangeFilter = TimeRangeFilter.between(session.startTime, session.endTime),
                            pageSize = 500
                        )
                    ).records
                    caloriesKcal = calories.sumOf { it.energy.inKilocalories }
                }
                val pkg = session.metadata.dataOrigin.packageName
                val durationSec = maxOf(1L, session.endTime.epochSecond - session.startTime.epochSecond)
                out.put(
                    JSONObject()
                        .put("recordId", session.metadata.id)
                        .put("title", session.title ?: "")
                        .put("notes", session.notes ?: "")
                        .put("exerciseType", session.exerciseType)
                        .put("startTime", session.startTime.toEpochMilli())
                        .put("endTime", session.endTime.toEpochMilli())
                        .put("durationSec", durationSec)
                        .put("distanceMeters", distanceMeters)
                        .put("caloriesKcal", if (caloriesKcal > 0.0) caloriesKcal else JSONObject.NULL)
                        .put("sourcePackage", pkg)
                        .put("sourceLabel", sourceLabel(pkg))
                        .put("deviceModel", session.metadata.device?.model ?: "")
                )
            }
            return HealthReadResult(
                ok = true,
                runs = out,
                message = if (out.length() == 0) "최근 ${safeDays}일 동안 Health Connect에 저장된 러닝 기록이 없어요."
                else "${out.length()}개의 러닝 기록을 찾았어요."
            )
        } catch (e: SecurityException) {
            return HealthReadResult(false, JSONArray(), errorCode = "permission_denied", message = "Health Connect 읽기 권한이 필요해요.")
        } catch (e: Exception) {
            return HealthReadResult(false, JSONArray(), errorCode = "read_failed", message = e.message ?: "Health Connect 기록을 불러오지 못했어요.")
        }
    }

    /** Health Connect 설정 화면으로 이동하는 인텐트 */
    fun settingsIntent(): Intent {
        val intent = Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 13 이하에서는 Health Connect 가 별도 앱이므로 패키지를 지정해야 합니다.
            intent.setPackage(HEALTH_CONNECT_PACKAGE)
        }
        return intent
    }

    /** Health Connect 앱 설치/업데이트용 플레이 스토어 인텐트 (Health Connect 온보딩 딥링크) */
    fun playStoreIntent(): Intent =
        Intent(
            Intent.ACTION_VIEW,
            Uri.parse("market://details?id=$HEALTH_CONNECT_PACKAGE&url=healthconnect%3A%2F%2Fonboarding")
        ).apply {
            setPackage("com.android.vending")
            putExtra("overlay", true)
            putExtra("callerId", context.packageName)
        }

    fun playStoreWebIntent(): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$HEALTH_CONNECT_PACKAGE"))

    private fun sourceLabel(packageName: String): String = when (packageName) {
        "com.sec.android.app.shealth" -> "삼성헬스"
        "com.google.android.apps.fitness" -> "Google Fit"
        HEALTH_CONNECT_PACKAGE -> "Health Connect"
        context.packageName -> "우리동네 러닝코스"
        else -> if (packageName.isBlank()) "Health Connect" else packageName
    }

    companion object {
        const val HEALTH_CONNECT_PACKAGE = "com.google.android.apps.healthdata"

        /** 매니페스트에 선언된 Health Connect 권한과 1:1로 대응하는 런타임 권한 집합 */
        val REQUIRED_PERMISSIONS: Set<String> = setOf(
            HealthPermission.getReadPermission(ExerciseSessionRecord::class),
            HealthPermission.getWritePermission(ExerciseSessionRecord::class),
            HealthPermission.getReadPermission(DistanceRecord::class),
            HealthPermission.getWritePermission(DistanceRecord::class),
            HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class),
            HealthPermission.getWritePermission(TotalCaloriesBurnedRecord::class)
        )
    }
}

data class HealthWriteResult(
    val ok: Boolean,
    val clientId: String,
    val recordId: String? = null,
    val errorCode: String? = null,
    val message: String = ""
) {
    fun toJson(): String = JSONObject().apply {
        put("ok", ok)
        put("clientId", clientId)
        put("recordId", recordId ?: JSONObject.NULL)
        put("errorCode", errorCode ?: JSONObject.NULL)
        put("message", message)
    }.toString()
}

data class HealthReadResult(
    val ok: Boolean,
    val runs: JSONArray,
    val errorCode: String? = null,
    val message: String = ""
) {
    fun toJson(): String = JSONObject().apply {
        put("ok", ok)
        put("runs", runs)
        put("errorCode", errorCode ?: JSONObject.NULL)
        put("message", message)
    }.toString()
}
