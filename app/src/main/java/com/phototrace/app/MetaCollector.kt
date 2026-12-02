package com.phototrace.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.GeomagneticField
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** 一张照片的全部采集结果。字段缺失一律 null，不写假值。 */
data class MetaSnapshot(
    val recordId: String,
    val takenAtMillis: Long,
    // 定位
    val lat: Double? = null,
    val lon: Double? = null,
    val altitudeM: Double? = null,
    val altitudeReason: String? = null,
    val hAccuracyM: Float? = null,
    val vAccuracyM: Float? = null,
    val locationProvider: String? = null,
    val locationAgeMs: Long? = null,
    val locationElapsedNs: Long? = null,
    val locationMock: Boolean? = null,
    // 姿态
    val azimuthDeg: Double? = null,
    val pitchDeg: Double? = null,
    val rollDeg: Double? = null,
    val declinationDeg: Double? = null,
    val trueNorthDeg: Double? = null,
    val attitudeTsNs: Long? = null,
    // 设备
    val deviceMake: String = Build.MANUFACTURER,
    val deviceModel: String = Build.MODEL,
    val androidRelease: String = Build.VERSION.RELEASE,
    val sdkInt: Int = Build.VERSION.SDK_INT,
    val harmonyPlatform: String? = null,
    val emui: String? = null,
    // 相机（来自 CaptureResult）
    val cameraId: String = "0",
    val iso: Int? = null,
    val exposureNs: Long? = null,
    val fNumber: Float? = null,
    val focalMm: Float? = null,
    val jpegOrientation: Int? = null,
    val sensorTsNs: Long? = null,
    val rollingShutterNs: Long? = null,
    val focusDistance: Float? = null,
    val awbMode: Int? = null,
    val afState: Int? = null,
    val flashState: Int? = null,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val exifIso: Int? = null,
    val exifExposure: String? = null
) {
    fun timeText(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(takenAtMillis))

    fun timeWithZone(): String {
        val tz = TimeZone.getDefault()
        val off = tz.getOffset(takenAtMillis) / 60000
        val sign = if (off >= 0) "+" else "-"
        return timeText() + String.format(Locale.US, " UTC%s%02d:%02d", sign, Math.abs(off) / 60, Math.abs(off) % 60)
    }

    fun coordText(): String {
        val la = lat ?: return "定位不可用"
        val lo = lon ?: return "定位不可用"
        val ns = if (la >= 0) "N" else "S"
        val ew = if (lo >= 0) "E" else "W"
        val acc = hAccuracyM?.let { String.format(Locale.US, "  ±%.0f m", it) } ?: ""
        return String.format(Locale.US, "%.6f°%s  %.6f°%s%s", Math.abs(la), ns, Math.abs(lo), ew, acc)
    }

    fun altitudeText(): String {
        val a = altitudeM ?: return altitudeReason ?: "海拔不可用"
        return String.format(Locale.US, "海拔 %.1f m", a)
    }

    fun attitudeText(): String {
        val az = azimuthDeg ?: return "姿态不可用"
        val p = pitchDeg ?: 0.0
        val r = rollDeg ?: 0.0
        val north = trueNorthDeg?.let { String.format(Locale.US, " 真北%.1f°", it) } ?: ""
        return String.format(Locale.US, "方位 %.1f°%s 俯仰 %.1f° 横滚 %.1f°", az, north, p, r)
    }

    fun cameraText(): String {
        val parts = mutableListOf<String>()
        parts.add("$deviceMake $deviceModel")
        fNumber?.let { parts.add(String.format(Locale.US, "f/%.1f", it)) }
        focalMm?.let { parts.add(String.format(Locale.US, "%.2fmm", it)) }
        iso?.let { parts.add("ISO $it") }
        exposureNs?.let { n ->
            parts.add(if (n >= 1_000_000_000L) String.format(Locale.US, "%.1fs", n / 1e9)
            else "1/${Math.round(1e9 / n)}s")
        }
        return parts.joinToString("  ")
    }
}

/** 采集定位与姿态；姿态用 ROTATION_VECTOR，磁偏角按经纬度修正为真北。 */
class MetaCollector(private val ctx: Context) : SensorEventListener {

    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private var lastFix: Location? = null
    private var lastFixElapsedNs: Long = 0L
    private var lastAcceptMs: Long = 0L

    private var azimuth: Double? = null
    private var pitch: Double? = null
    private var roll: Double? = null
    private var attitudeTs: Long = 0L

    private val rot = FloatArray(9)
    private val ori = FloatArray(3)

    fun start() {
        sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        primeLocation()
    }

    fun stop() {
        sm.unregisterListener(this)
        try { lm.removeUpdates(listener) } catch (_: Exception) {}
    }

