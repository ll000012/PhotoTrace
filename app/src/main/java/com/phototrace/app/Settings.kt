package com.phototrace.app

import android.content.Context

enum class WatermarkTemplate(val label: String) {
    SIMPLE("简洁"), STANDARD("标准"), DETAIL("详细")
}

/** 水印四个落角 */
enum class WmPos(val label: String) {
    BOTTOM_LEFT("左下"), BOTTOM_RIGHT("右下"), TOP_LEFT("左上"), TOP_RIGHT("右上")
}

data class WmConfig(
    val template: WatermarkTemplate = WatermarkTemplate.STANDARD,
    val showLocation: Boolean = true,
    val showAltitude: Boolean = true,
    val showAttitude: Boolean = true,
    val showCamera: Boolean = true,
    val showRecord: Boolean = true,
    val pos: WmPos = WmPos.BOTTOM_LEFT,
    /** 字号/整体缩放，1.0 为设计基准 */
    val scale: Float = 1.0f,
    /** 取景网格线（默认开启，设置里可关） */
    val showGrid: Boolean = true,
    /** 成图画幅："4:3" 原生全幅 / "16:9" 从 4:3 居中裁切 */
    val aspect: String = "4:3"
) {
    companion object {
        private const val P = "phototrace"
        val SCALES = listOf(0.8f to "小", 1.0f to "标准", 1.3f to "大")

        fun load(ctx: Context): WmConfig {
            val sp = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
            return WmConfig(
                template = try {
                    WatermarkTemplate.valueOf(sp.getString("tpl", "STANDARD")!!)
                } catch (_: Exception) { WatermarkTemplate.STANDARD },
                showLocation = sp.getBoolean("showLoc", true),
                showAltitude = sp.getBoolean("showAlt", true),
                showAttitude = sp.getBoolean("showAtt", true),
                showCamera = sp.getBoolean("showCam", true),
                showRecord = sp.getBoolean("showRec", true),
                pos = try {
                    WmPos.valueOf(sp.getString("pos", "BOTTOM_LEFT")!!)
                } catch (_: Exception) { WmPos.BOTTOM_LEFT },
                scale = sp.getFloat("scale", 1.0f).coerceIn(0.8f, 1.3f),
                showGrid = sp.getBoolean("grid", true),
                aspect = sp.getString("aspect", "4:3") ?: "4:3"
            )
        }

        fun save(ctx: Context, c: WmConfig) {
            ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit()
                .putString("tpl", c.template.name)
                .putBoolean("showLoc", c.showLocation)
                .putBoolean("showAlt", c.showAltitude)
                .putBoolean("showAtt", c.showAttitude)
                .putBoolean("showCam", c.showCamera)
                .putBoolean("showRec", c.showRecord)
                .putString("pos", c.pos.name)
                .putFloat("scale", c.scale)
                .putBoolean("grid", c.showGrid)
                .putString("aspect", c.aspect)
                .apply()
        }
    }
}
