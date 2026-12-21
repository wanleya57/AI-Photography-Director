package com.dafeiyu.photodirector.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.dafeiyu.photodirector.guidance.BodyObservation2D
import com.dafeiyu.photodirector.guidance.GuidanceCue
import com.dafeiyu.photodirector.guidance.GuidanceDecision
import com.dafeiyu.photodirector.guidance.Keypoint2D
import com.dafeiyu.photodirector.guidance.NormalizedBox
import com.dafeiyu.photodirector.guidance.ReadinessState
import com.dafeiyu.photodirector.guidance.StandingZoneNorm
import com.dafeiyu.photodirector.guidance.SubjectCountStatus
import kotlin.math.hypot

/**
 * Interactive 2D framing overlay aligned 1:1 with [AspectRatioSurfaceView] (`P_CANONICAL_NORM`):
 * - Visualizes confirmed standing zone, target half-body box, live shoulder/hip/nose landmarks,
 *   and large cast-friendly countdown digits (`3` / `2` / `1`).
 * - Supports single-tap repositioning of the custom target box inside the standing zone.
 */
class FramingOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var aspectRatio = 0f
    private var standingZone: StandingZoneNorm = StandingZoneNorm(0.15, 0.85, confirmed = true)
    private var targetBox: NormalizedBox = NormalizedBox(0.30, 0.14, 0.70, 0.86)
    private var latestObservation: BodyObservation2D? = null
    private var latestDecision: GuidanceDecision? = null
    private var countdownSec: Int? = null
    private var targetLabel: String = "目标框（点画面可移位）"
    private var isCustomBox: Boolean = false

    private var downX = 0f
    private var downY = 0f
    private var downActive = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    var onTapNormalized: ((normX: Double, normY: Double) -> Unit)? = null

    private val density = resources.displayMetrics.density

    private val outsideShadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val zoneLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(8f * density, 6f * density), 0f)
    }
    private val boxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFE082")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFE082")
        style = Paint.Style.STROKE
        strokeWidth = 4.5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * density
    }
    private val skeletonLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E676")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val keypointFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E676")
        style = Paint.Style.FILL
    }
    private val hipFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#40C4FF")
        style = Paint.Style.FILL
    }
    private val noseFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD740")
        style = Paint.Style.FILL
    }
    private val countdownHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(165, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val countdownTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#69F0AE")
        textSize = 96f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val boxRect = RectF()
    private val badgeRect = RectF()

    fun setAspectRatio(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val ratio = width.toFloat() / height.toFloat()
        if (ratio != aspectRatio) {
            aspectRatio = ratio
            requestLayout()
        }
    }

    fun updateOverlay(
        standingZone: StandingZoneNorm,
        targetBox: NormalizedBox,
        observation: BodyObservation2D?,
        decision: GuidanceDecision?,
        countdownRemainingSec: Int?,
        label: String,
        custom: Boolean,
    ) {
        this.standingZone = standingZone
        this.targetBox = targetBox
        this.latestObservation = observation
        this.latestDecision = decision
        this.countdownSec = countdownRemainingSec
        this.targetLabel = label
        this.isCustomBox = custom
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        if (aspectRatio <= 0f || width == 0 || height == 0) {
            setMeasuredDimension(width, height)
            return
        }
        val viewRatio = width.toFloat() / height.toFloat()
        if (aspectRatio > viewRatio) {
            setMeasuredDimension(width, (width / aspectRatio).toInt().coerceAtLeast(1))
        } else {
            setMeasuredDimension((height * aspectRatio).toInt().coerceAtLeast(1), height)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (onTapNormalized == null || width <= 0 || height <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                downActive = true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (downActive && hypot(event.x - downX, event.y - downY) > touchSlop) {
                    downActive = false
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (downActive) {
                    downActive = false
                    val nx = (event.x / width.toFloat()).toDouble().coerceIn(0.0, 1.0)
                    val ny = (event.y / height.toFloat()).toDouble().coerceIn(0.0, 1.0)
                    performClick()
                    onTapNormalized?.invoke(nx, ny)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                downActive = false
                return false
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 1. Confirmed standing zone boundaries
        val zoneLeft = (standingZone.minX * w).toFloat()
        val zoneRight = (standingZone.maxX * w).toFloat()
        if (zoneLeft > 0f) canvas.drawRect(0f, 0f, zoneLeft, h, outsideShadePaint)
        if (zoneRight < w) canvas.drawRect(zoneRight, 0f, w, h, outsideShadePaint)
        canvas.drawLine(zoneLeft, 0f, zoneLeft, h, zoneLinePaint)
        canvas.drawLine(zoneRight, 0f, zoneRight, h, zoneLinePaint)

        // 2. Target box with readiness-coded color + corner brackets + center reticle
        val boxColor = resolveBoxColor()
        boxStrokePaint.color = boxColor
        cornerPaint.color = boxColor
        boxRect.set(
            (targetBox.left * w).toFloat(),
            (targetBox.top * h).toFloat(),
            (targetBox.right * w).toFloat(),
            (targetBox.bottom * h).toFloat(),
        )
        canvas.drawRect(boxRect, boxStrokePaint)
        drawCorners(canvas, boxRect, minOf(boxRect.width(), boxRect.height()) * 0.14f)

        val cx = boxRect.centerX()
        val cy = boxRect.centerY()
        val cross = 10f * density
        canvas.drawLine(cx - cross, cy, cx + cross, cy, crosshairPaint)
        canvas.drawLine(cx, cy - cross, cx, cy + cross, crosshairPaint)

        // Target tag badge
        val tag = if (isCustomBox) "自选框 | $targetLabel" else targetLabel
        val textW = labelTextPaint.measureText(tag)
        val padH = 6f * density
        val padV = 4f * density
        val badgeTop = (boxRect.top + 6f * density).coerceAtMost(h - 28f * density)
        val badgeLeft = (boxRect.left + 6f * density).coerceIn(4f * density, (w - textW - padH * 2f - 4f * density).coerceAtLeast(4f * density))
        badgeRect.set(badgeLeft, badgeTop, badgeLeft + textW + padH * 2f, badgeTop + labelTextPaint.textSize + padV * 2f)
        canvas.drawRoundRect(badgeRect, 4f * density, 4f * density, labelBgPaint)
        canvas.drawText(tag, badgeRect.left + padH, badgeRect.bottom - padV - 2f * density, labelTextPaint)

        // 3. Live 2D body keypoints (shoulders, midpoint, visible hips, nose)
        val obs = latestObservation
        if (obs != null && obs.subjectStatus == SubjectCountStatus.SINGLE_CONFIRMED) {
            drawSkeleton(canvas, obs, w, h, boxColor)
        }

        // 4. Cast-friendly centered countdown digit
        val cd = countdownSec
        if (cd != null && cd > 0) {
            val radius = 64f * density
            canvas.drawCircle(w * 0.5f, h * 0.5f, radius, countdownHaloPaint)
            val fm = countdownTextPaint.fontMetrics
            val baseline = h * 0.5f - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(cd.toString(), w * 0.5f, baseline, countdownTextPaint)
        }
    }

    private fun resolveBoxColor(): Int {
        if (countdownSec != null) return Color.parseColor("#69F0AE")
        val dec = latestDecision ?: return Color.parseColor("#FFE082")
        return when (dec.readiness) {
            ReadinessState.READY -> Color.parseColor("#69F0AE")
            ReadinessState.HOLD -> when (dec.cue) {
                GuidanceCue.HOLD_STILL -> Color.parseColor("#FFD54F")
                GuidanceCue.MOVE_LEFT_A_BIT, GuidanceCue.MOVE_RIGHT_A_BIT, GuidanceCue.ADJUST_POSE ->
                    Color.parseColor("#4FC3F7")
                GuidanceCue.OBSERVATION_MISSING -> Color.parseColor("#FF8A65")
            }
            ReadinessState.UNKNOWN -> {
                if (dec.reason.contains("multiple") || dec.reason.contains("out_of_frame") || dec.reason.contains("missing")) {
                    Color.parseColor("#FF8A65")
                } else {
                    Color.parseColor("#FFE082")
                }
            }
        }
    }

    private fun drawCorners(canvas: Canvas, r: RectF, len: Float) {
        canvas.drawLine(r.left, r.top, r.left + len, r.top, cornerPaint)
        canvas.drawLine(r.left, r.top, r.left, r.top + len, cornerPaint)

        canvas.drawLine(r.right, r.top, r.right - len, r.top, cornerPaint)
        canvas.drawLine(r.right, r.top, r.right, r.top + len, cornerPaint)

        canvas.drawLine(r.left, r.bottom, r.left + len, r.bottom, cornerPaint)
        canvas.drawLine(r.left, r.bottom, r.left, r.bottom - len, cornerPaint)

        canvas.drawLine(r.right, r.bottom, r.right - len, r.bottom, cornerPaint)
        canvas.drawLine(r.right, r.bottom, r.right, r.bottom - len, cornerPaint)
    }

    private fun drawSkeleton(canvas: Canvas, obs: BodyObservation2D, w: Float, h: Float, accentColor: Int) {
        skeletonLinePaint.color = accentColor
        keypointFillPaint.color = accentColor
        val ls = obs.leftShoulder?.takeIf(::kpVisible)
        val rs = obs.rightShoulder?.takeIf(::kpVisible)
        val lh = obs.leftHip?.takeIf(::kpVisible)
        val rh = obs.rightHip?.takeIf(::kpVisible)

        val dotR = 6f * density
        if (ls != null && rs != null) {
            val lsX = (ls.x * w).toFloat()
            val lsY = (ls.y * h).toFloat()
            val rsX = (rs.x * w).toFloat()
            val rsY = (rs.y * h).toFloat()
            canvas.drawLine(rsX, rsY, lsX, lsY, skeletonLinePaint)
            canvas.drawCircle(lsX, lsY, dotR, keypointFillPaint)
            canvas.drawCircle(rsX, rsY, dotR, keypointFillPaint)
            val midX = (lsX + rsX) * 0.5f
            val midY = (lsY + rsY) * 0.5f
            canvas.drawCircle(midX, midY, dotR * 1.15f, noseFillPaint)

            if (lh != null && rh != null) {
                // Draw clean torso centerline to pelvis midpoint instead of BlazePose's narrow internal
                // femoral-head crossbar (landmarks 23/24 are ~0.53x shoulder width, narrower than outer hips).
                val hipMidX = ((lh.x + rh.x) * 0.5 * w).toFloat()
                val hipMidY = ((lh.y + rh.y) * 0.5 * h).toFloat()
                canvas.drawLine(midX, midY, hipMidX, hipMidY, skeletonLinePaint)
                canvas.drawCircle(hipMidX, hipMidY, dotR * 0.95f, hipFillPaint)
            }
        }
    }

    private fun kpVisible(kp: Keypoint2D): Boolean =
        kp.valid && kp.x.isFinite() && kp.y.isFinite() && kp.visibility >= 0.50 && kp.presence >= 0.50
}
