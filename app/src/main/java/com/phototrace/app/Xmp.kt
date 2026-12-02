package com.phototrace.app

import java.io.ByteArrayOutputStream

/**
 * 往 JPEG 里插入 / 替换 XMP APP1 段。
 * 插入点固定在上一个 APP1(Exif) 之后、SOS 之前，SOS 之后的图像数据原样拷贝，像素比特不变。
 */
object Xmp {

    private val NS = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)

    private fun xmpPacket(json: String): String {
        val esc = json.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        return """
<?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
    xmlns:phototrace="https://phototrace.app/ns/1.0/"
    xmlns:tiff="http://ns.adobe.com/tiff/1.0/"
    xmlns:exif="http://ns.adobe.com/exif/1.0/"
    xmlns:xmp="http://ns.adobe.com/xap/1.0/">
   <phototrace:record>$esc</phototrace:record>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>
""".trimIndent()
    }

    /** 返回插入 XMP 后的新字节数组；失败时原样返回。 */
    fun insert(jpeg: ByteArray, json: String): ByteArray {
        if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return jpeg
        val packet = xmpPacket(json).toByteArray(Charsets.UTF_8)
        val segLen = 2 + NS.size + packet.size
        if (segLen > 0xFFFF) return jpeg

        var insertAt = 2
        var i = 2
        while (i + 3 < jpeg.size) {
            if (jpeg[i] != 0xFF.toByte()) break
            val marker = jpeg[i + 1].toInt() and 0xFF
            if (marker == 0xDA) break                       // SOS
            if (marker == 0xD8 || (marker in 0xD0..0xD7)) { i += 2; continue }
            val len = ((jpeg[i + 2].toInt() and 0xFF) shl 8) or (jpeg[i + 3].toInt() and 0xFF)
            if (len < 2) break
            val end = i + 2 + len
            if (end > jpeg.size) break
            val isXmp = marker == 0xE1 && len > NS.size + 2 &&
                NS.indices.all { k -> jpeg[i + 4 + k] == NS[k] }
            val isExif = marker == 0xE1 && len >= 8 &&
                jpeg[i + 4] == 'E'.code.toByte() && jpeg[i + 5] == 'x'.code.toByte() &&
                jpeg[i + 6] == 'i'.code.toByte() && jpeg[i + 7] == 'f'.code.toByte()
            if (isXmp) {
                // 已存在：整段替换，避免重复
                val out = ByteArrayOutputStream(jpeg.size + segLen)
                out.write(jpeg, 0, i)
                writeSeg(out, packet)
                out.write(jpeg, end, jpeg.size - end)
                return out.toByteArray()
            }
            if (isExif) insertAt = end
            i = end
        }

        val out = ByteArrayOutputStream(jpeg.size + segLen + 4)
        out.write(jpeg, 0, insertAt)
        writeSeg(out, packet)
        out.write(jpeg, insertAt, jpeg.size - insertAt)
        return out.toByteArray()
    }

    private fun writeSeg(out: ByteArrayOutputStream, packet: ByteArray) {
        val len = 2 + NS.size + packet.size
        out.write(0xFF); out.write(0xE1)
        out.write((len shr 8) and 0xFF); out.write(len and 0xFF)
        out.write(NS)
        out.write(packet)
    }

    fun hasXmp(jpeg: ByteArray): Boolean {
        val head = String(jpeg, 0, minOf(jpeg.size, 65536), Charsets.ISO_8859_1)
        return head.contains("ns.adobe.com/xap")
    }
}
