package com.rabbitc.hanbao.core.context

/**
 * 图片附件的有界可见窗口选窗口器（纯 JVM，可单测）。
 *
 * 设计要点：
 * 1. **长图按附件组组织**：一张长图逻辑上仍是 1 条附件、UI 仍是 1 个 `[图片]` 占位，
 *    物理上切成 N 片，在同一条消息里连续发 N 个 `image_url` 并附阅读顺序说明；
 * 2. **图片池**：受组数 / 切片数 / 原始字节三重限制；文件文字识别只走服务商（`file_id`），
 *    软件内部不做本地抽取文本注入；
 * 3. **整组淘汰**：超预算时整组跳过，绝不切掉某张长图的后半段（半张图比看不到更危险）；
 * 4. **只挂最终选中的轮**：调用方传入的 [limited] 已经是 `fitBudget()` 的结果；
 * 5. **当前轮绝对优先**：先用 [selectCurrent] 扣掉当前轮预算，历史只使用剩余预算；
 * 6. **静态占位不变**：`[图片]` / `[文件]` 始终保留，不破坏缓存前缀与占位回显检测。
 *
 * 淘汰以组为单位一次降档，不让每一轮的 prompt 前缀都发生变化。
 */
object AttachmentWindow {

    // ---- 预算常量 ----
    /** 当前轮最多几个图片附件组。 */
    const val CURRENT_GROUP_BUDGET = 3
    /** 当前轮最多几个图片切片（长图按切片数计）。 */
    const val CURRENT_SLICE_BUDGET = 8
    /** 历史重挂最多几个图片附件组。 */
    const val HISTORY_GROUP_BUDGET = 2
    /** 历史重挂最多几个图片切片。 */
    const val HISTORY_SLICE_BUDGET = 4
    /** 当前轮 + 历史共享的图片原始字节预算（1.5MB）。 */
    const val IMAGE_BYTES_BUDGET = 1_500_000

    // ---- 选择与来源数据结构 ----
    /** 调用方按需加载的附件内容（只对 `limited` 涉及的 id 读盘编码）。 */
    data class Sources(
        val images: Map<Long, List<String>> = emptyMap(),
        val imageNotes: Map<Long, String> = emptyMap(),
    )

    /** 当前轮的图片选择结果。 */
    data class CurrentSelection(
        val images: List<String> = emptyList(),
        val notes: List<String> = emptyList(),
        val groupsUsed: Int = 0,
        val slicesUsed: Int = 0,
        val bytesUsed: Int = 0,
    )

    /** 历史轮的图片选择结果，按附件 id 索引。 */
    data class HistorySelection(
        val images: Map<Long, List<String>> = emptyMap(),
        val notes: Map<Long, String> = emptyMap(),
    )

    // ---- 当前轮整组挑选 ----
    /** data-url 的近似原始字节数（base64 3/4）；空或非 data-url 按 0 计。 */
    fun dataUrlBytes(url: String): Int {
        val b64 = url.substringAfter("base64,", "")
        return if (b64.isEmpty()) 0 else b64.length * 3 / 4
    }

    /**
     * 当前轮按整组挑选图片，永不被历史挤掉。
     *
     * @param groups 每个元素 = 一个图片附件组的切片 data-url（保持阅读顺序）
     * @param notes 与 [groups] 一一对应的阅读顺序说明（长图 / PDF 页序）
     */
    fun selectCurrent(
        groups: List<List<String>>,
        notes: List<String> = emptyList(),
        groupBudget: Int = CURRENT_GROUP_BUDGET,
        sliceBudget: Int = CURRENT_SLICE_BUDGET,
        bytesBudget: Int = IMAGE_BYTES_BUDGET,
    ): CurrentSelection {
        val images = ArrayList<String>()
        val pickedNotes = ArrayList<String>()
        var usedGroups = 0
        var usedSlices = 0
        var usedBytes = 0
        groups.forEachIndexed { index, group ->
            if (group.isEmpty()) return@forEachIndexed
            val bytes = group.sumOf { dataUrlBytes(it) }
            if (usedGroups >= groupBudget || usedSlices + group.size > sliceBudget ||
                usedBytes + bytes > bytesBudget
            ) {
                // 整组跳过：绝对不把一张长图切成两半发送
                return@forEachIndexed
            }
            usedGroups++
            usedSlices += group.size
            usedBytes += bytes
            images.addAll(group)
            notes.getOrNull(index)?.takeIf { it.isNotBlank() && it !in pickedNotes }
                ?.let { pickedNotes += it }
        }
        return CurrentSelection(images, pickedNotes, usedGroups, usedSlices, usedBytes)
    }

    // ---- 历史轮图片回补 ----
    /**
     * 从最终选中的完整轮里按新→旧收集历史图片切片组。
     *
     * 只有被选中的组才返回，调用方把它们挂回**原来那一条消息**；
     * 文件正文不在这里处理，文件识别只走服务商 `file_id`。
     */
    fun selectHistory(
        limited: List<DshContext.Turn>,
        sources: Sources,
        groupBudget: Int = HISTORY_GROUP_BUDGET,
        sliceBudget: Int = HISTORY_SLICE_BUDGET,
        bytesBudget: Int = IMAGE_BYTES_BUDGET,
    ): HistorySelection {
        if (limited.isEmpty() || groupBudget <= 0 || sliceBudget <= 0 || bytesBudget <= 0) {
            return HistorySelection()
        }
        val pickedImages = LinkedHashMap<Long, List<String>>()
        val pickedNotes = LinkedHashMap<Long, String>()
        var usedGroups = 0
        var usedSlices = 0
        var usedBytes = 0

        // 只扫 user 消息：服务商普遍拒绝 assistant 消息里的 image_url
        // （400 "Image in assistant message is not supported"），回复里只留静态占位。
        // 从最新轮往最老轮扫；每轮内部也按附件的新→旧顺序
        val messages = limited.map { it.user }.asReversed()
        for (m in messages) {
            val ids = m.attachmentIds.split(",")
                .mapNotNull { it.trim().toLongOrNull() }
                .distinct()
                .asReversed()
            for (id in ids) {
                val urls = sources.images[id]
                if (urls.isNullOrEmpty()) continue
                val bytes = urls.sumOf { dataUrlBytes(it) }
                if (usedGroups >= groupBudget || usedSlices + urls.size > sliceBudget ||
                    usedBytes + bytes > bytesBudget
                ) {
                    // 整组淘汰：绝不切掉长图后半段
                    continue
                }
                usedGroups++
                usedSlices += urls.size
                usedBytes += bytes
                pickedImages[id] = urls
                sources.imageNotes[id]?.takeIf { it.isNotBlank() }?.let { pickedNotes[id] = it }
            }
        }
        return HistorySelection(
            images = pickedImages.toList().asReversed().associate { it.first to it.second },
            notes = pickedNotes.toMap(),
        )
    }
}
