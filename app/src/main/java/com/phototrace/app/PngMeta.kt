package com.phototrace.app

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/**
 * PNG 没有 EXIF，XMP 规范把它放在 iTXt 块（keyword = "XML:com.adobe.xmp"）里。
 * 这里只插入元数据块，IDAT 图像数据原样保留。
 */
object PngMeta {

    private val SIG = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )

    fun insert(png: ByteArray, xmp: String): ByteArray {
        if (png.size < 33 || !png.copyOfRange(0, 8).contentEquals(SIG)) return png
        // IHDR 结束位置：8(sig) + 4(len) + 4(type) + 13(data) + 4(crc) = 33
        val insertAt = 33
        val out = ByteArrayOutputStream(png.size + xmp.length + 128)
        out.write(png, 0, insertAt)
        writeChunk(out, "iTXt", itxtData("XML:com.adobe.xmp", xmp))
        writeChunk(out, "tEXt", textData("Software", "PhotoTrace 0.2.0"))
        writeChunk(out, "tEXt", textData("Comment", "PhotoTrace geotagged record, metadata in XMP"))
        out.write(png, insertAt, png.size - insertAt)
        return out.toByteArray()
    }

    fun hasXmp(png: ByteArray): Boolean {
        val head = String(png, 0, minOf(png.size, 65536), Charsets.ISO_8859_1)
        return head.contains("XML:com.adobe.xmp")
    }

    private fun itxtData(keyword: String, text: String): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(keyword.toByteArray(Charsets.US_ASCII))
        o.write(0)              // null separator
        o.write(0)              // compression flag: uncompressed
        o.write(0)              // compression method
        o.write(0)              // empty language tag + null
        o.write(0)              // empty translated keyword + null
        o.write(text.toByteArray(Charsets.UTF_8))
        return o.toByteArray()
    }

    private fun textData(keyword: String, text: String): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(keyword.toByteArray(Charsets.ISO_8859_1))
        o.write(0)
        o.write(text.toByteArray(Charsets.ISO_8859_1))
        return o.toByteArray()
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        writeInt(out, data.size)
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        writeInt(out, crc.value.toInt())
    }

    private fun writeInt(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }
}
