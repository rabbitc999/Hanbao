package com.rabbitc.hanbao.ui.chat

import com.rabbitc.hanbao.R
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 背景选项表的口径：预设档数、相册档的位置、旧值归并与越界值的兜底。
 *
 * 这几条一旦错位，用户存的旧下标会被刷成别的图，或者点从相册选等于选了预设，
 * 或者旧版粉色渐变被误认成自定义图，但界面不会报错——所以只能靠测试盯住。
 *
 * 背景全局共用一个键，读取不到或脏值一律回落默认。
 */
class ChatBackgroundsTest {

    @Test
    fun `选项名与预设一一对应，末位留给相册`() {
        assertEquals(ChatBackgrounds.presetCount() + 1, ChatBackgrounds.labels().size)
        assertEquals(ChatBackgrounds.presetCount(), ChatBackgrounds.CUSTOM_INDEX)
        assertEquals("浅灰背景", ChatBackgrounds.labelOf(ChatBackgrounds.SHALLOW_INDEX))
        assertEquals("跟随主题", ChatBackgrounds.labelOf(ChatBackgrounds.FOLLOW_THEME_INDEX))
        assertEquals("从相册选一张…", ChatBackgrounds.labelOf(ChatBackgrounds.CUSTOM_INDEX))
    }

    @Test
    fun `越界下标回落默认而不是崩`() {
        assertEquals(ChatBackgrounds.resourceAt(0), ChatBackgrounds.resourceAt(99))
        assertEquals(ChatBackgrounds.labelOf(0), ChatBackgrounds.labelOf(-1))
        assertEquals(ChatBackgrounds.resourceAt(0), ChatBackgrounds.resourceAt(ChatBackgrounds.CUSTOM_INDEX))
        assertEquals("0", ChatBackgrounds.storageValue(-1))
    }

    @Test
    fun `启动页配色跟随聊天背景，跟随主题用主题 overlay 其余回落蓝色渐变`() {
        val sky = R.style.ThemeOverlay_Companion_Sky
        val sakura = R.style.ThemeOverlay_Companion_Sakura
        assertEquals(sakura, ChatBackgrounds.splashOverlay(ChatBackgrounds.FOLLOW_THEME_INDEX, sakura))
        assertEquals(sky, ChatBackgrounds.splashOverlay(ChatBackgrounds.SHALLOW_INDEX, sakura))
        assertEquals(sky, ChatBackgrounds.splashOverlay(ChatBackgrounds.CUSTOM_INDEX, sakura))
        assertEquals(sky, ChatBackgrounds.splashOverlay(-1, sakura))
        assertEquals(sky, ChatBackgrounds.splashOverlay(99, sakura))
    }

    @Test
    fun `读取背景键并归并旧值，缺失或脏值回落默认`() = runTest {
        // 落库值：浅灰 0、跟随主题 1、自定义 5
        assertEquals(ChatBackgrounds.SHALLOW_INDEX, ChatBackgrounds.readIndex { "0" })
        assertEquals(ChatBackgrounds.FOLLOW_THEME_INDEX, ChatBackgrounds.readIndex { "1" })
        assertEquals(ChatBackgrounds.CUSTOM_INDEX, ChatBackgrounds.readIndex { "5" })
        // 旧版 2..4 的粉 / 绿 / 紫渐变归并为跟随主题，不会误判成自定义图
        assertEquals(ChatBackgrounds.FOLLOW_THEME_INDEX, ChatBackgrounds.readIndex { "2" })
        assertEquals(ChatBackgrounds.FOLLOW_THEME_INDEX, ChatBackgrounds.readIndex { "3" })
        assertEquals(ChatBackgrounds.FOLLOW_THEME_INDEX, ChatBackgrounds.readIndex { "4" })
        assertEquals(ChatBackgrounds.SHALLOW_INDEX, ChatBackgrounds.readIndex { null })
        assertEquals(ChatBackgrounds.SHALLOW_INDEX, ChatBackgrounds.readIndex { "not-a-number" })
        assertEquals(ChatBackgrounds.SHALLOW_INDEX, ChatBackgrounds.readIndex { "99" })
        // 落库值往返一致
        listOf(
            ChatBackgrounds.SHALLOW_INDEX,
            ChatBackgrounds.FOLLOW_THEME_INDEX,
            ChatBackgrounds.CUSTOM_INDEX,
        ).forEach { index ->
            val stored = ChatBackgrounds.storageValue(index)
            assertEquals(index, ChatBackgrounds.readIndex { stored })
        }
    }
}
