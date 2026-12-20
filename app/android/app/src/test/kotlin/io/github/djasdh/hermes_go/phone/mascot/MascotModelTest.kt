package io.github.djasdh.hermes_go.phone.mascot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 吉祥物纯逻辑：气泡 5 秒生命周期、工具严格校验、授权/反问答案规范化。 */
class MascotModelTest {
    @Test fun foregroundTemporarilyHidesTheAvatarWithoutUndoingManualHide() {
        val visibility = MascotVisibilityState()
        visibility.setAutoVisible(true)
        assertFalse(visibility.avatarVisible(promptActive = false, hostVisible = true))
        assertTrue(visibility.avatarVisible(promptActive = false, hostVisible = false))
        visibility.setAutoVisible(false)
        assertFalse(visibility.avatarVisible(promptActive = false, hostVisible = true))
        visibility.hideManual()
        assertFalse(visibility.avatarVisible(promptActive = false, hostVisible = false))
        assertTrue(visibility.avatarVisible(promptActive = true, hostVisible = true))
    }

    @Test fun newNoticeReplacesOldRestartsFiveSecondTimerAndKeepsLastForRecall() {
        val feed = MascotFeedState()
        assertTrue(feed.update("第一句", MascotNoticeKind.REPLY, now = 100))
        assertEquals("第一句", feed.shown?.text)
        assertEquals(5_100L, feed.expiresAt)

        // 新内容覆盖旧内容，并从最后更新重新计 5 秒。
        assertTrue(feed.update("第二句（流式）", MascotNoticeKind.REPLY, now = 4_000))
        assertEquals("第二句（流式）", feed.shown?.text)
        assertEquals(9_000L, feed.expiresAt)
        assertFalse(feed.expire(8_999))
        assertNotNull(feed.shown)
        assertTrue(feed.expire(9_000))
        assertNull(feed.shown)
        // 气泡消失后吉祥物保留最近内容，点按可回看并重新计时 5 秒。
        assertEquals("第二句（流式）", feed.last?.text)
        assertTrue(feed.recall(10_000))
        assertEquals("第二句（流式）", feed.shown?.text)
        assertEquals(15_000L, feed.expiresAt)
        // 回看不产生新内容，last 仍是同一句。
        assertEquals("第二句（流式）", feed.last?.text)
    }

    @Test fun autoAppearanceCoversMainScreenControlIncludingBackgroundedAppButNotBackgroundVirtualScreen() {
        fun auto(main: Boolean = true, status: Boolean = true, preview: Boolean = false,
                 background: Boolean = false, screen: Boolean = false) =
            MascotVisibilityPolicy.autoVisible(main, status, preview, background, screen)
        // Hermes 是否在前台不在参数里：主屏操控在后台仍自动出现。
        assertTrue(auto())
        assertFalse(auto(main = false))
        assertFalse(auto(status = false))
        // 后台虚拟屏：预览、后台任务、后台画面窗口任一成立都不自动出现。
        assertFalse(auto(preview = true))
        assertFalse(auto(background = true))
        assertFalse(auto(screen = true))
    }

    @Test fun autoShownBallStaysAfterTaskEndUntilUserHidesAndBackgroundScreenNeverAutoShows() {
        val v = MascotVisibilityState()
        // 后台虚拟屏/无主屏操控：策略不自动出现，显式关闭也不会凭空显示。
        assertFalse(MascotVisibilityPolicy.autoVisible(false, true, true, false, true))
        v.setAutoVisible(false)
        assertFalse(v.avatarVisible(promptActive = false))

        // 手机操控主屏任务自动唤起：任务结束（操控浮层移除）后小球保留。
        v.setAutoVisible(true)
        assertTrue(v.avatarVisible(promptActive = false))
        v.setAutoVisible(false)
        assertTrue("任务结束后自动唤起的小球必须保留", v.avatarVisible(promptActive = false))

        // 用户手动隐藏后保持隐藏，普通会话更新/重复关闭不能把它弹回来。
        v.hideManual()
        assertFalse(v.avatarVisible(promptActive = false))
        v.setAutoVisible(false)
        assertFalse(v.avatarVisible(promptActive = false))

        // 只有下一次真正的主屏操控自动范围重新进入才再次出现。
        v.setAutoVisible(true)
        assertTrue(v.avatarVisible(promptActive = false))

        // 真正会话移除会清掉保留的小球；授权/反问仍独立保持显示。
        v.clearForSession()
        assertFalse(v.avatarVisible(promptActive = false))
        assertTrue(v.avatarVisible(promptActive = true))
    }

