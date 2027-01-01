package com.rabbitc.hanbao.core.tool

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---- 工具调用记录模型 ----
/**
 * 一次工具调用的完整记录：工具名、原始参数、完整结果与执行状态。
 *
 * 由宿主在工具分发时采集：
 * - 每个插件的调用累积成一份 Markdown 文档（[ToolTraceStore]），可在插件设置页打开；
 * - 理科人设与工具箱还会把单轮对话的调用记录作为 md 文件随回复发进聊天。
 */
data class ToolTraceEntry(
    /** 工具名，如 calc、amap_route。 */
    val tool: String,
    /** 模型传入的原始参数 JSON 文本。 */
    val arguments: String,
    /** 工具返回的完整结果文本（或宿主失败说明）。 */
    val content: String,
    /** 工具是否执行成功。 */
    val ok: Boolean,
    /** 所属插件 id。 */
    val pluginId: String = "",
    /** 发起调用的会话 id；-1 表示不属于任何会话。 */
    val conversationId: Long = -1L,
    /** 本次执行耗时（毫秒）。 */
    val durationMs: Long = 0L,
    /** true 表示崩溃 / 超时 / 宿主异常等运行时故障。 */
    val systemError: Boolean = false,
    /** true 表示超时被宿主掐断。 */
    val timedOut: Boolean = false,
    /** 宿主侧的补充状态说明（如 参数不合法、未执行），为空时按成败自动判定。 */
    val statusNote: String = "",
    /** 记录时间（毫秒时间戳）。 */
    val timeMillis: Long = System.currentTimeMillis(),
) {
    /** 展示用状态文案：显式说明优先，其次按失败类型区分，最后落到成功。 */
    val statusText: String
        get() = when {
            statusNote.isNotBlank() -> statusNote
            timedOut -> "超时"
            !ok && systemError -> "运行出错"
            !ok -> "失败"
            else -> "成功"
        }
}

// ---- Markdown 渲染 ----
/**
 * 把工具调用记录渲染成 Markdown 文档。
 *
 * 纯函数，不依赖 Android；参数与结果都放在动态围栏代码块里，
 * 结果本身带三个反引号（例如 Lua 脚本或 Markdown 源码）也不会把文档截断。
 */
object ToolTrace {

    /** 滚动记录里分隔相邻条目使用的注释标记，渲染时不可见。 */
    const val ENTRY_MARKER = "<!-- trace:entry -->"

    /**
     * 文档抬头：一级标题 + 可选说明引用块。
     *
     * @param title 文档标题
     * @param intro 说明文字，可为空
     * @return Markdown 抬头
     */
    fun header(title: String, intro: String = ""): String = buildString {
        append("# ").append(title).append("\n")
        if (intro.isNotBlank()) append("\n> ").append(intro.trim()).append("\n")
    }

    /**
     * 渲染单条调用记录。
     *
     * @param entry 调用记录
     * @return Markdown 片段，以二级标题开头
     */
    fun entryBlock(entry: ToolTraceEntry): String = buildString {
        append("## ").append(entry.tool).append(" · ").append(entry.statusText)
            .append(" · ").append(timeText(entry.timeMillis)).append("\n\n")
        append("- 工具：`").append(entry.tool).append("`\n")
        append("- 状态：").append(entry.statusText).append("\n")
        append("- 耗时：").append(entry.durationMs).append(" ms\n")
        if (entry.conversationId > 0) append("- 会话：").append(entry.conversationId).append("\n")
        append("\n**参数**\n\n")
        append(fenced(entry.arguments, textLang(entry.arguments))).append("\n\n")
        append("**结果**\n\n")
        append(fenced(entry.content, textLang(entry.content))).append("\n")
    }

    /**
     * 渲染一份完整的工具调用记录文档。
     *
     * @param title 文档标题
     * @param entries 调用记录，按调用顺序排列
     * @param intro 标题下的说明文字
     * @param userInput 本轮用户提问；为空时不输出该段
     */
    fun render(
        title: String,
        entries: List<ToolTraceEntry>,
        intro: String = "",
        userInput: String = "",
    ): String = buildString {
        append(header(title, intro))
        append("\n- 记录时间：").append(timeText(System.currentTimeMillis())).append("\n")
        append("- 调用次数：").append(entries.size).append("\n")
        if (userInput.isNotBlank()) {
            append("\n**本轮提问**\n\n").append(fenced(userInput, "text")).append("\n")
        }
        if (entries.isEmpty()) {
            append("\n暂无工具调用记录。\n")
        } else {
            entries.forEach { entry ->
                append("\n---\n\n")
                append(entryBlock(entry))
            }
        }
    }

    /**
     * 用动态围栏包住正文：围栏反引号数量取正文里最长连续反引号数 + 1（至少 3 个）。
     *
     * @param body 正文
     * @param lang 代码块语言标记
     */
    fun fenced(body: String, lang: String): String {
        val text = body.trimEnd('\n')
        if (text.isEmpty()) return "（空）"
        val fence = "`".repeat(maxBacktickRun(text) + 1)
        return "$fence$lang\n$text\n$fence"
    }

