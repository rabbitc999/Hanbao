package com.rabbitc.hanbao.core.context

import com.rabbitc.hanbao.core.data.db.CompanionEntity
import com.rabbitc.hanbao.core.data.db.MessageEntity
import com.rabbitc.hanbao.core.relation.RelationCodec
import com.rabbitc.hanbao.core.relation.RelationKind
import com.rabbitc.hanbao.core.relation.RelationProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 有界附件窗口回归：长图切片整组淘汰、只挂选中轮、当前轮优先、静态占位与服务商 file_id 保持。
 *
 * 文件文字识别只走服务商，本地不再注入抽取正文。
 */
class AttachmentWindowTest {

    // ---- 测试夹具 ----

    /** 构造带关系档案的角色实体，供上下文组装测试使用。 */
    private fun companion() = CompanionEntity(
        id = 1,
        name = "小雪",
        personalityJson = RelationCodec.write(
            """{"longDoc":"她是我的老朋友"}""",
            RelationProfile(RelationKind.BESTIE, "FEMALE", "MALE"),
        ),
    )

    /**
     * 构造一条会话消息，编号同时用作排序依据与创建时间。
     *
     * @param id 消息编号，也作为 createdAt 使用
     * @param role 发送角色，例如 user 或 assistant
     * @param content 消息正文
     * @param attachments 逗号分隔的附件编号字符串
     */
    private fun msg(
        id: Long,
        role: String,
        content: String,
        attachments: String = "",
    ) = MessageEntity(
        id = id,
        conversationId = 1,
        role = role,
        content = content,
        attachmentIds = attachments,
        createdAt = id,
    )

    /**
     * 构造指定载荷长度的图片数据地址，用于测算切片体积与预算淘汰。
     *
     * @param payloadChars base64 载荷字符数
     */
    private fun dataUrl(payloadChars: Int = 120) =
        "data:image/jpeg;base64," + "A".repeat(payloadChars)

    /**
     * 以固定角色夹具调用上下文组装，集中覆盖附件窗口的各路入参。
     *
     * @param history 历史消息列表
     * @param current 当前轮用户消息
     * @param maxTurns 允许保留的最大对话轮数
     * @param currentImageGroups 当前轮长图切片分组
     * @param currentImageNotes 当前轮长图阅读说明
     * @param attachmentLabels 附件编号到静态占位的映射
     * @param attachmentFileIds 附件编号到服务商文件标识的映射
     * @param historyImages 历史附件编号到图片数据地址的映射
     * @param historyImageNotes 历史附件编号到长图阅读说明的映射
     * @param attachmentLoader 按需读取历史附件的回调
     */
    private fun assemble(
        history: List<MessageEntity>,
        current: MessageEntity? = null,
        maxTurns: Int = DshContext.MAX_TURNS,
        currentImageGroups: List<List<String>> = emptyList(),
        currentImageNotes: List<String> = emptyList(),
        attachmentLabels: Map<Long, String> = emptyMap(),
        attachmentFileIds: Map<Long, String> = emptyMap(),
        historyImages: Map<Long, List<String>> = emptyMap(),
        historyImageNotes: Map<Long, String> = emptyMap(),
        attachmentLoader: ((Set<Long>) -> AttachmentWindow.Sources)? = null,
    ) = DshContext.assemble(
        companion = companion(),
        relationLocked = false,
        history = history,
        current = current,
        maxTurns = maxTurns,
        currentImageGroups = currentImageGroups,
        currentImageNotes = currentImageNotes,
        attachmentLabels = attachmentLabels,
        attachmentFileIds = attachmentFileIds,
        historyImages = historyImages,
        historyImageNotes = historyImageNotes,
        attachmentLoader = attachmentLoader,
    )

    // ---- 历史轮切片与整组淘汰 ----

    @Test
    fun `slices attach only to turns kept by fitBudget`() {
        // 4 个完整轮；第 1 轮带旧长图 3 片，第 4 轮带新长图 2 片
        val history = listOf(
            msg(1, "user", "看旧图\n[图片]", "10"),
            msg(2, "assistant", "旧图回复"),
            msg(3, "user", "第二句"),
            msg(4, "assistant", "第二回复"),
            msg(5, "user", "第三句"),
            msg(6, "assistant", "第三回复"),
            msg(7, "user", "看新图\n[图片]", "20"),
            msg(8, "assistant", "新图回复"),
        )
        val sources = AttachmentWindow.Sources(
            images = mapOf(10L to List(3) { dataUrl() }, 20L to List(2) { dataUrl() }),
            imageNotes = mapOf(
                10L to "【长图，共 3 段，按从上到下顺序拼接】",
                20L to "【长图，共 2 段，按从上到下顺序拼接】",
            ),
        )
        val p = assemble(
            history = history,
            current = msg(9, "user", "追问中段"),
            maxTurns = 2,
            attachmentLabels = mapOf(10L to "[图片]", 20L to "[图片]"),
            attachmentLoader = { ids -> AttachmentWindow.Sources(sources.images.filterKeys { it in ids }, sources.imageNotes.filterKeys { it in ids }) },
        )
        val withImages = p.messages.filter { it.images.isNotEmpty() }
        assertEquals(1, withImages.size)
        assertTrue(withImages[0].content.startsWith("看新图"))
        assertEquals(2, withImages[0].images.size)
        assertFalse("被裁掉轮的附件不能出现", p.messages.any { it.content.contains("看旧图") })
        assertEquals(2, p.includedTurns)
    }