    @Test fun taskEndRetainsBallAndLastResultThenBubbleExpiresWhileHistoryStays() {
        val state = MascotState()
        state.setAutoVisible(true)
        assertTrue(state.avatarVisible())
        assertTrue(state.feed.update("正在执行工具", MascotNoticeKind.TOOL, now = 1_000, sessionId = "s1"))

        // 真实任务收尾：操控浮层移除（自动范围关闭），但不清理会话；小球和气泡都保留。
        state.setAutoVisible(false)
        assertTrue("任务结束后小球保留", state.avatarVisible())
        assertEquals("正在执行工具", state.feed.shown?.text)

        // 最后一次结果从更新时刻起完整保留 5 秒；到期只收气泡，保留历史和头像。
        assertTrue(state.feed.update("最后结果", MascotNoticeKind.REPLY, now = 4_000, sessionId = "s1"))
        assertEquals(9_000L, state.feed.expiresAt)
        assertFalse(state.expire(8_999))
        assertEquals("最后结果", state.feed.shown?.text)
        assertTrue(state.expire(9_000))
        assertNull(state.feed.shown)
        assertEquals("最后结果", state.feed.last?.text)
        assertTrue(state.avatarVisible())
    }

    @Test fun newReplyRestartsFiveSecondsAndOldTaskCleanupCannotClearIt() {
        val state = MascotState()
        state.setAutoVisible(true)
        state.feed.update("旧任务结果", MascotNoticeKind.REPLY, now = 1_000, sessionId = "old")
        state.setAutoVisible(false)

        // 新回复覆盖旧内容并重新计时；旧任务迟到的清理只属于旧会话，不能清掉新回复或小球。
        assertTrue(state.feed.update("新回复", MascotNoticeKind.REPLY, now = 4_000, sessionId = "new"))
        assertEquals(9_000L, state.feed.expiresAt)
        assertFalse(state.clearFeed("old"))
        assertFalse(state.clearSession("old"))
        assertEquals("新回复", state.feed.shown?.text)
        assertTrue(state.avatarVisible())
        assertFalse(state.expire(8_999))
        assertEquals("新回复", state.feed.shown?.text)
        assertTrue(state.expire(9_000))
        assertNull(state.feed.shown)
        assertEquals("新回复", state.feed.last?.text)
    }

    @Test fun userHideAndTrueSessionRemovalAreDistinctFromTaskEnd() {
        val hidden = MascotState()
        hidden.setAutoVisible(true)
        hidden.feed.update("保留历史", MascotNoticeKind.REPLY, now = 1_000, sessionId = "s1")
        hidden.setAutoVisible(false)
        assertTrue(hidden.hideManual())
        assertFalse(hidden.avatarVisible())
        assertNull(hidden.feed.shown)
        assertEquals("保留历史", hidden.feed.last?.text)
        // 隐藏后普通会话更新不会自动弹回；下一次主屏操控自动范围才重新出现。
        hidden.setAutoVisible(false)
        assertFalse(hidden.avatarVisible())
        hidden.setAutoVisible(true)
        assertTrue(hidden.avatarVisible())

        val removed = MascotState()
        removed.setAutoVisible(true)
        removed.feed.update("普通结果", MascotNoticeKind.REPLY, now = 1_000, sessionId = "s1")
        removed.setAutoVisible(false)
        assertTrue(removed.clearSession("s1"))
        assertNull(removed.feed.shown)
        assertNull(removed.feed.last)
        assertFalse(removed.avatarVisible())
        // 待处理授权/反问仍由活动卡片强制保持显示。
        assertTrue(removed.avatarVisible(promptActive = true))
    }

    @Test fun blankTextNeverReplacesCurrentNoticeAndCollapseKeepsLast() {
        val feed = MascotFeedState()
        assertFalse(feed.update("  \u0000\n ", MascotNoticeKind.REPLY, now = 0))
        assertNull(feed.shown)
        assertTrue(feed.update("保留", MascotNoticeKind.REPLY, now = 10))
        assertFalse(feed.update("", MascotNoticeKind.TOOL, now = 20))
        assertEquals("保留", feed.shown?.text)
        assertTrue(feed.clearShown())
        assertNull(feed.shown)
        assertEquals("保留", feed.last?.text)
        assertTrue(feed.recall(30))
        assertEquals(5_030L, feed.expiresAt)
        // clearFeed 只收气泡保留最近历史，用于会话暂无新内容/切换气泡的路径。
        assertTrue(feed.clearFeed(null))
        assertNull(feed.shown)
        assertEquals("保留", feed.last?.text)
    }

    @Test fun textCleaningDropsControlCharactersAndDoesNotSplitSurrogates() {
        val cleaned = MascotText.clean("  a\u0001b\r\n\tc\u0000  ", 100)
        assertEquals("ab\n\tc", cleaned)
        val emoji = "😀".repeat(4)
        val capped = MascotText.clean(emoji, 5)!!
        assertEquals(4, capped.length)
        assertFalse(Character.isHighSurrogate(capped.last()))
    }

