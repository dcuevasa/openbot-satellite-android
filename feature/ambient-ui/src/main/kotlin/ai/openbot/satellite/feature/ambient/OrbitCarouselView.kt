package ai.openbot.satellite.feature.ambient

import ai.openbot.satellite.core.contracts.PerformanceTier
import android.content.Context
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Spatial horizontal floating-card carousel implementing UI_SPEC_M2 Section 4.1.
 *
 * Guarantees:
 * - Zero RecyclerView/ViewPager2 dependencies
 * - `clipToPadding = false` & `clipChildren = false` so flanking cards glide to screen edges
 * - Continuous focus transform (`1.00x` hero vs `0.88x` neighbors, `+8dp` drop, Tier-2 tilt)
 * - Touch protection inside top-left 120×120 dp `AdminEscapeHatch` hotspot
 * - Strict `0 Hz` settle cutoff once `OverScroller.computeScrollOffset()` finishes
 */
class OrbitCarouselView(
    context: Context
) : ViewGroup(context) {

    private val density: Float = resources.displayMetrics.density
    private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop
    private val scroller = OverScroller(context)
    private var velocityTracker: VelocityTracker? = null

    private var cardCentersPx = IntArray(0)
    private var focusedIndex: Int = 0
    private var isDragging: Boolean = false
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var lastX: Float = 0f
    private var minScrollX: Int = 0
    private var maxScrollX: Int = 0

    private var currentTier: PerformanceTier = PerformanceTier.TIER_1_BALANCED
    private var currentAccent: AccentPreset = AccentPreset.DEFAULT
    private var currentNightDim: Boolean = false
    private var enableTier2Glow: Boolean = false
    private var pendingScrollToIndex: Int? = null

    private var lastScrollTimeNanos: Long = 0L
    private var lastContinuousPage: Float = 0f
    private var currentVelocityPagesPerSec: Float = 0f
    private var settleMotionPending: Boolean = false
    private var lastLayoutWidth: Int = 0

    var onFocusChanged: ((index: Int, count: Int, slotId: String?) -> Unit)? = null
    var onMotionStateChanged: ((isMoving: Boolean) -> Unit)? = null
    var onScrollProgressChanged: ((continuousPage: Float, count: Int, velocityPagesPerSec: Float, isMoving: Boolean) -> Unit)? = null
    var onSnapSettled: ((index: Int) -> Unit)? = null

    init {
        clipChildren = false
        clipToPadding = false
        isHorizontalScrollBarEnabled = false
    }

    fun isMoving(): Boolean = isDragging || !scroller.isFinished

    fun currentFocusedIndex(): Int = focusedIndex

    fun currentFocusedSlotId(): String? =
        (getChildAt(focusedIndex) as? BaseOrbitCardView)?.slotId

    fun findCardIndexBySlotId(slotId: String): Int {
        for (i in 0 until childCount) {
            if ((getChildAt(i) as? BaseOrbitCardView)?.slotId == slotId) return i
        }
        return -1
    }

    fun applyVisualStyle(
        tier: PerformanceTier,
        accent: AccentPreset,
        nightDim: Boolean,
        enableTier2Glow: Boolean
    ) {
        currentTier = tier
        currentAccent = accent
        currentNightDim = nightDim
        this.enableTier2Glow = enableTier2Glow
        applyTransforms()
    }

    fun setCards(cards: List<BaseOrbitCardView>, initialFocusSlotId: String? = null) {
        scroller.forceFinished(true)
        removeAllViews()
        cards.forEach { addView(it) }
        val target = initialFocusSlotId?.let { findCardIndexBySlotId(it) }?.takeIf { it >= 0 } ?: 0
        focusedIndex = target.coerceIn(0, (childCount - 1).coerceAtLeast(0))
        pendingScrollToIndex = focusedIndex
        requestLayout()
    }

    fun scrollToIndex(index: Int, animate: Boolean = true) {
        if (childCount == 0) return
        val clamped = index.coerceIn(0, childCount - 1)
        if (cardCentersPx.size != childCount || width == 0) {
            focusedIndex = clamped
            pendingScrollToIndex = clamped
            requestLayout()
            return
        }
        val targetScroll = CarouselMath.computeSnapScrollX(cardCentersPx[clamped], width).coerceIn(minScrollX, maxScrollX)
        if (!animate || currentTier == PerformanceTier.TIER_0_ULTRA_LIGHT) {
            scroller.forceFinished(true)
            scrollTo(targetScroll, 0)
            updateFocusedIndex(clamped)
            applyTransforms()
            onMotionStateChanged?.invoke(false)
        } else {
            val dx = targetScroll - scrollX
            if (dx == 0) {
                updateFocusedIndex(clamped)
                applyTransforms()
                return
            }
            scroller.startScroll(scrollX, 0, dx, 0, 240)
            settleMotionPending = true
            lastScrollTimeNanos = System.nanoTime()
            onMotionStateChanged?.invoke(true)
            postInvalidateOnAnimation()
        }
    }

    fun scrollToSlot(slotId: String, animate: Boolean = true) {
        val idx = findCardIndexBySlotId(slotId)
        if (idx >= 0) scrollToIndex(idx, animate)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val viewportWidthDp = w / density
        val viewportHeightDp = (resources.displayMetrics.heightPixels / density).coerceAtLeast(h / density)
        val availableBandDp = (h / density) - 18f
        val cardHeightPx = (CarouselMath.computeCardHeightDp(viewportHeightDp, availableBandDp) * density).roundToInt()

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val span = (child as? BaseOrbitCardView)?.currentColumnSpan ?: 2
            val cardWidthPx = (CarouselMath.computeCardWidthDp(span, viewportWidthDp) * density).roundToInt()
            child.measure(
                MeasureSpec.makeMeasureSpec(cardWidthPx, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(cardHeightPx, MeasureSpec.EXACTLY)
            )
        }
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        if (childCount == 0 || w <= 0 || h <= 0) {
            cardCentersPx = IntArray(0)
            return
        }

        val gapPx = (CarouselMath.CARD_GAP_DP * density).roundToInt()
        val centers = IntArray(childCount)
        var cursorX = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            val top = (h - ch) / 2
            child.layout(cursorX, top, cursorX + cw, top + ch)
            centers[i] = cursorX + cw / 2
            cursorX += cw + gapPx
        }
        cardCentersPx = centers

        minScrollX = CarouselMath.computeSnapScrollX(centers.first(), w)
        maxScrollX = CarouselMath.computeSnapScrollX(centers.last(), w)

        val pending = pendingScrollToIndex
        val widthChanged = lastLayoutWidth != w
        lastLayoutWidth = w
        if (pending != null || (widthChanged && !isDragging && scroller.isFinished)) {
            pendingScrollToIndex = null
            val idx = (pending ?: focusedIndex).coerceIn(0, childCount - 1)
            scrollTo(CarouselMath.computeSnapScrollX(centers[idx], w).coerceIn(minScrollX, maxScrollX), 0)
            updateFocusedIndex(idx)
        } else {
            val clamped = scrollX.coerceIn(minScrollX, maxScrollX)
            if (clamped != scrollX) scrollTo(clamped, 0)
        }
        applyTransforms()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollTo(scroller.currX.coerceIn(minScrollX, maxScrollX), 0)
            applyTransforms()
            postInvalidateOnAnimation()
            if (scroller.isFinished) {
                finalizeSnapState()
            }
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (childCount == 0) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                lastX = ev.rawX
                isDragging = false
                if (!scroller.isFinished) {
                    scroller.abortAnimation()
                }
                val tappedCard = findChildIndexAt(ev.x + scrollX, ev.y)
                if (tappedCard != null && tappedCard != focusedIndex) {
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(ev.rawX - downX)
                val dy = abs(ev.rawY - downY)
                if (CarouselMath.isEscapeHatchZone(downX, downY, density) && dx <= touchSlop) {
                    return false
                }
                if (dx > touchSlop && dx > dy) {
                    isDragging = true
                    onMotionStateChanged?.invoke(true)
                    ensureVelocityTracker().addMovement(ev)
                    return true
                }
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (childCount == 0) return false
        val tracker = ensureVelocityTracker()
        tracker.addMovement(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                lastX = event.rawX
                if (!scroller.isFinished) scroller.abortAnimation()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - lastX
                lastX = event.rawX
                if (!isDragging && abs(event.rawX - downX) > touchSlop) {
                    isDragging = true
                    onMotionStateChanged?.invoke(true)
                }
            if (isDragging) {
                val next = (scrollX - dx).roundToInt().coerceIn(minScrollX, maxScrollX)
                scrollTo(next, 0)
                applyTransforms()
            }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!isDragging) {
                    val tapped = findChildIndexAt(event.x + scrollX, event.y)
                    if (tapped != null && tapped != focusedIndex) {
                        scrollToIndex(tapped, animate = true)
                    }
                    releaseVelocityTracker()
                    return true
                }
                isDragging = false
                tracker.computeCurrentVelocity(1000)
                val nearest = CarouselMath.computeNearestIndex(cardCentersPx, scrollX.toFloat(), width * 0.5f)
                val target = CarouselMath.computeSnapTargetIndex(nearest, childCount, tracker.xVelocity, density)
                releaseVelocityTracker()
                scrollToIndex(target, animate = true)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                releaseVelocityTracker()
                val nearest = CarouselMath.computeNearestIndex(cardCentersPx, scrollX.toFloat(), width * 0.5f)
                scrollToIndex(nearest, animate = true)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun finalizeSnapState() {
        val nearest = CarouselMath.computeNearestIndex(cardCentersPx, scrollX.toFloat(), width * 0.5f)
        val shouldNotifySettle = settleMotionPending
        settleMotionPending = false
        currentVelocityPagesPerSec = 0f
        lastScrollTimeNanos = 0L
        updateFocusedIndex(nearest)
        applyTransforms()
        onScrollProgressChanged?.invoke(focusedIndex.toFloat(), childCount, 0f, false)
        onMotionStateChanged?.invoke(false)
        if (shouldNotifySettle) {
            onSnapSettled?.invoke(focusedIndex)
        }
    }

    private fun updateFocusedIndex(newIndex: Int) {
        if (childCount == 0) return
        val clamped = newIndex.coerceIn(0, childCount - 1)
        focusedIndex = clamped
        onFocusChanged?.invoke(focusedIndex, childCount, currentFocusedSlotId())
    }

    private fun applyTransforms() {
        if (childCount == 0 || cardCentersPx.size != childCount || width <= 0) return
        val viewportCenterX = scrollX + width * 0.5f
        val snapPitch = (if (childCount > 1) {
            abs(cardCentersPx[1] - cardCentersPx[0]).toFloat()
        } else {
            width * 0.45f
        }).coerceAtLeast(1f)

        val continuousPage = CarouselMath.computeContinuousPage(cardCentersPx, scrollX.toFloat(), width * 0.5f)
        val moving = isMoving()
        if (moving) {
            val nowNs = System.nanoTime()
            if (lastScrollTimeNanos > 0L && nowNs > lastScrollTimeNanos) {
                val dtSec = (nowNs - lastScrollTimeNanos) / 1_000_000_000f
                if (dtSec > 0.001f) {
                    val instantVel = (continuousPage - lastContinuousPage) / dtSec
                    currentVelocityPagesPerSec = currentVelocityPagesPerSec * 0.45f + instantVel * 0.55f
                }
            }
            lastScrollTimeNanos = nowNs
            val nearest = CarouselMath.computeNearestIndex(cardCentersPx, scrollX.toFloat(), width * 0.5f)
            if (nearest != focusedIndex) {
                focusedIndex = nearest
                onFocusChanged?.invoke(focusedIndex, childCount, currentFocusedSlotId())
            }
        } else {
            currentVelocityPagesPerSec = 0f
            lastScrollTimeNanos = 0L
        }
        lastContinuousPage = continuousPage

        val camDist = 14f * width * density
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val d = (cardCentersPx[i] - viewportCenterX) / snapPitch
            val tf = CarouselMath.computeCardTransform(d, currentTier, currentNightDim)
            child.scaleX = tf.scale
            child.scaleY = tf.scale
            child.translationY = tf.translationYDp * density
            child.alpha = tf.alpha
            child.rotationY = tf.rotationYDeg
            if (tf.rotationYDeg != 0f) {
                child.cameraDistance = camDist
            }
            if (child is BaseOrbitCardView) {
                child.applyFocusVisual(
                    accent = currentAccent,
                    focusFraction = tf.focusFraction,
                    nightDim = currentNightDim,
                    enableTier2Glow = enableTier2Glow
                )
            }
        }

        onScrollProgressChanged?.invoke(
            continuousPage,
            childCount,
            currentVelocityPagesPerSec,
            moving
        )
    }

    private fun findChildIndexAt(contentX: Float, y: Float): Int? {
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (contentX >= child.left && contentX <= child.right && y >= child.top && y <= child.bottom) {
                return i
            }
        }
        return null
    }

    private fun ensureVelocityTracker(): VelocityTracker =
        velocityTracker ?: VelocityTracker.obtain().also { velocityTracker = it }

    private fun releaseVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    override fun onDetachedFromWindow() {
        scroller.forceFinished(true)
        releaseVelocityTracker()
        super.onDetachedFromWindow()
    }
}
