package com.phototrace.app

import java.io.ByteArrayOutputStream

/**
 * 自己构造 EXIF APP1 段，取代 androidx ExifInterface 的 saveAttributes()。
 *
 * 为什么要自己写：ExifInterface 1.3.7 在真机上会静默丢弃 FocalLength 与 GPSTimeStamp，
 * 而且重写时会丢掉华为私有厂商块。自写之后标签取舍完全可控。
 *
 * 结构：TIFF header(II) + IFD0 + ExifIFD + GPSIFD + 数据区，全部小端。
 */
object App1Writer {

    private const val T_BYTE = 1
    private const val T_ASCII = 2
    private const val T_SHORT = 3
    private const val T_LONG = 4
    private const val T_RATIONAL = 5
    private const val T_UNDEFINED = 7
    private const val T_SRATIONAL = 10

    private class Entry(val tag: Int, val type: Int, val count: Int, val data: ByteArray)

    private fun u16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
    private fun u32(v: Int) = byteArrayOf(
        (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte()
    )

    private fun ascii(s: String) = (s + "\u0000").toByteArray(Charsets.US_ASCII)
    private fun undefinedAscii(s: String) =
        byteArrayOf('A'.code.toByte(), 'S'.code.toByte(), 'C'.code.toByte(), 'I'.code.toByte(), 'I'.code.toByte(), 0, 0, 0) +
            s.toByteArray(Charsets.US_ASCII)

    private fun rational(v: Double, den: Int = 10000): ByteArray {
        val num = Math.round(v * den)
        return u32(num.toInt()) + u32(den)
    }

    private fun sRational(v: Double, den: Int = 1000): ByteArray {
        val num = Math.round(v * den).toInt()
        return u32(num) + u32(den)
    }

    private fun dms(v: Double): ByteArray {
        val abs = Math.abs(v)
        val deg = abs.toInt()
        val minF = (abs - deg) * 60
        val min = minF.toInt()
        val sec = (minF - min) * 60
        return u32(deg) + u32(1) + u32(min) + u32(1) + u32(Math.round(sec * 10000).toInt()) + u32(10000)
    }

    fun build(m: MetaSnapshot): ByteArray {
        val dateTime = fmt(m.takenAtMillis, "yyyy:MM:dd HH:mm:ss")
        val dateOnly = fmt(m.takenAtMillis, "yyyy:MM:dd")
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = m.takenAtMillis }

        val ifd0 = mutableListOf<Entry>()
        ifd0 += Entry(0x010F, T_ASCII, m.deviceMake.length + 1, ascii(m.deviceMake))
        ifd0 += Entry(0x0110, T_ASCII, m.deviceModel.length + 1, ascii(m.deviceModel))
        ifd0 += Entry(0x0112, T_SHORT, 1, u16(1))                       // Orientation: 像素已摆正
        ifd0 += Entry(0x0131, T_ASCII, 17, ascii("PhotoTrace 0.3.0"))
        ifd0 += Entry(0x0132, T_ASCII, 20, ascii(dateTime))

        val exif = mutableListOf<Entry>()
        m.exposureNs?.let { n ->
            val sec = n / 1e9
            exif += Entry(0x829A, T_RATIONAL, 1, rational(sec, 100000))   // ExposureTime
            exif += Entry(0x9201, T_SRATIONAL, 1, sRational(-Math.log(sec) / Math.log(2.0))) // ShutterSpeedValue
        }
        m.fNumber?.let {
            exif += Entry(0x829D, T_RATIONAL, 1, rational(it.toDouble()))  // FNumber
            exif += Entry(0x9202, T_RATIONAL, 1, rational(2 * Math.log(it.toDouble()) / Math.log(2.0))) // ApertureValue
        }
        exif += Entry(0x8822, T_SHORT, 1, u16(2))                        // ExposureProgram: normal
        m.iso?.let { exif += Entry(0x8827, T_SHORT, 1, u16(it)) }        // ISOSpeedRatings
        exif += Entry(0x9003, T_ASCII, 20, ascii(dateTime))              // DateTimeOriginal
        exif += Entry(0x9004, T_ASCII, 20, ascii(dateTime))              // DateTimeDigitized
        exif += Entry(0x9011, T_ASCII, 7, ascii(offsetText(m.takenAtMillis))) // OffsetTimeOriginal
        m.focalMm?.let {
            exif += Entry(0x920A, T_RATIONAL, 1, rational(it.toDouble()))  // FocalLength ← 之前被库丢掉
        }
        exif += Entry(0x9286, T_UNDEFINED, 8 + comment(m).length, undefinedAscii(comment(m)))
        exif += Entry(0xA001, T_SHORT, 1, u16(1))                        // ColorSpace: sRGB
        exif += Entry(0xA002, T_LONG, 1, u32(m.imageWidth))              // PixelXDimension
        exif += Entry(0xA003, T_LONG, 1, u32(m.imageHeight))             // PixelYDimension

        val gps = mutableListOf<Entry>()
        if (m.lat != null && m.lon != null) {
            gps += Entry(0x0000, T_BYTE, 4, byteArrayOf(2, 3, 0, 0))     // GPSVersionID
            gps += Entry(0x0001, T_ASCII, 2, ascii(if (m.lat >= 0) "N" else "S"))
            gps += Entry(0x0002, T_RATIONAL, 3, dms(m.lat))
            gps += Entry(0x0003, T_ASCII, 2, ascii(if (m.lon >= 0) "E" else "W"))
            gps += Entry(0x0004, T_RATIONAL, 3, dms(m.lon))
            m.altitudeM?.let { alt ->
                gps += Entry(0x0005, T_BYTE, 1, byteArrayOf(if (alt >= 0) 0 else 1))
                gps += Entry(0x0006, T_RATIONAL, 1, rational(Math.abs(alt), 100))
            }
            gps += Entry(0x0007, T_RATIONAL, 3,                         // GPSTimeStamp ← 之前被库丢掉
                u32(cal.get(java.util.Calendar.HOUR_OF_DAY)) + u32(1) +
                    u32(cal.get(java.util.Calendar.MINUTE)) + u32(1) +
                    u32(cal.get(java.util.Calendar.SECOND)) + u32(1))
            gps += Entry(0x001B, T_UNDEFINED, 11, undefinedAscii("GPS"))
            gps += Entry(0x001D, T_ASCII, 11, ascii(dateOnly))           // GPSDateStamp
        }

        // 计算布局：8 字节 TIFF 头 + IFD0 + ExifIFD + GPSIFD + 数据区
        val hasGps = gps.isNotEmpty()
        val n0 = ifd0.size + 1 + (if (hasGps) 1 else 0)   // + ExifIFD / GPSIFD 指针
        val offIfd0 = 8
        val offExif = offIfd0 + 2 + n0 * 12 + 4
        val offGps = offExif + 2 + exif.size * 12 + 4
        val dataStart = offGps + (if (hasGps) 2 + gps.size * 12 + 4 else 0)

        ifd0 += Entry(0x8769, T_LONG, 1, u32(offExif))
        if (hasGps) ifd0 += Entry(0x8825, T_LONG, 1, u32(offGps))

        val blob = ByteArrayOutputStream()
        var cursor = dataStart

        fun table(entries: List<Entry>): ByteArray {
            val sorted = entries.sortedBy { it.tag }
            val out = ByteArrayOutputStream()
            out.write(u16(sorted.size))
            for (e in sorted) {
                out.write(u16(e.tag)); out.write(u16(e.type)); out.write(u32(e.count))
                if (e.data.size <= 4) {
                    out.write(e.data)
                    repeat(4 - e.data.size) { out.write(0) }
                } else {
                    out.write(u32(cursor))
                    blob.write(e.data)
                    cursor += e.data.size
                    if (e.data.size % 2 == 1) { blob.write(0); cursor += 1 }
                }
            }
            out.write(u32(0))   // 无下一个 IFD
            return out.toByteArray()
        }

        val t0 = table(ifd0)
        val t1 = table(exif)
        val t2 = if (gps.isEmpty()) ByteArray(0) else table(gps)

        val body = ByteArrayOutputStream()
        body.write(byteArrayOf(0x49, 0x49, 0x2A, 0x00))   // "II*\0"
        body.write(byteArrayOf(0x08, 0x00, 0x00, 0x00))   // IFD0 offset = 8
        body.write(t0); body.write(t1); body.write(t2)
        body.write(blob.toByteArray())

        val out = ByteArrayOutputStream()
        out.write("Exif".toByteArray(Charsets.US_ASCII)); out.write(0); out.write(0)
        out.write(body.toByteArray())
        return out.toByteArray()
    }

