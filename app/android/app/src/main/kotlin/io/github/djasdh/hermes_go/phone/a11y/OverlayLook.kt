// Portions derived from Libraries.dev Border beam (https://github.com/Jakubantalik/Libraries.dev), MIT, Copyright (c) 2026 Jakub Antalik. See THIRD_PARTY_NOTICES.md.

package io.github.djasdh.hermes_go.phone.a11y

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.view.animation.PathInterpolator
import kotlin.math.roundToInt

internal class OverlayPalette(
    val surfaceTop: Int, val surfaceBottom: Int, val hairline: Int, val rim: Int, val shadow: Int,
    val ink: Int, val muted: Int, val faint: Int,
    val accent: Int, val accentSoft: Int, val onAccentSoft: Int, val onAccent: Int,
    val tonal: Int, val field: Int, val ripple: Int, val outline: Int,
    val danger: Int, val dangerSoft: Int, val onDangerSoft: Int,
    val dark: Boolean,
) {
    companion object {
        val LIGHT = OverlayPalette(
            surfaceTop = 0xFFFDFDFF.toInt(), surfaceBottom = 0xFFF5F7FC.toInt(),
            hairline = 0x1A0B152D, rim = 0xE6FFFFFF.toInt(), shadow = 0xFF0B152D.toInt(),
            ink = 0xFF1E232E.toInt(), muted = 0xFF4F5562.toInt(), faint = 0xFF646974.toInt(),
            accent = 0xFF4B67B4.toInt(), accentSoft = 0xFFDEE8FF.toInt(), onAccentSoft = 0xFF213262.toInt(), onAccent = Color.WHITE,
            tonal = 0xFFECEFF6.toInt(), field = 0xFFEEF1F7.toInt(), ripple = 0x1F1E232E, outline = 0x3D0B152D,
            danger = 0xFFA54743.toInt(), dangerSoft = 0xFFFBE5E3.toInt(), onDangerSoft = 0xFF642724.toInt(),
            dark = false,
        )
        val DARK = OverlayPalette(
            surfaceTop = 0xFF2C313C.toInt(), surfaceBottom = 0xFF262A34.toInt(),
            hairline = 0x1AFFFFFF, rim = 0x24FFFFFF, shadow = 0xFF000000.toInt(),
            ink = 0xFFE6E9F0.toInt(), muted = 0xFFB6BBC5.toInt(), faint = 0xFF9A9EA9.toInt(),
            accent = 0xFF97B1F0.toInt(), accentSoft = 0xFF2E3C5F.toInt(), onAccentSoft = 0xFFD8E1F6.toInt(), onAccent = 0xFF121C34.toInt(),
            tonal = 0xFF393E4A.toInt(), field = 0xFF333844.toInt(), ripple = 0x2EFFFFFF, outline = 0x40FFFFFF,
            danger = 0xFFE69089.toInt(), dangerSoft = 0xFF4E2D2C.toInt(), onDangerSoft = 0xFFF8D9D7.toInt(),
            dark = true,
        )
    }
}

internal enum class MarkLook { RUNNING, PAUSED, WAITING, STOPPED }

internal object OverlayMotion {
    /** The app's emphasized curve (AppMotion.emphasized, M3 0.2 / 0 / 0 / 1). */
    val emphasized = PathInterpolator(0.2f, 0f, 0f, 1f)

    /** iOS-style long tail for things that travel (AppMotion.glide). */
    val glide = PathInterpolator(0.32f, 0.72f, 0f, 1f)

    /** Cross-fades of text and marks (AppMotion.quick). */
    const val QUICK_MS = 160L

    /** 系统设置 → 移除动画 sets the animator scale to 0. */
    fun on(): Boolean = if (Build.VERSION.SDK_INT >= 26) ValueAnimator.areAnimatorsEnabled() else true
}

internal fun Context.dp(v: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).roundToInt()