    @Test fun toolRequestsAreStrictPerAction() {
        assertFalse("say" in MascotToolAction.entries.map { it.wire })
        assertFalse("say" in MascotNoticeKind.entries.map { it.wire })
        assertEquals(MascotToolRequest.Show(null, null), MascotToolCodec.parse(mapOf("action" to "show")))
        assertEquals(
            MascotToolRequest.Show(MascotMood.HAPPY, "你好"),
            MascotToolCodec.parse(mapOf("action" to "show", "mood" to "happy", "text" to " 你好 ")),
        )
        assertEquals(
            MascotToolRequest.Show(MascotMood.WORKING, "正在处理"),
            MascotToolCodec.parse(mapOf("action" to "show", "mood" to "working", "text" to "正在处理")),
        )
        assertEquals(
            MascotToolRequest.Live(MascotMood.WORKING, "执行工具", 42),
            MascotToolCodec.parse(mapOf("action" to "live", "mood" to "working", "text" to "执行工具", "percent" to 42)),
        )
        assertEquals(MascotToolRequest.Hide, MascotToolCodec.parse(mapOf("action" to "hide")))
        assertEquals(MascotToolRequest.Status, MascotToolCodec.parse(mapOf("action" to "status")))
        assertEquals(MascotToolRequest.Collapse, MascotToolCodec.parse(mapOf("action" to "collapse")))

        val ask = MascotToolCodec.parse(mapOf("action" to "ask", "question" to "继续吗？")) as MascotToolRequest.Ask
        assertEquals(MascotTiming.PROMPT_DEFAULT_MS, ask.spec.timeoutMs)
        assertTrue(ask.spec.freeForm)
        assertFalse(ask.spec.multiSelect)

        val multi = MascotToolCodec.parse(mapOf(
            "action" to "ask", "question" to "选哪些？", "choices" to listOf(" A ", "B"),
            "multi_select" to true, "timeout_ms" to 5000,
        )) as MascotToolRequest.Ask
        assertEquals(listOf("A", "B"), multi.spec.choices)
        assertTrue(multi.spec.multiSelect)
        assertFalse(multi.spec.freeForm)
        assertEquals(5000L, multi.spec.timeoutMs)

        for (bad in listOf(
            mapOf("action" to "hide", "text" to "x"),
            mapOf("action" to "say"),
            mapOf("action" to "say", "text" to "x", "percent" to 10),
            mapOf("action" to "show", "mood" to "angry"),
            mapOf("action" to "live", "text" to "x", "percent" to 101),
            mapOf("action" to "ask", "question" to "x", "choices" to emptyList<String>()),
            mapOf("action" to "ask", "question" to "x", "choices" to listOf("A", "A")),
            mapOf("action" to "ask", "question" to "x", "choices" to listOf("A"), "free_form" to true, "multi_select" to true),
            mapOf("action" to "ask", "question" to "x", "multi_select" to true),
            mapOf("action" to "ask", "question" to "x", "free_form" to false),
            mapOf("action" to "ask", "question" to "x", "timeout_ms" to 999),
            mapOf("action" to "ask", "question" to "x", "timeout_ms" to 600001),
            mapOf("action" to "unknown"),
        )) {
            var rejected = false
            try {
                MascotToolCodec.parse(bad)
            } catch (_: MascotArgumentException) {
                rejected = true
            }
            assertTrue("应拒绝：$bad", rejected)
        }
    }

