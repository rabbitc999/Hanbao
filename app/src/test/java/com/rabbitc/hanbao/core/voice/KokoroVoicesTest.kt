package com.rabbitc.hanbao.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 本地 Kokoro 中文音色映射与默认回退回归。 */
class KokoroVoicesTest {

    @Test
    fun `eight chinese voices map to expected sids`() {
        assertEquals(8, KokoroVoices.VOICES.size)
        assertEquals(
            listOf(45, 46, 47, 48, 49, 50, 51, 52),
            KokoroVoices.VOICES.map { it.sid },
        )
        assertEquals(
            listOf(
                "zf_xiaobei",
                "zf_xiaoni",
                "zf_xiaoxiao",
                "zf_xiaoyi",
                "zm_yunjian",
                "zm_yunxi",
                "zm_yunxia",
                "zm_yunyang",
            ),
            KokoroVoices.VOICES.map { it.id },
        )
        assertEquals(4, KokoroVoices.VOICES.count { it.label.contains("女") })
        assertEquals(4, KokoroVoices.VOICES.count { it.label.contains("男") })
    }

    @Test
    fun `unknown or blank voice falls back to default`() {
        assertNull(KokoroVoices.find("af_heart"))
        assertEquals(KokoroVoices.DEFAULT_SID, KokoroVoices.sidOf(null))
        assertEquals(KokoroVoices.DEFAULT_SID, KokoroVoices.sidOf(""))
        assertEquals(KokoroVoices.DEFAULT_SID, KokoroVoices.sidOf("af_heart"))
        assertEquals(KokoroVoices.DEFAULT_SID, KokoroVoices.sidOf("not-a-voice"))
        assertEquals(KokoroVoices.DEFAULT_SID, KokoroVoices.sidOf(KokoroVoices.DEFAULT_ID))
        assertEquals(45, KokoroVoices.sidOf("zf_xiaobei"))
        assertEquals(52, KokoroVoices.sidOf("zm_yunyang"))
    }

    @Test
    fun `sid is clamped to actual speaker count`() {
        assertEquals(52, KokoroVoices.clampSid(52, 53))
        assertEquals(KokoroVoices.DEFAULT_SID, KokoroVoices.clampSid(52, 48))
        assertEquals(39, KokoroVoices.clampSid(52, 40))
        assertEquals(KokoroVoices.DEFAULT_SID, KokoroVoices.clampSid(52, 0))
    }
}
