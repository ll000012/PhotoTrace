package com.phototrace.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Store {

    const val ALBUM = "DCIM/PhotoTrace"
    const val SUB_ORIGINAL = "original"
    const val SUB_OUT = "output"

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02X".format(it) }

    fun appRoot(ctx: Context): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        return File(base, "PhotoTrace").apply { mkdirs() }
    }

    fun recordsDir(ctx: Context): File = File(appRoot(ctx), "records").apply { mkdirs() }

    fun app1Dir(ctx: Context): File = File(appRoot(ctx), "app1").apply { mkdirs() }

    fun newRecordId(takenAt: Long): String =
        "PT-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(takenAt)) + "-" +
            "%04X".format((takenAt / 1000 % 65536))

    /** 公有相册写入（MediaStore + IS_PENDING）。targetSdk 34 下这是唯一可行路径。 */
    fun saveImage(ctx: Context, bytes: ByteArray, displayName: String, mime: String, subDir: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "$ALBUM/$subDir")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return null
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }

    fun pathOf(ctx: Context, uri: Uri): String? = try {
        ctx.contentResolver.query(uri, arrayOf(MediaStore.Images.Media.DATA), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (_: Exception) { null }

    /** 取出原图 APP1(Exif) 整段原始字节，作为证据备份。 */
    fun extractApp1(jpeg: ByteArray): ByteArray? {
        if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return null
        var i = 2
        while (i + 3 < jpeg.size) {
            if (jpeg[i] != 0xFF.toByte()) return null
            val marker = jpeg[i + 1].toInt() and 0xFF
            if (marker == 0xDA) return null
            if (marker == 0xD8 || marker in 0xD0..0xD7) { i += 2; continue }
            val len = ((jpeg[i + 2].toInt() and 0xFF) shl 8) or (jpeg[i + 3].toInt() and 0xFF)
            val end = i + 2 + len
            if (end > jpeg.size) return null
            if (marker == 0xE1 && len >= 8 &&
                jpeg[i + 4] == 'E'.code.toByte() && jpeg[i + 5] == 'x'.code.toByte() &&
                jpeg[i + 6] == 'i'.code.toByte() && jpeg[i + 7] == 'f'.code.toByte()
            ) return jpeg.copyOfRange(i, end)
            i = end
        }
        return null
    }

    fun writeApp1Backup(ctx: Context, recordId: String, app1: ByteArray?): String? {
        if (app1 == null) return null
        val f = File(app1Dir(ctx), "$recordId.app1")
        f.writeBytes(app1)
        return f.absolutePath
    }

    /** 写 EXIF（只作用于成图副本，原图始终一字不改）。 */
    fun writeExif(file: File, m: MetaSnapshot) {
        val ex = ExifInterface(file.absolutePath)
        ex.setAttribute(ExifInterface.TAG_MAKE, m.deviceMake)
        ex.setAttribute(ExifInterface.TAG_MODEL, m.deviceModel)
        ex.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, exifTime(m.takenAtMillis))
        ex.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, exifTime(m.takenAtMillis))
        ex.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, offsetText(m.takenAtMillis))
        ex.setAttribute(ExifInterface.TAG_SOFTWARE, "PhotoTrace 0.2.0")
        ex.setAttribute(ExifInterface.TAG_ORIENTATION, "1")
        m.iso?.let { ex.setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, it.toString()) }
        m.exposureNs?.let { n ->
            val sec = n / 1e9
            ex.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, String.format(Locale.US, "%.6f", sec))
            ex.setAttribute(ExifInterface.TAG_SHUTTER_SPEED_VALUE, String.format(Locale.US, "%.4f", -Math.log(sec) / Math.log(2.0)))
        }
        m.fNumber?.let { ex.setAttribute(ExifInterface.TAG_F_NUMBER, String.format(Locale.US, "%.1f", it)) }
        m.focalMm?.let { ex.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, String.format(Locale.US, "%.2f", it)) }

        if (m.lat != null && m.lon != null) {
            ex.setLatLong(m.lat, m.lon)
            ex.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, if (m.lat >= 0) "N" else "S")
            ex.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, if (m.lon >= 0) "E" else "W")
            m.altitudeM?.let {
                ex.setAltitude(it)
                ex.setAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF, if (it >= 0) "0" else "1")
            }
            ex.setAttribute(ExifInterface.TAG_GPS_TIMESTAMP, gpsTime(m.takenAtMillis))
            ex.setAttribute(ExifInterface.TAG_GPS_DATESTAMP, gpsDate(m.takenAtMillis))
            ex.setAttribute(ExifInterface.TAG_GPS_PROCESSING_METHOD, "GPS")
        }
        ex.setAttribute(ExifInterface.TAG_USER_COMMENT, buildComment(m))
        ex.saveAttributes()
    }

    private fun buildComment(m: MetaSnapshot): String {
        // UserComment 在 EXIF 里默认按 ASCII 存储，中文会变问号，这里用纯英文标签
        val sb = StringBuilder()
        sb.append("PhotoTrace record ").append(m.recordId)
        sb.append("; az=").append(m.azimuthDeg?.let { String.format(Locale.US, "%.2f", it) })
        sb.append("; pitch=").append(m.pitchDeg?.let { String.format(Locale.US, "%.2f", it) })
        sb.append("; roll=").append(m.rollDeg?.let { String.format(Locale.US, "%.2f", it) })
        m.locationProvider?.let { sb.append("; loc=").append(it) }
        m.hAccuracyM?.let { sb.append("; hAcc=").append(String.format(Locale.US, "%.1f", it)) }
        if (m.altitudeM == null) sb.append("; alt=NA (no barometer / GPS altitude=0)")
        return sb.toString()
    }

    private fun exifTime(ms: Long) = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(ms))
    private fun gpsDate(ms: Long) = SimpleDateFormat("yyyy:MM:dd", Locale.US).format(Date(ms))
    private fun gpsTime(ms: Long): String {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = ms }
        return String.format(
            Locale.US, "%d/1,%d/1,%d/1",
            cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE),
            cal.get(java.util.Calendar.SECOND)
        )
    }

    private fun offsetText(ms: Long): String {
        val off = java.util.TimeZone.getDefault().getOffset(ms) / 60000
        val sign = if (off >= 0) "+" else "-"
        return String.format(Locale.US, "%s%02d:%02d", sign, Math.abs(off) / 60, Math.abs(off) % 60)
    }

    // ---------- 记录索引（1.0.0 起不再为每张照片写侧车 JSON） ----------

    private const val INDEX_PREFS = "PhotoTraceRecordIndex"
    private const val INDEX_KEY = "records"

    private fun indexPrefs(ctx: Context) =
        ctx.getSharedPreferences(INDEX_PREFS, Context.MODE_PRIVATE)

    /** 读取索引；顺带把旧版本遗留的侧车 JSON 并入索引后删除，保证相册目录只剩 jpg/png。 */
    private fun loadIndex(ctx: Context): JSONArray {
        val arr = try {
            JSONArray(indexPrefs(ctx).getString(INDEX_KEY, "[]") ?: "[]")
        } catch (_: Exception) { JSONArray() }
        val legacy = recordsDir(ctx).listFiles { f -> f.extension == "json" } ?: return arr
        if (legacy.isEmpty()) return arr
        for (f in legacy) {
            try {
                val o = JSONObject(f.readText(Charsets.UTF_8))
                val id = o.optString("recordId")
                var exists = false
                for (i in 0 until arr.length()) {
                    if (arr.optJSONObject(i)?.optString("recordId") == id) { exists = true; break }
                }
                if (!exists && id.isNotEmpty()) arr.put(o)
            } catch (_: Exception) {}
            f.delete()
        }
        saveIndex(ctx, arr)
        return arr
    }

    private fun saveIndex(ctx: Context, arr: JSONArray) {
        indexPrefs(ctx).edit().putString(INDEX_KEY, arr.toString()).apply()
    }

    fun listRecords(ctx: Context): List<JSONObject> {
        val arr = loadIndex(ctx)
        val kept = JSONArray()
        val out = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            // 顺手剔除成图已被系统相册删除的陈旧条目，避免档案里出现空白格子
            val uriStr = o.optJSONObject("files")?.optString("outputUri").orEmpty()
            val alive = uriStr.isNotEmpty() && try {
                ctx.contentResolver.openAssetFileDescriptor(Uri.parse(uriStr), "r")?.use { true } ?: false
            } catch (_: Exception) { false }
            if (alive) {
                kept.put(o)
                out.add(o)
            }
        }
        if (kept.length() != arr.length()) saveIndex(ctx, kept)
        return out.sortedWith(
            compareByDescending<JSONObject> { it.optLong("takenAtMillis") }
                .thenByDescending { it.optString("recordId") }
        )
    }

    fun addRecord(ctx: Context, data: JSONObject) {
        val arr = loadIndex(ctx)
        val id = data.optString("recordId")
        val out = JSONArray().put(data)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("recordId") != id) out.put(o)
        }
        saveIndex(ctx, out)
    }

    fun removeRecord(ctx: Context, recordId: String) {
        val arr = loadIndex(ctx)
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("recordId") != recordId) out.put(o)
        }
        saveIndex(ctx, out)
    }

    fun metaJson(m: MetaSnapshot): JSONObject = JSONObject().apply {
        put("recordId", m.recordId)
        put("takenAtMillis", m.takenAtMillis)
        put("timeText", m.timeText())
        put("timeWithZone", m.timeWithZone())
        put("location", JSONObject().apply {
            put("lat", m.lat ?: JSONObject.NULL)
            put("lon", m.lon ?: JSONObject.NULL)
            put("altitudeM", m.altitudeM ?: JSONObject.NULL)
            put("altitudeReason", m.altitudeReason ?: JSONObject.NULL)
            put("hAccuracyM", m.hAccuracyM ?: JSONObject.NULL)
            put("vAccuracyM", m.vAccuracyM ?: JSONObject.NULL)
            put("provider", m.locationProvider ?: JSONObject.NULL)
            put("ageMs", m.locationAgeMs ?: JSONObject.NULL)
            put("elapsedRealtimeNs", m.locationElapsedNs ?: JSONObject.NULL)
            put("isMock", m.locationMock ?: JSONObject.NULL)
            put("source", "LocationManager")
        })
        put("attitude", JSONObject().apply {
            put("azimuthDeg", m.azimuthDeg ?: JSONObject.NULL)
            put("pitchDeg", m.pitchDeg ?: JSONObject.NULL)
            put("rollDeg", m.rollDeg ?: JSONObject.NULL)
            put("declinationDeg", m.declinationDeg ?: JSONObject.NULL)
            put("trueNorthDeg", m.trueNorthDeg ?: JSONObject.NULL)
            put("sensorTimestampNs", m.attitudeTsNs ?: JSONObject.NULL)
            put("eulerBasis", "device-natural")
        })
        put("device", JSONObject().apply {
            put("make", m.deviceMake)
            put("model", m.deviceModel)
            put("androidRelease", m.androidRelease)
            put("sdkInt", m.sdkInt)
            put("harmonyPlatform", m.harmonyPlatform ?: JSONObject.NULL)
            put("emui", m.emui ?: JSONObject.NULL)
        })
        put("camera", JSONObject().apply {
            put("cameraId", m.cameraId)
            put("source", "CaptureResult")
            put("iso", m.iso ?: JSONObject.NULL)
            put("exposureTimeNs", m.exposureNs ?: JSONObject.NULL)
            put("fNumber", m.fNumber ?: JSONObject.NULL)
            put("focalLengthMm", m.focalMm ?: JSONObject.NULL)
            put("jpegOrientation", m.jpegOrientation ?: JSONObject.NULL)
            put("sensorTimestampNs", m.sensorTsNs ?: JSONObject.NULL)
            put("rollingShutterSkewNs", m.rollingShutterNs ?: JSONObject.NULL)
            put("focusDistanceDiopter", m.focusDistance ?: JSONObject.NULL)
            put("awbMode", m.awbMode ?: JSONObject.NULL)
            put("afState", m.afState ?: JSONObject.NULL)
            put("flashState", m.flashState ?: JSONObject.NULL)
            put("exifIso", m.exifIso ?: JSONObject.NULL)
            put("exifExposure", m.exifExposure ?: JSONObject.NULL)
        })
        put("image", JSONObject().apply {
            put("width", m.imageWidth)
            put("height", m.imageHeight)
        })
    }

    fun encode(bitmap: Bitmap, format: Bitmap.CompressFormat): ByteArray {
        val out = ByteArrayOutputStream(16 * 1024 * 1024)
        bitmap.compress(format, if (format == Bitmap.CompressFormat.PNG) 100 else 95, out)
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): Bitmap? {
        val opt = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opt) ?: return null
        // CameraX 只写 EXIF 方向标记，BitmapFactory 不会自动转，必须自己转，否则横向拍摄会歪 90°
        val orientation = try {
            ExifInterface(java.io.ByteArrayInputStream(bytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        if (orientation == ExifInterface.ORIENTATION_NORMAL || orientation == ExifInterface.ORIENTATION_UNDEFINED) return raw

        val m = android.graphics.Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
        }
        return try {
            val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
            if (rotated !== raw) raw.recycle()
            rotated
        } catch (_: Throwable) {
            raw
        }
    }
}
