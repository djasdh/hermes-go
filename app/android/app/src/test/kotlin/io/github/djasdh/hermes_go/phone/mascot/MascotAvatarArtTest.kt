package io.github.djasdh.hermes_go.phone.mascot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 新吉祥物绘制姿态的纯 Kotlin 回归：各表情/说话波形的关键帧与静止帧。 */
class MascotAvatarArtTest {
    private fun assertClose(expected: Float, actual: Float, tolerance: Float = 0.002f) {
        assertEquals(expected, actual, tolerance)
    }

    @Test fun idleBreathesAndBlinksAroundDesignCoordinates() {
        val rest = MascotAvatarArt.pose(MascotMood.IDLE, speaking = false, phase = 0f)
        assertClose(1f, rest.ballScaleX)
        assertClose(1f, rest.ballScaleY)
        assertClose(1f, rest.eyeScaleY)
        assertFalse(rest.happyEyes)
        // 平视中性眼位在脸部中部，与工具正视帧 y=156.5 同高。
        assertClose(156.5f, MascotAvatarArt.EYE_CENTER_Y)

        val inhale = MascotAvatarArt.pose(MascotMood.IDLE, speaking = false, phase = 4000f / 6250f)
        assertClose(272f / 260f, inhale.ballScaleX)
        assertClose(272f / 260f, inhale.ballScaleY)

        // 眨眼中心眼睛压扁到设计高度 4/49。
        val blink = MascotAvatarArt.pose(MascotMood.IDLE, speaking = false, phase = 6000f / 6250f)
        assertClose(4f / 49f, blink.eyeScaleY)
    }

    @Test fun thinkingSweepsGazeLeftAndRightAndScalesAtExtremes() {
        val left = MascotAvatarArt.pose(MascotMood.THINKING, speaking = false, phase = 0.25f)
        assertClose(-20f, left.eyeOffsetX)
        assertClose(280f / 260f, left.ballScaleX)
        val right = MascotAvatarArt.pose(MascotMood.THINKING, speaking = false, phase = 0.75f)
        assertClose(20f, right.eyeOffsetX)
        assertClose(280f / 260f, right.ballScaleX)
        val center = MascotAvatarArt.pose(MascotMood.THINKING, speaking = false, phase = 0f)
        assertClose(0f, center.eyeOffsetX)
        assertClose(1f, center.ballScaleX)
    }

    @Test fun workingWavesBodyAndEyesTogether() {
        // 4πp 的波峰在 p = 0.125。
        val peak = MascotAvatarArt.pose(MascotMood.WORKING, speaking = false, phase = 0.125f)
        assertClose(-5f, peak.ballOffsetY)
        assertClose(-5f, peak.eyeOffsetY)
        assertClose(1.04f, peak.ballScaleX)
        assertClose(0.96f, peak.ballScaleY)
        val trough = MascotAvatarArt.pose(MascotMood.WORKING, speaking = false, phase = 0.375f)
        assertClose(5f, trough.ballOffsetY)
        assertClose(0.96f, trough.ballScaleX)
        assertClose(1.04f, trough.ballScaleY)
    }

    @Test fun waitingTiltsEyesAndHappyJumpsWithoutLeavingWindow() {
        val rest = MascotAvatarArt.pose(MascotMood.WAITING, speaking = false, phase = 0f)
        assertClose(0f, rest.eyeTilt)
        val tilt = MascotAvatarArt.pose(MascotMood.WAITING, speaking = false, phase = 0.5f)
        assertClose(14f, tilt.eyeTilt)

        val happy = MascotAvatarArt.pose(MascotMood.HAPPY, speaking = false, phase = 0.37f)
        assertTrue(happy.happyEyes)
        assertTrue(happy.ballOffsetY < 0f)
        assertTrue((130f - happy.ballOffsetY) * 44f / 260f <= 26f)
    }

    @Test fun speechReturnsToLightWithoutClippingOrDetachingEyes() {
        val period = MascotAvatarArt.periodMs(null, true)
        fun at(ms: Int) = MascotAvatarArt.pose(null, true, ms.toFloat() / period)
        assertClose(265f, at(0).waveSize)
        assertClose(285f, at(400).waveSize)
        assertClose(275f, at(720).waveSize)
        assertEquals(at(0), at(1120))
        for (ms in 0..1120 step 10) {
            val pose = at(ms)
            assertClose(pose.ballOffsetY, pose.eyeOffsetY)
            assertTrue((pose.waveSize / 2 - pose.ballOffsetY) * 44f / 260f <= 26f)
        }
    }
}
