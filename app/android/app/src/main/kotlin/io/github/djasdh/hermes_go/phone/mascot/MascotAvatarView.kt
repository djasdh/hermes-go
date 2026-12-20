package io.github.djasdh.hermes_go.phone.mascot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import io.github.djasdh.hermes_go.phone.a11y.OverlayMotion

/**
 * 吉祥物头像原生绘制：蓝色径向渐变球 + 白色椭圆/弧线眼睛。
 *
 * 窗口固定 52dp，球体按设计稿映射为 44dp 基准直径（呼吸/思考时放大到约 46~47.4dp，
 * 始终落在 52dp 窗内）。动效只依据现有 [mood] 与 [speaking] 驱动；窗口不可见、未挂载
 * 或系统关闭动画（移除动画/动画缩放为 0）时停止 ValueAnimator 并绘制静止帧。
 */
internal class MascotAvatarView(context: Context) : View(context) {
    var mood: MascotMood? = null
        set(value) {
            if (field == value) return
            field = value
            syncAnimation()
            invalidate()
        }

    /** 当前展示的是实时更新的内容：说话三段轻中强波浪。 */
    var speaking = false
        set(value) {
            if (field == value) return
            field = value
            syncAnimation()
            invalidate()
        }

    private val density = resources.displayMetrics.density
    /** 设计稿中主体直径 260 映射为 44dp。 */
    private val baseBallDiameterPx = BALL_DIAMETER_DP * density

