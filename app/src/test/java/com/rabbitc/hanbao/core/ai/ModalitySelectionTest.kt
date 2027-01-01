package com.rabbitc.hanbao.core.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 角色耳朵 / 眼睛 / 手掌的服务选择纯计算回归。 */
class ModalitySelectionTest {

    @Test
    fun `inherit brain uses bound provider or default`() {
        assertEquals(
            7L,
            ModalitySelection.providerId(
                boundProviderId = 7L,
                modalityProviderId = AiServiceResolver.INHERIT_BRAIN,
            ),
        )
        assertEquals(
            0L,
            ModalitySelection.providerId(
                boundProviderId = 0L,
                modalityProviderId = AiServiceResolver.INHERIT_BRAIN,
            ),
        )
    }

    @Test
    fun `disabled modality returns null`() {
        assertNull(
            ModalitySelection.providerId(
                boundProviderId = 7L,
                modalityProviderId = AiServiceResolver.DISABLED,
            ),
        )
    }

    @Test
    fun `local tts is not an online provider`() {
        assertNull(
            ModalitySelection.providerId(
                boundProviderId = 7L,
                modalityProviderId = AiServiceResolver.LOCAL_TTS,
            ),
        )
    }

    @Test
    fun `explicit provider overrides brain binding`() {
        assertEquals(
            12L,
            ModalitySelection.providerId(boundProviderId = 7L, modalityProviderId = 12L),
        )
    }

    /** 眼睛 / 手掌开关读取：只有 -1 才算关闭，默认与历史指定服务都按开启显示。 */
    @Test
    fun `toggle reads disabled only for minus one`() {
        assertFalse(ModalityToggle.isEnabled(AiServiceResolver.DISABLED))
        assertTrue(ModalityToggle.isEnabled(AiServiceResolver.INHERIT_BRAIN))
        assertTrue(ModalityToggle.isEnabled(12L))
    }

    /** 眼睛 / 手掌开关写回：开 = 与大脑一致，关 = 不使用。 */
    @Test
    fun `toggle writes inherit or disabled`() {
        assertEquals(AiServiceResolver.INHERIT_BRAIN, ModalityToggle.providerId(enabled = true))
        assertEquals(AiServiceResolver.DISABLED, ModalityToggle.providerId(enabled = false))
    }
}
