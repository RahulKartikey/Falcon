package dev.falcon.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.AbsSeekBar
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Switch
import kotlin.math.abs

/**
 * Pure native GPU-accelerated left navigation drawer (zero AndroidX bloat).
 * - Smooth 1:1 finger tracking with zero jump on drag start
 * - VelocityTracker fling physics (fast flicks open/close naturally)
 * - Works from empty non-clickable spaces as well as cards
 * - Yields cleanly to EditTexts, SeekBars, Switches, and horizontal Carousel strips
 */
class DrawerHostView(
    context: Context,
    private val palette: ThemePalette,
    private val contentView: View,
    drawerContent: View,
    private val onBeforeOpen: (() -> Unit)? = null
) : FrameLayout(context) {

    private val drawerWidthPx = minOf(
        (resources.displayMetrics.widthPixels * 0.80f).toInt(),
        context.dp(304f)
    )
    private val scrim = View(context).apply {
        setBackgroundColor(Color.argb(if (palette.isDark) 172 else 112, 0, 0, 0))
        alpha = 0f
        visibility = View.GONE
        isClickable = true
        setOnClickListener { close() }
    }
    private val drawerContainer = FrameLayout(context).apply {
        val strokePx = context.dp(1f).coerceAtLeast(1)
        val shape = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            val r = context.dpF(22f)
            cornerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
            setColor(palette.panelBg)
            setStroke(strokePx, palette.panelBorder)
        }
        background = InsetDrawable(shape, -strokePx, -strokePx, 0, -strokePx)
        elevation = context.dpF(18f)
        translationX = -drawerWidthPx.toFloat()
        visibility = View.GONE
        isClickable = true
        addView(
            drawerContent,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    private val interpolator = PathInterpolator(0.2f, 0.95f, 0.25f, 1f)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val flingThresholdPx = context.dpF(360f)
    private val hitRect = Rect()

    private var velocityTracker: VelocityTracker? = null
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var isOpen = false
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var dragStartX = 0f
    private var dragStartTransX = 0f
    private var yieldCurrentGesture = false

    init {
        addView(
            contentView,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        addView(
            scrim,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        addView(
            drawerContainer,
            LayoutParams(drawerWidthPx, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.START
            }
        )
    }

    fun isDrawerOpen(): Boolean = isOpen

    fun applyDrawerInsets(left: Int, top: Int, bottom: Int) {
        drawerContainer.setPadding(left, top, 0, bottom)
    }

    fun open() {
        onBeforeOpen?.invoke()
        isOpen = true
        scrim.animate().cancel()
        drawerContainer.animate().cancel()
        scrim.visibility = View.VISIBLE
        drawerContainer.visibility = View.VISIBLE
        val remaining = abs(drawerContainer.translationX) / drawerWidthPx.toFloat().coerceAtLeast(1f)
        val dur = (110L + (130f * remaining)).toLong().coerceIn(110L, 240L)
        scrim.animate().alpha(1f).setDuration(dur).setInterpolator(interpolator).start()
        drawerContainer.animate()
            .translationX(0f)
            .setDuration(dur)
            .setInterpolator(interpolator)
            .setListener(null)
            .start()
    }

    fun close() {
        isOpen = false
        scrim.animate().cancel()
        drawerContainer.animate().cancel()
        val remaining = (1f + drawerContainer.translationX / drawerWidthPx.toFloat().coerceAtLeast(1f))
            .coerceIn(0f, 1f)
        val dur = (105L + (115f * remaining)).toLong().coerceIn(105L, 220L)
        scrim.animate().alpha(0f).setDuration(dur).setInterpolator(interpolator).start()
        drawerContainer.animate()
            .translationX(-drawerWidthPx.toFloat())
            .setDuration(dur)
            .setInterpolator(interpolator)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!isOpen && !dragging) {
                        scrim.visibility = View.GONE
                        drawerContainer.visibility = View.GONE
                    }
                }
            })
            .start()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetTracker()
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(ev) }
                activePointerId = ev.getPointerId(0)
                downX = ev.x
                downY = ev.y
                dragging = false
                yieldCurrentGesture = false
            }

            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val idx = ev.findPointerIndex(activePointerId)
                if (idx < 0) return false
                val x = ev.getX(idx)
                val y = ev.getY(idx)
                val dx = x - downX
                val dy = y - downY

                if (yieldCurrentGesture) return false
                if (abs(dy) > touchSlop * 1.15f && abs(dy) > abs(dx) * 1.1f) {
                    yieldCurrentGesture = true
                    return false
                }
                if (abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.35f) {
                    if (tryBeginDrag(x, dx)) return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                resetTracker()
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (velocityTracker == null && event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL) {
            velocityTracker = VelocityTracker.obtain()
        }
        velocityTracker?.addMovement(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                downX = event.x
                downY = event.y
                dragging = false
                yieldCurrentGesture = false
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val pointerIdx = event.actionIndex
                if (event.getPointerId(pointerIdx) == activePointerId) {
                    val newIdx = if (pointerIdx == 0) 1 else 0
                    if (newIdx < event.pointerCount) {
                        val oldX = event.getX(pointerIdx)
                        val newX = event.getX(newIdx)
                        activePointerId = event.getPointerId(newIdx)
                        dragStartX += (newX - oldX)
                    }
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
                val x = event.getX(idx)
                val y = event.getY(idx)
                if (!dragging) {
                    val dx = x - downX
                    val dy = y - downY
                    if (!yieldCurrentGesture && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.25f) {
                        tryBeginDrag(x, dx)
                    }
                    return true
                }
                val next = (dragStartTransX + (x - dragStartX)).coerceIn(-drawerWidthPx.toFloat(), 0f)
                drawerContainer.translationX = next
                scrim.alpha = (1f + next / drawerWidthPx.toFloat()).coerceIn(0f, 1f)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasDragging = dragging
                dragging = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                val vx = velocityTracker?.let {
                    it.computeCurrentVelocity(1000)
                    it.xVelocity
                } ?: 0f
                resetTracker()

                if (wasDragging) {
                    val openFraction = (1f + drawerContainer.translationX / drawerWidthPx.toFloat()).coerceIn(0f, 1f)
                    when {
                        vx > flingThresholdPx -> open()
                        vx < -flingThresholdPx -> close()
                        openFraction > 0.38f -> open()
                        else -> close()
                    }
                }
                return true
            }
        }
        return true
    }

    private fun tryBeginDrag(currentX: Float, dx: Float): Boolean {
        val canOpenSwipe = !isOpen && dx > 0f && downX <= width * 0.58f
        val canCloseSwipe = isOpen && dx < 0f
        if (!canOpenSwipe && !canCloseSwipe) return false

        if (canOpenSwipe && shouldYieldToChild(contentView, downX.toInt(), downY.toInt(), dx)) {
            yieldCurrentGesture = true
            return false
        }

        if (canOpenSwipe) onBeforeOpen?.invoke()
        dragging = true
        scrim.animate().cancel()
        drawerContainer.animate().cancel()
        scrim.visibility = View.VISIBLE
        drawerContainer.visibility = View.VISIBLE
        dragStartX = currentX
        dragStartTransX = if (drawerContainer.visibility == View.VISIBLE) {
            drawerContainer.translationX
        } else {
            if (isOpen) 0f else -drawerWidthPx.toFloat()
        }
        parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }

    private fun shouldYieldToChild(view: View, x: Int, y: Int, dx: Float): Boolean {
        if (view.visibility != View.VISIBLE) return false
        if (view is ViewGroup) {
            val sx = x + view.scrollX
            val sy = y + view.scrollY
            for (i in view.childCount - 1 downTo 0) {
                val child = view.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                hitRect.set(child.left, child.top, child.right, child.bottom)
                if (hitRect.contains(sx, sy)) {
                    if (shouldYieldToChild(child, sx - child.left, sy - child.top, dx)) {
                        return true
                    }
                }
            }
        }
        if (view is AbsSeekBar || view is EditText || view is Switch) return true
        val dir = if (dx > 0f) -1 else 1
        return view.canScrollHorizontally(dir)
    }

    private fun resetTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }
}
