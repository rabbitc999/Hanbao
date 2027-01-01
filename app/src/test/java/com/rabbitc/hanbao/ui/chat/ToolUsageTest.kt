package com.rabbitc.hanbao.ui.chat

import com.rabbitc.hanbao.core.tool.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 插件使用记录的文案口径：成功用使用了XX插件标明用了哪个插件。
 *
 * 记录以 role=tool 落库，聊天框显示灰字，同时进入导出与备份便于排查。
 */
class ToolUsageTest {

    @Test
    fun `成功文案标明使用了哪个插件`() {
        assertEquals("使用了导航服务插件", toolUsageText("导航服务"))
    }

    @Test
    fun `流程引导结果能读出下一步指引`() {
        val result = ToolResult(
            callId = "1", name = "rps_start", ok = false,
            content = """{"ok":false,"flow_guide":true,"guidance":"请调用 rps_play"}""",
        )
        assertEquals("请调用 rps_play", result.flowGuide())
    }

    @Test
    fun `普通失败不带流程引导`() {
        val result = ToolResult(
            callId = "2", name = "rps_play", ok = false,
            content = """{"ok":false,"error":"参数不对"}""",
        )
        assertNull(result.flowGuide())
    }
}