    /** 先吃缓存，再发一次单次请求；拍照不会被定位阻塞。 */
    private fun primeLocation() {
        if (!hasLocationPermission()) return
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            try {
                lm.getLastKnownLocation(p)?.let { accept(it) }
            } catch (_: Exception) {}
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 0f, listener, Looper.getMainLooper())
        } catch (_: Exception) {}
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun accept(loc: Location) {
        val cand = 0
        if (lastFix == null) {
            lastFix = loc; lastFixElapsedNs = loc.elapsedRealtimeNanos; lastAcceptMs = System.currentTimeMillis()
            return
        }
        // 优先 GPS；否则取更新的
        val oldIsGps = lastFix!!.provider == LocationManager.GPS_PROVIDER
        val newIsGps = loc.provider == LocationManager.GPS_PROVIDER
        if (newIsGps && !oldIsGps || (newIsGps == oldIsGps && loc.elapsedRealtimeNanos > lastFixElapsedNs) || cand < 0) {
            lastFix = loc; lastFixElapsedNs = loc.elapsedRealtimeNanos; lastAcceptMs = System.currentTimeMillis()
        }
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) = accept(location)
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
        SensorManager.getRotationMatrixFromVector(rot, event.values)
        SensorManager.getOrientation(rot, ori)
        azimuth = Math.toDegrees(ori[0].toDouble()).let { if (it < 0) it + 360 else it }
        pitch = Math.toDegrees(ori[1].toDouble())
        roll = Math.toDegrees(ori[2].toDouble())
        attitudeTs = event.timestamp
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    fun snapshot(takenAt: Long, camera: CameraParams, w: Int, h: Int): MetaSnapshot {
        val loc = lastFix
        var decl: Double? = null
        var trueNorth: Double? = null
        if (loc != null && azimuth != null) {
            val altForGeo = if (loc.hasAltitude() && loc.altitude != 0.0) loc.altitude.toFloat() else 0f
            decl = GeomagneticField(loc.latitude.toFloat(), loc.longitude.toFloat(), altForGeo, takenAt).declination.toDouble()
            trueNorth = ((azimuth!! + decl) % 360 + 360) % 360
        }

        // 海拔：0 或没有垂直精度 → 视为不可用，并写明原因
        var altM: Double? = null
        var altReason: String? = null
        if (loc == null) {
            altReason = "海拔不可用（无定位）"
        } else if (!loc.hasAltitude()) {
            altReason = "海拔不可用（GPS 未提供）"
        } else if (loc.altitude == 0.0) {
            altReason = "海拔不可用（GPS 返回 0，无气压计兜底）"
        } else if (Build.VERSION.SDK_INT >= 26 && !loc.hasVerticalAccuracy()) {
            // GPS 只给海拔数值但不给垂直精度时，数值不可信（本机常出现 ±百米的乱跳）
            altReason = "海拔不可用（GPS 无垂直精度，无气压计）"
        } else {
            altM = loc.altitude
        }

        return MetaSnapshot(
            recordId = "",
            takenAtMillis = takenAt,
            lat = loc?.latitude,
            lon = loc?.longitude,
            altitudeM = altM,
            altitudeReason = altReason,
            hAccuracyM = if (loc?.hasAccuracy() == true) loc.accuracy else null,
            vAccuracyM = if (Build.VERSION.SDK_INT >= 26 && loc?.hasVerticalAccuracy() == true) loc.verticalAccuracyMeters else null,
            locationProvider = loc?.provider,
            locationAgeMs = if (loc == null) null else System.currentTimeMillis() - lastAcceptMs,
            locationElapsedNs = if (loc == null) null else lastFixElapsedNs,
            locationMock = loc?.isFromMockProvider,
            azimuthDeg = azimuth,
            pitchDeg = pitch,
            rollDeg = roll,
            declinationDeg = decl,
            trueNorthDeg = trueNorth,
            attitudeTsNs = if (attitudeTs == 0L) null else attitudeTs,
            harmonyPlatform = getProp("hw_sc.build.platform.version"),
            emui = getProp("ro.build.version.emui"),
            cameraId = camera.cameraId,
            iso = camera.iso,
            exposureNs = camera.exposureNs,
            fNumber = camera.fNumber,
            focalMm = camera.focalMm,
            jpegOrientation = camera.jpegOrientation,
            sensorTsNs = camera.sensorTsNs,
            rollingShutterNs = camera.rollingShutterNs,
            focusDistance = camera.focusDistance,
            awbMode = camera.awbMode,
            afState = camera.afState,
            flashState = camera.flashState,
            imageWidth = w,
            imageHeight = h
        )
    }

    private fun getProp(key: String): String? = try {
        val c = Class.forName("android.os.SystemProperties")
        val m = c.getMethod("get", String::class.java)
        (m.invoke(null, key) as? String)?.takeIf { it.isNotBlank() }
    } catch (_: Throwable) {
        null
    }
}

/** 从 TotalCaptureResult 抽出的相机参数。 */
data class CameraParams(
    val cameraId: String = "0",
    val iso: Int? = null,
    val exposureNs: Long? = null,
    val fNumber: Float? = null,
    val focalMm: Float? = null,
    val jpegOrientation: Int? = null,
    val sensorTsNs: Long? = null,
    val rollingShutterNs: Long? = null,
    val focusDistance: Float? = null,
    val awbMode: Int? = null,
    val afState: Int? = null,
    val flashState: Int? = null
)
