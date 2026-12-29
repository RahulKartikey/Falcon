package dev.falcon.app

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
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
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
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

data class SheetAction(
    val label: String,
    val iconRes: Int,
    val subtitle: String? = null,
    val destructive: Boolean = false,
    val onClick: () -> Unit
)

object ThumbLoader {
    private val maxCacheBytes = minOf(
        24 * 1024 * 1024,
        (Runtime.getRuntime().maxMemory() / 8L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    ).coerceAtLeast(4 * 1024 * 1024)

    private val cache = object : LruCache<String, Bitmap>(maxCacheBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fl-thumb-ui").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    fun load(
        path: String?,
        imageView: ImageView,
        maxDimPx: Int = 360,
        onResult: (Boolean) -> Unit = {}
    ) {
        val safeMaxDim = maxDimPx.coerceAtLeast(64)
        if (path.isNullOrBlank()) {
            imageView.tag = null
            imageView.setImageBitmap(null)
            onResult(false)
            return
        }
        val cacheKey = "$path#$safeMaxDim"
        imageView.tag = cacheKey
        val cached = cache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            imageView.setImageBitmap(cached)
            onResult(true)
            return
        }
        executor.execute {
            val bmp = cache.get(cacheKey)?.takeUnless { it.isRecycled } ?: try {
                val f = File(path)
                if (f.exists() && f.length() > 0) decodeSampled(path, safeMaxDim) else null
            } catch (_: Throwable) {
                null
            }
            if (bmp != null) cache.put(cacheKey, bmp)
            mainHandler.post {
                if (imageView.tag == cacheKey) {
                    imageView.setImageBitmap(bmp)
                    onResult(bmp != null)
                }
            }
        }
    }

