package com.phototrace.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/**
 * 水印版式：左下角信息面板。
 * 同一套绘制代码同时用于「实时预览」和「成图烘焙」，保证所见即所得。
 * 所有尺寸按画布宽度等比缩放，12MP 成图与手机预览的比例一致。
 */
object Watermark {

    private const val DESIGN_W = 1080f

    private class Line(val text: String, val sizeSp: Float, val bold: Boolean, val color: Int)

    private fun buildLines(m: MetaSnapshot, cfg: WmConfig): List<Line> {
        val out = mutableListOf<Line>()
        val tpl = cfg.template
        out.add(Line(m.timeText(), 40f, true, Color.WHITE))

        if (cfg.showLocation) out.add(Line(m.coordText(), 24f, false, Color.WHITE))
        if (cfg.showAltitude && tpl != WatermarkTemplate.SIMPLE) {
            out.add(Line(m.altitudeText(), 24f, false, if (m.altitudeM == null) 0xFFFFB4A0.toInt() else Color.WHITE))
        }
        if (cfg.showAttitude && tpl != WatermarkTemplate.SIMPLE) {
            out.add(Line(m.attitudeText(), 22f, false, 0xFFEDEDED.toInt()))
        }
        if (cfg.showCamera && tpl == WatermarkTemplate.DETAIL) {
            out.add(Line(m.cameraText(), 22f, false, 0xFFEDEDED.toInt()))
        }
        if (cfg.showRecord && tpl == WatermarkTemplate.DETAIL) {
            val rec = if (m.recordId.isBlank()) "PhotoTrace" else "PhotoTrace · ${m.recordId}"
            out.add(Line(rec, 17f, false, 0xFFF2C14E.toInt()))
        }
        return out
    }

    fun draw(canvas: Canvas, width: Int, height: Int, m: MetaSnapshot, cfg: WmConfig) {
        val unit = width / DESIGN_W * cfg.scale
        val margin = 36f * unit
        val padH = 26f * unit
        val padV = 20f * unit
        val gap = 8f * unit

        val lines = buildLines(m, cfg)
        val paints = lines.map {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = it.color
                textSize = it.sizeSp * unit
                typeface = if (it.bold) Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                else Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            }
        }

        val textW = lines.indices.maxOf { paints[it].measureText(lines[it].text) }
        val blockW = minOf(textW + padH * 2 + 6f * unit, width - margin * 2)
        var blockH = padV * 2
        lines.indices.forEach { blockH += paints[it].textSize + gap }

        val rightSide = cfg.pos == WmPos.BOTTOM_RIGHT || cfg.pos == WmPos.TOP_RIGHT
        val topSide = cfg.pos == WmPos.TOP_LEFT || cfg.pos == WmPos.TOP_RIGHT
        val left = if (rightSide) width - margin - blockW else margin
        val top = if (topSide) margin else height - margin - blockH
        val bottom = top + blockH

        val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xA6000000.toInt() }
        canvas.drawRoundRect(RectF(left, top, left + blockW, bottom), 10f * unit, 10f * unit, panel)
        val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF2C14E.toInt() }
        canvas.drawRoundRect(RectF(left, top, left + 5f * unit, bottom), 3f * unit, 3f * unit, bar)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1f, 1.2f * unit)
            color = 0x33FFFFFF
        }
        canvas.drawRoundRect(RectF(left, top, left + blockW, bottom), 10f * unit, 10f * unit, stroke)

        var y = top + padV
        lines.indices.forEach { i ->
            val p = paints[i]
            y += p.textSize
            var text = lines[i].text
            if (p.measureText(text) > blockW - padH * 2 - 6f * unit) {
                while (text.length > 4 && p.measureText("$text…") > blockW - padH * 2 - 6f * unit) {
                    text = text.substring(0, text.length - 1)
                }
                text = "$text…"
            }
            canvas.drawText(text, left + padH + 3f * unit, y, p)
            y += gap
        }
    }
}

/** 预览用的水印层。 */
class WatermarkView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null
) : View(ctx, attrs) {

    var snapshot: MetaSnapshot? = null
        set(value) { field = value; invalidate() }

    var config: WmConfig = WmConfig()
        set(value) { field = value; invalidate() }

    var showWatermark: Boolean = true
        set(value) { field = value; invalidate() }

    /** 底部控制条高度：水印要落在控制条上方，横竖屏都不会压住按钮 */
    var bottomInset: Int = 0
        set(value) {
            if (field != value) { field = value; invalidate() }
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!showWatermark) return
        val s = snapshot ?: return
        val usableH = (height - bottomInset).coerceAtLeast(1)
        Watermark.draw(canvas, width, usableH, s, config)
    }
}
