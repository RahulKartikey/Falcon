package dev.falcon.app

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun Context.dp(value: Float): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
        .roundToInt()

internal fun Context.dpF(value: Float): Float =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

class PillProgressBarView(
    context: Context,
    private var trackColor: Int,
    private var activeColor: Int,
    trackHeightDp: Float = 10.5f
) : View(context) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = trackColor }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = activeColor }

    private val trackRect = RectF()
    private val fillRect = RectF()
    private val clipPath = Path()

    private val glideInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private var glideAnimator: ValueAnimator? = null
    private var sweepAnimator: ValueAnimator? = null

    private val baseTrackH = context.dpF(trackHeightDp)
    private var displayFraction = 0f
    private var targetFraction = 0f
    private var indeterminate = false
    private var sweepPhase = 0f

    fun setActiveColor(color: Int) {
        if (activeColor == color) return
        activeColor = color
        fillPaint.color = color
        invalidate()
    }

    fun setProgress(percent: Float, animate: Boolean = true) {
        if (percent < 0f) {
            startIndeterminate()
            return
        }
        stopIndeterminate()
        val next = (percent / 100f).coerceIn(0f, 1f)
        if (abs(next - targetFraction) < 0.001f && !animate) return
        targetFraction = next

        glideAnimator?.cancel()
        if (animate && isAttachedToWindow && abs(next - displayFraction) > 0.004f) {
            glideAnimator = ValueAnimator.ofFloat(displayFraction, next).apply {
                duration = 180L
                interpolator = glideInterpolator
                addUpdateListener { anim ->
                    displayFraction = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            displayFraction = next
            invalidate()
        }
    }

    private fun startIndeterminate() {
        if (indeterminate) return
        indeterminate = true
        glideAnimator?.cancel()
        if (sweepAnimator == null) {
            sweepAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1150L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    sweepPhase = anim.animatedValue as Float
                    invalidate()
                }
            }
        }
        if (isAttachedToWindow && sweepAnimator?.isStarted != true) {
            sweepAnimator?.start()
        }
        invalidate()
    }

    private fun stopIndeterminate() {
        if (!indeterminate) return
        indeterminate = false
        sweepAnimator?.cancel()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (indeterminate && sweepAnimator?.isStarted != true) sweepAnimator?.start()
    }

    override fun onDetachedFromWindow() {
        glideAnimator?.cancel()
        sweepAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val th = baseTrackH.coerceAtMost(h.toFloat())
        val top = (h - th) * 0.5f
        val left = paddingLeft.toFloat()
        val right = (w - paddingRight).toFloat().coerceAtLeast(left + 1f)
        trackRect.set(left, top, right, top + th)
        clipPath.rewind()
        val r = th * 0.5f
        clipPath.addRoundRect(trackRect, r, r, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        val th = trackRect.height()
        if (th <= 0f || trackRect.width() <= 0f) return
        val r = th * 0.5f

        canvas.drawRoundRect(trackRect, r, r, trackPaint)

        if (indeterminate) {
            val totalW = trackRect.width()
            val segW = (totalW * 0.34f).coerceAtLeast(th * 1.4f)
            val travel = totalW + segW
            val left = trackRect.left - segW + travel * sweepPhase
            val right = left + segW
            val saveCount = canvas.save()
            canvas.clipPath(clipPath)
            fillRect.set(left, trackRect.top, right, trackRect.bottom)
            canvas.drawRoundRect(fillRect, r, r, fillPaint)
            canvas.restoreToCount(saveCount)
            return
        }

        val fillW = trackRect.width() * displayFraction.coerceIn(0f, 1f)
        if (fillW > 0.5f) {
            val fillRight = trackRect.left + fillW
            if (fillW >= th) {
                fillRect.set(trackRect.left, trackRect.top, fillRight, trackRect.bottom)
                canvas.drawRoundRect(fillRect, r, r, fillPaint)
            } else {
                val saveCount = canvas.save()
                canvas.clipPath(clipPath)
                fillRect.set(trackRect.left - r, trackRect.top, fillRight, trackRect.bottom)
                canvas.drawRoundRect(fillRect, r, r, fillPaint)
                canvas.restoreToCount(saveCount)
            }
        }
    }
}

object ThumbLoader {
    private val cache = object : LruCache<String, Bitmap>(32) {}
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fl-thumb-ui").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    fun load(path: String?, imageView: ImageView, onResult: (Boolean) -> Unit = {}) {
        imageView.tag = path
        if (path.isNullOrBlank()) {
            imageView.setImageBitmap(null)
            onResult(false)
            return
        }
        val cached = cache.get(path)
        if (cached != null && !cached.isRecycled) {
            imageView.setImageBitmap(cached)
            onResult(true)
            return
        }
        executor.execute {
            val bmp = try {
                val f = File(path)
                if (f.exists() && f.length() > 0) BitmapFactory.decodeFile(path) else null
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) cache.put(path, bmp)
            mainHandler.post {
                if (imageView.tag == path) {
                    imageView.setImageBitmap(bmp)
                    onResult(bmp != null)
                }
            }
        }
    }
}

object UiKit {