    private fun decodeSampled(path: String, maxDimPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
        var inSampleSize = 1
        while (maxSide / inSampleSize > maxDimPx * 1.5f) {
            inSampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply { this.inSampleSize = inSampleSize }
        return BitmapFactory.decodeFile(path, opts)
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

    fun makeRippleRoundedBg(
        context: Context,
        fillColor: Int,
        rippleColor: Int,
        cornerDp: Float = 13f,
        strokeColor: Int? = null
    ): RippleDrawable {
        val content = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dpF(cornerDp)
            setColor(fillColor)
            if (strokeColor != null) {
                setStroke(context.dp(1f).coerceAtLeast(1), strokeColor)
            }
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dpF(cornerDp)
            setColor(Color.WHITE)
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    @SuppressLint("ClickableViewAccessibility")
    @Suppress("DEPRECATION")
    fun showBottomSheet(
        context: Context,
        palette: ThemePalette,
        title: String? = null,
        subtitle: String? = null,
        thumbPath: String? = null,
        fallbackIconRes: Int? = null,
        fallbackIconDestructive: Boolean = false,
        actions: List<SheetAction> = emptyList(),
        customContent: View? = null,
        primaryLabel: String? = null,
        primaryDestructive: Boolean = false,
        onPrimary: (() -> Unit)? = null,
        secondaryLabel: String? = null,
        onSecondary: (() -> Unit)? = null
    ): Dialog {
        val sheetInterpolator = PathInterpolator(0.2f, 0.95f, 0.25f, 1f)
        val dismissInterpolator = PathInterpolator(0.4f, 0f, 1f, 1f)
        var isDismissing = false
        lateinit var root: FrameLayout
        lateinit var scrim: View
        lateinit var sheet: LinearLayout

        lateinit var dialog: Dialog
        fun animateDismiss(afterDismiss: (() -> Unit)? = null) {
            if (isDismissing) return
            isDismissing = true
            scrim.animate().cancel()
            sheet.animate().cancel()
            scrim.animate()
                .alpha(0f)
                .setDuration(155L)
                .start()
            val targetY = (sheet.height.toFloat().coerceAtLeast(context.dpF(220f))) * 0.85f
            sheet.animate()
                .translationY(targetY)
                .alpha(0.65f)
                .setDuration(165L)
                .setInterpolator(dismissInterpolator)
                .withEndAction {
                    try {
                        if (dialog.isShowing) dialog.dismiss()
                    } catch (_: Throwable) {
                    }
                    afterDismiss?.invoke()
                }
                .start()
        }

        dialog = object : Dialog(context, android.R.style.Theme_Translucent_NoTitleBar) {
            override fun cancel() {
                animateDismiss()
            }
        }

        // Only window properties that never require DecorView go before setContentView.
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            clearFlags(
                WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
                    WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION
            )
            statusBarColor = Color.TRANSPARENT
            navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                isNavigationBarContrastEnforced = false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                attributes = attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                attributes = attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }

        root = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        scrim = View(context).apply {
            setBackgroundColor(Color.argb(if (palette.isDark) 172 else 112, 4, 8, 16))
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { animateDismiss() }
        }
        root.addView(scrim)

        val topRadius = context.dpF(24f)
        val strokePx = context.dp(1f).coerceAtLeast(1)
        val panelFill = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(topRadius, topRadius, topRadius, topRadius, 0f, 0f, 0f, 0f)
            setColor(palette.panelBg)
            setStroke(strokePx, palette.panelBorder)
        }
        val sheetBg = LayerDrawable(arrayOf(panelFill)).apply {
            setLayerInset(0, -strokePx, 0, -strokePx, -strokePx)
        }

        val hPadBase = context.dp(16f)
        val bottomPadBase = context.dp(14f)
        val maxSheetWidth = context.dp(480f)
        val screenW = context.resources.displayMetrics.widthPixels

        sheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            background = sheetBg
            elevation = context.dpF(20f)
            setPadding(hPadBase, context.dp(10f), hPadBase, bottomPadBase)
            layoutParams = FrameLayout.LayoutParams(
                minOf(screenW, maxSheetWidth),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            )
        }

        // Top drag handle pill
        val handle = View(context).apply {
            background = pillBg(
                context,
                if (palette.isDark) Color.argb(76, 255, 255, 255) else Color.argb(48, 12, 24, 41),
                999f
            )
            layoutParams = LinearLayout.LayoutParams(context.dp(38f), context.dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = context.dp(12f)
            }
        }
        sheet.addView(handle)

        // Optional header with thumbnail/icon + title + subtitle
        if (!title.isNullOrBlank() || !subtitle.isNullOrBlank()) {
            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dp(4f), context.dp(2f), context.dp(4f), context.dp(2f))
            }
            if (!thumbPath.isNullOrBlank() || fallbackIconRes != null) {
                val thumbBox = FrameLayout(context).apply {
                    background = pillBg(
                        context,
                        if (fallbackIconDestructive) palette.dangerSoft else palette.segmentBg,
                        12f
                    )
                    applyRoundedClip(this, 12f)
                    layoutParams = LinearLayout.LayoutParams(context.dp(44f), context.dp(44f)).apply {
                        marginEnd = context.dp(12f)
                    }
                }
                val fallbackIv = ImageView(context).apply {
                    if (fallbackIconRes != null) setImageResource(fallbackIconRes)
                    setColorFilter(if (fallbackIconDestructive) palette.danger else palette.accent)
                    layoutParams = FrameLayout.LayoutParams(context.dp(20f), context.dp(20f), Gravity.CENTER)
                }
                thumbBox.addView(fallbackIv)
                if (!thumbPath.isNullOrBlank()) {
                    val thumbIv = ImageView(context).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        visibility = View.GONE
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                    thumbBox.addView(thumbIv)
                    ThumbLoader.load(thumbPath, thumbIv, maxDimPx = 180) { loaded ->
                        thumbIv.visibility = if (loaded) View.VISIBLE else View.GONE
                        fallbackIv.visibility = if (loaded) View.GONE else View.VISIBLE
                    }
                }
                header.addView(thumbBox)
            }
            val metaCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            if (!title.isNullOrBlank()) {
                metaCol.addView(TextView(context).apply {
                    text = title
                    setTextColor(palette.textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
            }
            if (!subtitle.isNullOrBlank()) {
                metaCol.addView(TextView(context).apply {
                    text = subtitle
                    setTextColor(palette.textSecondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
                    fontFeatureSettings = "tnum"
                    maxLines = if (title.isNullOrBlank()) 4 else 3
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, if (title.isNullOrBlank()) 0 else context.dp(2.5f), 0, 0)
                })
            }
            header.addView(metaCol)
            sheet.addView(header)

            if (actions.isNotEmpty() || customContent != null) {
                sheet.addView(makeDivider(context, palette, topMargin = 12f, bottomMargin = 6f))
            }
        }

        // Optional custom content wrapped in a height-capped ScrollView
        if (customContent != null) {
            val maxContentH = (context.resources.displayMetrics.heightPixels * 0.48f).roundToInt()
            val scroller = object : ScrollView(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val capped = MeasureSpec.makeMeasureSpec(maxContentH, MeasureSpec.AT_MOST)
                    super.onMeasure(widthMeasureSpec, capped)
                }
            }.apply {
                isVerticalScrollBarEnabled = true
                overScrollMode = View.OVER_SCROLL_NEVER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            scroller.addView(customContent)
            sheet.addView(scroller)
        }

        // Optional action rows
        if (actions.isNotEmpty()) {
            val neutralRipple = if (palette.isDark) {
                Color.argb(26, 255, 255, 255)
            } else {
                Color.argb(18, 12, 24, 41)
            }
            val dangerRipple = if (palette.isDark) {
                Color.argb(40, 251, 113, 133)
            } else {
                Color.argb(28, 225, 29, 72)
            }
            actions.forEachIndexed { idx, action ->
                val prevWasNonDestructive = idx > 0 && !actions[idx - 1].destructive
                if (action.destructive && prevWasNonDestructive) {
                    sheet.addView(makeDivider(context, palette, topMargin = 5f, bottomMargin = 5f))
                }
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = context.dp(50f)
                    isClickable = true
                    isFocusable = true
                    background = makeRippleRoundedBg(
                        context = context,
                        fillColor = Color.TRANSPARENT,
                        rippleColor = if (action.destructive) dangerRipple else neutralRipple,
                        cornerDp = 14f
                    )
                    setPadding(context.dp(6f), context.dp(8f), context.dp(8f), context.dp(8f))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (idx > 0 && !(action.destructive && prevWasNonDestructive)) {
                            topMargin = context.dp(2f)
                        }
                    }
                    attachPressScale(this, 0.985f)
                    setOnClickListener {
                        Haptics.perform(context, Haptics.Kind.TICK)
                        animateDismiss { action.onClick() }
                    }
                }
                val iconChip = FrameLayout(context).apply {
                    background = pillBg(
                        context,
                        if (action.destructive) palette.dangerSoft else palette.segmentBg,
                        11f
                    )
                    layoutParams = LinearLayout.LayoutParams(context.dp(38f), context.dp(38f)).apply {
                        marginEnd = context.dp(12f)
                    }
                    addView(ImageView(context).apply {
                        setImageResource(action.iconRes)
                        setColorFilter(if (action.destructive) palette.danger else palette.textPrimary)
                        layoutParams = FrameLayout.LayoutParams(
                            context.dp(18f), context.dp(18f), Gravity.CENTER
                        )
                    })
                }
                val textCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                textCol.addView(TextView(context).apply {
                    text = action.label
                    setTextColor(if (action.destructive) palette.danger else palette.textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                if (!action.subtitle.isNullOrBlank()) {
                    textCol.addView(TextView(context).apply {
                        text = action.subtitle
                        setTextColor(palette.textSecondary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.6f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, context.dp(1.5f), 0, 0)
                    })
                }
                row.addView(iconChip)
                row.addView(textCol)
                sheet.addView(row)
            }
        }

        // Optional button bar (Secondary + Primary pill buttons side-by-side)
        if (!primaryLabel.isNullOrBlank() || !secondaryLabel.isNullOrBlank()) {
            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = context.dp(14f)
                }
            }
            if (!secondaryLabel.isNullOrBlank()) {
                val secRipple = if (palette.isDark) {
                    Color.argb(30, 255, 255, 255)
                } else {
                    Color.argb(20, 12, 24, 41)
                }
                val secBtn = TextView(context).apply {
                    text = secondaryLabel
                    gravity = Gravity.CENTER
                    setTextColor(palette.textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    background = makeRippleRoundedBg(context, palette.segmentBg, secRipple, 13f)
                    layoutParams = LinearLayout.LayoutParams(
                        0, context.dp(46f), 1f
                    ).apply {
                        if (!primaryLabel.isNullOrBlank()) marginEnd = context.dp(10f)
                    }
                    attachPressScale(this, 0.96f)
                    setOnClickListener {
                        Haptics.perform(context, Haptics.Kind.TICK)
                        animateDismiss { onSecondary?.invoke() }
                    }
                }
                btnRow.addView(secBtn)
            }
            if (!primaryLabel.isNullOrBlank()) {
                val priRipple = Color.argb(48, 255, 255, 255)
                val priBg = if (primaryDestructive) {
                    // Solid deep rose gives crisp WCAG contrast (>5:1) with white text in both Light & Dark mode
                    makeRippleRoundedBg(
                        context = context,
                        fillColor = Color.parseColor("#E11D48"),
                        rippleColor = priRipple,
                        cornerDp = 13f
                    )
                } else {
                    RippleDrawable(
                        ColorStateList.valueOf(priRipple),
                        accentButtonBg(context, palette, 13f),
                        pillBg(context, Color.WHITE, 13f)
                    )
                }
                val priBtn = TextView(context).apply {
                    text = primaryLabel
                    gravity = Gravity.CENTER
                    setTextColor(if (primaryDestructive) Color.WHITE else palette.onAccent)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    background = priBg
                    layoutParams = LinearLayout.LayoutParams(0, context.dp(46f), 1f)
                    attachPressScale(this, 0.96f)
                    setOnClickListener {
                        Haptics.perform(context, Haptics.Kind.CLICK)
                        animateDismiss { onPrimary?.invoke() }
                    }
                }
                btnRow.addView(priBtn)
            }
            sheet.addView(btnRow)
        }

        // Swipe-down-to-dismiss gesture on sheet container
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        val flingDismissVy = context.dpF(650f)
        val distanceDismiss = context.dpF(88f)
        var dragStartY = 0f
        var draggingDown = false
        var vt: VelocityTracker? = null

        sheet.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    vt?.recycle()
                    vt = VelocityTracker.obtain().also { it.addMovement(ev) }
                    dragStartY = ev.rawY
                    draggingDown = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    vt?.addMovement(ev)
                    val dy = ev.rawY - dragStartY
                    if (!draggingDown && dy > slop) {
                        draggingDown = true
                    }
                    if (draggingDown) {
                        val clamped = dy.coerceAtLeast(0f)
                        sheet.translationY = clamped
                        val h = sheet.height.toFloat().coerceAtLeast(context.dpF(240f))
                        scrim.alpha = (1f - (clamped / h) * 0.7f).coerceIn(0.2f, 1f)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dy = (ev.rawY - dragStartY).coerceAtLeast(0f)
                    val vy = vt?.let {
                        it.computeCurrentVelocity(1000)
                        it.yVelocity
                    } ?: 0f
                    vt?.recycle()
                    vt = null
                    if (draggingDown && (dy > distanceDismiss || vy > flingDismissVy)) {
                        animateDismiss()
                    } else if (draggingDown) {
                        sheet.animate().translationY(0f).setDuration(180L).setInterpolator(sheetInterpolator).start()
                        scrim.animate().alpha(1f).setDuration(180L).start()
                    }
                    draggingDown = false
                    true
                }
                else -> false
            }
        }