    /** 把毫秒时间戳格式化成 yyyy-MM-dd HH:mm:ss。 */
    private fun timeText(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))

    /** 看起来是 JSON 对象 / 数组就用 json 高亮，否则按纯文本。 */
    private fun textLang(text: String): String {
        val t = text.trimStart()
        return if (t.startsWith("{") || t.startsWith("[")) "json" else "text"
    }

    /** 正文里最长连续反引号长度。 */
    private fun maxBacktickRun(text: String): Int {
        var best = 0
        var run = 0
        text.forEach { ch ->
            if (ch == '`') {
                run++
                if (run > best) best = run
            } else {
                run = 0
            }
        }
        return best
    }
}

// ---- 每插件滚动记录存储 ----
/**
 * 按插件保存工具调用记录的 Markdown 文件。
 *
 * 每个插件一份 `<pluginId>-工具调用记录.md`，最新记录在最前；超过最大条数或
 * 总字数上限时整条丢弃最旧记录（不截断单条的参数与结果）。文件读写串行执行，
 * 调用方负责放到后台线程，避免文件 IO 占住主线程。
 */
class ToolTraceStore(
    private val dir: File,
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxChars: Int = MAX_CHARS,
) {
    private val lock = Any()

    /**
     * 插件对应的 Markdown 文件路径。
     *
     * @param pluginId 插件 id
     */
    fun fileOf(pluginId: String): File = File(dir, "${safeName(pluginId)}-工具调用记录.md")

    /**
     * 读取插件的完整 Markdown 文档；还没有记录时返回只有抬头与暂无记录的文档。
     *
     * @param pluginId 插件 id
     * @param title 文档标题
     * @param intro 说明文字
     */
    fun read(pluginId: String, title: String, intro: String = ""): String = synchronized(lock) {
        val file = fileOf(pluginId)
        val existing = if (file.isFile) runCatching { file.readText() }.getOrDefault("") else ""
        existing.takeIf { it.isNotBlank() } ?: ToolTrace.render(title, emptyList(), intro)
    }

    /**
     * 确保文档文件存在（没有记录时写入抬头与暂无记录），返回文件供预览页直接打开。
     *
     * @param pluginId 插件 id
     * @param title 文档标题
     * @param intro 说明文字
     */
    fun ensure(pluginId: String, title: String, intro: String = ""): File = synchronized(lock) {
        val file = fileOf(pluginId)
        if (!file.isFile || runCatching { file.length() == 0L }.getOrDefault(true)) {
            write(file, ToolTrace.render(title, emptyList(), intro))
        }
        file
    }

    /**
     * 追加一条记录：最新记录排在最前，随后按条数与字数上限裁剪最旧记录。
     *
     * @param pluginId 插件 id
     * @param title 文档标题
     * @param entry 调用记录
     * @param intro 说明文字
     */
    fun append(
        pluginId: String,
        title: String,
        entry: ToolTraceEntry,
        intro: String = "",
    ): File = synchronized(lock) {
        val file = fileOf(pluginId)
        val blocks = (listOf(ToolTrace.entryBlock(entry)) + readBlocks(file)).toMutableList()
        while (blocks.size > maxEntries) blocks.removeAt(blocks.lastIndex)
        var doc = compose(title, intro, blocks)
        while (blocks.size > 1 && doc.length > maxChars) {
            blocks.removeAt(blocks.lastIndex)
            doc = compose(title, intro, blocks)
        }
        write(file, doc)
        file
    }

    // ---- 文档拼接与读取 ----
    /** 抬头 + 每条记录前加分隔标记；条目之间只隔一个空行。 */
    private fun compose(title: String, intro: String, blocks: List<String>): String = buildString {
        append(ToolTrace.header(title, intro))
        blocks.forEach { block ->
            append("\n").append(ToolTrace.ENTRY_MARKER).append("\n\n")
            append(block.trim()).append("\n")
        }
    }

    /** 从已有文档里拆出全部记录块（抬头部分丢弃，追加时按新参数重写）。 */
    private fun readBlocks(file: File): List<String> {
        if (!file.isFile) return emptyList()
        val text = runCatching { file.readText() }.getOrDefault("")
        val marker = "\n${ToolTrace.ENTRY_MARKER}\n"
        val first = text.indexOf(marker)
        if (first < 0) return emptyList()
        return text.substring(first + marker.length)
            .split(marker)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    /** 写文件失败不抛出：记录失败不能影响工具结果与聊天流程。 */
    private fun write(file: File, text: String) {
        runCatching {
            dir.mkdirs()
            file.writeText(text)
        }
    }

    /** 清洗插件 id 为可用文件名，防止路径分隔符混入。 */
    private fun safeName(pluginId: String): String =
        pluginId.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(40).ifBlank { "plugin" }

    companion object {
        /** 每个插件最多保留的调用条数（足够覆盖一个会话里连续多轮工具调用）。 */
        const val MAX_ENTRIES = 50
        /** 单份文档总字数上限，超出后从最旧记录开始整条丢弃。 */
        const val MAX_CHARS = 500_000
    }
}