internal fun Context.dpf(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

/**
 * The control's line glyphs, on a 24-unit grid, drawn with a round-capped 1.75-unit stroke unless
 * filled: Phosphor-like, the weight of the app's own icons.
 */
internal enum class Glyph(val filled: Boolean) {
    PAUSE(true), PLAY(true), BACK(false),
    MINIMIZE(false);

    fun path(): Path = Path().apply {
        when (this@Glyph) {
            PAUSE -> {
                addRoundRect(RectF(7f, 5.5f, 10.5f, 18.5f), 1.5f, 1.5f, Path.Direction.CW)
                addRoundRect(RectF(13.5f, 5.5f, 17f, 18.5f), 1.5f, 1.5f, Path.Direction.CW)
            }
            PLAY -> {
                // A rounded triangle, its optical centre on the grid's centre.
                moveTo(9f, 6.2f)
                cubicTo(9f, 5.4f, 9.9f, 4.9f, 10.6f, 5.4f)
                lineTo(18.2f, 10.8f)
                cubicTo(18.8f, 11.2f, 18.8f, 12.8f, 18.2f, 13.2f)
                lineTo(10.6f, 18.6f)
                cubicTo(9.9f, 19.1f, 9f, 18.6f, 9f, 17.8f)
                close()
            }
            // 最小化: a short bar low in the square, the window's own minimise sign.
            MINIMIZE -> { moveTo(7f, 15f); lineTo(17f, 15f) }
            BACK -> {
                // 回到 Hermes Go: a U-turn arrow back to the upper left (Phosphor's ArrowUUpLeft).
                moveTo(7.5f, 12.75f); lineTo(3.5f, 8.75f); lineTo(7.5f, 4.75f)
                moveTo(3.5f, 8.75f); lineTo(15f, 8.75f)
                cubicTo(17.9f, 8.75f, 20.5f, 11.1f, 20.5f, 14f)
                cubicTo(20.5f, 16.9f, 17.9f, 19.25f, 15f, 19.25f)
                lineTo(8.5f, 19.25f)
            }
        }
    }

    companion object {
        private val cache = HashMap<Glyph, Path>()
        private val m = Matrix()
        private val out = Path()

        /** Draws [g] [size] px square centred on ([cx], [cy]) with [paint] (its colour and alpha as set). */
        fun draw(canvas: Canvas, g: Glyph, cx: Float, cy: Float, size: Float, paint: Paint, rotation: Float = 0f) {
            val base = cache.getOrPut(g) { g.path() }
            val s = size / 24f
            m.reset()
            m.setScale(s, s)
            m.postTranslate(cx - size / 2, cy - size / 2)
            if (rotation != 0f) m.postRotate(rotation, cx, cy)
            base.transform(m, out)
            if (g.filled) {
                paint.style = Paint.Style.FILL
            } else {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.75f * s
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeJoin = Paint.Join.ROUND
            }
            canvas.drawPath(out, paint)
        }
    }
}

internal class MarkPainter(private val context: Context) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()

    /** [phase] 0–1: the breath (1 = full ring). [alpha] multiplies everything. */
    fun draw(canvas: Canvas, cx: Float, cy: Float, look: MarkLook, c: OverlayPalette, phase: Float, alpha: Float) {
        if (alpha <= 0f) return
        fun a(v: Float) = (255 * v * alpha).roundToInt().coerceIn(0, 255)
        ring.strokeWidth = context.dpf(2f)
        val r = context.dpf(10f)
        when (look) {
            MarkLook.RUNNING -> {
                ring.color = c.accent
                ring.alpha = a(0.3f + 0.7f * phase)
                canvas.drawCircle(cx, cy, r, ring)
                fill.color = c.accent
                fill.alpha = a(1f)
                canvas.drawCircle(cx, cy, context.dpf(3.5f), fill)
            }
            MarkLook.PAUSED -> {
                ring.color = c.muted
                ring.alpha = a(0.34f)
                canvas.drawCircle(cx, cy, r, ring)
                fill.color = c.muted
                fill.alpha = a(1f)
                val w = context.dpf(2.5f)
                val h = context.dpf(9f)
                val gap = context.dpf(3f)
                rect.set(cx - gap / 2 - w, cy - h / 2, cx - gap / 2, cy + h / 2)
                canvas.drawRoundRect(rect, w / 2, w / 2, fill)
                rect.set(cx + gap / 2, cy - h / 2, cx + gap / 2 + w, cy + h / 2)
                canvas.drawRoundRect(rect, w / 2, w / 2, fill)
            }
            MarkLook.WAITING -> {
                ring.color = c.accent
                ring.alpha = a(1f)
                canvas.drawCircle(cx, cy, r, ring)
                fill.color = c.accent
                fill.alpha = a(1f)
                val step = context.dpf(4.5f)
                val dot = context.dpf(1.6f)
                for (i in -1..1) canvas.drawCircle(cx + i * step, cy, dot, fill)
            }
            MarkLook.STOPPED -> {
                ring.color = c.muted
                ring.alpha = a(0.34f)
                canvas.drawCircle(cx, cy, r, ring)
                fill.color = c.muted
                fill.alpha = a(1f)
                val s = context.dpf(8f)
                rect.set(cx - s / 2, cy - s / 2, cx + s / 2, cy + s / 2)
                canvas.drawRoundRect(rect, context.dpf(2f), context.dpf(2f), fill)
            }
        }
    }

    /**
     * The state as a small badge on an app icon's corner, centred on ([cx], [cy]): a disc of the
     * surface with, inside, a breathing accent dot (working), two bars (paused), three dots
     * (waiting) or a square (stopped).
     */
    fun drawBadge(canvas: Canvas, cx: Float, cy: Float, look: MarkLook, c: OverlayPalette, phase: Float, alpha: Float) {
        if (alpha <= 0f) return
        fun a(v: Float) = (255 * v * alpha).roundToInt().coerceIn(0, 255)
        fill.color = c.surfaceBottom
        fill.alpha = a(1f)
        canvas.drawCircle(cx, cy, context.dpf(7.5f), fill)
        when (look) {
            MarkLook.RUNNING -> {
                fill.color = c.accent
                fill.alpha = a(0.22f + 0.3f * (1f - phase))
                canvas.drawCircle(cx, cy, context.dpf(4.5f + 1.5f * (1f - phase)), fill)
                fill.alpha = a(1f)
                canvas.drawCircle(cx, cy, context.dpf(3.5f), fill)
            }
            MarkLook.PAUSED -> {
                fill.color = c.ink
                fill.alpha = a(1f)
                val w = context.dpf(2f)
                val h = context.dpf(7f)
                val gap = context.dpf(2f)
                rect.set(cx - gap / 2 - w, cy - h / 2, cx - gap / 2, cy + h / 2)
                canvas.drawRoundRect(rect, w / 2, w / 2, fill)
                rect.set(cx + gap / 2, cy - h / 2, cx + gap / 2 + w, cy + h / 2)
                canvas.drawRoundRect(rect, w / 2, w / 2, fill)
            }
            MarkLook.WAITING -> {
                fill.color = c.accent
                fill.alpha = a(1f)
                val step = context.dpf(3.2f)
                for (i in -1..1) canvas.drawCircle(cx + i * step, cy, context.dpf(1.2f), fill)
            }
            MarkLook.STOPPED -> {
                fill.color = c.muted
                fill.alpha = a(1f)
                val s = context.dpf(6f)
                rect.set(cx - s / 2, cy - s / 2, cx + s / 2, cy + s / 2)
                canvas.drawRoundRect(rect, context.dpf(1.5f), context.dpf(1.5f), fill)
            }
        }
    }
}

