package io.github.djasdh.hermes_go.phone.mascot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.LinearInterpolator
import io.github.djasdh.hermes_go.R
import io.github.djasdh.hermes_go.phone.a11y.OverlayMotion
import io.github.djasdh.hermes_go.phone.a11y.OverlayPalette
import io.github.djasdh.hermes_go.phone.a11y.dp
import io.github.djasdh.hermes_go.phone.a11y.dpf
import io.github.djasdh.hermes_go.phone.a11y.softShadow
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * 吉祥物头像：直接复用现有 Hermes 品牌素材 `ic_launcher_foreground`（莱茵橙软体形象），
 * 放在与手机操控浮层一致的深色岛屿圆盘上，带轻微呼吸 / 说话脉动与状态环。
 *
 * 通用组件：只依赖 [OverlayPalette] 和 [MascotMood]/[MascotNoticeKind]，不关心业务与会话。
 * 动画跟随系统「移除动画」设置；不可见或销毁时自动停掉动画。
 */
internal class MascotAvatarView(context: Context) : View(context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val orbit = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private val brand: Drawable? = runCatching { context.getDrawable(R.drawable.ic_launcher_foreground)?.mutate() }.getOrNull()

    var palette: OverlayPalette = OverlayPalette.LIGHT
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var mood: MascotMood? = null
        set(value) {
            if (field == value) return
            field = value
            syncAnimation()
            invalidate()
        }

    /** 当前展示的是会说话/实时更新的内容：头像轻微脉动。 */
    var speaking = false
        set(value) {
            if (field == value) return
            field = value
            syncAnimation()
            invalidate()
        }

    private var visible = false
    private var phase = 0f
    private var animator: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        softShadow(palette, 6f)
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

    private fun wantAnimation(): Boolean =
        visible && OverlayMotion.on() && (speaking || mood == MascotMood.WORKING || mood == MascotMood.THINKING || mood == MascotMood.WAITING)

    private fun syncAnimation() {
        if (!wantAnimation()) {
            animator?.cancel()
            animator = null
            phase = 0f
            invalidate()
            return
        }
        if (animator != null) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_800L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = (it.animatedValue as Float).coerceIn(0f, 1f)
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val c = palette
        val cx = width / 2f
        val cy = height / 2f
        val radius = minOf(width, height) / 2f
        // 呼吸：说话/工作时轻微起伏，静止时安静。
        val pulse = if (animator != null) (0.5f + 0.5f * cos(2 * PI * phase)).toFloat() else 0f
        val scale = 1f - 0.03f * pulse

        canvas.save()
        canvas.scale(scale, scale, cx, cy)

        // 深色岛屿圆盘 + 顶缘高光，与悬浮条一致。
        fill.color = c.surfaceTop
        fill.alpha = 255
        canvas.drawCircle(cx, cy, radius - context.dp(1), fill)
        disc.color = c.surfaceBottom
        disc.alpha = 70
        canvas.drawCircle(cx, cy, radius - context.dp(4), disc)
        ring.strokeWidth = context.dpf(1.2f)
        ring.color = c.hairline
        canvas.drawCircle(cx, cy, radius - context.dpf(1.2f), ring)
        ring.color = c.rim
        ring.alpha = 120
        canvas.drawArc(cx - radius + context.dp(2), cy - radius + context.dp(2),
            cx + radius - context.dp(2), cy + radius - context.dp(2), 205f, 130f, false, ring)
        ring.alpha = 255

        // 现有品牌素材：居中放在圆盘的 78% 区域。
        val inset = radius * 0.11f
        val side = (radius - inset) * 2f * 0.92f
        val left = (cx - side / 2f).roundToInt()
        val top = (cy - side / 2f).roundToInt()
        val drawable = brand
        if (drawable != null) {
            drawable.setBounds(left, top, left + side.roundToInt(), top + side.roundToInt())
            drawable.alpha = 255
            drawable.draw(canvas)
        } else {
            // 素材缺失时的兜底：与品牌一致的橙色软体与两只深色眼睛。
            fill.color = 0xFFF4762B.toInt()
            canvas.drawCircle(cx, cy, radius * 0.58f, fill)
            dot.color = 0xFF1B202A.toInt()
            val eyeW = radius * 0.12f
            val eyeH = radius * 0.24f
            box.set(cx - radius * 0.22f - eyeW / 2, cy - eyeH / 2, cx - radius * 0.22f + eyeW / 2, cy + eyeH / 2)
            canvas.drawRoundRect(box, eyeW / 2, eyeW / 2, dot)
            box.set(cx + radius * 0.22f - eyeW / 2, cy - eyeH / 2, cx + radius * 0.22f + eyeW / 2, cy + eyeH / 2)
            canvas.drawRoundRect(box, eyeW / 2, eyeW / 2, dot)
        }

        // 状态环：等待/思考/工作时在右下角呼吸；不说话时保持安静。
        val active = speaking || mood == MascotMood.WORKING || mood == MascotMood.WAITING || mood == MascotMood.THINKING
        if (active) {
            val ringR = radius - context.dpf(3.5f)
            orbit.strokeWidth = context.dpf(2f)
            orbit.color = c.accent
            orbit.alpha = (110 + 130 * pulse).roundToInt().coerceIn(0, 255)
            canvas.drawArc(cx - ringR, cy - ringR, cx + ringR, cy + ringR, -90f + 360f * phase, 86f, false, orbit)
        }
        if (speaking) {
            // 说话时右上角的小光点。
            val ox = cx + radius * 0.62f
            val oy = cy - radius * 0.62f
            dot.color = c.surfaceTop
            canvas.drawCircle(ox, oy, context.dpf(5.5f), dot)
            dot.color = c.accent
            dot.alpha = (160 + 95 * pulse).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(ox, oy, context.dpf(3.6f), dot)
            dot.alpha = 255
        }
        canvas.restore()
    }
}