    @Test
    fun `over budget evicts whole group instead of half a long image`() {
        val history = listOf(
            msg(1, "user", "旧长图\n[图片]", "10"),
            msg(2, "assistant", "旧回复"),
            msg(3, "user", "新长图\n[图片]", "20"),
            msg(4, "assistant", "新回复"),
        )
        val p = assemble(
            history = history,
            current = msg(5, "user", "继续"),
            attachmentLabels = mapOf(10L to "[图片]", 20L to "[图片]"),
            // 旧组 3 片 + 新组 2 片 = 5 > 4，只能留最新的 2 片整组
            historyImages = mapOf(10L to List(3) { dataUrl() }, 20L to List(2) { dataUrl() }),
            historyImageNotes = mapOf(20L to "【长图，共 2 段，按从上到下顺序拼接】"),
        )
        val old = p.messages.first { it.content.startsWith("旧长图") }
        val new = p.messages.first { it.content.startsWith("新长图") }
        assertTrue("旧组超预算整组淘汰，不能出现半张图", old.images.isEmpty())
        assertEquals(2, new.images.size)
        assertTrue("静态占位保持不变", old.content.contains("[图片]"))
        assertTrue(new.content.contains("共 2 段"))
    }

    // ---- 当前轮附件优先级 ----

    @Test
    fun `current images never evicted by history`() {
        val history = listOf(
            msg(1, "user", "历史图\n[图片]", "10"),
            msg(2, "assistant", "回复"),
        )
        val currentGroup = List(AttachmentWindow.CURRENT_SLICE_BUDGET) { dataUrl() }
        val p = assemble(
            history = history,
            current = msg(3, "user", "当前长图"),
            currentImageGroups = listOf(currentGroup),
            currentImageNotes = listOf("【长图，共 8 段，按从上到下顺序拼接】"),
            attachmentLabels = mapOf(10L to "[图片]"),
            historyImages = mapOf(10L to listOf(dataUrl())),
        )
        assertEquals(AttachmentWindow.CURRENT_SLICE_BUDGET, p.messages.last().images.size)
        assertTrue("当前轮阅读说明保留", p.messages.last().content.contains("共 8 段"))
        assertEquals("当前轮占满切片预算后历史不重挂", 0, p.messages.first { it.content.startsWith("历史图") }.images.size)
    }

    // ---- 文件标识与消息角色约束 ----

    @Test
    fun `provider file id remains in history and static file marker is intact`() {
        val history = listOf(
            msg(1, "user", "这份文件\n[文件]", "30"),
            msg(2, "assistant", "看完了"),
        )
        val p = assemble(
            history = history,
            attachmentLabels = mapOf(30L to "[文件]"),
            attachmentFileIds = mapOf(30L to "file_abc"),
        )
        val hist = p.messages.first { it.content.startsWith("这份文件") }
        assertTrue(hist.content.contains("[文件]"))
        assertEquals(listOf("file_abc"), hist.fileIds)
        assertTrue(hist.images.isEmpty())
    }

    @Test
    fun `assistant history messages never receive image urls`() {
        // 服务商拒绝 assistant 消息里的 image_url（400 Image in assistant message is not supported）
        val history = listOf(
            msg(1, "user", "看这张\n[图片]", "10"),
            msg(2, "assistant", "图里是公式\n[图片]", "40"),
        )
        val p = assemble(
            history = history,
            current = msg(3, "user", "再问一句"),
            attachmentLabels = mapOf(10L to "[图片]", 40L to "[图片]"),
            historyImages = mapOf(10L to listOf(dataUrl()), 40L to listOf(dataUrl())),
        )
        val reply = p.messages.first { it.role == "assistant" }
        assertTrue("assistant 只留静态占位，不挂 image_url", reply.images.isEmpty())
        assertTrue(reply.content.contains("[图片]"))
        assertEquals(1, p.messages.first { it.content.startsWith("看这张") }.images.size)
    }

    // ---- 当前轮共享字节预算 ----

    @Test
    fun `selectCurrent skips whole group exceeding shared byte budget`() {
        // 0.9MB + 0.75MB = 1.65MB > 1.5MB，第二组必须整组跳过
        val first = listOf(dataUrl(1_200_000))
        val second = listOf(dataUrl(1_000_000))
        val sel = AttachmentWindow.selectCurrent(listOf(first, second))
        assertEquals(1, sel.groupsUsed)
        assertEquals(first, sel.images)
        assertTrue("第二组不能出现半片", sel.bytesUsed <= AttachmentWindow.IMAGE_BYTES_BUDGET)
        assertFalse(sel.images.containsAll(second))
    }
}
