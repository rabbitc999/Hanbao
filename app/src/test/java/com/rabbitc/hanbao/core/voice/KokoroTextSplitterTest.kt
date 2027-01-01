package com.rabbitc.hanbao.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本地合成前的文本切句回归。 */
class KokoroTextSplitterTest {

    @Test
    fun `blank text yields no sentence`() {
        assertEquals(emptyList<String>(), KokoroTextSplitter.split(""))
        assertEquals(emptyList<String>(), KokoroTextSplitter.split("   \n\t "))
    }

    @Test
    fun `chinese sentence punctuation is kept`() {
        assertEquals(
            listOf("你好。", "今天怎么样？", "很好！"),
            KokoroTextSplitter.split("你好。今天怎么样？很好！"),
        )
    }

    @Test
    fun `ellipsis and closing quote stay with sentence`() {
        assertEquals(
            listOf("他说：“走吧……”", "随后离开了。"),
            KokoroTextSplitter.split("他说：“走吧……”随后离开了。"),
        )
    }

    @Test
    fun `newline and semicolon split sentences`() {
        assertEquals(
            listOf("第一句；", "第二句", "第二行"),
            KokoroTextSplitter.split("第一句；第二句\n第二行"),
        )
    }

    @Test
    fun `english exclamation and question mark split but dot does not`() {
        assertEquals(
            listOf("Hello!", "How are you?", "Fine.Thanks"),
            KokoroTextSplitter.split("Hello! How are you? Fine.Thanks"),
        )
    }

    @Test
    fun `long sentence prefers comma breakpoint`() {
        val text = "第一段".repeat(10) + "，" + "第二段".repeat(10)
        val pieces = KokoroTextSplitter.split(text, maxChars = 50)
        assertEquals(2, pieces.size)
        assertTrue(pieces.all { it.length <= 50 })
        assertTrue(pieces.first().endsWith("，"))
        assertEquals(text, pieces.joinToString(""))
    }

    @Test
    fun `long sentence without soft breakpoint is hard cut`() {
        val text = "啊".repeat(250)
        val pieces = KokoroTextSplitter.split(text, maxChars = 100)
        assertEquals(listOf(100, 100, 50), pieces.map { it.length })
        assertEquals(text, pieces.joinToString(""))
    }

    @Test
    fun `max chars must be positive`() {
        assertThrows(IllegalArgumentException::class.java) {
            KokoroTextSplitter.split("你好。", maxChars = 0)
        }
    }

    @Test
    fun `softenPauses replaces sentence marks with one comma`() {
        assertEquals(
            "你好，今天怎么样，我很好，可以的话，真的，",
            KokoroTextSplitter.softenPauses("你好。今天怎么样？我很好！可以的话；真的……"),
        )
    }

    @Test
    fun `softenPauses collapses consecutive marks and keeps commas`() {
        assertEquals(
            "嗯，好，是的",
            KokoroTextSplitter.softenPauses("嗯？！好\n\n是的"),
        )
        assertEquals(
            "一来，二去",
            KokoroTextSplitter.softenPauses("一来，二去"),
        )
    }
}