/**
 * An app's icon as the preview shows it: [sizePx] square, a rounded square whatever the launcher's
 * shape — its corners rounded to [CORNER] of its side — centred on ([cx], [cy]). An adaptive icon
 * is drawn from its layers (they reach a quarter of the side past each edge, as the system lays
 * them out) under that mask, not the system's own (often a circle); any other icon is cut to it.
 */
internal class IconPainter {
    private val clip = Path()
    private val box = RectF()
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    fun draw(canvas: Canvas, icon: android.graphics.drawable.Drawable, cx: Float, cy: Float, sizePx: Float, alpha: Float) {
        if (alpha <= 0f) return
        box.set(cx - sizePx / 2, cy - sizePx / 2, cx + sizePx / 2, cy + sizePx / 2)
        val corner = sizePx * CORNER
        clip.reset()
        clip.addRoundRect(box, corner, corner, Path.Direction.CW)
        val a = (255 * alpha).roundToInt().coerceIn(0, 255)
        val save = canvas.save()
        canvas.clipPath(clip)
        if (icon is AdaptiveIconDrawable) {
            val bleed = sizePx * ADAPTIVE_BLEED
            val l = (box.left - bleed).roundToInt()
            val t = (box.top - bleed).roundToInt()
            val r = (box.right + bleed).roundToInt()
            val b = (box.bottom + bleed).roundToInt()
            for (layer in listOfNotNull(icon.background, icon.foreground)) {
                layer.setBounds(l, t, r, b)
                layer.alpha = a
                layer.draw(canvas)
            }
        } else {
            icon.setBounds(box.left.roundToInt(), box.top.roundToInt(), box.right.roundToInt(), box.bottom.roundToInt())
            icon.alpha = a
            icon.draw(canvas)
        }
        canvas.restoreToCount(save)
        // A hairline round it, so a white icon still has an edge on the dark preview.
        rim.strokeWidth = sizePx / 40f
        rim.color = 0x26FFFFFF
        rim.alpha = (0x26 * alpha).roundToInt()
        val inset = rim.strokeWidth / 2
        box.inset(inset, inset)
        canvas.drawRoundRect(box, corner - inset, corner - inset, rim)
    }