    @Suppress("DEPRECATION")
    fun configureSystemBars(window: Window, palette: ThemePalette, translucent: Boolean = false) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val barColor = if (translucent) Color.TRANSPARENT else palette.pageBg
        window.statusBarColor = barColor
        window.navigationBarColor = barColor
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ic = try {
                window.decorView
                window.insetsController
            } catch (_: Throwable) {
                null
            }
            if (ic != null) {
                val lightFlag =
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                if (!palette.isDark && !translucent) {
                    ic.setSystemBarsAppearance(lightFlag, lightFlag)
                } else {
                    ic.setSystemBarsAppearance(0, lightFlag)
                }
                return
            }
        }
        var flags = window.decorView.systemUiVisibility
        if (!palette.isDark && !translucent) {
            flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
        } else {
            flags = flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                flags = flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            }
        }
        window.decorView.systemUiVisibility = flags
    }

    fun applyRoundedClip(view: View, radiusDp: Float) {
        val radiusPx = view.context.dpF(radiusDp)
        view.clipToOutline = true
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, radiusPx)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attachPressScale(view: View, pressedScale: Float = 0.96f) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN ->
                    v.animate().scaleX(pressedScale).scaleY(pressedScale).setDuration(90L).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
            }
            false
        }
    }

    fun makeCard(context: Context, palette: ThemePalette, padVertical: Float = 12f): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = context.dpF(18f)
                setColor(palette.cardBg)
                setStroke(context.dp(1f).coerceAtLeast(1), palette.cardBorder)
            }
            setPadding(context.dp(15f), context.dp(padVertical), context.dp(15f), context.dp(padVertical))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = context.dp(10f)
            }
        }
    }

    fun pillBg(context: Context, color: Int, cornerDp: Float = 999f): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dpF(cornerDp)
            setColor(color)
        }
    }

    fun accentButtonBg(
        context: Context,
        palette: ThemePalette,
        cornerDp: Float = 13f
    ): GradientDrawable {
        val colors = if (palette.isDark) {
            intArrayOf(Color.parseColor("#38BDF8"), Color.parseColor("#22D3EE"))
        } else {
            intArrayOf(Color.parseColor("#0284C7"), Color.parseColor("#0369A1"))
        }
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dpF(cornerDp)
        }
    }

    fun borderedRoundedBg(
        context: Context,
        fillColor: Int,
        borderColor: Int,
        cornerDp: Float = 12f
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dpF(cornerDp)
            setColor(fillColor)
            setStroke(context.dp(1f).coerceAtLeast(1), borderColor)
        }
    }

    fun createStyledSwitch(context: Context, palette: ThemePalette): Switch {
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        val thumbColors = intArrayOf(
            Color.WHITE,
            if (palette.isDark) Color.parseColor("#CBD5E1") else Color.WHITE
        )
        val trackColors = intArrayOf(palette.accent, palette.trackBg)
        return Switch(context).apply {
            thumbTintList = ColorStateList(states, thumbColors)
            trackTintList = ColorStateList(states, trackColors)
        }
    }

    fun makeSegmentedControl(
        context: Context,
        palette: ThemePalette,
        options: List<String>,
        isSelected: (Int) -> Boolean,
        onSelect: (Int) -> Unit,
        registry: MutableList<() -> Unit>
    ): LinearLayout {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = context.dpF(10.5f)
                setColor(palette.segmentBg)
            }
            val p = context.dp(3f)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                context.dp(34f)
            )
        }
        options.forEachIndexed { idx, label ->
            val itemPill = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = context.dpF(8f)
                setColor(palette.segmentSelectedBg)
                if (palette.isDark) {
                    setStroke(context.dp(0.8f).coerceAtLeast(1), Color.parseColor("#32456A"))
                }
            }
            val tv = TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 1
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (options.size >= 4) 11.8f else 12.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                setOnClickListener {
                    Haptics.perform(context, Haptics.Kind.TICK)
                    onSelect(idx)
                }
            }
            var wasActive: Boolean? = null
            val updater = {
                val active = isSelected(idx)
                if (wasActive != active) {
                    wasActive = active
                    tv.setTextColor(if (active) palette.textPrimary else palette.textSecondary)
                    tv.background = if (active) itemPill else null
                    tv.elevation = if (active && !palette.isDark) context.dpF(1.5f) else 0f
                }
            }
            registry.add(updater)
            bar.addView(tv)
        }
        return bar
    }

    fun makeDivider(
        context: Context,
        palette: ThemePalette,
        topMargin: Float = 0f,
        bottomMargin: Float = 0f
    ): View {
        return View(context).apply {
            setBackgroundColor(palette.divider)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                context.dp(0.8f).coerceAtLeast(1)
            ).apply {
                this.topMargin = context.dp(topMargin)
                this.bottomMargin = context.dp(bottomMargin)
            }
        }
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format("%.2f GB", gb)
            mb >= 1.0 -> String.format("%.1f MB", mb)
            else -> String.format("%.0f KB", kb.coerceAtLeast(1.0))
        }
    }

    fun formatDuration(seconds: Long): String {
        if (seconds <= 0L) return ""
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    fun formatRelativeTime(timestampMs: Long): String {
        if (timestampMs <= 0L) return ""
        val diff = (System.currentTimeMillis() - timestampMs).coerceAtLeast(0L)
        val mins = diff / 60_000L
        val hours = mins / 60L
        val days = hours / 24L
        return when {
            mins < 1 -> "Just now"
            mins < 60 -> "${mins}m ago"
            hours < 24 -> "${hours}h ago"
            days < 7 -> "${days}d ago"
            else -> "${days / 7}w ago"
        }
    }
}
