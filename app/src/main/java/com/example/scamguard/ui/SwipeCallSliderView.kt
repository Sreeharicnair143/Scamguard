package com.example.scamguard.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.util.AttributeSet
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.example.scamguard.R
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Pure-Kotlin, zero-dependency, 60–120 FPS center-thumb swipe call slider.
 *
 * Dragging left past -72% commits Decline; dragging right past +72% commits Answer.
 * All animators stop automatically when hidden, stopped, or detached (LeakCanary safe).
 */
class SwipeCallSliderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onAnswer: (() -> Unit)? = null
    var onDecline: (() -> Unit)? = null

    private val argbEvaluator = ArgbEvaluator()

    // Core geometry (in px)
    private val trackHeightPx = dp(72f)
    private val thumbDiameterPx = dp(60f)
    private val thumbRadiusPx = thumbDiameterPx / 2f
    private val touchHitRadiusPx = dp(38f) // 76dp generous touch hit-box
    private val trackCornerPx = trackHeightPx / 2f
    private val endIconSizePx = dp(22f)
    private val thumbIconSizePx = dp(26f)
    private val strokeWidthPx = dp(1f)
    private val chevronHalfSizePx = dp(5.5f)
    private val chevronSpacingPx = dp(11f)

    // Atmospheric dark-glass palette (sourced from colors.xml)
    private val trackFillNeutral = ContextCompat.getColor(context, R.color.sg_incall_glass_fill)
    private val trackBorderNeutral = ContextCompat.getColor(context, R.color.sg_incall_glass_border)
    private val thumbNeutralFill = ContextCompat.getColor(context, R.color.sg_incall_thumb_neutral)
    private val thumbNeutralIcon = ContextCompat.getColor(context, R.color.sg_incall_thumb_icon_dark)
    private val answerColor = ContextCompat.getColor(context, R.color.sg_incall_answer)
    private val declineColor = ContextCompat.getColor(context, R.color.sg_incall_decline)
    private val whiteColor = ContextCompat.getColor(context, R.color.sg_white)

    // Vector icons
    private val thumbCallIcon: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_call)?.mutate()
    private val endDeclineIcon: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_call_declined)?.mutate()
    private val endAnswerIcon: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_call)?.mutate()

    // Paints (pre-allocated — zero allocations inside onDraw)
    private val trackRect = RectF()
    private val trackFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val trackBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ColorUtils.setAlphaComponent(Color.BLACK, 110)
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val thumbGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(2f) }
    private val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val chevronPath = Path()

    // Runtime gesture state
    private var maxDragDistancePx = 0f
    private var centerX = 0f
    private var centerY = 0f
    private var dragOffsetPx = 0f
    private var hintOffsetPx = 0f
    private var downTouchX = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var isDragging = false
    private var hasTriggered = false
    private var hasTouchedOnce = false
    private var crossedThresholdDir = 0 // -1 = left, 0 = none, +1 = right

    // Animators
    private var chevronPhase = 0f
    private var chevronAnimator: ValueAnimator? = null
    private var snapAnimator: ValueAnimator? = null
    private var hintAnimator: ValueAnimator? = null

    init {
        isFocusable = true
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = "Incoming call slider. Swipe left to decline or right to answer."

        ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(
                host: View,
                info: AccessibilityNodeInfoCompat
            ) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(
                    AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                        ACTION_ANSWER_ID,
                        "Answer call"
                    )
                )
                info.addAction(
                    AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                        ACTION_DECLINE_ID,
                        "Decline call"
                    )
                )
            }

            override fun performAccessibilityAction(
                host: View,
                action: Int,
                args: Bundle?
            ): Boolean {
                return when (action) {
                    ACTION_ANSWER_ID -> {
                        commitAction(isAnswer = true)
                        true
                    }
                    ACTION_DECLINE_ID -> {
                        commitAction(isAnswer = false)
                        true
                    }
                    else -> super.performAccessibilityAction(host, action, args)
                }
            }
        })
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = dp(80f).toInt() // 72dp track + room for soft thumb elevation shadow
        val width = resolveSize(dp(320f).toInt(), widthMeasureSpec)
        val height = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(width, height)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        centerX = w / 2f
        centerY = h / 2f
        val halfTrackH = trackHeightPx / 2f
        trackRect.set(
            paddingLeft.toFloat() + strokeWidthPx,
            centerY - halfTrackH,
            w.toFloat() - paddingRight - strokeWidthPx,
            centerY + halfTrackH
        )
        val innerTrackPadding = (trackHeightPx - thumbDiameterPx) / 2f
        maxDragDistancePx = ((trackRect.width() / 2f) - innerTrackPadding - thumbRadiusPx)
            .coerceAtLeast(1f)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (isShown && !hasTriggered) {
            startChevronAnimation()
        }
    }

    override fun onDetachedFromWindow() {
        stopAllAnimations()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && isAttachedToWindow && !hasTriggered) {
            startChevronAnimation()
        } else {
            stopAllAnimations()
        }
    }

    fun resetSlider() {
        hasTriggered = false
        isDragging = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        crossedThresholdDir = 0
        hasTouchedOnce = false
        cancelSnapAndHint()
        dragOffsetPx = 0f
        hintOffsetPx = 0f
        if (isAttachedToWindow && isShown) {
            startChevronAnimation()
        }
        invalidate()
    }

    fun startIdleAnimations() {
        if (!hasTriggered && isShown && isAttachedToWindow) {
            startChevronAnimation()
        }
    }

    fun pauseAnimations() {
        stopAllAnimations()
    }

    fun playHintShimmer() {
        if (hasTriggered || hasTouchedOnce || isDragging || !isAttachedToWindow || !isShown) return
        hintAnimator?.cancel()
        val nudge = dp(7f)
        hintAnimator = ValueAnimator.ofFloat(0f, nudge, -nudge, 0f).apply {
            duration = 950L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (!isDragging && !hasTriggered) {
                    hintOffsetPx = anim.animatedValue as Float
                    invalidate()
                }
            }
            start()
        }
    }

    private fun startChevronAnimation() {
        if (chevronAnimator?.isRunning == true) return
        chevronAnimator?.cancel()
        chevronAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1600L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                chevronPhase = anim.animatedValue as Float
                if (!hasTriggered) invalidate()
            }
            start()
        }
    }

    private fun cancelSnapAndHint() {
        snapAnimator?.cancel()
        snapAnimator = null
        hintAnimator?.cancel()
        hintAnimator = null
    }

    private fun stopAllAnimations() {
        chevronAnimator?.cancel()
        chevronAnimator = null
        cancelSnapAndHint()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || hasTriggered) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val tx = event.x
                val ty = event.y
                val currentThumbX = centerX + dragOffsetPx
                val dist = hypot(tx - currentThumbX, ty - centerY)
                if (dist <= touchHitRadiusPx + dp(6f)) {
                    activePointerId = event.getPointerId(0)
                    downTouchX = tx - dragOffsetPx
                    isDragging = true
                    hasTouchedOnce = true
                    crossedThresholdDir = 0
                    cancelSnapAndHint()
                    hintOffsetPx = 0f
                    parent?.requestDisallowInterceptTouchEvent(true)
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    invalidate()
                    return true
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDragging || activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return false
                val rawOffset = event.getX(idx) - downTouchX
                dragOffsetPx = rawOffset.coerceIn(-maxDragDistancePx, maxDragDistancePx)

                val progress = dragOffsetPx / maxDragDistancePx
                val newDir = when {
                    progress >= COMMIT_THRESHOLD -> 1
                    progress <= -COMMIT_THRESHOLD -> -1
                    else -> 0
                }
                if (newDir != 0 && newDir != crossedThresholdDir) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                crossedThresholdDir = newDir
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val pointerIdx = event.actionIndex
                val pointerId = event.getPointerId(pointerIdx)
                if (pointerId == activePointerId) {
                    val newIdx = if (pointerIdx == 0) 1 else 0
                    if (newIdx < event.pointerCount) {
                        activePointerId = event.getPointerId(newIdx)
                        downTouchX = event.getX(newIdx) - dragOffsetPx
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!isDragging) return false
                isDragging = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                parent?.requestDisallowInterceptTouchEvent(false)

                val progress = dragOffsetPx / maxDragDistancePx
                when {
                    progress >= COMMIT_THRESHOLD -> commitAction(isAnswer = true)
                    progress <= -COMMIT_THRESHOLD -> commitAction(isAnswer = false)
                    else -> springBackToCenter()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (!isDragging) return false
                isDragging = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
                parent?.requestDisallowInterceptTouchEvent(false)
                springBackToCenter()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun commitAction(isAnswer: Boolean) {
        if (hasTriggered) return
        hasTriggered = true
        chevronAnimator?.cancel()
        chevronAnimator = null
        hintAnimator?.cancel()
        hintAnimator = null

        performHapticFeedback(
            if (isAnswer) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.REJECT
        )

        val targetOffset = if (isAnswer) maxDragDistancePx else -maxDragDistancePx
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofFloat(dragOffsetPx, targetOffset).apply {
            duration = 140L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                dragOffsetPx = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled && isAttachedToWindow) {
                        if (isAnswer) onAnswer?.invoke() else onDecline?.invoke()
                    }
                }
            })
            start()
        }
    }

    private fun springBackToCenter() {
        crossedThresholdDir = 0
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofFloat(dragOffsetPx, 0f).apply {
            duration = 260L
            interpolator = OvershootInterpolator(1.1f)
            addUpdateListener { anim ->
                dragOffsetPx = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val effectiveOffset = (dragOffsetPx + hintOffsetPx).coerceIn(-maxDragDistancePx, maxDragDistancePx)
        val progress = (effectiveOffset / maxDragDistancePx).coerceIn(-1f, 1f)
        val absProgress = abs(progress)

        // 1. Track fill & border interpolated smoothly toward emerald (right) or coral (left)
        val targetColor = if (progress >= 0f) answerColor else declineColor
        val tintTrack = ColorUtils.setAlphaComponent(targetColor, 108)
        val tintBorder = ColorUtils.setAlphaComponent(targetColor, 195)

        trackFillPaint.color = argbEvaluator.evaluate(absProgress, trackFillNeutral, tintTrack) as Int
        trackBorderPaint.color = argbEvaluator.evaluate(absProgress, trackBorderNeutral, tintBorder) as Int
        canvas.drawRoundRect(trackRect, trackCornerPx, trackCornerPx, trackFillPaint)
        canvas.drawRoundRect(trackRect, trackCornerPx, trackCornerPx, trackBorderPaint)

        // 2. End target icons (Decline on left, Answer on right)
        val endMargin = trackHeightPx / 2f
        val leftIconCenterX = trackRect.left + endMargin
        val rightIconCenterX = trackRect.right - endMargin

        val leftEmphasis = if (progress < 0f) (-progress) else 0f
        val rightEmphasis = if (progress > 0f) progress else 0f
        val leftAlpha = if (progress > 0f) (1f - progress * 1.4f).coerceIn(0f, 1f) else (0.72f + leftEmphasis * 0.28f)
        val rightAlpha = if (progress < 0f) (1f + progress * 1.4f).coerceIn(0f, 1f) else (0.72f + rightEmphasis * 0.28f)

        drawVectorIcon(
            canvas = canvas,
            icon = endDeclineIcon,
            cx = leftIconCenterX,
            cy = centerY,
            sizePx = endIconSizePx * (1f + leftEmphasis * 0.16f),
            tintColor = argbEvaluator.evaluate(leftEmphasis, ColorUtils.setAlphaComponent(declineColor, 220), whiteColor) as Int,
            alphaFraction = leftAlpha
        )
        drawVectorIcon(
            canvas = canvas,
            icon = endAnswerIcon,
            cx = rightIconCenterX,
            cy = centerY,
            sizePx = endIconSizePx * (1f + rightEmphasis * 0.16f),
            tintColor = argbEvaluator.evaluate(rightEmphasis, ColorUtils.setAlphaComponent(answerColor, 220), whiteColor) as Int,
            alphaFraction = rightAlpha
        )

        // 3. Traveling animated chevrons outward from center thumb
        val leftChevronFade = (1f - rightEmphasis * 1.6f).coerceIn(0f, 1f) * (1f - leftEmphasis * 0.85f).coerceIn(0f, 1f)
        val rightChevronFade = (1f - leftEmphasis * 1.6f).coerceIn(0f, 1f) * (1f - rightEmphasis * 0.85f).coerceIn(0f, 1f)

        val innerEdgeClearance = thumbRadiusPx + dp(14f)
        val leftStart = centerX - innerEdgeClearance
        val rightStart = centerX + innerEdgeClearance

        for (i in 0 until 3) {
            val wave = ((sin(((chevronPhase * 2.0 * PI) - (i * 0.95))).toFloat() + 1f) * 0.5f)
            val baseAlpha = (0.20f + wave * 0.58f)

            val lx = leftStart - (i * chevronSpacingPx)
            if (lx > leftIconCenterX + dp(18f) && leftChevronFade > 0.02f) {
                chevronPaint.color = ColorUtils.setAlphaComponent(
                    declineColor,
                    (baseAlpha * leftChevronFade * 255f).toInt().coerceIn(0, 255)
                )
                drawChevron(canvas, lx, centerY, pointingRight = false)
            }

            val rx = rightStart + (i * chevronSpacingPx)
            if (rx < rightIconCenterX - dp(18f) && rightChevronFade > 0.02f) {
                chevronPaint.color = ColorUtils.setAlphaComponent(
                    answerColor,
                    (baseAlpha * rightChevronFade * 255f).toInt().coerceIn(0, 255)
                )
                drawChevron(canvas, rx, centerY, pointingRight = true)
            }
        }

        // 4. Center elevated thumb handle with soft shadow + color/icon morphing
        val thumbCx = centerX + effectiveOffset
        canvas.drawCircle(thumbCx, centerY + dp(2f), thumbRadiusPx, thumbShadowPaint)

        val thumbColor = argbEvaluator.evaluate(absProgress, thumbNeutralFill, targetColor) as Int
        thumbPaint.color = thumbColor
        canvas.drawCircle(thumbCx, centerY, thumbRadiusPx, thumbPaint)

        if (absProgress >= COMMIT_THRESHOLD) {
            thumbGlowPaint.color = ColorUtils.setAlphaComponent(whiteColor, 200)
            canvas.drawCircle(thumbCx, centerY, thumbRadiusPx - dp(1f), thumbGlowPaint)
        }

        // Rotate phone icon smoothly toward hang-up orientation when dragged left
        val iconRotationDeg = if (progress < 0f) (-progress * 135f) else 0f
        val thumbIconTint = argbEvaluator.evaluate(absProgress, thumbNeutralIcon, whiteColor) as Int
        canvas.save()
        canvas.rotate(iconRotationDeg, thumbCx, centerY)
        drawVectorIcon(
            canvas = canvas,
            icon = thumbCallIcon,
            cx = thumbCx,
            cy = centerY,
            sizePx = thumbIconSizePx,
            tintColor = thumbIconTint,
            alphaFraction = 1f
        )
        canvas.restore()
    }

    private fun drawChevron(canvas: Canvas, cx: Float, cy: Float, pointingRight: Boolean) {
        val dx = if (pointingRight) chevronHalfSizePx else -chevronHalfSizePx
        chevronPath.reset()
        chevronPath.moveTo(cx - dx * 0.55f, cy - chevronHalfSizePx)
        chevronPath.lineTo(cx + dx * 0.55f, cy)
        chevronPath.lineTo(cx - dx * 0.55f, cy + chevronHalfSizePx)
        canvas.drawPath(chevronPath, chevronPaint)
    }

    private fun drawVectorIcon(
        canvas: Canvas,
        icon: Drawable?,
        cx: Float,
        cy: Float,
        sizePx: Float,
        tintColor: Int,
        alphaFraction: Float
    ) {
        if (icon == null || alphaFraction <= 0.01f) return
        val half = sizePx / 2f
        DrawableCompat.setTint(icon, tintColor)
        icon.alpha = (alphaFraction.coerceIn(0f, 1f) * 255f).toInt()
        icon.setBounds(
            (cx - half).toInt(),
            (cy - half).toInt(),
            (cx + half).toInt(),
            (cy + half).toInt()
        )
        icon.draw(canvas)
    }

    private fun dp(value: Float): Float {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            resources.displayMetrics
        )
    }

    companion object {
        private const val COMMIT_THRESHOLD = 0.72f
        private const val ACTION_ANSWER_ID = 0x53470001
        private const val ACTION_DECLINE_ID = 0x53470002
    }
}