    companion object {
        /** iOS-like: a little under a quarter of the side. */
        const val CORNER = 0.235f

        /** An adaptive icon's layers are 108 dp for a 72 dp face: 18 dp, a quarter of it, past each edge. */
        const val ADAPTIVE_BLEED = 0.25f
    }
}

/**
 * Paints the solid surface into a rounded rect: a faint top-to-bottom fall of the surface colour,
 * a top rim of light (the glass's highlight, which gives the dark surface its edge) and a hairline.
 */
internal class SurfacePainter(private val context: Context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val hairline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val r = RectF()
    private val shift = Matrix()
    private var shadedTop = Float.NaN
    private var shadedWith: OverlayPalette? = null

    fun draw(canvas: Canvas, rect: RectF, radius: Float, c: OverlayPalette) {
        val top = rect.top
        if (c !== shadedWith) {
            val span = context.dpf(48f)
            fill.shader = LinearGradient(0f, 0f, 0f, span, c.surfaceTop, c.surfaceBottom, Shader.TileMode.CLAMP)
            rim.shader = LinearGradient(0f, 0f, 0f, span / 3, c.rim, c.rim and 0x00FFFFFF, Shader.TileMode.CLAMP)
            shadedWith = c
            shadedTop = Float.NaN
        }
        if (top != shadedTop) {
            // The card grows up: the top moves every frame of the morph, the gradients follow it.
            shift.setTranslate(0f, top)
            fill.shader.setLocalMatrix(shift)
            rim.shader.setLocalMatrix(shift)
            shadedTop = top
        }
        canvas.drawRoundRect(rect, radius, radius, fill)
        val hair = context.dpf(1f)
        r.set(rect)
        r.inset(hair / 2, hair / 2)
        rim.strokeWidth = hair
        hairline.strokeWidth = hair
        hairline.color = c.hairline
        canvas.drawRoundRect(r, radius - hair / 2, radius - hair / 2, rim)
        canvas.drawRoundRect(r, radius - hair / 2, radius - hair / 2, hairline)
    }
}


/** A soft cool-ink shadow for a view with an outline (API 28+ tints it; older ones draw grey). */
internal fun View.softShadow(c: OverlayPalette, elevationDp: Float) {
    elevation = context.dpf(elevationDp)
    if (Build.VERSION.SDK_INT >= 28) {
        val ink = c.shadow and 0x00FFFFFF
        outlineSpotShadowColor = ink or (if (c.dark) 0xFF000000.toInt() else 0x80000000.toInt())
        outlineAmbientShadowColor = ink or (if (c.dark) 0xCC000000.toInt() else 0x66000000)
    }
}

/**
 * 暂停 / 继续 / 停止: a 48 dp touch target with a [discDp] disc and a glyph, a ripple over the
 * disc and a small press. Changing the glyph cross-fades it.
 */
internal class RoundKey(context: Context, private val discDp: Int, private val glyphDp: Int) : View(context) {
    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var swap: ValueAnimator? = null
    private var swapT = 1f

    var disc: Int = Color.TRANSPARENT
        set(v) { if (field != v) { field = v; invalidate() } }

    var ink: Int = Color.BLACK
        set(v) { if (field != v) { field = v; invalidate() } }

    var glyph: Glyph = Glyph.PAUSE
        private set

    /** 0–1: the hold-to-stop ring round the disc, in [holdColor]. */
    var hold = 0f
        set(v) { val x = v.coerceIn(0f, 1f); if (field != x) { field = x; invalidate() } }
    var holdColor: Int = Color.RED

