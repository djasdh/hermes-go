package io.github.djasdh.hermes_go.phone.mascot

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * 新吉祥物的纯 Kotlin 绘制几何与动效姿态。
 *
 * 设计稿坐标系固定为 320×320：主体圆 260×260 位于 (30,30)，两只白眼睛平视时位于
 * (109,132) 与 (179,132)（中心 y=156.5，脸部中部，与工具正视帧同高），尺寸均为 30×49。
 * 绘制层只需按比例映射到 52dp 窗口即可；
 * 这里不依赖 Android，方便在 JVM 单测里核对各表情的数值与边界。
 */
internal data class MascotAvatarPose(
    /** 主体（含眼睛一起）的设计坐标偏移，单位为设计稿像素。 */
    val ballOffsetX: Float = 0f,
    val ballOffsetY: Float = 0f,
    /** 主体围绕圆心的缩放，待机呼吸和思考聚焦会轻微放大。 */
    val ballScaleX: Float = 1f,
    val ballScaleY: Float = 1f,
    /** 眼睛相对设计位置的偏移与整体倾斜（度）。 */
    val eyeOffsetX: Float = 0f,
    val eyeOffsetY: Float = 0f,
    val eyeTilt: Float = 0f,
    /** 椭圆眼睛的纵向缩放：眨眼时压扁到 4/49。 */
    val eyeScaleY: Float = 1f,
    /** 开心时改为白色上弯弧眼。 */
    val happyEyes: Boolean = false,
    /** 说话时圆球外沿的十二瓣波形图层，0 表示隐藏。 */
    val waveSize: Float = 0f,
)

internal object MascotAvatarArt {
    const val BALL_CENTER = 160f
    const val BALL_SIZE = 260f
    const val BALL_RADIUS = 130f
    const val EYE_LEFT = 109f
    const val EYE_RIGHT = 179f
    const val EYE_TOP = 132f
    const val EYE_WIDTH = 30f
    const val EYE_HEIGHT = 49f
    const val EYE_CENTER_Y = EYE_TOP + EYE_HEIGHT / 2f
    const val EYE_HAPPY_WIDTH = 40f
    const val EYE_HAPPY_STROKE = 7.5f

    private const val TWO_PI = (2.0 * PI).toFloat()
    private const val BREATH_SCALE = 272f / BALL_SIZE
    private const val THINK_SCALE = 280f / BALL_SIZE
    private const val BLINK_MIN_HEIGHT = 4f
    private const val THINK_GAZE_SHIFT = 20f
    private const val WORK_WAVE_OFFSET = 5f
    private const val WORK_WAVE_STRETCH = 0.04f
    private const val WAIT_TILT_MAX = 14f
    fun periodMs(mood: MascotMood?, speaking: Boolean): Long = when {
        speaking -> 1120L
        mood == null || mood == MascotMood.IDLE -> 6250L
        mood == MascotMood.THINKING -> 3600L
        mood == MascotMood.HAPPY -> 1070L
        else -> 2400L
    }

    /**
     * 根据当前表情、说话状态与 0..1 循环相位生成姿态。
     * 相位 0 是各动画的静止起点，系统关闭动画时直接使用该帧。
     */
    fun pose(mood: MascotMood?, speaking: Boolean, phase: Float): MascotAvatarPose {
        val p = phase - floor(phase)
        if (speaking) return speakingPose(p, happy = mood == MascotMood.HAPPY)
        return when (mood ?: MascotMood.IDLE) {
            MascotMood.IDLE -> idlePose(p)
            MascotMood.THINKING -> thinkingPose(p)
            MascotMood.WORKING -> workingPose(p)
            MascotMood.WAITING -> waitingPose(p)
            MascotMood.HAPPY -> {
                val jump = -20f * sin(PI * p).toFloat()
                MascotAvatarPose(happyEyes = true, ballOffsetY = jump, eyeOffsetY = jump)
            }
        }
    }

    private fun ease(ms: Float, start: Float, duration: Float): Float {
        val t = ((ms - start) / duration).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** 待机：与首页共用 6250ms 节拍，吸气后短暂闭眼。 */
    private fun idlePose(p: Float): MascotAvatarPose {
        val ms = p * 6250f
        val closing = ease(ms, 5800f, 150f)
        val breath = ease(ms, 3000f, 1000f) - closing
        val scale = 1f + (BREATH_SCALE - 1f) * breath
        val blink = closing - ease(ms, 6050f, 200f)
        val eyeScaleY = 1f - (1f - BLINK_MIN_HEIGHT / EYE_HEIGHT) * blink
        return MascotAvatarPose(ballScaleX = scale, ballScaleY = scale, eyeScaleY = eyeScaleY)
    }

    /** 思考：视线左右张望 ±20，主体在张望到两侧时轻微放大到 280/260。 */
    private fun thinkingPose(p: Float): MascotAvatarPose {
        val gaze = -sin(TWO_PI * p)
        val scale = 1f + (THINK_SCALE - 1f) * abs(gaze)
        return MascotAvatarPose(
            ballScaleX = scale,
            ballScaleY = scale,
            eyeOffsetX = THINK_GAZE_SHIFT * gaze,
        )
    }

    /** 工作：主体上下轻晃并伴随轻微横向/纵向波浪形变。 */
    private fun workingPose(p: Float): MascotAvatarPose {
        val wave = sin(TWO_PI * p * 2f)
        val offsetY = -WORK_WAVE_OFFSET * wave
        return MascotAvatarPose(
            ballOffsetY = offsetY,
            eyeOffsetY = offsetY,
            ballScaleX = 1f + WORK_WAVE_STRETCH * wave,
            ballScaleY = 1f - WORK_WAVE_STRETCH * wave,
        )
    }

    /** 等待：整组眼睛围绕两眼中线歪头到 14° 再回正。 */
    private fun waitingPose(p: Float): MascotAvatarPose {
        val tilt = WAIT_TILT_MAX * (0.5f - 0.5f * cos(TWO_PI * p))
        return MascotAvatarPose(eyeTilt = tilt)
    }

    /** 原稿说话动画：轻 → 强 → 中 → 轻，各停留 100ms，过渡 300/220/300ms。 */
    private fun speakingPose(p: Float, happy: Boolean): MascotAvatarPose {
        val ms = p * 1120f
        val strong = ease(ms, 100f, 300f)
        val medium = ease(ms, 500f, 220f)
        val light = ease(ms, 820f, 300f)
        val offsetY = -6f * (strong - light)
        return MascotAvatarPose(
            ballOffsetY = offsetY,
            eyeOffsetY = offsetY,
            happyEyes = happy,
            waveSize = 265f + 20f * strong - 10f * (medium + light),
        )
    }
}