        // System nav bar & cutout inset handling (works for 3-button AND gesture nav)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val sysLeft: Int
            val sysRight: Int
            val sysBottom: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                sysLeft = sys.left
                sysRight = sys.right
                sysBottom = sys.bottom
            } else {
                sysLeft = insets.systemWindowInsetLeft
                sysRight = insets.systemWindowInsetRight
                sysBottom = insets.systemWindowInsetBottom
            }
            sheet.setPadding(
                hPadBase + sysLeft,
                context.dp(10f),
                hPadBase + sysRight,
                bottomPadBase + sysBottom
            )
            insets
        }

        root.addView(sheet)
        dialog.setContentView(root)
        // Configure layout, edge-to-edge, and WindowInsetsController strictly AFTER setContentView
        // so PhoneWindow.mDecor is initialized (avoids Android 14 NPE in getInsetsController).
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    decorView
                    setDecorFitsSystemWindows(false)
                } catch (_: Throwable) {
                }
            }
        }
        if (context is Activity && (context.isFinishing || context.isDestroyed)) return dialog
        dialog.show()
        dialog.window?.apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val ic = try {
                    decorView
                    insetsController
                } catch (_: Throwable) {
                    null
                }
                if (ic != null) {
                    val navFlag = android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    if (!palette.isDark) {
                        ic.setSystemBarsAppearance(navFlag, navFlag)
                    } else {
                        ic.setSystemBarsAppearance(0, navFlag)
                    }
                }
            } else {
                try {
                    var flags = decorView.systemUiVisibility
                    if (!palette.isDark && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        flags = flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                    }
                    decorView.systemUiVisibility = flags
                } catch (_: Throwable) {
                }
            }
        }
        root.requestApplyInsets()

        // Smooth enter animation
        sheet.alpha = 0.85f
        sheet.translationY = context.dpF(180f)
        scrim.alpha = 0f
        sheet.post {
            if (isDismissing || !dialog.isShowing) return@post
            val h = sheet.height.toFloat().coerceAtLeast(context.dpF(180f))
            sheet.translationY = h
            scrim.animate()
                .alpha(1f)
                .setDuration(220L)
                .start()
            sheet.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(270L)
                .setInterpolator(sheetInterpolator)
                .start()
        }
        return dialog
    }

    fun showConfirmSheet(
        context: Context,
        palette: ThemePalette,
        title: String,
        message: String,
        confirmLabel: String,
        cancelLabel: String = "Cancel",
        destructive: Boolean = true,
        iconRes: Int? = if (destructive) R.drawable.ic_delete else null,
        onConfirm: () -> Unit
    ): Dialog {
        return showBottomSheet(
            context = context,
            palette = palette,
            title = title,
            subtitle = message,
            fallbackIconRes = iconRes,
            fallbackIconDestructive = destructive,
            primaryLabel = confirmLabel,
            primaryDestructive = destructive,
            onPrimary = onConfirm,
            secondaryLabel = cancelLabel
        )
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
