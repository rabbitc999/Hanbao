package com.rabbitc.hanbao.core.summary

import com.rabbitc.hanbao.core.context.DshContext
import com.rabbitc.hanbao.core.data.db.CompanionEntity
import com.rabbitc.hanbao.core.prompt.PromptAssembler
import com.rabbitc.hanbao.core.relation.RelationCodec
import com.rabbitc.hanbao.core.relation.RelationKind
import com.rabbitc.hanbao.core.relation.RelationProfile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 滚动摘要只进动态区：不能混进稳定 system，否则摘要一更新就打穿缓存前缀。 */
class SummaryPromptTest {

    private val summary = "用户最近在准备考试，压力很大；你们说好考完一起去看海。"

    /** 构造闺蜜关系的角色实体，供摘要注入位置断言复用。 */
    private fun companion() = CompanionEntity(
        id = 1,
        name = "小雪",
        personalityJson = RelationCodec.write(
            "{}",
            RelationProfile(RelationKind.BESTIE, "FEMALE", "MALE"),
        ),
    )

    @Test
    fun `summary is injected into volatile context only`() {
        val stable = PromptAssembler.buildStableSystemPrompt(companion())
        assertFalse("摘要不能进稳定 system", stable.contains("更早对话的摘要"))
        assertFalse(stable.contains(summary))

        val volatile = PromptAssembler.buildVolatileContext(
            companion(), historySummary = summary,
        )
        assertTrue(volatile.contains("更早对话的摘要"))
        assertTrue(volatile.contains(summary))
    }

    @Test
    fun `dsh plan carries the summary in the dynamic snapshot`() {
        val plan = DshContext.assemble(
            companion = companion(),
            relationLocked = false,
            historySummary = summary,
            history = emptyList(),
            current = null,
        )
        assertFalse(plan.system.contains(summary))
        assertTrue(plan.messages.any { it.content.contains(summary) })
    }

    @Test
    fun `blank summary leaves no empty block`() {
        val volatile = PromptAssembler.buildVolatileContext(companion(), )
        assertFalse(volatile.contains("更早对话的摘要"))
    }
}