    private val ballPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            MascotAvatarArt.BALL_CENTER,
            MascotAvatarArt.BALL_CENTER,
            MascotAvatarArt.BALL_RADIUS,
            intArrayOf(COLOR_CENTER, COLOR_EDGE),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val happyEyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = MascotAvatarArt.EYE_HAPPY_STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val eyeRect = RectF()
    private val happyPath = Path()
    // 从「说话-轻」图层提取一个 30° 的贝塞尔轮廓，重复拼成完整的十二瓣波形。
    private val wavePath = Path().apply {
        moveTo(-20.0634f, -119.2878f)
        for (i in 0 until 12) {
            val angle = Math.toRadians(i * 30.0)
            val c = kotlin.math.cos(angle).toFloat()
            val s = kotlin.math.sin(angle).toFloat()
            fun curve(x: Float, y: Float, a: Float, b: Float, u: Float, v: Float) {
                cubicTo(x * c - y * s, x * s + y * c, a * c - b * s, a * s + b * c, u * c - v * s, u * s + v * c)
            }
            curve(-7.8891f, -127.3049f, 7.8891f, -127.3049f, 20.0634f, -119.2878f)
            curve(26.6304f, -114.9633f, 34.419f, -112.8764f, 42.2685f, -113.338f)
        }
        close()
    }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_EDGE }

    private var visible = false
    private var phase = 0f
    private var animator: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        syncAnimation()
    }

    override fun onDetachedFromWindow() {
        visible = false
        syncAnimation()
        super.onDetachedFromWindow()
    }

    private fun syncAnimation() {
        if (!visible || !OverlayMotion.on()) {
            animator?.cancel()
            animator = null
            phase = if (visible && mood == MascotMood.WAITING) 0.5f else 0f
            invalidate()
            return
        }
        val period = MascotAvatarArt.periodMs(mood, speaking)
        if (animator?.duration == period) return
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = period
            repeatCount = if (!speaking && mood == MascotMood.HAPPY) 0 else ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                val next = it.animatedFraction
                if (!speaking && (mood == null || mood == MascotMood.IDLE) && next >= phase) {
                    // 只在呼吸和眨眼发生时重绘；静置阶段跳过绘制。
                    if ((next - phase) * period < 50f) return@addUpdateListener
                    if (next * period < 3000f || (phase * period >= 4000f && next * period < 5800f)) {
                        return@addUpdateListener
                    }
                }
                phase = next
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pose = MascotAvatarArt.pose(mood, speaking, phase)

        // 把设计稿 320×320 的圆心映射到视图中心；主体直径按 44dp 基准缩放。
        val unit = baseBallDiameterPx / MascotAvatarArt.BALL_SIZE
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(unit, unit)
        canvas.translate(-MascotAvatarArt.BALL_CENTER, -MascotAvatarArt.BALL_CENTER)

        drawBall(canvas, pose)
        drawEyes(canvas, pose)
        canvas.restore()
    }

    private fun drawBall(canvas: Canvas, pose: MascotAvatarPose) {
        canvas.save()
        canvas.translate(pose.ballOffsetX, pose.ballOffsetY)
        if (pose.waveSize > 0f) {
            canvas.save()
            canvas.translate(MascotAvatarArt.BALL_CENTER, MascotAvatarArt.BALL_CENTER)
            canvas.scale(pose.waveSize / 265f, pose.waveSize / 265f)
            canvas.drawPath(wavePath, wavePaint)
            canvas.restore()
        }
        if (pose.ballScaleX != 1f || pose.ballScaleY != 1f) {
            canvas.scale(
                pose.ballScaleX,
                pose.ballScaleY,
                MascotAvatarArt.BALL_CENTER,
                MascotAvatarArt.BALL_CENTER,
            )
        }
        canvas.drawCircle(
            MascotAvatarArt.BALL_CENTER,
            MascotAvatarArt.BALL_CENTER,
            MascotAvatarArt.BALL_RADIUS,
            ballPaint,
        )
        canvas.restore()
    }

    private fun drawEyes(canvas: Canvas, pose: MascotAvatarPose) {
        canvas.save()
        canvas.translate(pose.eyeOffsetX, pose.eyeOffsetY)
        if (pose.eyeTilt != 0f) {
            canvas.rotate(pose.eyeTilt, MascotAvatarArt.BALL_CENTER, MascotAvatarArt.EYE_CENTER_Y)
        }
        val leftCenter = MascotAvatarArt.EYE_LEFT + MascotAvatarArt.EYE_WIDTH / 2f
        val rightCenter = MascotAvatarArt.EYE_RIGHT + MascotAvatarArt.EYE_WIDTH / 2f
        if (pose.happyEyes) {
            drawHappyEye(canvas, leftCenter)
            drawHappyEye(canvas, rightCenter)
        } else {
            drawOvalEye(canvas, MascotAvatarArt.EYE_LEFT, pose.eyeScaleY)
            drawOvalEye(canvas, MascotAvatarArt.EYE_RIGHT, pose.eyeScaleY)
        }
        canvas.restore()
    }

    private fun drawOvalEye(canvas: Canvas, left: Float, scaleY: Float) {
        val height = MascotAvatarArt.EYE_HEIGHT * scaleY
        val top = MascotAvatarArt.EYE_CENTER_Y - height / 2f
        eyeRect.set(left, top, left + MascotAvatarArt.EYE_WIDTH, top + height)
        canvas.drawOval(eyeRect, eyePaint)
    }

    private fun drawHappyEye(canvas: Canvas, centerX: Float) {
        val half = MascotAvatarArt.EYE_HAPPY_WIDTH / 2f
        val top = MascotAvatarArt.EYE_CENTER_Y - 15f
        val bottom = MascotAvatarArt.EYE_CENTER_Y + 7f
        happyPath.reset()
        happyPath.moveTo(centerX - half, bottom)
        happyPath.cubicTo(
            centerX - half * 0.92f, top + 4.5f,
            centerX - half * 0.45f, top,
            centerX, top,
        )
        happyPath.cubicTo(
            centerX + half * 0.45f, top,
            centerX + half * 0.92f, top + 4.5f,
            centerX + half, bottom,
        )
        canvas.drawPath(happyPath, happyEyePaint)
    }

    private companion object {
        const val BALL_DIAMETER_DP = 44f
        val COLOR_CENTER = 0xFF0000F2.toInt()
        val COLOR_EDGE = 0xFF00008C.toInt()
    }
}
