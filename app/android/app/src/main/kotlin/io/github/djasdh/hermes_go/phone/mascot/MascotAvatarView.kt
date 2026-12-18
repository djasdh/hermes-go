package io.github.djasdh.hermes_go.phone.mascot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.view.View
import android.view.animation.LinearInterpolator
import io.github.djasdh.hermes_go.R
import io.github.djasdh.hermes_go.phone.a11y.OverlayMotion
import kotlin.math.PI
import kotlin.math.cos

/** 只绘制透明前景；动画随系统设置和窗口可见性启停。 */
internal class MascotAvatarView(context: Context) : View(context) {
    private val brand = requireNotNull(context.getDrawable(R.drawable.ic_launcher_foreground)).mutate()

    var mood: MascotMood? = null
        set(value) {
            if (field == value) return
            field = value
            syncAnimation()
            invalidate()
        }

    /** 当前展示的是实时更新的内容：头像轻微脉动。 */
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
        // 启动图标为自适应蒙版留了空白，放大前景以填满触摸区域。
        val pulse = if (animator != null) (0.5 + 0.5 * cos(2 * PI * phase)).toFloat() else 0f
        val scale = 1.68f - 0.05f * pulse
        canvas.save()
        canvas.scale(scale, scale, width / 2f, height / 2f)
        brand.setBounds(0, 0, width, height)
        brand.draw(canvas)
        canvas.restore()
    }
}