    @Test fun promptAnswersSupportChoiceTextAndMultiSelect() {
        val single = MascotPromptRequest(
            key = "p1", title = "t", body = "b", priority = MascotPromptPriority.AUTHORIZATION,
            actions = listOf(MascotPromptChoice("allow", "允许"), MascotPromptChoice("deny", "拒绝")),
        )
        assertNull(single.normalizedAnswers(emptyMap()))
        assertFalse(single.isQuestion)

        val choiceQuestion = MascotPromptQuestion(
            "q1", "部署到哪？", listOf(MascotPromptChoice("staging", "staging"), MascotPromptChoice("production", "production")),
        )
        assertEquals("production", MascotAnswerRules.normalize(choiceQuestion, "production"))
        assertNull(MascotAnswerRules.normalize(choiceQuestion, "other"))

        val freeQuestion = MascotPromptQuestion("q2", "怎么称呼？", freeForm = true)
        assertEquals("小明", MascotAnswerRules.normalize(freeQuestion, " 小明 "))
        assertNull(MascotAnswerRules.normalize(freeQuestion, "   "))

        val multiQuestion = MascotPromptQuestion(
            "q3", "选哪些？",
            listOf(MascotPromptChoice("A", "A"), MascotPromptChoice("B", "B"), MascotPromptChoice("C", "C")),
            multiSelect = true,
        )
        assertEquals("[\"A\",\"C\"]", MascotAnswerRules.normalize(multiQuestion, "[\"C\",\"A\"]"))
        assertNull(MascotAnswerRules.normalize(multiQuestion, "[]"))
        assertNull(MascotAnswerRules.normalize(multiQuestion, "[\"A\",\"A\"]"))
        assertNull(MascotAnswerRules.normalize(multiQuestion, "[\"D\"]"))
        assertNull(MascotAnswerRules.normalize(multiQuestion, "A"))
        assertNull(MascotAnswerRules.normalize(multiQuestion, "[\"A\",1]"))

        val request = MascotPromptRequest(
            "p2", "标题", "", MascotPromptPriority.QUESTION,
            questions = listOf(multiQuestion, freeQuestion),
            timeoutMs = 5_000,
        )
        val answers = request.normalizedAnswers(mapOf("q3" to "[\"B\",\"A\"]", "q2" to " 你好 "))
        assertEquals(mapOf("q3" to "[\"A\",\"B\"]", "q2" to "你好"), answers)
        assertNull(request.normalizedAnswers(mapOf("q3" to "[\"A\"]")))
        assertNull(request.normalizedAnswers(mapOf("q3" to "[\"A\"]", "q2" to " ", "q4" to "x")))
    }

    @Test fun promptForcesWaitingAndToolProgressForcesWorkingWithoutLosingExplicitMood() {
        val mood = MascotMoodState()
        mood.set(MascotMood.HAPPY)
        assertEquals(MascotMood.HAPPY, mood.effective(promptActive = false, noticeKind = MascotNoticeKind.REPLY))
        assertEquals(MascotMood.HAPPY, mood.effective(promptActive = false, noticeKind = null))

        // 授权/反问优先于工具进度与显式表情。
        assertEquals(MascotMood.WAITING, mood.effective(promptActive = true, noticeKind = null))
        assertEquals(MascotMood.WAITING, mood.effective(promptActive = true, noticeKind = MascotNoticeKind.TOOL))

        // 工具进度气泡单独存在时自动工作；结束后显式表情仍在。
        assertEquals(MascotMood.WORKING, mood.effective(promptActive = false, noticeKind = MascotNoticeKind.TOOL))
        assertEquals(MascotMood.HAPPY, mood.effective(promptActive = false, noticeKind = MascotNoticeKind.LIVE))

        // speaking 仅由非等待态的回复/流式气泡驱动。
        assertTrue(mood.speaking(promptActive = false, noticeKind = MascotNoticeKind.REPLY))
        assertTrue(mood.speaking(promptActive = false, noticeKind = MascotNoticeKind.LIVE))
        assertFalse(mood.speaking(promptActive = false, noticeKind = MascotNoticeKind.TOOL))
        assertFalse(mood.speaking(promptActive = true, noticeKind = MascotNoticeKind.REPLY))

        // 传 null 不改变显式表情，显式清理后才回到未设置。
        mood.set(null)
        assertEquals(MascotMood.HAPPY, mood.explicit)
        mood.clear()
        assertNull(mood.explicit)
        assertNull(mood.effective(promptActive = false, noticeKind = MascotNoticeKind.REPLY))
        assertEquals(MascotMood.WAITING, mood.effective(promptActive = true, noticeKind = null))
        assertEquals(MascotMood.WORKING, mood.effective(promptActive = false, noticeKind = MascotNoticeKind.TOOL))
    }

    @Test fun hideAndSessionRemovalClearExplicitMoodResidue() {
        val hidden = MascotState()
        hidden.setAutoVisible(true)
        hidden.mood.set(MascotMood.WORKING)
        hidden.feed.update("工作", MascotNoticeKind.REPLY, now = 100)
        assertTrue(hidden.hideManual())
        assertNull(hidden.mood.explicit)
        assertNull(hidden.mood.effective(promptActive = false, noticeKind = null))

        val removed = MascotState()
        removed.setAutoVisible(true)
        removed.mood.set(MascotMood.HAPPY)
        removed.feed.update("旧会话", MascotNoticeKind.REPLY, now = 100, sessionId = "s1")
        // 不匹配的旧会话清理不能抹掉当前新会话的显式表情。
        assertFalse(removed.clearSession("old"))
        assertEquals(MascotMood.HAPPY, removed.mood.explicit)
        assertTrue(removed.clearSession("s1"))
        assertNull(removed.mood.explicit)
    }
}