    private val holdPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }

    init {
        isClickable = true
        isFocusable = true
    }

    override fun getAccessibilityClassName(): CharSequence = android.widget.Button::class.java.name

    fun setGlyph(g: Glyph, animated: Boolean) {
        if (g == glyph) return
        glyph = g
        swap?.cancel()
        if (!animated || !OverlayMotion.on()) {
            swapT = 1f
            invalidate()
            return
        }
        swap = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = OverlayMotion.QUICK_MS
            interpolator = OverlayMotion.emphasized
            addUpdateListener { swapT = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    fun setRipple(color: Int) {
        val inset = (context.dp(48) - context.dp(discDp)) / 2
        val mask = InsetDrawable(GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }, inset)
        foreground = RippleDrawable(ColorStateList.valueOf(color), null, mask)
    }

    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed)
        val s = if (pressed) 0.92f else 1f
        if (OverlayMotion.on()) animate().scaleX(s).scaleY(s).setDuration(if (pressed) 90 else 200).setInterpolator(OverlayMotion.glide).start()
        else { scaleX = s; scaleY = s }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        discPaint.color = disc
        canvas.drawCircle(cx, cy, context.dpf(discDp / 2f), discPaint)
        glyphPaint.color = ink
        glyphPaint.alpha = (Color.alpha(ink) * swapT).roundToInt()
        val size = context.dpf(glyphDp.toFloat()) * (0.7f + 0.3f * swapT)
        Glyph.draw(canvas, glyph, cx, cy, size, glyphPaint)
        if (hold > 0f) {
            holdPaint.color = holdColor
            holdPaint.strokeWidth = context.dpf(2.5f)
            val r = context.dpf(discDp / 2f) - context.dpf(1.25f)
            canvas.drawArc(cx - r, cy - r, cx + r, cy + r, -90f, 360f * hold, false, holdPaint)
        }
    }
}

/**
 * 暂停 doubles as 停止: a tap pauses or resumes ([View.performClick]); held still for a second it
 * stops ([onStop]) — the ball's [HoldToStop], a ring filling round the disc first, letting go
 * cancels. Screen readers get the stop as an action ([stopLabel]).
 */
internal fun RoundKey.holdToStop(stopLabel: () -> CharSequence?, onStop: () -> Unit) {
    val key = this
    val hold = HoldToStop()
    val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    var downX = 0f
    var downY = 0f
    fun fire() {
        key.hold = 1f
        key.isPressed = false
        key.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        onStop()
        key.postDelayed({ if (hold.state != HoldToStop.State.FILLING) key.hold = 0f }, 600)
    }
    val tick = object : Runnable {
        override fun run() {
            val now = android.os.SystemClock.uptimeMillis()
            if (hold.tick(now)) { fire(); return }
            key.hold = hold.progress(now)
            if (hold.nextAt() != null) key.postOnAnimation(this)
        }
    }
    setOnTouchListener { _, e ->
        val now = android.os.SystemClock.uptimeMillis()
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                hold.down(now)
                key.drawableHotspotChanged(e.x, e.y)
                key.isPressed = true
                key.postOnAnimation(tick)
            }
            android.view.MotionEvent.ACTION_MOVE -> if (hold.state != HoldToStop.State.DRAGGING &&
                (kotlin.math.abs(e.x - downX) > slop || kotlin.math.abs(e.y - downY) > slop)) {
                // Sliding off is neither a tap nor a stop.
                hold.moved()
                key.removeCallbacks(tick)
                key.hold = 0f
                key.isPressed = false
            }
            android.view.MotionEvent.ACTION_UP -> {
                val release = hold.up(now)
                key.removeCallbacks(tick)
                key.isPressed = false
                when (release) {
                    HoldToStop.Release.TAP -> key.performClick()
                    HoldToStop.Release.STOP -> fire()
                    HoldToStop.Release.STOPPED -> Unit
                    else -> key.hold = 0f
                }
            }
            android.view.MotionEvent.ACTION_CANCEL -> {
                hold.cancel()
                key.removeCallbacks(tick)
                key.hold = 0f
                key.isPressed = false
            }
        }
        true
    }
    accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            stopLabel()?.let { info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(io.github.djasdh.hermes_go.R.id.overlay_action_stop, it)) }
        }

        override fun performAccessibilityAction(host: View, action: Int, args: android.os.Bundle?): Boolean {
            if (action == io.github.djasdh.hermes_go.R.id.overlay_action_stop && stopLabel() != null) { onStop(); return true }
            return super.performAccessibilityAction(host, action, args)
        }
    }
}
