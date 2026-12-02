package com.phototrace.app

import android.Manifest
import android.app.AlertDialog
import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.PackageManager
import android.provider.MediaStore
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.view.PreviewView
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var watermarkView: WatermarkView
    private lateinit var statusText: TextView
    private lateinit var shutter: View
    private lateinit var watermarkBtn: TextView
    private lateinit var formatBtn: TextView
    private lateinit var lensBtn: TextView
    private lateinit var camPill: TextView
    private lateinit var aspectChip: TextView
    private lateinit var segView: LinearLayout
    private lateinit var segJpg: TextView
    private lateinit var segPng: TextView
    private lateinit var thumbBtn: ImageView
    private lateinit var zoomRow: LinearLayout
    private var cameraRef: androidx.camera.core.Camera? = null
    private var zoomRatio = 1f
    private val zoomButtons = mutableListOf<Pair<TextView, Float>>()
    private lateinit var rootView: FrameLayout
    private lateinit var contentRoot: LinearLayout
    private lateinit var previewLayer: FrameLayout
    private lateinit var gridView: GridOverlay
    private lateinit var zoomHint: TextView
    private lateinit var captureFlash: View
    private lateinit var zoomBar: View
    private lateinit var portraitBar: LinearLayout
    private lateinit var barRow: FrameLayout
    private lateinit var sideColumn: LinearLayout
    private lateinit var segSlot: FrameLayout
    private lateinit var shutterHost: FrameLayout
    private lateinit var bottomScrim: View
    /** 当前是否竖屏布局，旋转时按它重排而不重建 */
    private var portraitMode = true
    private var forcedLandscape = false
    /** 设备真实变焦范围，档位按它生成 */
    private var minZoom = 1f
    private var maxZoom = 8f

    private val collector by lazy { MetaCollector(this) }
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private var provider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var cameraParams = CameraParams()
    private var watermarkOn = true
    private var pngMode = false
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var busy = false
    private var cfg = WmConfig()

    /** 逻辑相机清单：id -> 显示名，供 ⇄ 循环切换 */
    private data class CamChoice(val id: String, val facing: Int, val label: String)

    private var choices: List<CamChoice> = emptyList()
    private var camIndex = 0
    private var currentCamId = "0"

    private val liveTick = object : Runnable {
        override fun run() {
            refreshPreviewMeta()
            main.postDelayed(this, 800)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 调试用：adb ... --ez landscape true 可强制横屏，便于在竖放的机器上验证横屏布局
        if (intent?.getBooleanExtra("landscape", false) == true) {
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        cfg = WmConfig.load(this)
        android.util.Log.i("PhotoTrace", "onCreate instance=${hashCode()} cam=$currentCamId")
        // 兜底：万一系统重建 Activity，也保持用户当前选中的镜头，不回落默认后置
        savedInstanceState?.let {
            currentCamId = it.getString("camId", "0") ?: "0"
            camIndex = it.getInt("camIndex", 0)
        }
        buildUi()
        collector.start()
        if (hasPermissions()) startCamera() else requestPermissions(
            arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ), 10
        )
    }

    override fun onResume() {
        super.onResume()
        main.post(liveTick)
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(liveTick)
    }

    override fun onDestroy() {
        super.onDestroy()
        collector.stop()
        io.shutdown()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("camId", currentCamId)
        outState.putInt("camIndex", camIndex)
    }

    // ---------------- UI ----------------

    // ---------------- UI ----------------

    private fun buildUi() {
        val portrait = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_PORTRAIT
        portraitMode = portrait

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        rootView = root

        // 内容层：预览 + 控制区。横竖屏切换只改挂载与可见性，不重建、不碰相机
        contentRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        previewLayer = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        previewLayer.addView(previewView, FrameLayout.LayoutParams(-1, -1))

        // 横屏时压暗取景区底部，保证浮在画面上的快门/格式可读；竖屏被黑条挡住不需要
        bottomScrim = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xB8000000.toInt(), 0x00000000)
            )
            visibility = View.GONE
        }
        previewLayer.addView(bottomScrim, FrameLayout.LayoutParams(-1, dp(180), Gravity.BOTTOM))

        gridView = GridOverlay(this)
        previewLayer.addView(gridView, FrameLayout.LayoutParams(-1, -1))
        gridView.visibility = if (cfg.showGrid) View.VISIBLE else View.GONE

        watermarkView = WatermarkView(this).apply { config = cfg }
        previewLayer.addView(watermarkView, FrameLayout.LayoutParams(-1, -1))

        captureFlash = View(this).apply {
            setBackgroundColor(Color.WHITE)
            alpha = 0f
        }
        previewLayer.addView(captureFlash, FrameLayout.LayoutParams(-1, -1))

        previewLayer.addView(buildTopBar(), FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        zoomBar = buildZoomBar()
        previewLayer.addView(
            zoomBar,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(96)
            }
        )

        // 横屏专用落位：格式切换在取景区右下角（竖屏隐藏，控件搬到底栏）
        segSlot = FrameLayout(this).apply { visibility = View.GONE }
        previewLayer.addView(
            segSlot,
            FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.BOTTOM).apply {
                rightMargin = dp(14); bottomMargin = dp(14)
            }
        )

        buildCoreControls()

        row.addView(previewLayer, LinearLayout.LayoutParams(0, -1, 1f))
        sideColumn = buildSideColumn()
        row.addView(sideColumn, LinearLayout.LayoutParams(dp(120), -1))
        contentRoot.addView(row, LinearLayout.LayoutParams(-1, 0, 1f))

        portraitBar = buildPortraitBar()
        contentRoot.addView(portraitBar, LinearLayout.LayoutParams(-1, -2))

        root.addView(contentRoot, FrameLayout.LayoutParams(-1, -1))

        // 快门容器：竖屏用来把快门浮在底栏上方；横屏时快门搬进右侧控制列
        shutterHost = FrameLayout(this).apply { isClickable = false }
        root.addView(shutterHost, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
        applySafeInsets()
        applyLayoutMode(portrait)
        syncButtons()
        updateThumb()
        setupPinchZoom()
    }

    /** 竖屏底栏：上面给快门留位，下面一行放缩略图 / 格式 / 镜头 */
    private fun buildPortraitBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(22), 0, dp(22), dp(10))
        }
        bar.addView(View(this), LinearLayout.LayoutParams(-1, dp(98)))
        barRow = FrameLayout(this)
        bar.addView(barRow, LinearLayout.LayoutParams(-1, dp(50)))
        return bar
    }

    /** 横屏右侧控制列：只放镜头与缩略图，快门固定在屏幕底部中央 */
    private fun buildSideColumn(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(10), dp(14), dp(10), dp(14))
        }
    }

    /** 旋转时只做重排，不重建 Activity、不解绑相机：竖屏快门在底栏中央，横屏跟系统相机一样在右侧竖排居中 */
    private fun applyLayoutMode(portrait: Boolean) {
        portraitMode = portrait
        barRow.removeAllViews()
        sideColumn.removeAllViews()
        segSlot.removeAllViews()
        (shutter.parent as? android.view.ViewGroup)?.removeView(shutter)

        if (portrait) {
            portraitBar.visibility = View.VISIBLE
            sideColumn.visibility = View.GONE
            segSlot.visibility = View.GONE
            bottomScrim.visibility = View.GONE
            barRow.addView(
                thumbBtn,
                FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL)
            )
            barRow.addView(
                segView,
                FrameLayout.LayoutParams(-2, dp(40), Gravity.CENTER)
            )
            barRow.addView(
                lensBtn,
                FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL)
            )
            // 竖屏：快门浮在底栏上方正中（原有位置，不动）
            shutterHost.addView(
                shutter,
                FrameLayout.LayoutParams(dp(86), dp(86), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                    .apply { bottomMargin = dp(66) }
            )
            (zoomBar.layoutParams as? FrameLayout.LayoutParams)?.bottomMargin = dp(96)
            zoomHint.visibility = View.VISIBLE
        } else {
            portraitBar.visibility = View.GONE
            sideColumn.visibility = View.VISIBLE
            segSlot.visibility = View.VISIBLE
            bottomScrim.visibility = View.VISIBLE
            // 横屏：照系统相机的做法——右侧黑色控制列，⇄ 在顶、快门竖向居中、缩略图在底
            sideColumn.addView(lensBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
            sideColumn.addView(vspacer(1f))
            sideColumn.addView(shutter, LinearLayout.LayoutParams(dp(86), dp(86)))
            sideColumn.addView(vspacer(1f))
            sideColumn.addView(thumbBtn, LinearLayout.LayoutParams(dp(46), dp(46)))
            segSlot.addView(segView, FrameLayout.LayoutParams(-2, dp(40)))
            // 横屏：变焦条压在水印块上方，隐藏倍率说明让出高度，避免和中央准星挤在一起
            (zoomBar.layoutParams as? FrameLayout.LayoutParams)?.bottomMargin = dp(112)
            zoomHint.visibility = View.GONE
        }
        contentRoot.requestLayout()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        android.util.Log.i(
            "PhotoTrace",
            "onConfigurationChanged ${if (newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait"} instance=${hashCode()} cam=$currentCamId"
        )
        applySafeInsets()
        applyLayoutMode(newConfig.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT)
    }
    /** 顶部：左「水印 / 镜头」，中间状态，右「设置 / 档案」图标；背景为透明渐变，与预览融合 */
    private fun buildTopBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(12), dp(18))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xD9000000.toInt(), 0x00000000)
            )
            clipToPadding = false
        }

        watermarkBtn = pillToggle("水印") {
            watermarkOn = !watermarkOn
            syncButtons()
        }
        camPill = TextView(this).apply {
            text = "后置"
            textSize = 12f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setSingleLine(true)
            maxLines = 1
            setTextColor(0xFFEDEDED.toInt())
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = pillBg(false)
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        left.addView(watermarkBtn)
        left.addView(space(dp(8)))
        left.addView(camPill)
        left.addView(space(dp(8)))
        aspectChip = TextView(this).apply {
            text = cfg.aspect
            textSize = 11f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setSingleLine(true)
            setTextColor(0xFFEDEDED.toInt())
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = pillBg(false)
            setOnClickListener {
                cfg = cfg.copy(aspect = if (cfg.aspect == "4:3") "16:9" else "4:3")
                WmConfig.save(this@MainActivity, cfg)
                syncButtons()
            }
        }
        left.addView(aspectChip)
        bar.addView(left, LinearLayout.LayoutParams(-2, -2))

        statusText = TextView(this).apply {
            text = "正在初始化相机…"
            textSize = 10f
            setTextColor(0xB3FFFFFF.toInt())
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        // 调试钩子：长按状态文字强制切换横竖屏，便于在平放的机器上验证旋转（不影响正常使用）
        statusText.setOnLongClickListener {
            forcedLandscape = !forcedLandscape
            requestedOrientation = if (forcedLandscape)
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            toast(if (forcedLandscape) "调试：强制横屏" else "调试：强制竖屏")
            true
        }
        bar.addView(statusText, LinearLayout.LayoutParams(0, -2, 1.4f))

        val right = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        right.addView(iconButton("⚙") { showSettings() })
        right.addView(space(dp(8)))
        right.addView(iconButton("▤") { showGallery() })
        bar.addView(right)
        return bar
    }

    /** 变焦条：胶囊 + 倍率说明，档位按设备真实变焦能力生成 */
    private fun buildZoomBar(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        zoomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(17).toFloat()
                setColor(0x4D000000)
            }
        }
        wrap.addView(zoomRow)
        zoomHint = TextView(this).apply {
            textSize = 9f
            setTextColor(0x99FFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, 0)
        }
        wrap.addView(zoomHint)
        rebuildZoomChips()
        return wrap
    }

    /** 只用设备真实支持的倍率：minZoom..maxZoom 之外的档位不出现 */
    private fun rebuildZoomChips() {
        if (!::zoomRow.isInitialized) return
        zoomRow.removeAllViews()
        zoomButtons.clear()
        val presets = sortedSetOf(1f)
        if (minZoom <= 0.5f) presets.add(0.5f)
        if (maxZoom >= 2f) presets.add(2f)
        if (maxZoom >= 5f) presets.add(5f)
        presets.forEach { r ->
            val b = TextView(this).apply {
                text = if (r < 1f) String.format(Locale.US, "%.1fx", r) else "${r.toInt()}x"
                textSize = 11f
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(dp(13), dp(5), dp(13), dp(5))
                setOnClickListener { setZoom(r) }
            }
            zoomButtons += b to r
            zoomRow.addView(b)
        }
        styleZoom()
    }

    private fun setZoom(r: Float) {
        val cam = cameraRef ?: run { toast("相机未就绪"); return }
        val target = r.coerceIn(minZoom, maxZoom)
        zoomRatio = target
        try {
            cam.cameraControl.setZoomRatio(target)
        } catch (e: Throwable) {
            toast("变焦不可用：${e.message}")
            return
        }
        styleZoom()
        zoomButtons.firstOrNull { kotlin.math.abs(it.second - target) < 0.05f }?.first?.let { chip ->
            chip.animate().scaleX(1.12f).scaleY(1.12f).setDuration(90)
                .withEndAction { chip.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }
                .start()
        }
    }

    private fun styleZoom() {
        zoomButtons.forEach { (v, r) ->
            val on = r <= zoomRatio + 0.02f && r >= zoomRatio - 0.02f ||
                (zoomRatio > 1f && r == zoomButtons.map { it.second }.filter { it <= zoomRatio }.maxOrNull())
            v.background = GradientDrawable().apply {
                cornerRadius = dp(13).toFloat()
                setColor(if (on) 0x8C000000.toInt() else Color.TRANSPARENT)
            }
            v.setTextColor(if (on) 0xFFF2C14E.toInt() else 0xE6FFFFFF.toInt())
        }
        if (::zoomHint.isInitialized) {
            zoomHint.text = if (kotlin.math.abs(zoomRatio - 1f) < 0.02f) "1x · 光学"
            else String.format(Locale.US, "%.1fx · 数码", zoomRatio)
        }
    }

    /** 预览双指缩放：直接改 CameraControl.zoomRatio，画面真实变化 */
    private fun setupPinchZoom() {
        val detector = android.view.ScaleGestureDetector(this, object :
            android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                val cam = cameraRef ?: return false
                val target = (zoomRatio * d.scaleFactor).coerceIn(minZoom, maxZoom)
                zoomRatio = target
                try {
                    cam.cameraControl.setZoomRatio(target)
                } catch (_: Throwable) {
                    return false
                }
                styleZoom()
                return true
            }
        })
        previewLayer.setOnTouchListener { _, e ->
            detector.onTouchEvent(e)
            false
        }
    }

    private fun buildCoreControls() {
        shutter = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(dp(4), 0xFFD9D9D9.toInt())
            }
            contentDescription = "快门"
            setOnClickListener {
                it.animate().scaleX(0.88f).scaleY(0.88f).setDuration(80)
                    .withEndAction { it.animate().scaleX(1f).scaleY(1f).setDuration(150).start() }
                    .start()
                takePhoto()
            }
        }
        lensBtn = circleButton("⇄") {
            // 切镜头：预览淡出再淡入，避免硬切
            previewView.animate().alpha(0.35f).setDuration(110).withEndAction {
                previewView.animate().alpha(1f).setDuration(180).start()
            }.start()
            switchLens()
        }
        thumbBtn = buildThumb()
        buildSeg()
    }

    private fun spacer(weight: Float): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, 0, weight)
    }

    /** 竖排里的弹性留白：撑满宽度、只吃高度权重 */
    private fun vspacer(weight: Float): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(-1, 0, weight)
    }
    private fun applySafeInsets() {
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val i = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(i.left, i.top, i.right, i.bottom)
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(rootView)
    }

    // ---- 小控件 ----

    private fun pillBg(active: Boolean) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(20).toFloat()
        setColor(if (active) 0xFFF2C14E.toInt() else 0x59000000)
        setStroke(dp(1), if (active) 0xFFF2C14E.toInt() else 0x33FFFFFF)
    }

    private fun pillToggle(text: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            includeFontPadding = false
            setPadding(dp(14), dp(7), dp(14), dp(7))
            background = pillBg(false)
            setOnClickListener { onClick() }
        }

    private fun circleButton(text: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            includeFontPadding = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x8C1C1C1E.toInt())
                setStroke(dp(1), 0x40FFFFFF)
            }
            setOnClickListener { onClick() }
        }

    private fun iconButton(glyph: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = glyph
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            includeFontPadding = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x59000000)
            }
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
            setOnClickListener { onClick() }
        }

    private fun stylePill(v: TextView, active: Boolean) {
        v.background = pillBg(active)
        v.setTextColor(if (active) Color.BLACK else Color.WHITE)
    }

    private fun pillButton(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(0x33FFFFFF)
                setStroke(dp(1), 0x66FFFFFF)
            }
            setPadding(dp(12), dp(6), dp(12), dp(6))
            minWidth = 0
            minHeight = 0
            setOnClickListener { onClick() }
        }

    /** JPG / PNG 胶囊分段 */
    private fun buildSeg() {
        segView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(0x66000000)
                setStroke(dp(1), 0x33FFFFFF)
            }
        }
        segJpg = segPill("JPG") { if (pngMode) { pngMode = false; syncButtons(); segView.animate().scaleX(1.03f).scaleY(1.03f).setDuration(80).withEndAction { segView.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }.start() } }
        segPng = segPill("PNG") { if (!pngMode) { pngMode = true; syncButtons(); segView.animate().scaleX(1.03f).scaleY(1.03f).setDuration(80).withEndAction { segView.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }.start() } }
        segView.addView(segJpg, LinearLayout.LayoutParams(-2, -1))
        segView.addView(segPng, LinearLayout.LayoutParams(-2, -1))
        styleSeg()
    }

    private fun segPill(text: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 12f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dp(18), 0, dp(18), 0)
            setOnClickListener { onClick() }
        }

    private fun styleSeg() {
        listOf(segJpg to !pngMode, segPng to pngMode).forEach { (v, on) ->
            v.background = GradientDrawable().apply {
                cornerRadius = dp(17).toFloat()
                setColor(if (on) 0xFFF2C14E.toInt() else Color.TRANSPARENT)
            }
            v.setTextColor(if (on) Color.BLACK else 0xE6FFFFFF.toInt())
        }
    }

    /** 缩略图：显示最近一张成图，点开档案 */
    private fun buildThumb(): ImageView = ImageView(this).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFF1C1C1E.toInt())
            setStroke(dp(1), 0x40FFFFFF)
        }
        scaleType = ImageView.ScaleType.CENTER_CROP
        clipToOutline = true
        contentDescription = "档案"
        setOnClickListener { showGallery() }
    }

    private fun updateThumb() {
        if (!::thumbBtn.isInitialized) return
        try {
            val rec = Store.listRecords(this).firstOrNull() ?: return
            val uriStr = rec.optJSONObject("files")?.optString("outputUri").orEmpty()
            if (uriStr.isEmpty()) return
            thumbBtn.setImageBitmap(
                contentResolver.loadThumbnail(Uri.parse(uriStr), Size(dp(120), dp(120)), null)
            )
        } catch (_: Throwable) {
        }
    }

    private fun space(w: Int, weight: Float = 0f) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(w, 1).apply { this.weight = weight }
    }

    private fun syncButtons() {
        watermarkBtn.text = "水印"
        stylePill(watermarkBtn, watermarkOn)
        camPill.text = choices.getOrNull(camIndex)?.label
            ?: if (lensFacing == CameraSelector.LENS_FACING_BACK) "后置" else "前置"
        if (::aspectChip.isInitialized) aspectChip.text = cfg.aspect
        if (::segJpg.isInitialized) styleSeg()
        if (::gridView.isInitialized) {
            gridView.visibility = if (cfg.showGrid) View.VISIBLE else View.GONE
        }
        watermarkView.showWatermark = watermarkOn
        watermarkView.config = cfg
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------------- 设置 ----------------

    private fun showSettings() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }

        box.addView(label("水印模板"))
        val tplRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tplButtons = mutableListOf<Pair<Button, WatermarkTemplate>>()
        WatermarkTemplate.values().forEach { t ->
            val b = pillButton(t.label) {
                cfg = cfg.copy(template = t)
                WmConfig.save(this, cfg)
                tplButtons.forEach { (x, tt) -> styleTemplate(x, cfg.template == tt) }
                refreshPreviewMeta()
            }
            tplButtons.add(b to t)
            tplRow.addView(b)
            tplRow.addView(space(dp(8)))
        }
        tplButtons.forEach { (b, t) -> styleTemplate(b, cfg.template == t) }
        box.addView(tplRow)

        // 水印落角：四个角可选，成图与预览同一套绘制代码
        box.addView(label("水印位置"))
        val posRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val posButtons = mutableListOf<Pair<Button, WmPos>>()
        WmPos.values().forEach { p ->
            val b = pillButton(p.label) {
                cfg = cfg.copy(pos = p)
                WmConfig.save(this, cfg)
                posButtons.forEach { (x, pp) -> styleTemplate(x, cfg.pos == pp) }
                refreshPreviewMeta()
            }
            posButtons.add(b to p)
            posRow.addView(b, LinearLayout.LayoutParams(0, -2, 1f))
            posRow.addView(space(dp(6)))
        }
        posButtons.forEach { (b, p) -> styleTemplate(b, cfg.pos == p) }
        box.addView(posRow)

        // 字号：三档，整体等比缩放
        box.addView(label("水印字号"))
        val sizeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val sizeButtons = mutableListOf<Pair<Button, Float>>()
        WmConfig.SCALES.forEach { (s, name) ->
            val b = pillButton(name) {
                cfg = cfg.copy(scale = s)
                WmConfig.save(this, cfg)
                sizeButtons.forEach { (x, ss) -> styleTemplate(x, cfg.scale == ss) }
                refreshPreviewMeta()
            }
            sizeButtons.add(b to s)
            sizeRow.addView(b)
            sizeRow.addView(space(dp(6)))
        }
        sizeButtons.forEach { (b, s) -> styleTemplate(b, cfg.scale == s) }
        box.addView(sizeRow)

        box.addView(label("显示字段"))
        fun check(title: String, value: Boolean, onChange: (Boolean) -> Unit) {
            val c = CheckBox(this).apply {
                text = title
                isChecked = value
                setTextColor(Color.WHITE)
                textSize = 13f
                setOnCheckedChangeListener { _, v -> onChange(v); WmConfig.save(this@MainActivity, cfg); refreshPreviewMeta() }
            }
            box.addView(c)
        }
        check("经纬度", cfg.showLocation) { cfg = cfg.copy(showLocation = it) }
        check("海拔（缺失时显示原因）", cfg.showAltitude) { cfg = cfg.copy(showAltitude = it) }
        check("方位/俯仰/横滚", cfg.showAttitude) { cfg = cfg.copy(showAttitude = it) }
        check("相机与设备参数（仅详细模板）", cfg.showCamera) { cfg = cfg.copy(showCamera = it) }
        check("记录编号（仅详细模板）", cfg.showRecord) { cfg = cfg.copy(showRecord = it) }

        box.addView(label("取景"))
        check("网格线（三分构图）", cfg.showGrid) {
            cfg = cfg.copy(showGrid = it)
            gridView.visibility = if (it) View.VISIBLE else View.GONE
        }

        box.addView(label("成图画幅（16:9 由 4:3 居中裁切）"))
        val aspRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val aspButtons = mutableListOf<Pair<Button, String>>()
        listOf("4:3", "16:9").forEach { a ->
            val b = pillButton(a) {
                cfg = cfg.copy(aspect = a)
                WmConfig.save(this, cfg)
                aspButtons.forEach { (x, aa) -> styleTemplate(x, cfg.aspect == aa) }
            }
            aspButtons.add(b to a)
            aspRow.addView(b)
            aspRow.addView(space(dp(8)))
        }
        aspButtons.forEach { (b, a) -> styleTemplate(b, cfg.aspect == a) }
        box.addView(aspRow)

        box.addView(label("提示：无论水印是否显示，元数据都会完整写入成图的 EXIF / XMP。"))

        AlertDialog.Builder(this)
            .setTitle("水印设置")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun styleTemplate(b: Button, active: Boolean) {
        b.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(18).toFloat()
            setColor(if (active) 0xFFF2C14E.toInt() else 0x33FFFFFF)
            setStroke(dp(1), if (active) 0xFFF2C14E.toInt() else 0x66FFFFFF)
        }
        b.setTextColor(if (active) Color.BLACK else Color.WHITE)
    }

    private fun label(t: String) = TextView(this).apply {
        text = t
        setTextColor(0x99FFFFFF.toInt())
        textSize = 12f
        setPadding(0, dp(12), 0, dp(4))
    }

    // ---------------- 权限 / 相机 ----------------

    private fun hasPermissions(): Boolean = listOf(
        Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_FINE_LOCATION
    ).all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) startCamera()
        else statusText.text = "相机权限被拒绝，无法拍摄"
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                provider = future.get()
                buildCameraChoices()
                // 等首帧布局完成，PreviewView.viewPort 才可用（ViewPort 决定成图取景范围）
                previewView.post { bindCamera() }
            } catch (e: Exception) {
                statusText.text = "相机初始化失败：${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** 枚举逻辑相机（0/1 为主副摄，2/3 为单色副摄），给 ⇄ 按钮循环用 */
    private fun buildCameraChoices() {
        val p = provider ?: return
        val list = p.availableCameraInfos.mapNotNull { info ->
            val id = try {
                Camera2CameraInfo.from(info).cameraId
            } catch (_: Throwable) { null } ?: return@mapNotNull null
            CamChoice(id, info.lensFacing ?: -1, cameraLabel(id))
        }.sortedBy { it.id.toIntOrNull() ?: 99 }
        if (list.isNotEmpty()) {
            choices = list
            val keep = choices.indexOfFirst { it.id == currentCamId }
            camIndex = if (keep >= 0) keep else choices.indexOfFirst { it.id == "0" }.coerceAtLeast(0)
            currentCamId = choices[camIndex].id
        }
    }

    private fun cameraLabel(id: String): String = when (id) {
        "0" -> "后置"
        "1" -> "前置"
        else -> "副摄$id"
    }

    private fun switchLens() {
        if (choices.isEmpty()) {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) CameraSelector.LENS_FACING_FRONT
            else CameraSelector.LENS_FACING_BACK
        } else {
            camIndex = (camIndex + 1) % choices.size
            currentCamId = choices[camIndex].id
            lensFacing = choices[camIndex].facing
            if (lensFacing != CameraSelector.LENS_FACING_FRONT && lensFacing != CameraSelector.LENS_FACING_BACK) {
                lensFacing = CameraSelector.LENS_FACING_BACK
            }
        }
        syncButtons()
        bindCamera()
    }

    private fun bindCamera() {
        val p = provider ?: return
        // 采集锁 4:3（传感器原生比例），预览用 FILL_CENTER 等比裁切铺满屏幕，不拉伸
        val preview = Preview.Builder()
            .setTargetAspectRatio(androidx.camera.core.AspectRatio.RATIO_4_3)
            .build()
        preview.setSurfaceProvider(previewView.surfaceProvider)

        val builder = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setTargetAspectRatio(androidx.camera.core.AspectRatio.RATIO_4_3)
            .setTargetRotation(previewView.display?.rotation ?: Surface.ROTATION_0)

        Camera2Interop.Extender(builder).setSessionCaptureCallback(object :
            android.hardware.camera2.CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: android.hardware.camera2.CameraCaptureSession,
                request: android.hardware.camera2.CaptureRequest,
                result: TotalCaptureResult
            ) {
                cameraParams = CameraParams(
                    cameraId = currentCamId.ifBlank {
                        if (lensFacing == CameraSelector.LENS_FACING_BACK) "0" else "1"
                    },
                    iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                    exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    fNumber = result.get(CaptureResult.LENS_APERTURE),
                    focalMm = result.get(CaptureResult.LENS_FOCAL_LENGTH),
                    jpegOrientation = result.get(CaptureResult.JPEG_ORIENTATION),
                    sensorTsNs = result.get(CaptureResult.SENSOR_TIMESTAMP),
                    rollingShutterNs = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
                    focusDistance = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                    awbMode = result.get(CaptureResult.CONTROL_AWB_MODE),
                    afState = result.get(CaptureResult.CONTROL_AF_STATE),
                    flashState = result.get(CaptureResult.FLASH_STATE)
                )
            }
        })

        val capture = builder.build()
        imageCapture = capture
        try {
            p.unbindAll()
            val choice = choices.getOrNull(camIndex)
            // 有具体 ID 就按 ID 过滤，才能选中 2/3 号单色副摄；否则退回按前后置选
            val selector = if (choice != null) {
                CameraSelector.Builder().addCameraFilter { infos ->
                    infos.filter { info ->
                        try {
                            Camera2CameraInfo.from(info).cameraId == choice.id
                        } catch (_: Throwable) { false }
                    }
                }.build()
            } else {
                CameraSelector.Builder().requireLensFacing(lensFacing).build()
            }
            val bound = bindUseCases(p, selector, preview, capture)
            cameraRef = bound
            if (bound != null) {
                // 倍率档位只取设备真实能力
                try {
                    bound.cameraInfo.zoomState.value?.let {
                        minZoom = it.minZoomRatio
                        maxZoom = it.maxZoomRatio
                    }
                } catch (_: Throwable) {}
                zoomRatio = zoomRatio.coerceIn(minZoom, maxZoom)
                rebuildZoomChips()
                try {
                    bound.cameraControl.setZoomRatio(zoomRatio)
                } catch (_: Throwable) {}
            }
            statusText.text = if (bound != null) {
                val name = choice?.label ?: if (lensFacing == CameraSelector.LENS_FACING_BACK) "后置" else "前置"
                val extra = if (choice != null && choice.id !in listOf("0", "1")) "（单色）" else ""
                "就绪 · $name$extra"
            } else "相机绑定失败：无可用的 UseCase 组合"
            syncButtons()
        } catch (e: Exception) {
            statusText.text = "绑定失败：${e.message}"
        }
    }

    /**
     * ProcessCameraProvider 的 Kotlin 内部重载会遮蔽公开的 vararg 方法，
     * 这里按签名直接调用公开的那个。
     */
    private fun bindUseCases(p: ProcessCameraProvider, selector: CameraSelector, vararg useCases: UseCase): androidx.camera.core.Camera? {
        val m = p.javaClass.methods.firstOrNull {
            it.name == "bindToLifecycle" && it.parameterCount == 4 && it.parameterTypes[3].isArray
        } ?: p.javaClass.methods.firstOrNull {
            it.name == "bindToLifecycle" && it.parameterCount == 3 && it.parameterTypes[2].isArray
        }
        return try {
            if (m == null) null
            else (if (m.parameterCount == 4) m.invoke(p, this, selector, null, useCases)
            else m.invoke(p, this, selector, useCases)) as? androidx.camera.core.Camera
        } catch (e: Exception) {
            statusText.text = "绑定异常：${e.cause?.message ?: e.message}"
            null
        }
    }

    /** 绑定 UseCaseGroup（带 ViewPort），公开接口同样被内部重载遮蔽，按签名反射 */
    private fun bindGroup(
        p: ProcessCameraProvider,
        selector: CameraSelector,
        group: androidx.camera.core.UseCaseGroup
    ): androidx.camera.core.Camera? {
        val m = p.javaClass.methods.firstOrNull {
            it.name == "bindToLifecycle" && it.parameterCount == 3 &&
                it.parameterTypes[2].name == "androidx.camera.core.UseCaseGroup"
        } ?: return null
        return try {
            m.invoke(p, this, selector, group) as? androidx.camera.core.Camera
        } catch (e: Exception) {
            statusText.text = "绑定异常：${e.cause?.message ?: e.message}"
            null
        }
    }

    // ---------------- 拍摄 ----------------

    private fun refreshPreviewMeta() {
        if (busy) return
        val s = collector.snapshot(System.currentTimeMillis(), cameraParams, 0, 0)
        watermarkView.snapshot = s
    }

    private fun takePhoto() {
        val capture = imageCapture ?: run { toast("相机未就绪"); return }
        if (busy) { toast("正在处理上一张"); return }
        busy = true
        shutter.isEnabled = false
        statusText.text = "拍摄中…"
        // 快门反馈：画面轻微闪一下
        captureFlash.animate().cancel()
        captureFlash.alpha = 0f
        captureFlash.animate().alpha(0.32f).setDuration(60).withEndAction {
            captureFlash.animate().alpha(0f).setDuration(240).start()
        }.start()

        val tmp = File(cacheDir, "shots").apply { mkdirs() }
        val raw = File(tmp, "cap_${System.currentTimeMillis()}.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(raw).build()

        // 拍摄瞬间按当前屏幕方向取景，横竖屏都能拍正
        try {
            capture.targetRotation = previewView.display?.rotation ?: Surface.ROTATION_0
        } catch (_: Throwable) {
        }

        capture.takePicture(options, io, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) = processCapture(raw)
            override fun onError(exception: ImageCaptureException) = finishBusy("拍摄失败：${exception.message}")
        })
    }

    /** 按画幅居中裁切；4:3 若已是原生比例则原样返回 */
    private fun cropToAspect(src: Bitmap, aspect: String): Bitmap {
        val target = when (aspect) {
            "16:9" -> if (src.width >= src.height) 16f / 9f else 9f / 16f
            else -> if (src.width >= src.height) 4f / 3f else 3f / 4f
        }
        val cur = src.width.toFloat() / src.height.toFloat()
        if (kotlin.math.abs(cur - target) < 0.01f) return src
        return if (cur > target) {
            // 太宽：裁左右
            val nw = (src.height * target).toInt().coerceAtMost(src.width)
            val x = ((src.width - nw) / 2).coerceAtLeast(0)
            Bitmap.createBitmap(src, x, 0, nw, src.height)
        } else {
            // 太高：裁上下
            val nh = (src.width / target).toInt().coerceAtMost(src.height)
            val y = ((src.height - nh) / 2).coerceAtLeast(0)
            Bitmap.createBitmap(src, 0, y, src.width, nh)
        }
    }

    private fun processCapture(raw: File) {
        val started = System.currentTimeMillis()
        val takenAt = System.currentTimeMillis()
        val recordId = Store.newRecordId(takenAt)
        try {
            val originalBytes = raw.readBytes()
            val decoded = Store.decode(originalBytes) ?: run { finishBusy("解码失败"); return }
            // 画幅：4:3 保留原生全幅；16:9 从 4:3 居中裁切（不拉伸）
            val bitmap = cropToAspect(decoded, cfg.aspect)
            val w = bitmap.width
            val h = bitmap.height
            val params = cameraParams
            val orientationFallback = params.jpegOrientation ?: when (imageCapture?.targetRotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            var meta = collector.snapshot(takenAt, params.copy(jpegOrientation = orientationFallback), w, h)
                .copy(recordId = recordId)
            meta = meta.copy(
                exifIso = params.iso,
                exifExposure = params.exposureNs?.let { n ->
                    if (n >= 1_000_000_000) String.format(Locale.US, "%.2f", n / 1e9)
                    else "1/${Math.round(1e9 / n)}"
                }
            )

            val originalName = "${recordId}_original.jpg"
            val originalUri = Store.saveImage(this, originalBytes, originalName, "image/jpeg", Store.SUB_ORIGINAL)

            val outBitmap: Bitmap = if (watermarkOn) {
                val mutable = bitmap.copy(Bitmap.Config.ARGB_8888, true)
                Watermark.draw(Canvas(mutable), w, h, meta, cfg)
                mutable
            } else bitmap

            val fmt = if (pngMode) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val ext = if (pngMode) "png" else "jpg"
            val mime = if (pngMode) "image/png" else "image/jpeg"
            val baseBytes = Store.encode(outBitmap, fmt)

            val app1 = Store.extractApp1(originalBytes)
            val app1Path = Store.writeApp1Backup(this, recordId, app1)
            val app1Sha = app1?.let { Store.sha256(it) }

            var finalBytes = baseBytes
            var exifOk = false
            var xmpOk = false
            val xmpJson = Store.metaJson(meta).toString()
            if (!pngMode) {
                try {
                    finalBytes = App1Writer.applyTo(baseBytes, meta)
                    exifOk = true
                } catch (_: Exception) {}
                try {
                    finalBytes = Xmp.insert(finalBytes, xmpJson)
                    xmpOk = Xmp.hasXmp(finalBytes)
                } catch (_: Exception) {}
            } else {
                try {
                    finalBytes = PngMeta.insert(finalBytes, xmpJson)
                    xmpOk = PngMeta.hasXmp(finalBytes)
                } catch (_: Exception) {}
            }

            val outName = "${recordId}.$ext"
            val outUri = Store.saveImage(this, finalBytes, outName, mime, Store.SUB_OUT)

            val sidecar = Store.metaJson(meta).apply {
                put("files", JSONObject().apply {
                    put("originalName", originalName)
                    put("originalUri", originalUri?.toString() ?: JSONObject.NULL)
                    put("outputName", outName)
                    put("outputUri", outUri?.toString() ?: JSONObject.NULL)
                    put("outputFormat", ext.uppercase(Locale.US))
                    put("originalBytes", originalBytes.size)
                    put("outputBytes", finalBytes.size)
                    put("watermarkBurned", watermarkOn)
                    put("watermarkTemplate", cfg.template.name)
                })
                put("integrity", JSONObject().apply {
                    put("originalSha256", Store.sha256(originalBytes))
                    put("outputSha256", Store.sha256(finalBytes))
                    put("originalApp1Bytes", app1?.size ?: 0)
                    put("originalApp1Sha256", app1Sha ?: JSONObject.NULL)
                    put("originalApp1Backup", app1Path ?: JSONObject.NULL)
                    put("pixelDataRewritten", false)
                    put("exifWriter", "App1Writer/self-built")
                })
                put("metadata", JSONObject().apply {
                    put("exifWritten", exifOk)
                    put("xmpWritten", xmpOk)
                    put("note", if (pngMode) "PNG 无 EXIF；完整元数据写在 iTXt(XMP)"
                    else if (!exifOk) "EXIF 写入失败，元数据仅存在 XMP" else "")
                })
            }
            Store.addRecord(this, sidecar)

            bitmap.recycle()
            if (outBitmap !== bitmap) outBitmap.recycle()
            raw.delete()

            val cost = System.currentTimeMillis() - started
            finishBusy("已保存 $recordId · ${if (pngMode) "PNG" else "JPG"} ${finalBytes.size / 1024} KB · 原图 ${originalBytes.size / 1024} KB · 耗时 $cost ms")
        } catch (e: Exception) {
            finishBusy("处理失败：${e.message}")
        }
    }

    private fun finishBusy(msg: String) {
        main.post {
            busy = false
            shutter.isEnabled = true
            statusText.text = msg
            refreshPreviewMeta()
            updateThumb()
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---------------- 档案 ----------------

    private fun showGallery() {
        val records = Store.listRecords(this)
        if (records.isEmpty()) { toast("还没有拍摄记录"); return }
        val grid = GridView(this).apply {
            numColumns = 3
            horizontalSpacing = dp(6)
            verticalSpacing = dp(6)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            adapter = RecordAdapter(records)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("档案（${records.size}）")
            .setView(grid)
            .setNeutralButton("导出全部") { _, _ -> exportAll(records) }
            .setNegativeButton("关闭", null)
            .create()
        grid.setOnItemClickListener { _, _, position, _ -> showDetail(records[position]) }
        grid.setOnItemLongClickListener { _, _, position, _ ->
            confirmDelete(records[position]) { dialog.dismiss(); showGallery() }
            true
        }
        dialog.show()
    }

    /**
     * 导出全部记录到「下载/PhotoTraceExport/<时间戳>/」：
     * 1.0.0 起只导出成图本身（EXIF/XMP 都写在图里），不再附带任何 JSON。
     * 走 MediaStore.Downloads 写入，Android 10 分区存储下无需额外权限。
     */
    private fun exportAll(records: List<JSONObject>) {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(java.util.Date())
        val rel = "Download/PhotoTraceExport/$stamp/"
        statusText.text = "导出中…"
        io.execute {
            var ok = 0
            var fail = 0
            records.forEach { r ->
                try {
                    val files = r.optJSONObject("files")
                    val uriStr = files?.optString("outputUri").orEmpty()
                    val id = r.optString("recordId")
                    if (uriStr.isEmpty() || id.isEmpty()) { fail++; return@forEach }

                    val isPng = uriStr.contains(".png", true)
                    val name = if (isPng) "$id.png" else "$id.jpg"
                    val mime = if (isPng) "image/png" else "image/jpeg"

                    val outUri = contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, name)
                            put(MediaStore.Downloads.MIME_TYPE, mime)
                            put(MediaStore.Downloads.RELATIVE_PATH, rel)
                        }
                    ) ?: throw IllegalStateException("无法创建导出文件")
                    contentResolver.openInputStream(Uri.parse(uriStr)).use { input ->
                        contentResolver.openOutputStream(outUri).use { out ->
                            requireNotNull(input) { "读不到成图" }
                            input.copyTo(requireNotNull(out))
                        }
                    }
                    ok++
                } catch (_: Exception) {
                    fail++
                }
            }
            main.post {
                statusText.text = "已导出 $ok 张（失败 $fail）→ 下载/PhotoTraceExport/$stamp"
                toast("导出完成：$ok 张，位置 下载/PhotoTraceExport/$stamp")
            }
        }
    }

    private inner class RecordAdapter(val items: List<JSONObject>) : BaseAdapter() {        override fun getCount() = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val iv = (convertView as? ImageView) ?: ImageView(this@MainActivity).apply {
                layoutParams = ViewGroup.LayoutParams(-1, dp(120))
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0x33000000)
            }
            val files = items[position].optJSONObject("files")
            val uriStr = files?.optString("outputUri").orEmpty()
            iv.setImageDrawable(null)
            if (uriStr.isNotEmpty()) {
                try {
                    val uri = Uri.parse(uriStr)
                    iv.setImageBitmap(contentResolver.loadThumbnail(uri, Size(dp(160), dp(160)), null))
                } catch (_: Exception) {}
            }
            return iv
        }
    }

    private fun confirmDelete(r: JSONObject, onDone: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("删除这条记录？")
            .setMessage("会同时删除原图、成图与 APP1 备份，不可恢复。")
            .setPositiveButton("删除") { _, _ ->
                deleteRecord(r)
                toast("已删除")
                main.postDelayed({ onDone() }, 200)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteRecord(r: JSONObject) {
        val files = r.optJSONObject("files")
        for (k in listOf("outputUri", "originalUri")) {
            val s = files?.optString(k).orEmpty()
            if (s.isNotEmpty()) {
                try { contentResolver.delete(Uri.parse(s), null, null) } catch (_: Exception) {}
            }
        }
        val id = r.optString("recordId")
        Store.removeRecord(this, id)
        File(Store.app1Dir(this), "$id.app1").delete()
    }

    private fun showDetail(r: JSONObject) {
        val scroll = ScrollView(this)
        val tv = TextView(this).apply {
            text = r.toString(2)
            setTextColor(0xFFEDEDED.toInt())
            textSize = 10f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTextIsSelectable(true)
        }
        scroll.addView(tv)
        AlertDialog.Builder(this).setTitle("记录详情").setView(scroll).setNegativeButton("关闭", null).show()
    }
}


/** 取景网格，纯装饰，不影响出图（1.0.0 起去掉中央准星） */
class GridOverlay(ctx: android.content.Context) : View(ctx) {

    private val line = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF
        strokeWidth = 2f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        for (i in 1..2) {
            canvas.drawLine(w * i / 3f, 0f, w * i / 3f, h, line)
            canvas.drawLine(0f, h * i / 3f, w, h * i / 3f, line)
        }
    }
}

/** 固定 4:3 画幅的预览容器：按可用空间等比缩放并居中，绝不拉伸画面 */
class AspectBox(ctx: android.content.Context) : FrameLayout(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availW = android.view.View.MeasureSpec.getSize(widthMeasureSpec)
        val availH = android.view.View.MeasureSpec.getSize(heightMeasureSpec)
        val portrait = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_PORTRAIT
        val target = if (portrait) 3f / 4f else 4f / 3f   // 宽 / 高
        var w = availW
        var h = (w / target).toInt()
        if (h > availH) {
            h = availH
            w = (h * target).toInt()
        }
        setMeasuredDimension(w, h)
        measureChildren(
            android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)
        )
    }
}