    /** 替换 JPEG 里的 Exif APP1；没有就插在 SOI 之后。XMP 段不受影响。 */
    fun applyTo(jpeg: ByteArray, m: MetaSnapshot): ByteArray {
        val payload = build(m)
        val seg = ByteArrayOutputStream()
        val len = payload.size + 2
        seg.write(0xFF); seg.write(0xE1)
        seg.write((len shr 8) and 0xFF); seg.write(len and 0xFF)
        seg.write(payload)
        val segBytes = seg.toByteArray()

        if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return jpeg

        var i = 2
        while (i + 3 < jpeg.size) {
            if (jpeg[i] != 0xFF.toByte()) break
            val marker = jpeg[i + 1].toInt() and 0xFF
            if (marker == 0xDA) break
            if (marker == 0xD8 || marker in 0xD0..0xD7) { i += 2; continue }
            val l = ((jpeg[i + 2].toInt() and 0xFF) shl 8) or (jpeg[i + 3].toInt() and 0xFF)
            val end = i + 2 + l
            if (end > jpeg.size) break
            val isExif = marker == 0xE1 && l >= 8 &&
                jpeg[i + 4] == 'E'.code.toByte() && jpeg[i + 5] == 'x'.code.toByte() &&
                jpeg[i + 6] == 'i'.code.toByte() && jpeg[i + 7] == 'f'.code.toByte()
            if (isExif) {
                val out = ByteArrayOutputStream(jpeg.size - (end - i) + segBytes.size)
                out.write(jpeg, 0, i)
                out.write(segBytes)
                out.write(jpeg, end, jpeg.size - end)
                return out.toByteArray()
            }
            i = end
        }

        // 没有 Exif 段：紧跟 SOI 插入
        val out = ByteArrayOutputStream(jpeg.size + segBytes.size)
        out.write(jpeg, 0, 2)
        out.write(segBytes)
        out.write(jpeg, 2, jpeg.size - 2)
        return out.toByteArray()
    }

    private fun comment(m: MetaSnapshot): String {
        val sb = StringBuilder("PhotoTrace ").append(m.recordId)
        sb.append(" az=").append(fmt1(m.azimuthDeg))
        sb.append(" pitch=").append(fmt1(m.pitchDeg))
        sb.append(" roll=").append(fmt1(m.rollDeg))
        m.locationProvider?.let { sb.append(" loc=").append(it) }
        m.hAccuracyM?.let { sb.append(" hAcc=").append(String.format(java.util.Locale.US, "%.0f", it)) }
        if (m.altitudeM == null) sb.append(" alt=NA")
        return sb.toString()
    }

    private fun fmt1(v: Double?) = if (v == null) "NA" else String.format(java.util.Locale.US, "%.2f", v)

    private fun fmt(ms: Long, pattern: String) =
        java.text.SimpleDateFormat(pattern, java.util.Locale.US).format(java.util.Date(ms))

    private fun offsetText(ms: Long): String {
        val off = java.util.TimeZone.getDefault().getOffset(ms) / 60000
        val sign = if (off >= 0) "+" else "-"
        return String.format(java.util.Locale.US, "%s%02d:%02d", sign, Math.abs(off) / 60, Math.abs(off) % 60)
    }
}
