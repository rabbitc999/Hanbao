package com.rabbitc.hanbao.ui.chat

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rabbitc.hanbao.core.ai.AiEndpointConfig
import com.rabbitc.hanbao.core.ai.AiException
import com.rabbitc.hanbao.core.ai.AiFailurePolicy
import com.rabbitc.hanbao.core.ai.WebSearchTrigger
import com.rabbitc.hanbao.core.companion.PersonaSettings
import com.rabbitc.hanbao.core.permission.SystemPermissionRequester
import com.rabbitc.hanbao.core.ai.AiServiceResolver
import com.rabbitc.hanbao.core.summary.SingleChatSummarizer
import com.rabbitc.hanbao.core.ai.DocumentUploader
import com.rabbitc.hanbao.core.ai.ChatMessage
import com.rabbitc.hanbao.core.ai.AiClient
import com.rabbitc.hanbao.core.ai.OpenAiCompatibleClient
import com.rabbitc.hanbao.core.data.MessagePaging
import com.rabbitc.hanbao.core.data.RecentMessageCache
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.data.db.getBool
import com.rabbitc.hanbao.core.data.db.setBool
import com.rabbitc.hanbao.core.data.db.getInt
import com.rabbitc.hanbao.core.data.db.setInt
import com.rabbitc.hanbao.core.data.db.AttachmentEntity
import com.rabbitc.hanbao.core.data.db.CompanionEntity
import com.rabbitc.hanbao.core.data.db.MoodEventEntity
import com.rabbitc.hanbao.core.mood.MoodDynamics
import com.rabbitc.hanbao.core.mood.MoodProfile
import com.rabbitc.hanbao.core.mood.MoodState
import com.rabbitc.hanbao.core.relation.RelationCodec
import com.rabbitc.hanbao.core.relation.RelationDirective
import com.rabbitc.hanbao.core.relation.RelationPolicy
import com.rabbitc.hanbao.CompanionApp
import com.rabbitc.hanbao.core.plugin.PluginManager
import com.rabbitc.hanbao.core.plugin.PluginTriggerEvaluator
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.core.tool.RichComponentSvg
import com.rabbitc.hanbao.core.tool.ToolCall
import com.rabbitc.hanbao.core.tool.ToolDirectReply
import com.rabbitc.hanbao.core.tool.ToolResult
import com.rabbitc.hanbao.core.tool.ToolTrace
import com.rabbitc.hanbao.core.tool.ToolTraceEntry
import com.rabbitc.hanbao.core.reply.BubbleSplitter
import com.rabbitc.hanbao.core.reply.ChatReply
import com.rabbitc.hanbao.core.reply.DsmlToolCall
import com.rabbitc.hanbao.core.reply.PlaceholderEcho
import com.rabbitc.hanbao.core.reply.ReplyFile
import com.rabbitc.hanbao.core.relation.RelationRules
import com.rabbitc.hanbao.core.data.db.ConversationEntity
import com.rabbitc.hanbao.core.data.db.MessageEntity
import com.rabbitc.hanbao.core.data.db.QuoteSnapshot
import com.rabbitc.hanbao.core.memory.PreviewTokenCounter
import com.rabbitc.hanbao.core.context.AttachmentWindow
import com.rabbitc.hanbao.core.context.DshContext
import com.rabbitc.hanbao.core.context.QueuedUserMerge
import com.rabbitc.hanbao.core.forward.ForwardSnapshot
import com.rabbitc.hanbao.core.prompt.template.PromptTemplates
import com.rabbitc.hanbao.core.chat.ChatDrafts
import com.rabbitc.hanbao.core.files.AttachmentMedia
import com.rabbitc.hanbao.core.files.FileDoc
import com.rabbitc.hanbao.core.files.LongImageSlicer
import com.rabbitc.hanbao.core.user.UserPrefs
import com.rabbitc.hanbao.core.voice.VoiceMessages
import com.rabbitc.hanbao.platform.ConversationNotifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * ChatViewModel 类。
 */
class ChatViewModel(
    private val db: AppDatabase,
    initialCompanionId: Long = 0L,
    /** 只用于读本地 UI 偏好（用户性别）；测试可不传。 */
    private val appContext: Context? = null,
) : ViewModel() {

    private val resolver = AiServiceResolver(db)
    private val client = AiClient()

    /** 当前选中的角色 id，0 表示第一个角色。 */
    val selectedCompanionId = MutableStateFlow(initialCompanionId)

    /**
     * 当前会话 id。
     *
     * 单聊口径是一个角色一段会话：这个值只由角色决定，不再接受外部传入的会话 id。
     * 0 表示这个角色还没聊过（会话在第一条消息落库时才建）。
     */
    private val selectedConversationId = MutableStateFlow(0L)

    /** 全部角色（按最近更新倒序），角色增删改后自动重发。 */
    val companions: StateFlow<List<CompanionEntity>> =
        db.companionDao().observeAll().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 当前会话对应的角色：优先 [selectedCompanionId]，找不到时回落到列表第一个。 */
    val activeCompanion: StateFlow<CompanionEntity?> =
        combine(companions, selectedCompanionId) { list, sel ->
            list.firstOrNull { it.id == sel } ?: list.firstOrNull()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /**
     * 一次性系统提示的临时气泡（发送失败说明）：不写数据库、不进 [buildPayload] 与摘要。
     * 插件使用记录不在聊天框显示，只以 [MessageEntity.ROLE_TOOL] 消息落库供导出 / 备份排查。
     */
    private val _noticeBubbles = MutableStateFlow<List<MessageEntity>>(emptyList())

    /**
     * 等待 AI 回复期间用户追加发送的消息：先以临时用户气泡（负 id，不落库）上屏，
     * 等本轮回复结束后统一落库并由真实消息行接替。声明放在 [messages] 之前，避免初始化顺序问题。
     */
    private val _queuedBubbles = MutableStateFlow<List<MessageEntity>>(emptyList())

    /**
     * 落库的 assistant 消息可能带 DSML 标记或裸工具意图 JSON。
     * 展示时做只读清洗：工具意图轮整条隐藏，残留标记剥掉；不改数据库。
     */
    private fun sanitizeHistoryForDisplay(message: MessageEntity): MessageEntity? {
        // 插件使用记录只落库供导出 / 备份排查，不在聊天框显示（流水查询走 observeWindow 已排除）
        if (message.role == MessageEntity.ROLE_TOOL) return null
        if (message.role != "assistant") return message
        if (DsmlToolCall.isToolIntentOnly(message.content)) return null
        if (!DsmlToolCall.contains(message.content)) return message
        val cleaned = DsmlToolCall.strip(message.content)
        return if (cleaned.isBlank()) null else message.copy(content = cleaned)
    }

    /**
     * 懒加载窗口大小：首屏 20 条，上滑到顶时 [loadOlder] 再往前翻 30 条。
     *
     * 只影响**展示**——上下文 / 摘要 / 记忆抽取仍走 `getLatest` 的完整口径，
     * 不会因为界面只显示 20 条就把 AI 的历史记忆截断。
     */
    private val _visibleLimit = MutableStateFlow(MessagePaging.INITIAL_LIMIT)

    /** 把落库消息（或缓存快照）清洗 + 合并本轮气泡 + 排序，缓存首帧和 Room 结果共用一套口径。 */
    private fun composeMessages(
        rows: List<MessageEntity>,
        bubbles: List<MessageEntity>,
        convId: Long,
    ): List<MessageEntity> =
        // 排队气泡可能在会话还没建好时就发出来（conversationId 为 0），不能因为会话 id 变了就被过滤掉
        (rows.mapNotNull(::sanitizeHistoryForDisplay) +
            bubbles.filter { it.conversationId == convId || it.conversationId == 0L })
            .sortedWith(compareBy<MessageEntity> { it.createdAt }.thenBy { it.id })

    /**
     * 当前会话消息流（只含最近 [visibleLimit] 条落库消息 + 本轮临时气泡）。
     *
     * 冷启动首帧先用 [RecentMessageCache] 的预热快照立刻渲染，Room 查询回来后立刻覆盖；
     * 缓存只读不写，写操作不用同步它——避免已删消息还在这类一致性问题。
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val messages: StateFlow<List<MessageEntity>> =
        combine(
            activeCompanion,
            selectedConversationId,
            _noticeBubbles,
            _queuedBubbles,
            _visibleLimit,
        ) { c, sel, noticeBubbles, queuedBubbles, limit ->
            Quad(c, sel, noticeBubbles + queuedBubbles, limit)
        }
            .flatMapLatest { (_, sel, bubbles, limit) ->
                val convId = sel
                if (convId > 0) {
                    flow {
                        // 首帧：预热的 40 条快照，按当前窗口截尾，和 Room 的 observeWindow 口径一致
                        val seed = RecentMessageCache.seed(convId)
                        if (!seed.isNullOrEmpty()) {
                            emit(composeMessages(seed.takeLast(limit), bubbles, convId))
                        }
                        emitAll(
                            db.messageDao().observeWindow(convId, limit).map { rows ->
                                composeMessages(rows, bubbles, convId)
                            },
                        )
                    }
                } else {
                    flowOf(bubbles)
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * 会话总数，用来判断上面还有没有更早消息。
     *
     * 注意这里必须用 [SharingStarted.Eagerly]：界面只在滚动时用 `hasMore.value` 读取，
     * 不会 collect 这条流；若用 WhileSubscribed，上游 COUNT 查询永远不启动，
     * value 会一直是初始的 false，导致上滑翻页永远不触发。
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val hasMore: StateFlow<Boolean> =
        combine(selectedConversationId, _visibleLimit) { sel, limit -> sel to limit }
            .flatMapLatest { (sel, limit) ->
                if (sel > 0) {
                    db.messageDao().observeCount(sel).map { total -> MessagePaging.hasMore(total, limit) }
                } else {
                    flowOf(false)
                }
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 上滑加载更早的 30 条；到头后界面不会再调，这里仍单调增，重复调用无害。 */
    fun loadOlder() {
        _visibleLimit.value = MessagePaging.nextLimit(_visibleLimit.value)
    }

    /** combine 四元的容器：Kotlin 的 combine 到四元就写成 data class。 */
    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    /** 附件 id → 本地文件路径，消息气泡靠它把1 张图片换成真图。 */
    val attachments: StateFlow<Map<Long, String>> =
        db.attachmentDao().observeAll()
            .map { list -> list.associate { it.id to it.localPath } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /**
     * 语音附件 id 集合：气泡据此把消息渲染成语音条，而不是纯文字。
     *
     * 语音靠附件表的 MIME 判定，不新开字段也不升 Room schema；
     * 转写文字已经直接存在 [MessageEntity.content] 里，AI 与历史记忆读的就是这段文本。
     */
    val voiceAttachmentIds: StateFlow<Set<Long>> =
        db.attachmentDao().observeAll()
            .map { list -> list.filter { it.mimeType.startsWith("audio/") }.map { it.id }.toSet() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    /**
     * GenerationState 类。
     */
    data class GenerationState(
        val generating: Boolean = false,
        /** 模型正在输出思维链（思考模式）。 */
        val thinking: Boolean = false,
        val error: String = "",
    )

    private val _generation = MutableStateFlow(GenerationState())
    /** 当前这一轮的生成状态：是否在生成、是否在输出思维链、失败原因。 */
    val generation: StateFlow<GenerationState> = _generation

    /** 读取时算出的情绪状态；数字只留在代码里，不进 UI。 */
    private val _moodState = MutableStateFlow<MoodState?>(null)
    /** 当前角色此刻的情绪状态，尚未算出时为 null。 */
    val moodState: StateFlow<MoodState?> = _moodState

    /** 待发送的图片附件。 */
    data class PendingAttachment(
        val attachmentId: Long,
        val localPath: String,
        /** 图片是 1 张（1 个 data-url）；PDF 是逐页渲染后的多张。 */
        val dataUrls: List<String> = emptyList(),
        /** 文件类附件才有：抽出来的正文（PDF 只有一句说明，正文靠图）。 */
        val doc: FileDoc? = null,
        /** 长图拼接 / 截断 / PDF 页序说明；普通图为空。 */
        val note: String = "",
    ) {
        val isFile: Boolean get() = doc != null
        /** 附件栏里显示的名字。 */
        val label: String get() = doc?.name ?: "图片"
    }

    private val _pendingAttachments = MutableStateFlow<List<PendingAttachment>>(emptyList())
    /** 已选入输入区、尚未随消息发出的附件。 */
    val pendingAttachments: StateFlow<List<PendingAttachment>> = _pendingAttachments

    /**
     * 输入框里正在打的字：只用来重算本条消息附加多少 Token的预览，不落库。
     *
     * 摘要内容变化后预览要跟着变；
     * 但真正发消息仍走 [buildPayload] 的同一套筛选，预览不会比实际多报或少报。
     */
    private val _composingText = MutableStateFlow("")

    /** 预览数据的强制刷新信号：从设置页切回、确认记忆后手动打一下。 */
    private val _previewRefresh = MutableStateFlow(0)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val attachedTokens: StateFlow<PreviewTokenCounter.Breakdown> =
        combine(activeCompanion, _composingText, messages, _previewRefresh) { c, text, msgs, _ ->
            Triple(c, text, msgs)
        }
            .distinctUntilChanged()
            .flatMapLatest { (companion, text, msgs) ->
                if (companion == null) {
                    flowOf(PreviewTokenCounter.Breakdown())
                } else {
                    flow {
                        emit(computeAttachedTokens(companion, text, msgs))
                    }
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PreviewTokenCounter.Breakdown())

    /** 输入变化时刷新附加 Token 预览。 */
    fun onComposing(text: String) {
        _composingText.value = text
    }

    /** 从聊天记忆页返回后刷新预览（手动改写 / 删除记忆会改变注入内容）。 */
    fun refreshAttachedTokens() {
        _previewRefresh.value++
    }

    /** 真实发消息时的同一套筛选口径，这里只读库、不发请求。 */
    private suspend fun computeAttachedTokens(
        companion: CompanionEntity,
        input: String,
        msgs: List<MessageEntity>,
    ): PreviewTokenCounter.Breakdown = withContext(Dispatchers.IO) {
        // 聊天摘要固定全局启用；
        // 军师常驻背景资料每轮都进动态区，按 buildPayload 的同一口径计入预览，避免少报。
        val summary = db.conversationDao().getLatest(companion.id)?.summary.orEmpty()
        val advisorProfile = PersonaSettings.advisorProfileOf(companion.personalityJson)
        PreviewTokenCounter.count(summary = summary, advisorProfile = advisorProfile)
    }

    private var sendJob: Job? = null

    /** 从事件表惰性重算当前情绪；不写库、不跑衰减定时器。 */
    suspend fun refreshMood() {
        activeCompanion.value?.let { refreshMood(it) }
    }

    /**
     * 刷新心情。
     *
     * @param companion 角色
     */
    private suspend fun refreshMood(companion: CompanionEntity) {
        // 角色级情绪开关关闭：清空内存态并跳过 MoodDynamics.at，避免切角色后残留上一位的情绪；
        // 历史 mood_events 不删，重新打开开关后状态仍可恢复。
        if (!PersonaSettings.moodEnabledOf(companion.personalityJson)) {
            _moodState.value = null
            return
        }
        val events = db.moodEventDao().getByCompanion(companion.id)
        val profile = MoodProfile.from(companion.personalityJson)
        _moodState.value = MoodDynamics.at(events, profile, System.currentTimeMillis())
    }

    /**
     * 拿到这个角色**唯一**的那段单聊：有就复用，没有才建。
     *
     * 这里是一个角色一段会话的最后一道闸。界面上已经没有任何新建会话的入口，
     * 但通知、重试、后台主动消息都可能带着旧会话 id 进来，所以绝不能再按 id 建第二段。
     */
    private suspend fun ensureConversation(companion: CompanionEntity): ConversationEntity {
        db.conversationDao().getLatest(companion.id)?.let {
            selectedConversationId.value = it.id
            return it
        }
        val created = ConversationEntity(companionId = companion.id, title = "与${companion.name}的对话")
        val id = db.conversationDao().upsert(created)
        selectedConversationId.value = id
        return db.conversationDao().getById(id) ?: created.copy(id = id)
    }

    // ---------- 图片附件 ----------

    /** 从系统相册选择后接入：先校验角色眼睛，再拷贝到应用私有目录并登记附件元数据。 */
    fun addImageAttachment(context: Context, uri: Uri) {
        viewModelScope.launch {
            val pending = withContext(Dispatchers.IO) {
                val companion = activeCompanion.value
                val eye = companion?.let { runCatching { resolver.resolveEye(it) }.getOrNull() }
                if (eye == null) {
                    _generation.value = _generation.value.copy(
                        error = "需要正确配置模型的眼睛才能识别图片，请在编辑角色里打开图片识别",
                    )
                    return@withContext null
                }
                buildPendingImage(context, uri)
            }
            if (pending != null) _pendingAttachments.value = _pendingAttachments.value + pending
        }
    }

    /**
     * 构建Pending图片：EXIF 校正 → 长图切片 / 普通图长边 ≤1536 → JPEG q80，再登记附件。
     *
     * 原图仍留在 [AttachmentEntity.localPath] 供预览和 `.bak` / 导出备份使用；
     * 切片落盘到同名子目录，历史重挂时直接读切片，不重复解码大图。
     * 预处理失败退回原图直拷，不让选图失败卡住发送。
     *
     * @param context 上下文
     * @param uri 资源 URI
     * @return PendingAttachment? 类型结果
     */
    private suspend fun buildPendingImage(context: Context, uri: Uri): PendingAttachment? =
        withContext(Dispatchers.IO) {
            val processed = LongImageSlicer.process(context, uri)
            if (processed != null) {
                val id = db.attachmentDao().upsert(
                    AttachmentEntity(
                        localPath = processed.originalPath,
                        mimeType = processed.mimeType,
                        sizeBytes = File(processed.originalPath).length(),
                        slicePaths = AttachmentMedia.encodeSlicePaths(processed.slicePaths),
                        width = processed.width,
                        height = processed.height,
                    ),
                )
                return@withContext PendingAttachment(
                    id, processed.originalPath, processed.dataUrls, note = processed.note,
                )
            }
            runCatching {
                val dir = File(context.filesDir, "attachments").apply { mkdirs() }
                // 多选会连续落多张图，毫秒时间戳可能撞名，必须带 UUID。
                val dest = File(dir, "img_${System.currentTimeMillis()}_${UUID.randomUUID()}.jpg")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { input.copyTo(it) }
                } ?: return@runCatching null
                val id = db.attachmentDao().upsert(
                    AttachmentEntity(localPath = dest.absolutePath, mimeType = "image/jpeg", sizeBytes = dest.length()),
                )
                val dataUrl = AttachmentMedia.encodeFile(dest.absolutePath) ?: return@runCatching null
                PendingAttachment(id, dest.absolutePath, listOf(dataUrl))
            }.getOrNull()
        }

    /**
     * 从系统文件管理器选文件后接入：**文件文字识别只走角色手掌选定的服务商**。
     *
     * 手掌服务支持文件解析时把原文件交给该服务商、拿 `file_id` 引用，
     * 多轮追问通过 `attachmentFileIds` 继续带上；没有配置手掌或手掌服务不支持时直接拒绝。
     * 软件内部不再做本地文字抽取 / PDF 页图渲染（见 [DshContext]）。
     */
    fun addFileAttachment(context: Context, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val name = queryDisplayName(context, uri)
                val companion = activeCompanion.value
                val hand = companion?.let { runCatching { resolver.resolveHand(it) }.getOrNull() }
                if (hand == null) {
                    _generation.value = _generation.value.copy(
                        error = "需要正确配置模型的手掌才能解析文件，请在编辑角色里打开文件解析",
                    )
                    return@launch
                }
                // 每个文件单独一个子目录，文件名保持原样：历史占位只显示[文件]，
                // 如果把时间戳拼进文件名，回放时就得再反解一次（还解不干净）。
                val dir = File(File(context.filesDir, "attachments"), "doc_${System.currentTimeMillis()}")
                    .apply { mkdirs() }
                val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(60)
                val dest = File(dir, safe)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { input.copyTo(it) }
                } ?: return@launch

                val fileId = runCatching { DocumentUploader.upload(hand, dest, name) }
                    .getOrElse { e ->
                        dest.delete()
                        _generation.value = _generation.value.copy(error = "服务商文件解析失败：${e.message}")
                        return@launch
                    }
                val kind = kindOf(name)
                val mime = mimeOf(kind)
                val doc = FileDoc(name = name, text = "", kind = kind, remoteFileId = fileId)
                val id = db.attachmentDao().upsert(
                    AttachmentEntity(
                        localPath = dest.absolutePath,
                        mimeType = mime,
                        sizeBytes = dest.length(),
                        remoteFileId = fileId,
                    ),
                )
                _pendingAttachments.value = _pendingAttachments.value +
                    PendingAttachment(id, dest.absolutePath, emptyList(), doc)
            }.onFailure {
                _generation.value = _generation.value.copy(error = "文件读取失败：${it.message}")
            }
        }
    }

    /** 仅按后缀推断 MIME 分类，不做任何内容识别。 */
    private fun kindOf(name: String): FileDoc.Kind = when (name.substringAfterLast('.', "").lowercase()) {
        "docx" -> FileDoc.Kind.DOCX
        "xlsx" -> FileDoc.Kind.XLSX
        "pdf" -> FileDoc.Kind.PDF
        else -> FileDoc.Kind.TEXT
    }

    /** [FileDoc.Kind] → 附件表保存的 MIME 类型。 */
    private fun mimeOf(kind: FileDoc.Kind): String = when (kind) {
        FileDoc.Kind.PDF -> "application/pdf"
        FileDoc.Kind.DOCX -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        FileDoc.Kind.XLSX -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        FileDoc.Kind.TEXT -> "text/plain"
    }

    /** 从 `content://` 拿到原始文件名；拿不到就按时间戳凑一个。 */
    private fun queryDisplayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) {
                    val name = c.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
        return "文件_${System.currentTimeMillis()}.txt"
    }

    /**
     * 从草稿恢复待发附件：草稿里只存元数据 + data-url，不重新读文件（避免恢复时再编码一遍大图）。
     * 原文件已被删除 / 被别处消费掉的条目直接跳过，不让坏草稿卡住聊天页。
     */
    fun restorePendingAttachments(items: List<ChatDrafts.DraftAttachment>) {
        val restored = items.mapNotNull { d: ChatDrafts.DraftAttachment ->
            if (!java.io.File(d.path).exists()) return@mapNotNull null
            val doc: FileDoc? = if (d.isFile) {
                val kind = runCatching {
                    FileDoc.Kind.valueOf(d.kind)
                }.getOrDefault(FileDoc.Kind.TEXT)
                FileDoc(
                    name = d.name, text = d.text, kind = kind, pages = d.pages,
                    remoteFileId = d.remoteFileId,
                )
            } else null
            PendingAttachment(d.id, d.path, d.dataUrls, doc)
        }
        _pendingAttachments.value = restored
        // 长图 / PDF 的说明从附件表补回，避免草稿恢复后丢失阅读顺序提示
        viewModelScope.launch(Dispatchers.IO) {
            val ids = restored.map { it.attachmentId }
            val notes = runCatching {
                db.attachmentDao().getByIds(ids).associate { a -> a.id to AttachmentMedia.imageNote(a) }
            }.getOrDefault(emptyMap())
            if (notes.isNotEmpty()) {
                _pendingAttachments.value = _pendingAttachments.value.map {
                    it.copy(note = notes[it.attachmentId].orEmpty())
                }
            }
        }
    }

    /**
     * 移除Pending附件。
     *
     * @param attachmentId 附件标识
     */
    fun removePendingAttachment(attachmentId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val item = _pendingAttachments.value.firstOrNull { it.attachmentId == attachmentId } ?: return@launch
            val original = File(item.localPath)
            original.delete()
            // 切片 / PDF 页图缓存放在同名子目录，删待发附件时一并清理，不留孤立文件
            runCatching {
                File(original.parentFile, original.nameWithoutExtension).listFiles()?.forEach { it.delete() }
                File(original.parentFile, original.nameWithoutExtension).delete()
            }
            db.attachmentDao().delete(attachmentId)
            _pendingAttachments.value = _pendingAttachments.value.filterNot { it.attachmentId == attachmentId }
        }
    }

    // ---------- 发送 ----------

    /**
     * 一条待发消息：正常发送与生成期间排队发送共用。
     *
     * [attachments] 在入队时就从输入区摘走，之后用户继续选图 / 发送不会重复带上这一份；
     * [bubbleId] 只在生成期间排队时分配（负 id 临时气泡），落库后由真实消息行接替。
     */
    private data class Outgoing(
        val input: String,
        val quote: QuoteSnapshot? = null,
        val attachments: List<PendingAttachment> = emptyList(),
        val extraContext: String = "",
        val skipBackgroundLearning: Boolean = false,
        /** true = 这一轮不落库用户消息、不显示用户气泡（材料只经 [extraContext] 进 prompt，复盘用）。 */
        val silentUser: Boolean = false,
        val bubbleId: Long = 0L,
    )

    /** 待发队列：生成期间用户追加的消息排在这里，等当前这轮回复结束后合并成下一轮。 */
    private val outgoingQueue = ArrayDeque<Outgoing>()

    /** 一条待自动回复的转发记录：由 [replyToForward] 入队，按到达顺序逐条生成。 */
    private data class ForwardReplyTask(
        val companionId: Long,
        val conversationId: Long,
        val forwardMessageId: Long,
    )

    /** 转发自动回复队列与执行协程：同一角色连续收到多条转发时串行跑，不并发抢生成态。 */
    private val forwardReplyQueue = ArrayDeque<ForwardReplyTask>()
    private var forwardReplyJob: Job? = null

    /** 临时气泡负 id 计数，避开工具气泡（-2…）和失败气泡（-100）。 */
    private var queuedBubbleSeq = 1000L

    /** 上一条临时气泡的时间戳：保证同一毫秒连发时仍按发送顺序稳定排序。 */
    private var queuedBubbleStamp = 0L

    // ---- 初始化 ----
    // 必须放在全部实例属性声明之后：viewModelScope 使用 Main.immediate，
    // 主线程构造时 launch 会立刻执行到 collect，此时若队列字段还没初始化就会读到 null。
    init {
        viewModelScope.launch {
            companions.collect { list ->
                if (list.isNotEmpty() && selectedCompanionId.value == 0L) {
                    selectedCompanionId.value = list.first().id
                }
            }
        }
        // 会话跟着角色走：切到哪个角色就定位到它唯一的那段会话；
        // 还没聊过的角色这里拿到 0，等第一条消息落库时再建。
        viewModelScope.launch {
            activeCompanion
                .map { it?.id }
                .distinctUntilChanged()
                .collect { id ->
                    val nextId = if (id == null) 0L else db.conversationDao().getLatest(id)?.id ?: 0L
                    // 换角色 = 换会话，窗口回到首屏；否则会带着上一个角色的翻页深度进来
                    if (nextId != selectedConversationId.value) {
                        _visibleLimit.value = MessagePaging.INITIAL_LIMIT
                    }
                    selectedConversationId.value = nextId
                    activeCompanion.value?.let { refreshMood(it) }
                }
        }
        // 任何生成路径（正常回复 / 重试 / 插件直出 / 后台摘要）结束后，
        // 只要队列里还有等待期间追加的消息，就立刻接着发下一轮。
        viewModelScope.launch {
            _generation
                .map { it.generating }
                .distinctUntilChanged()
                .collect { generating ->
                    if (!generating) drainQueueIfNeeded()
                }
        }
    }

    /**
     * 发送消息。
     *
     * 等待 AI 回复期间不提供停止按钮，用户可以继续发送：这些消息先排队上屏，
     * 等当前回复结束后再一次性落库、与历史一起合成下一轮请求。
     *
     * @param input 输入文本
     * @param quote 引用快照
     */
    fun send(input: String, quote: QuoteSnapshot? = null) {
        val companion = activeCompanion.value ?: run {
            _generation.value = GenerationState(error = "请先创建一个角色")
            return
        }
        val text = input.trim()
        val attachments = _pendingAttachments.value
        if (text.isEmpty() && attachments.isEmpty()) return
        // 入队前先同步摘走输入区附件：之后继续选图 / 再发一条不会重复带上这一份
        _pendingAttachments.value = emptyList()
        submit(companion, Outgoing(input = text, quote = quote, attachments = attachments))
    }

    /**
     * 发送一条语音消息。
     *
     * 转写文字直接作为消息正文落库：模型、上下文、摘要与历史查找读的都是这段文字；
     * 录音文件挂在 [AttachmentEntity] 上，只给用户点语音气泡回放，不发给模型也不做本地再识别。
     * 转写为空或音频文件不存在时直接放弃，避免给模型发一条没有正文的消息。
     *
     * @param path 私有目录下的语音文件路径
     * @param durationMs 录制时长（毫秒），用于命名与时长展示
     * @param transcript 系统识别出的转写文字
     * @param quote 引用快照
     */
    fun sendVoice(
        path: String,
        durationMs: Long,
        transcript: String,
        quote: QuoteSnapshot? = null,
    ) {
        val text = VoiceMessages.cleanTranscript(transcript)
        if (text.isEmpty() || !File(path).isFile) return
        val companion = activeCompanion.value ?: run {
            _generation.value = GenerationState(error = "请先创建一个角色")
            return
        }
        viewModelScope.launch {
            val attachment = withContext(Dispatchers.IO) {
                val id = db.attachmentDao().upsert(
                    AttachmentEntity(
                        localPath = path,
                        mimeType = VoiceMessages.MIME,
                        sizeBytes = File(path).length(),
                    ),
                )
                PendingAttachment(id, path, emptyList())
            }
            submit(companion, Outgoing(input = text, quote = quote, attachments = listOf(attachment)))
        }
    }

    /**
     * 把一条消息交给发送循环：空闲时立刻开跑，生成中则排队并先挂一个临时气泡。
     *
     * 生成也可能来自重试 / 插件直出 / 后台摘要等不经过发送循环的路径，
     * 这时只入队；等那条路径把 generating 置回 false 后由 init 里的监听接手。
     */
    private fun submit(companion: CompanionEntity, outgoing: Outgoing) {
        val queued = if (_generation.value.generating && !outgoing.silentUser) {
            outgoing.copy(bubbleId = -(++queuedBubbleSeq))
        } else {
            outgoing
        }
        outgoingQueue.addLast(queued)
        if (queued.bubbleId != 0L) publishQueuedBubble(queued)
        if (!_generation.value.generating) startSendLoop(companion)
    }

    /** 生成中追加的消息立刻上屏一个临时用户气泡（负 id，不可长按操作）。 */
    private fun publishQueuedBubble(item: Outgoing) {
        val now = System.currentTimeMillis()
        queuedBubbleStamp = maxOf(now, queuedBubbleStamp + 1)
        val bubble = MessageEntity(
            id = item.bubbleId,
            conversationId = selectedConversationId.value,
            role = "user",
            content = item.input,
            attachmentIds = item.attachments.joinToString(",") { it.attachmentId.toString() },
            createdAt = queuedBubbleStamp,
            quoteId = item.quote?.messageId ?: 0,
            quoteSender = item.quote?.sender.orEmpty(),
            quoteTime = item.quote?.time ?: 0,
            quoteContent = item.quote?.content.orEmpty(),
        )
        _queuedBubbles.value = _queuedBubbles.value + bubble
    }

    /** 这一批消息已经落库，摘掉对应的临时气泡，让真实消息行接替显示；重复调用无副作用。 */
    private fun removeQueuedBubbles(batch: List<Outgoing>) {
        val ids = batch.map { it.bubbleId }.filter { it != 0L }.toSet()
        if (ids.isEmpty()) return
        _queuedBubbles.value = _queuedBubbles.value.filterNot { it.id in ids }
    }

    /**
     * 发送循环：串行处理待发队列。
     *
     * 每一轮把开始这一轮时队列里的全部消息合并成一次请求：
     * 生成期间追加的新消息留在队列里，等本轮结束后自然进入下一轮，
     * 所以模型不会在上一轮还没回完时被同时打两次请求。
     */
    private fun startSendLoop(companion: CompanionEntity) {
        if (sendJob?.isActive == true) return
        sendJob = viewModelScope.launch {
            try {
                while (outgoingQueue.isNotEmpty()) {
                    val batch = outgoingQueue.toList()
                    outgoingQueue.clear()
                    runTurn(companion, batch)
                }
            } finally {
                _generation.value = GenerationState()
            }
        }
    }

    /** 生成态回到空闲时（任何生成路径结束）把排队的消息接上。 */
    private fun drainQueueIfNeeded() {
        if (outgoingQueue.isEmpty()) return
        if (sendJob?.isActive == true) return
        val companion = activeCompanion.value ?: return
        startSendLoop(companion)
    }

    /**
     * 对局复盘：让 AI 点评一盘下完的棋，或只告诉 AI 本会话累计战绩，但**不在聊天记录里留下那条长棋谱**。
     *
     * 完整棋谱或累计战绩作为一次性背景（[extraContext]）只注入本次 prompt，正文用一句自然短句当引子；
     * 用户消息不落库、不显示（[silentUser]），只有 AI 的点评按正常流程落库出现。这样回看聊天
     * 时不会看到一大段第1手…第17手的坐标流水账。
     *
     * 跳过背景学习（关系 / 情绪 / 摘要）：复盘是一次性点评，不该触发关系演化或污染滚动摘要。
     * input 由插件 review_input 决定（不做棋谱总结、只报累计战绩时换成问战绩的短句），空串回落默认复盘问法。
     *
     * @param record 插件 review action 返回的背景材料
     * @param input 给 AI 的引子短句，空串时用默认复盘问法
     */
    fun sendReview(record: String, input: String = "帮我复盘点评一下刚才这盘棋") {
        if (record.isBlank()) return
        val companion = activeCompanion.value ?: run {
            _generation.value = GenerationState(error = "请先创建一个角色")
            return
        }
        if (_generation.value.generating) return
        // record 是画布页从插件 review action 取回的完整文本：棋谱 + 点评要求（含禁念坐标），
        // 插件侧已把话术写全，这里不再套模板，原样作为一次性背景注入。
        submit(
            companion,
            Outgoing(
                input = input.ifBlank { "帮我复盘点评一下刚才这盘棋" },
                extraContext = record.trim(),
                skipBackgroundLearning = true,
                silentUser = true,
            ),
        )
    }

    /**
     * 被转发角色的自动回复。
     *
     * 用户把聊天记录转发到这个角色后调用：转发那条按 user 材料作为当前轮进上下文
     * （不再额外写用户消息），沿用正常回复链路的工具循环、连发气泡、情绪 / 关系 /
     * 摘要与未读通知。生成挂在应用级 ViewModelStore 的 viewModelScope 上，
     * 转发页关闭后仍继续；同一角色连续收到多条转发时按到达顺序逐条回复。
     *
     * @param companionId 目标角色 id
     * @param conversationId 目标会话 id
     * @param forwardMessageId 刚落库的转发消息 id
     */
    fun replyToForward(companionId: Long, conversationId: Long, forwardMessageId: Long) {
        if (companionId <= 0L || conversationId <= 0L || forwardMessageId <= 0L) return
        viewModelScope.launch {
            forwardReplyQueue.addLast(ForwardReplyTask(companionId, conversationId, forwardMessageId))
            if (forwardReplyJob?.isActive == true) return@launch
            forwardReplyJob = viewModelScope.launch {
                while (forwardReplyQueue.isNotEmpty()) {
                    // 普通发送正在生成时先等这一轮结束，避免同一会话并发写消息、抢生成态。
                    _generation.filter { !it.generating }.first()
                    val task = forwardReplyQueue.removeFirst()
                    runCatching { runForwardReplyTurn(task) }
                        .onFailure { android.util.Log.e(TAG, "转发自动回复失败", it) }
                }
            }
        }
    }

    /**
     * 聊天更多面板直接执行入口：dispatch 一次插件工具，把 `direct_reply` 作为一条
     * 助手消息落库上屏，不请求模型、不写用户消息、不跑关系 / 情绪 / 摘要演化。
     *
     * 为什么不经 [send]：这是确定性的工具结果，没有自然语言理解需求；
     * 也没有用户发言，记关系演化会把工具结果误当角色互动。格式与
     * [com.rabbitc.hanbao.ui.plugincanvas.PluginCanvasViewModel] 的落库一致——
     * 正文 + ```svg 围栏，走同一套气泡渲染。
     *
     * @return true 表示确实落了一条消息；false 表示插件未启用 / 工具无内容 / 无角色。
     */
    fun runDirectTool(tool: String, args: String, onError: (String) -> Unit = {}) {
        if (tool.isBlank()) return
        val companion = activeCompanion.value ?: run {
            onError("请先创建一个角色")
            return
        }
        val manager = pluginManager() ?: run {
            onError("插件系统未就绪")
            return
        }
        if (_generation.value.generating) return
        viewModelScope.launch {
            _generation.value = GenerationState(generating = true)
            try {
                val conversation = ensureConversation(companion)
                val result = withContext(Dispatchers.IO) {
                    manager.registry.dispatch(
                        ToolCall(
                            id = UUID.randomUUID().toString(),
                            name = tool,
                            arguments = args,
                            conversationId = conversation.id,
                        ),
                        pluginId = manager.pluginIdForTool(tool),
                    )
                }
                val direct = result.directReply
                if (!result.ok || direct?.hasContent != true) {
                    onError(if (result.ok) "插件没有返回可显示的内容" else "插件执行失败")
                    return@launch
                }
                val content = directReplyContent(direct)
                withContext(Dispatchers.IO) {
                    db.messageDao().upsert(
                        MessageEntity(conversationId = conversation.id, role = "assistant", content = content),
                    )
                    db.conversationDao().touch(conversation.id)
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "直接执行插件工具失败", e)
                onError("插件执行失败")
            } finally {
                _generation.value = GenerationState()
            }
        }
    }

    /** 把插件 direct_reply 压成与聊天气泡一致的落库正文。 */
    private fun directReplyContent(direct: ToolDirectReply): String = buildString {
        if (direct.text.isNotBlank()) append(direct.text.trim())
        if (direct.html.isNotBlank()) {
            if (isNotBlank()) append("\n\n")
            append("```html\n").append(direct.html.trim()).append("\n```")
        }
    }

    /**
     * 消息长按菜单的插件动作：把结构化消息参数交给声明该动作的插件工具处理。
     *
     * 与 [runDirectTool] 同口径——不请求模型、不写用户消息、不跑关系 / 情绪 / 摘要演化；
     * 有 `direct_reply` 时作为一条助手消息落库上屏，没有 `direct_reply` 但有结果文本时
     * 回填空输入框方便继续编辑 / 发送，失败只提示不污染会话。
     *
     * @param pluginId 声明该动作的插件 id（显式指定，避免同名工具串插件）
     * @param tool 工具名
     * @param args 合并了 `message` 对象的参数 JSON
     * @param onError 失败 / 无内容时的提示回调
     * @param onDraft 无 direct_reply 时回填输入框的结果文本
     */
    fun runMessageAction(
        pluginId: String,
        tool: String,
        args: String,
        onError: (String) -> Unit = {},
        onDraft: (String) -> Unit = {},
    ) {
        if (tool.isBlank() || pluginId.isBlank()) return
        val companion = activeCompanion.value ?: run {
            onError("请先创建一个角色")
            return
        }
        val manager = pluginManager() ?: run {
            onError("插件系统未就绪")
            return
        }
        if (!manager.isEnabled(pluginId)) {
            onError("插件未启用")
            return
        }
        viewModelScope.launch {
            _generation.value = GenerationState(generating = true)
            try {
                val conversation = ensureConversation(companion)
                val result = withContext(Dispatchers.IO) {
                    manager.registry.dispatch(
                        ToolCall(
                            id = UUID.randomUUID().toString(),
                            name = tool,
                            arguments = args,
                            conversationId = conversation.id,
                        ),
                        pluginId = pluginId,
                    )
                }
                val direct = result.directReply
                if (!result.ok) {
                    onError("插件处理失败：${result.content.take(120)}")
                    return@launch
                }
                if (direct?.hasContent == true) {
                    withContext(Dispatchers.IO) {
                        db.messageDao().upsert(
                            MessageEntity(
                                conversationId = conversation.id,
                                role = "assistant",
                                content = directReplyContent(direct),
                            ),
                        )
                        db.conversationDao().touch(conversation.id)
                    }
                } else if (result.content.isNotBlank()) {
                    onDraft(result.content.take(MESSAGE_ACTION_DRAFT_CHARS))
                } else {
                    onError("插件没有返回可显示的内容")
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "消息长按插件动作失败", e)
                onError("插件处理失败")
            } finally {
                _generation.value = GenerationState()
            }
        }
    }

    /**
     * 跑一轮：把这一批用户消息按顺序落库，用队列消息 + 最近历史组装上下文请求回复。
     *
     * 单条消息与原来的单条发送完全一致；多条排队消息会合并成同一条当前发言
     * （历史仍按 DSH 的 20 轮口径压缩），落库时仍逐条保留为用户气泡。
     */
    private suspend fun runTurn(companion: CompanionEntity, batch: List<Outgoing>) {
        _noticeBubbles.value = emptyList()
        _generation.value = GenerationState(generating = true)
        try {
            val conversation = ensureConversation(companion)
            val savedUsers = persistOutgoingBatch(conversation.id, batch)
            // 临时气泡由真实消息行接替；后面任何异常分支也在 finally 兜底摘掉
            removeQueuedBubbles(batch)

            refreshMood(companion)
            val endpoint = resolver.resolve(companion)
            val mergedInput = batch.joinToString("\n") { it.input.trim() }.trim()
            // 多条排队消息合并成一条当前消息；单条保持原路径（含引用字段直接走 DshContext）
            val currentOverride = if (savedUsers.size > 1) QueuedUserMerge.merge(savedUsers) else null
            val payload = buildPayload(
                companion = companion,
                conversationId = conversation.id,
                userMsgId = savedUsers.lastOrNull()?.id ?: 0L,
                input = mergedInput,
                // 静默复盘轮不带聊天页残留的待发附件；正常发送才带。
                // 按附件分组传切片：一组 = 一张图 / 一份 PDF，预算超限时整组淘汰
                imageGroups = batch.flatMap { item ->
                    if (item.silentUser) emptyList()
                    else item.attachments.mapNotNull { it.dataUrls.takeIf { urls -> urls.isNotEmpty() } }
                },
                imageNotes = batch.flatMap { item ->
                    if (item.silentUser) emptyList()
                    else item.attachments.filter { it.dataUrls.isNotEmpty() }.map { it.note }
                },
                files = batch.flatMap { item ->
                    if (item.silentUser) emptyList() else item.attachments.mapNotNull { it.doc }
                },
                extraContext = batch.map { it.extraContext }
                    .filter { it.isNotBlank() }.joinToString("\n\n"),
                currentOverride = currentOverride,
            )

            android.util.Log.d(
                TAG,
                "发送请求: model=${endpoint.model} " +
                    "fileParsing=${endpoint.supportsFileParsing} messages=${payload.size} " +
                    "queued=${batch.size}",
            )
            // 联网搜索已改成 web-search 插件：服务端 deepseek_web_search 与 JSON Output
            // 互斥，会关掉插件工具协议。这里不再声明服务端联网，只把明确搜索意图
            // 转成一条上下文提示，引导模型调用 web_search 工具。
            val finalPayload = withSearchPluginHint(payload, mergedInput)
            val toolTrace = mutableListOf<ToolTraceEntry>()
            val reply = requestWithRegenerate(
                conversation.id, endpoint, finalPayload, webSearch = false, trace = toolTrace,
            ) ?: return // 重生成后仍失败：原因已由气泡说明，这里只收尾
            afterReply(
                companion = companion,
                conversationId = conversation.id,
                skipBackgroundLearning = batch.all { it.skipBackgroundLearning },
                rawReply = reply,
                userInput = mergedInput,
                toolTrace = toolTrace,
            )
        } catch (e: AiException) {
            if (e == AiException.Cancelled) {
                _generation.value = GenerationState()
            } else {
                android.util.Log.e(TAG, "发送失败(${e.javaClass.simpleName})", e)
                publishFailureBubble(e, selectedConversationId.value)
            }
        } catch (e: Exception) {
            android.util.Log.e(TAG, "发送失败(${e.javaClass.name})", e)
            publishFailureBubble(e, selectedConversationId.value)
        } finally {
            // 异常路径也不能把临时气泡留在界面上（成功路径上这里已是空操作）
            removeQueuedBubbles(batch)
        }
    }

    /**
     * 跑一轮转发自动回复：不新增用户消息，把转发消息当当前 user 轮送进模型。
     *
     * 转发那条本身按 user 材料参与上下文（[DshContext] 会跳过历史里 id 相同的转发，
     * 避免记录前置两遍），回复落库、未读与通知、情绪 / 关系 / 摘要都与正常回复同口径。
     */
    private suspend fun runForwardReplyTurn(task: ForwardReplyTask) {
        val companion = db.companionDao().getById(task.companionId) ?: return
        val forward = db.messageDao().getById(task.forwardMessageId) ?: return
        if (forward.role != ForwardSnapshot.ROLE) return
        _noticeBubbles.value = emptyList()
        _generation.value = GenerationState(generating = true)
        try {
            val snapshot = ForwardSnapshot.decode(forward.content)
            val current = forward.copy(
                role = "user",
                content = snapshot?.promptText() ?: "（用户转发了一段聊天记录，但内容已无法解析）",
            )
            refreshMood(companion)
            val endpoint = resolver.resolve(companion)
            val payload = buildPayload(
                companion = companion,
                conversationId = task.conversationId,
                userMsgId = forward.id,
                input = "",
                currentOverride = current,
            )
            android.util.Log.d(
                TAG,
                "转发自动回复请求: model=${endpoint.model} conversation=${task.conversationId} " +
                    "messages=${payload.size}",
            )
            val toolTrace = mutableListOf<ToolTraceEntry>()
            val reply = requestWithRegenerate(
                task.conversationId, endpoint, payload, webSearch = false, trace = toolTrace,
            ) ?: return
            afterReply(
                companion = companion,
                conversationId = task.conversationId,
                skipBackgroundLearning = false,
                rawReply = reply,
                userInput = "",
                toolTrace = toolTrace,
            )
        } catch (e: AiException) {
            if (e != AiException.Cancelled) {
                android.util.Log.e(TAG, "转发自动回复失败(${e.javaClass.simpleName})", e)
                notifyForwardReplyFailure(companion, task.conversationId, e)
            }
        } catch (e: Exception) {
            android.util.Log.e(TAG, "转发自动回复失败(${e.javaClass.name})", e)
            notifyForwardReplyFailure(companion, task.conversationId, e)
        } finally {
            _generation.value = GenerationState()
        }
    }

    /**
     * 自动回复失败提示：只在目标会话正打开时落到聊天页临时气泡；
     * 用户不在该会话时静默记日志，不把过期的发送失败提示留给下一次进入。
     */
    private fun notifyForwardReplyFailure(
        companion: CompanionEntity,
        conversationId: Long,
        e: Throwable,
    ) {
        if (!ConversationPresence.isShowingSingle(companion.id)) return
        publishFailureBubble(e, conversationId)
    }

    /**
     * 把这一批待发消息逐条落成用户消息（附件挂到各自消息上），返回落库后的消息行。
     *
     * 静默轮（复盘）不写用户消息，跳过即可；多条排队消息各占一行，聊天里仍是各自的气泡。
     */
    private suspend fun persistOutgoingBatch(
        conversationId: Long,
        batch: List<Outgoing>,
    ): List<MessageEntity> {
        val saved = ArrayList<MessageEntity>(batch.size)
        for (item in batch) {
            if (item.silentUser) continue
            val draft = MessageEntity(
                conversationId = conversationId,
                role = "user",
                content = item.input.trim(),
                attachmentIds = item.attachments.joinToString(",") { it.attachmentId.toString() },
                // 转发那一轮的消息不参与记忆抽取（文档 §3.2 防护第二条）
                analyzed = item.skipBackgroundLearning,
                // 引用快照只用于气泡展示；被引用的原消息本来就在历史里，不重复注入 prompt
                quoteId = item.quote?.messageId ?: 0,
                quoteSender = item.quote?.sender.orEmpty(),
                quoteTime = item.quote?.time ?: 0,
                quoteContent = item.quote?.content.orEmpty(),
            )
            val id = db.messageDao().upsert(draft)
            item.attachments.forEach { p ->
                db.attachmentDao().getById(p.attachmentId)?.let {
                    db.attachmentDao().upsert(it.copy(messageId = id))
                }
            }
            saved += draft.copy(id = id)
        }
        if (saved.isNotEmpty()) db.conversationDao().touch(conversationId)
        return saved
    }

    /**
     * DSH 口径的上下文：
     * 稳定 system + 完整 turn 历史 + 动态上下文快照 + 当前 user（仅当前轮带图片 / 文件正文）。
     * 历史里的图片留 `[图片]`、文件留 `[文件]`，并按 [AttachmentWindow] 整组回补切片 / 文件摘录。
     */
    private suspend fun buildPayload(
        companion: CompanionEntity,
        conversationId: Long,
        userMsgId: Long,
        input: String,
        imageGroups: List<List<String>> = emptyList(),
        imageNotes: List<String> = emptyList(),
        files: List<FileDoc> = emptyList(),
        extraContext: String = "",
        /** 多条排队消息合并成当前轮时传入合并后的当前消息；null = 按 userMsgId 查库。 */
        currentOverride: MessageEntity? = null,
    ): List<ChatMessage> {
        val history = db.messageDao()
            .getLatest(conversationId, DshContext.HISTORY_FETCH_LIMIT)
            .asReversed()
        val currentRaw = currentOverride ?: db.messageDao().getById(userMsgId)
            ?: MessageEntity(
                id = userMsgId,
                conversationId = conversationId,
                role = "user",
                content = input,
            )
        // 出站改写：只改发给 AI 的文本，不动落库 / 用户气泡。
        // 石头剪刀布用它把用户出的拳瞒住 AI（用户自己仍看得见原文）。
        val outboundText = pluginManager()?.onOutbound(currentRaw.content, conversationId)
            ?: currentRaw.content
        // 主动触发安全点：按用户原文评估 keyword 触发器，冷却与去重由宿主统一控制。
        // 触发失败绝不能挡住聊天主流程，所以单独包 runCatching。
        runCatching {
            pluginManager()?.evaluateTriggers(
                PluginTriggerEvaluator.Request(kind = "keyword", text = currentRaw.content),
                conversationId = conversationId,
            )
        }
        val current = if (outboundText == currentRaw.content) currentRaw
            else currentRaw.copy(content = outboundText)
        // 不读候选表、也不传空列表占位，
        // 只由滚动摘要（historySummary）给模型补更早对话的背景。
        val userGender = UserPrefs.gender(appContext)
        val hints = attachmentHints(history + current)
        // 语音消息发给 AI 时前置 [语音]：让模型知道这是语音说的，不是打字递的文本。
        // 只改上下文副本，落库正文与聊天气泡保持纯转写文字。
        val voiceIds = hints.voiceIds
        fun isVoiceMessage(m: MessageEntity): Boolean =
            voiceIds.isNotEmpty() && m.attachmentIds.split(",")
                .mapNotNull { it.trim().toLongOrNull() }
                .any { it in voiceIds }
        val historyForPrompt = if (voiceIds.isEmpty()) history else history.map { m ->
            if (m.role == "user" && isVoiceMessage(m)) {
                m.copy(content = VoiceMessages.forPrompt(m.content, true))
            } else m
        }
        val currentForPrompt = if (current.role == "user" && isVoiceMessage(current)) {
            current.copy(content = VoiceMessages.forPrompt(current.content, true))
        } else current
        // 插件增强：只让 kind 含 prompt 的插件参与，且片段只进动态区。
        // 角色级提示词增强按 personalityJson 过滤：增强类片段受角色总开关门控，
        // 位置天气等对局/运行时上下文片段不受影响，仍照常注入。
        // 组装失败绝不能挡住聊天，所以整个调用包在 runCatching 里。
        val pluginContext = runCatching {
            val manager = (appContext?.applicationContext as? com.rabbitc.hanbao.CompanionApp)
                ?.pluginManager ?: return@runCatching ""
            val roleEnhancements = com.rabbitc.hanbao.core.plugin.RolePluginEnhancements
            val roleSettings = roleEnhancements.of(companion.personalityJson)
            // 角色级设置随 ctxJson 传给增强插件的 on_prompt；插件优先读角色值，
            // 读不到再回落全局 host_setting（也就是新建角色时的模板默认值）。
            val companionSettings = buildJsonObject {
                roleSettings.forEach { (pluginId, values) ->
                    if (!roleEnhancements.enabledOf(companion.personalityJson, pluginId)) return@forEach
                    put(pluginId, buildJsonObject {
                        values.forEach { (key, value) ->
                            if (key != roleEnhancements.ENABLED_KEY) put(key, JsonPrimitive(value))
                        }
                    })
                }
            }.toString()
            val ctxJson = buildString {
                append('{')
                append("\"role\":\"").append(companion.name.replace("\"", "\\\"")).append('"')
                append(",\"conversation_id\":").append(conversationId)
                append(",\"text\":\"").append(outboundText.take(200).replace("\"", "\\\"").replace("\n", " ")).append('"')
                append(",\"companion_settings\":").append(companionSettings)
                append('}')
            }
            manager.onPrompt(ctxJson).filter { frag ->
                !frag.enhancement || roleEnhancements.enabledOf(companion.personalityJson, frag.pluginId)
            }.joinToString("\n") { frag ->
                buildString {
                    if (frag.injectSkill && frag.skill.isNotBlank()) append(frag.skill)
                    if (frag.fragment.isNotBlank()) {
                        if (isNotBlank()) append('\n')
                        append(frag.fragment)
                    }
                }
            }
        }.getOrDefault("")
        // ---- 角色级能力开关与军师常驻资料 ----
        // 开关只认人格 JSON 里的布尔字面量，缺省全开。
        val moodEnabled = PersonaSettings.moodEnabledOf(companion.personalityJson)
        val relationEnabled = PersonaSettings.relationEnabledOf(companion.personalityJson)
        val advisorProfile = PersonaSettings.advisorProfileOf(companion.personalityJson)
        // 不让 Ta 修改关系已改为角色级设置，且仅对陪伴类型生效，不再读聊天全局偏好
        val relationLocked = PersonaSettings.relationLockAppliesOf(companion.personalityJson)
        val companionMode = PersonaSettings.companionModeAppliesOf(companion.personalityJson)
        // fitBudget 从最新完整轮往前取且最多 MAX_TURNS 轮：只需预载这段时间的附件，
        // 不解码全部 160 条历史；DshContext 仍只把最终 selectedIds 交给附件窗口。
        val candidateIds = DshContext.completeTurns(history, current.id)
            .takeLast(DshContext.MAX_TURNS)
            .map { it.user }
            .flatMap { it.attachmentIds.split(",").asSequence() }
            .mapNotNull { it.trim().toLongOrNull() }
            .toSet()
        val candidateSources = attachmentSources(candidateIds)
        return DshContext.assemble(
            companion = companion,
            relationLocked = relationLocked,
            userGender = userGender,
            // 角色叫我的昵称。只进动态快照，改一次不会打穿缓存前缀
            userNickname = UserPrefs.nickname(appContext),
            // 位置 / 天气已完全迁到 travel-buddy 插件：on_prompt 用缓存 GPS 现算反查
            // 位置、读 on_timer 预抓取的天气块，统一注入动态区。App 侧不再直读注入，
            // 避免同一份数据注入两遍（DshContext 里 pluginContext 已含这两段）。
            userLocation = "",
            weatherContext = "",
            // 单聊滚动摘要：最近 20 轮之外的旧对话，固定全局注入
            historySummary = db.conversationDao().getById(conversationId)?.summary.orEmpty(),
            pluginContext = pluginContext,
            // 工具短目录与能力清单进稳定区：插件开关不变时逐字节稳定，不会打穿缓存前缀。
            toolCatalog = pluginManager()?.toolCatalog().orEmpty(),
            toolHints = pluginManager()?.toolHints().orEmpty(),
            // 语音播报开着时，让模型知道用户真能听到它说话（只进可变快照）
            voiceEnabled = appContext?.let {
                com.rabbitc.hanbao.core.voice.VoiceSettings.isTtsEnabled(it, companion.id)
            } ?: false,
            history = historyForPrompt,
            current = currentForPrompt,
            currentImageGroups = imageGroups,
            currentImageNotes = imageNotes,
            currentFiles = files,
            attachmentLabels = hints.labels,
            attachmentFileIds = hints.fileIds,
            attachmentLoader = { ids ->
                AttachmentWindow.Sources(
                    images = candidateSources.images.filterKeys { it in ids },
                    imageNotes = candidateSources.imageNotes.filterKeys { it in ids },
                )
            },
            extraContext = extraContext,
            // 情绪关闭时连内存态一并屏蔽，防止切换开关的瞬间把旧状态注入动态区
            moodState = if (moodEnabled) _moodState.value else null,
            moodProfile = MoodProfile.from(companion.personalityJson),
            // 角色级门控：DshContext 据此决定是否注入 careContext / relation_directive / mood
            moodEnabled = moodEnabled,
            relationEnabled = relationEnabled,
            // 军师背景资料只进动态区，改资料不打穿稳定 system 前缀缓存
            advisorProfile = advisorProfile,
            // 陪伴模式：隐藏经过时长并禁止责怪久未回复，仅陪伴类型生效
            companionMode = companionMode,
        ).messages
    }

    /**
     * AttachmentHints 类。
     */
    private data class AttachmentHints(
        val labels: Map<Long, String>,
        val fileIds: Map<Long, String>,
        /** 语音附件 id 集合：发给 AI 时给所在消息正文前置 [语音]。 */
        val voiceIds: Set<Long> = emptySet(),
    )

    /**
     * 附件 id → 历史占位文字（`[图片]` / `[文件]`）与服务商 file_id。
     *
     * 为什么要查库：`MessageEntity` 里只存了 id，光凭 id 分不清是图还是文档，也拿不到
     * 服务商解析返回的 file_id。一次批量查询把两件事都取回来。
     */
    private suspend fun attachmentHints(messages: List<MessageEntity>): AttachmentHints {
        val ids = messages.asSequence()
            .flatMap { it.attachmentIds.split(",").asSequence() }
            .mapNotNull { it.trim().toLongOrNull() }
            .distinct()
            .toList()
        if (ids.isEmpty()) return AttachmentHints(emptyMap(), emptyMap())
        val rows = db.attachmentDao().getByIds(ids)
        val labels = rows.associate { a ->
            a.id to when {
                a.mimeType.startsWith("image/") -> "[图片]"
                // 语音的转写文字已经在正文里，历史上下文不需要再补占位
                a.mimeType.startsWith("audio/") -> ""
                else -> "[文件]"
            }
        }
        val fileIds = rows.filter { it.remoteFileId.isNotBlank() }
            .associate { it.id to it.remoteFileId }
        val voiceIds = rows.filter { it.mimeType.startsWith("audio/") }
            .map { it.id }
            .toSet()
        return AttachmentHints(labels, fileIds, voiceIds)
    }

    /**
     * 只为 `DshContext.fitBudget()` 选中的附件 id 读盘编码切片，避免每轮全库解码大图。
     *
     * 文件文字识别只走服务商，这里不读本地抽取文本。
     */
    private suspend fun attachmentSources(ids: Set<Long>): AttachmentWindow.Sources =
        withContext(Dispatchers.IO) {
            if (ids.isEmpty()) return@withContext AttachmentWindow.Sources()
            val rows = db.attachmentDao().getByIds(ids.toList())
            val images = LinkedHashMap<Long, List<String>>()
            val notes = LinkedHashMap<Long, String>()
            for (a in rows) {
                val urls = AttachmentMedia.imageDataUrls(a)
                if (urls.isNotEmpty()) {
                    images[a.id] = urls
                    notes[a.id] = AttachmentMedia.imageNote(a)
                }
            }
            AttachmentWindow.Sources(images, notes)
        }

    /**
     * 插件Manager相关处理。
     * @return PluginManager? 类型结果
     */
    private fun pluginManager(): PluginManager? =
        (appContext?.applicationContext as? CompanionApp)?.pluginManager

    /**
     * 延迟加载式插件工具调用编排。
     *
     * 为什么不用原生 `tools` 数组：Chat Completion API 不支持延迟加载，改动顶层 tools
     * 会改变请求开头的提示词，DeepSeek 的前缀缓存就命中不了。这里的做法是：
     * 1. 工具短目录放 stable system（只有开关变化时才变）；
     * 2. 模型在 JSON 回复里给 tool_call，客户端解析；
     * 3. 需要完整用法 / 参数不合法时，把 SKILL 追加到历史尾部，不动开头；
     * 4. 执行结果回填后再请求一次，才让模型说人话。
     *
     * 工具轮不落库、不上屏；只有最后一轮正常回复交给 [afterReply]。
     * 插件使用记录单独以 [MessageEntity.ROLE_TOOL] 消息落库（不在聊天框显示），
     * 随 `.bak` / 电脑备份 / 会话导出留存，便于排查。
     */
    private suspend fun requestReplyWithTools(
        conversationId: Long,
        endpoint: AiEndpointConfig,
        payload: List<ChatMessage>,
        webSearch: Boolean,
        trace: MutableList<ToolTraceEntry>,
    ): String {
        val manager = pluginManager()
        val registry = manager?.registry
        if (manager == null || registry == null || registry.catalogText().isBlank()) {
            return requestReply(conversationId, endpoint, payload, webSearch)
        }

        var working = payload
        var last = ""
        // 只记录真正 dispatch 过的工具；load_skill 只是读说明，不算使用了插件。
        // 同一工具在一轮里重复调用时原地覆盖（成功覆盖先前的失败），聊天里只留一条。
        val usageRows = linkedMapOf<String, MessageEntity>()
        // 记录最近一次成功的工具结果，仅用于模型没产出正文时的日志诊断；
        // 不再拿它伪造一条助手消息——AI 输出空就如实报错，不替它编话。
        var lastGoodToolContent: String? = null

        /**
         * 写一条插件使用记录：落库为 role=tool 的消息，只在导出 / 备份里可查，聊天框不显示，
         * 也不进模型上下文与摘要。
         *
         * 同一工具名在同一轮重复调用时就地更新同一行，避免记录堆出多条重复。
         * 用 NonCancellable 包住：即使用户离开页面 / 发送被取消，已发生的调用也要留下来。
         */
        suspend fun recordUsage(toolName: String, text: String) {
            val prev = usageRows[toolName]
            val draft = MessageEntity(
                id = prev?.id ?: 0L,
                conversationId = conversationId,
                role = MessageEntity.ROLE_TOOL,
                content = text,
                createdAt = prev?.createdAt ?: System.currentTimeMillis(),
            )
            val id = withContext(kotlinx.coroutines.NonCancellable) {
                db.messageDao().upsert(draft)
            }
            usageRows[toolName] = draft.copy(id = if (id > 0) id else draft.id)
        }

        loop@ for (round in 0 until MAX_TOOL_ROUNDS) {
            // 联网工具是服务端 tool，只在第一轮带；后续是客户端工具回填轮。
            last = requestReply(conversationId, endpoint, working, webSearch && round == 0)
            // 模型有时只说我去查一下却不带 tool_calls（表态型弱回复）。
            // 第一轮遇到这种情况，注入强提示再要一次工具调用，避免空转。
            if (round == 0 && isPromiseWithoutTool(last)) {
                // 带上 web_search 的完整用法，明确要求用 tool_calls，而不是只表态。
                val skill = manager.skillFor("web_search").take(MAX_SKILL_INJECT_CHARS)
                val retry = requestReply(
                    conversationId, endpoint,
                    working + injectedNote(
                        "你上一条只说要去查，却没有调用任何工具——这是不允许的。" +
                            "如果问题涉及外部事实或最新情况，必须立刻用 tool_calls 调用 web_search；" +
                            "如果是本地导航/位置，就调用对应插件工具。" +
                            "不要输出工具出错了 / 插件工具调用失败这类编造的失败，也不要只在正文里说要去查。" +
                            if (skill.isBlank()) "" else "\n\nweb_search 用法：\n$skill",
                    ),
                    webSearch = false,
                )
                if (ChatReply.parse(retry).toolCalls.isNotEmpty()) last = retry
            }
            // 计算型推脱：模型说自己算不出来，或写好脚本让用户自己跑，同样注入用法再要一次真实调用。
            if (round == 0 && isComputeWithoutTool(last)) {
                val skill = manager.skillFor("code").take(MAX_SKILL_INJECT_CHARS)
                val retry = requestReply(
                    conversationId, endpoint,
                    working + injectedNote(
                        "你上一条没有调用任何工具，却把计算推给用户或让他自己跑脚本——这是不允许的。" +
                            "客户端能直接执行 Lua：必须用 tool_calls 的 invoke 调用 code，" +
                            "把脚本放进 arguments.code，把最终答案赋给全局变量 result，再依据返回的 result 作答。" +
                            "不要输出 python 文件让用户自己跑，也不要说你算不出来。" +
                            if (skill.isBlank()) "" else "\n\ncode 用法：\n$skill",
                    ),
                    webSearch = false,
                )
                if (ChatReply.parse(retry).toolCalls.isNotEmpty()) last = retry
            }
            val intents = ChatReply.parse(last).toolCalls
            if (intents.isEmpty()) break@loop
            // 模型自己的工具意图留在历史里，让下一轮知道它刚才想干什么。
            // DSML 标记先归一成干净 JSON，否则下一轮模型会照着历史里的标记复述。
            working = working + ChatMessage("assistant", DsmlToolCall.normalizeForHistory(last))
            val directParts = mutableListOf<ToolDirectReply>()

            // ---- 第一遍：处理加载说明 / 校验参数与权限，收集本轮可执行的工具调用 ----
            // 统一交给 dispatchBatch：单工具超时、批量上限与结构化审计集中在一处，
            // 避免逐个 dispatch 时漏掉耗时与超时记录。
            /** 本轮待执行的一条工具调用：展示名 [label] 用于提示，[call] 是带调用 id 的请求。 */
            data class PendingInvoke(val name: String, val label: String, val call: ToolCall)
            val pending = ArrayList<PendingInvoke>(intents.size)
            for (intent in intents) {
                android.util.Log.d(TAG, "插件工具意图: action=${intent.action} name=${intent.name}")
                when {
                    intent.isLoadSkill -> {
                        val skill = manager.skillFor(intent.name)
                        if (skill.isBlank()) {
                            working = working + injectedNote(
                                "插件工具调用失败，因此无法获取${registry.briefOf(intent.name)}；" +
                                    "该工具没有可加载的说明。",
                            )
                        } else {
                            working = working + injectedNote(
                                "已加载插件工具${intent.name}的完整用法（客户端注入，不是用户新消息）。" +
                                    "请按下面的调用协议给出 tool_calls，不要再请求加载。\n\n" +
                                    skill.take(MAX_SKILL_INJECT_CHARS),
                            )
                        }
                    }

                    intent.isInvoke -> {
                        val label = manager.displayNameForTool(intent.name)
                        val error = registry.validateArgs(intent.name, intent.arguments)
                        if (error != null) {
                            recordUsage(intent.name, "${label}工具调用失败")
                            trace += ToolTraceEntry(
                                tool = intent.name,
                                arguments = intent.arguments,
                                content = error,
                                ok = false,
                                pluginId = manager.pluginIdForTool(intent.name),
                                conversationId = conversationId,
                                statusNote = "参数不合法",
                            )
                            val skill = manager.skillFor(intent.name)
                            working = working + injectedNote(
                                "上次工具参数不合法：$error。下面是该工具的完整用法，请重新给出 tool_call。" +
                                    if (skill.isBlank()) "" else "\n\n" + skill.take(MAX_SKILL_INJECT_CHARS),
                            )
                        } else {
                            // 插件声明了 Android 危险权限（当前是定位）时，先弹系统授权框。
                            // 没有前台 Activity / 用户拒绝就跳过执行，按无权限处理。
                            val ctx = appContext
                            val needed = manager.permissionsForTool(intent.name)
                                .firstOrNull { !SystemPermissionRequester.isGranted(ctx, it) }
                            if (ctx != null && needed != null &&
                                !SystemPermissionRequester.request(ctx, needed)
                            ) {
                                recordUsage(intent.name, "${label}需要系统权限")
                                trace += ToolTraceEntry(
                                    tool = intent.name,
                                    arguments = intent.arguments,
                                    content = "需要的系统权限未授予，本次未执行",
                                    ok = false,
                                    pluginId = manager.pluginIdForTool(intent.name),
                                    conversationId = conversationId,
                                    statusNote = "未执行（缺少系统权限）",
                                )
                                working = working + injectedNote(
                                    "插件工具${intent.name}需要的系统权限未授予，本次未能执行；" +
                                        "请根据这句话告诉用户需要到系统设置里开启相应权限，不要编造工具结果。",
                                )
                                continue
                            }
                            pending += PendingInvoke(
                                name = intent.name,
                                label = label,
                                call = ToolCall(
                                    id = UUID.randomUUID().toString(),
                                    name = intent.name,
                                    arguments = intent.arguments,
                                    conversationId = conversationId,
                                ),
                            )
                        }
                    }

                    else -> working = working + injectedNote(
                        "插件工具调用失败，因此无法获取${registry.briefOf(intent.name)}；" +
                            "工具意图无法识别。",
                    )
                }
            }
            // ---- 第二遍：批量串行分发并按调用 id 回填结果 ----
            val results: Map<String, ToolResult> = if (pending.isEmpty()) emptyMap()
            else registry.dispatchBatch(pending.map { it.call }, manager::pluginIdForTool)
                .associateBy { it.callId }
            for (item in pending) {
                val result = results[item.call.id] ?: continue
                val intentName = item.name
                val label = item.label
                // 完整调用记录：参数与结果都不截断，供 md 文档与聊天里的调用记录文件使用。
                trace += ToolTraceEntry(
                    tool = intentName,
                    arguments = item.call.arguments,
                    content = result.content,
                    ok = result.ok,
                    pluginId = manager.pluginIdForTool(intentName),
                    conversationId = conversationId,
                    durationMs = result.durationMs,
                    systemError = result.systemError,
                    timedOut = result.timedOut,
                )
                // 流程引导（如游戏中误调开局工具）不是插件故障：不显示失败灰字，
                // 把插件给的 guidance 作为下一轮强提示回灌给模型，避免它在工具调用里打转。
                val flowGuide = result.flowGuide()
                if (!result.ok) {
                    if (flowGuide == null) {
                        recordUsage(
                            intentName,
                            if (result.systemError) "${label}插件出错了" else "${label}插件调用失败",
                        )
                    }
                } else {
                    if (result.content.isNotBlank()) lastGoodToolContent = result.content
                    // 直出型插件（骰子 / 运势 / 棋类）同样记一条使用提示，
                    // 不能因为正文由插件直接给出就漏掉聊天框提示与落库记录。
                    recordUsage(intentName, toolUsageText(label))
                }
                if (result.directReply?.hasContent == true) {
                    // 工具自带可直接上屏的内容：作为最终回复，不再回传 AI。
                    directParts += result.directReply!!
                } else {
                    working = working + toolResultNote(intentName, result, registry.briefOf(intentName))
                }
            }

            if (directParts.isNotEmpty()) {
                return directReplyJson(directParts)
            }
        }
        // 极端情况下模型一直在 tool_calls 里打转：再给一次不许调用的兜底请求，
        // 避免把空的 JSON 意图当成 assistant 正文落库显示。
        if (ChatReply.parse(last).toolCalls.isNotEmpty()) {
            working = working + injectedNote(
                "本轮插件工具调用已达上限，请不要再调用工具，直接根据已有信息用 text 回复用户。",
            )
            last = requestReply(conversationId, endpoint, working, webSearch = false)
        }
        // 最后一次仍只有工具意图 / DSML 残留 / 空正文（如模型输出 `{}`）时，
        // 不再伪造一条文案落进聊天气泡——那等于替模型编了一句话。只在错误条说明，
        // 由调用方捕获后设置 GenerationState(error)，不写库、不进上下文。
        val finalReply = ChatReply.parse(last)
        if (finalReply.toolCalls.isNotEmpty() || DsmlToolCall.isToolIntentOnly(last) ||
            (finalReply.displayText.isBlank() && finalReply.files.isEmpty() && finalReply.images.isEmpty())
        ) {
            android.util.Log.w(
                TAG,
                "工具后模型没有给出可用正文，raw=${last.take(400)}；" +
                    "hasToolResult=${lastGoodToolContent != null}",
            )
            throw AiException.EmptyOutput
        }
        return last
    }

    /**
     * 表态型弱回复：模型说我去查一下 / 我帮你搜搜但没带任何 tool_calls。
     * 只在第一轮判定，避免工具回填轮的正常正文被误伤。
     */
    private fun isPromiseWithoutTool(raw: String): Boolean {
        val reply = ChatReply.parse(raw)
        if (reply.toolCalls.isNotEmpty()) return false
        // 两类：①整句就是一句短表态；②表态 + 工具失败口径（模型没调用工具却编失败）。
        val text = reply.displayText.replace(Regex("[\\s，。！？、…\\u2014\\u201c\\u201d]+"), "")
        if (text.isEmpty() || text.length > 160) return false
        if (text.contains("插件工具调用失败") || text.contains("工具出错了") ||
            text.contains("无法获取")
        ) return true
        if (text.length > 30) return false
        return PROMISE_PATTERN.matches(text)
    }

    /**
     * 计算型推脱：没带任何 tool_calls，却说自己算不出来，或把脚本写成文件交给用户自己跑。
     * 只在第一轮判定，命中后注入 code 用法再要一次真实工具调用。
     */
    private fun isComputeWithoutTool(raw: String): Boolean {
        val reply = ChatReply.parse(raw)
        if (reply.toolCalls.isNotEmpty()) return false
        val text = reply.displayText.replace(Regex("[\\s，。！？、…\\u2014\\u201c\\u201d]+"), "")
        if (text.isEmpty() || text.length > 160) return false
        return COMPUTE_DEFLECT_PATTERN.containsMatchIn(text)
    }

    /**
     * 富组件 SVG 的配色取当前主题语义色，SVG 才能跟着换肤；取不到时用中性灰阶兜底。
     * 十六进制串直接嵌进 SVG 的 fill/stroke，不写死任何具体色值。
     */
    private fun componentPalette(): RichComponentSvg.Palette {
        val ctx = appContext
        /**
         * hex相关处理。
         *
         * @param attr attr
         * @param fallback fallback
         * @return String 类型结果
         */
        fun hex(attr: Int, fallback: Int): String = if (ctx == null) "#888888"
            else String.format("#%06X", 0xFFFFFF and ThemeStyle.color(ctx, attr).let {
                if (it == 0) fallback else it
            })
        return RichComponentSvg.Palette(
            accent = hex(com.rabbitc.hanbao.R.attr.mcAccent, 0x3B82F6),
            soft = hex(com.rabbitc.hanbao.R.attr.mcAccentSoft, 0xE8EEFF),
            text = hex(com.rabbitc.hanbao.R.attr.mcAccentDeep, 0x1F2937),
            subText = hex(com.rabbitc.hanbao.R.attr.mcAccentDeep, 0x6B7280),
        )
    }

    /** 把插件的直接回复拼成 ChatReply 能解析的 JSON，交给 [afterReply] 统一落库。 */
    private fun directReplyJson(parts: List<ToolDirectReply>): String = buildJsonObject {
        put(
            "text",
            parts.mapNotNull { it.text.takeIf(String::isNotBlank) }.joinToString("\n\n"),
        )
        val images = buildJsonArray {
            parts.forEach { part ->
                if (part.html.isNotBlank()) {
                    add(buildJsonObject {
                        put("type", "html")
                        put("content", part.html.take(60_000))
                    })
                }
                // 旧画布 SVG 协议已退役；富组件画成自包含 SVG，走和图片一样的落库 / 渲染链。
                if (part.components.isNotEmpty()) {
                    RichComponentSvg.renderAll(part.components, componentPalette()).forEach { svg ->
                        add(buildJsonObject {
                            put("type", "svg")
                            put("content", svg.take(60_000))
                        })
                    }
                }
            }
        }
        if (images.isNotEmpty()) put("image", images)
        val files = buildJsonArray {
            parts.flatMap { it.files }.take(5).forEach { file ->
                add(buildJsonObject {
                    put("name", file.name.take(60))
                    put("content", file.content.take(200_000))
                })
            }
        }
        if (files.isNotEmpty()) put("file", files)
    }.toString()

    /** 客户端注入的说明走 user 角色，包一层标记，避免模型误认为是用户刚说的话。 */
    private fun injectedNote(text: String): ChatMessage =
        ChatMessage("user", DshContext.CONTEXT_HEADER + "\n" + text + "\n" + DshContext.CONTEXT_FOOTER)

    /**
     * 结果回填，两类失败分开处理（与 rules_tool_failure 一致）：
     * - ok=false 且非 [ToolResult.systemError]：工具正常运行给出的说明性失败，把 error 原文给模型如实转述；
     * - 崩溃 / 超时等运行时异常：只给工具出错了的口径，不把 Key / 网络 / 限流原因喂给模型复述。
     */
    private fun toolResultNote(name: String, result: ToolResult, brief: String): ChatMessage {
        val target = brief.ifBlank { name }
        val flowGuide = result.flowGuide()
        val body = when {
            result.ok ->
                "工具 $name 调用成功，结果如下（客户端注入，不是用户新消息）：\n" +
                    result.content.take(MAX_TOOL_RESULT_CHARS)
            result.systemError ->
                "工具 $name 运行出错或超时（客户端注入，不是用户新消息）。" +
                    "这是工具故障，请如实告诉用户“工具出错了，因此无法获取$target”，" +
                    "不要解释技术原因，不要复述错误文本，也不要编造结果。"
            !flowGuide.isNullOrBlank() ->
                "工具 $name 返回的是流程引导（客户端注入，不是用户新消息）。" +
                    "这不是故障，不要转述给用户，也不要重新调用 $name。" +
                    "请严格按下面的指引继续本轮，需要工具时只调用一次：\n$flowGuide"
            else ->
                "工具 $name 返回了说明性失败，不是崩溃（客户端注入，不是用户新消息）。" +
                    "结果如下，请把其中的 error 说明如实转述给用户，不要说工具出错了，" +
                    "也不要编造结果：\n" + result.content.take(MAX_TOOL_RESULT_CHARS)
        }
        return injectedNote(body)
    }

    /**
     * 发一次聊天请求。
     *
     * JSON Output 把非 JSON 内容替换成空格时，content 可能只剩空白（DeepSeek 文档明确提过）。
     * 这时必须保持 JSON 模式重试，但**不能原样重试**——实测模型会连续吐空白或退化成工具意图。
     * 在尾部追加一条直接给正文的注入，只动请求尾部，不打穿稳定区前缀缓存。
     */
    private suspend fun requestReply(
        conversationId: Long,
        endpoint: AiEndpointConfig,
        payload: List<ChatMessage>,
        webSearch: Boolean,
    ): String {
        // JSON Output 下部分模型（实测 deepseek-flash）会整段吐空格，加提示也救不回来。
        // 三级降级：JSON 原样 → JSON + 提示 → 关掉 response_format 走自然语言。
        /**
         * call相关处理。
         *
         * @param list 列表
         * @param json json
         * @return String 类型结果
         */
        suspend fun call(list: List<ChatMessage>, json: Boolean): String =
            client.completeChat(
                endpoint, list, allowTools = true, jsonOutput = json, webSearch = webSearch,
            )

        /**
         * blank相关处理。
         *
         * @param s s
         * @return Boolean 类型结果
         */
        fun blank(s: String): Boolean {
            val p = ChatReply.parse(s)
            return p.toolCalls.isEmpty() && p.displayText.isBlank() &&
                p.files.isEmpty() && p.images.isEmpty()
        }

        var raw = call(payload, true)
        android.util.Log.d(TAG, "模型原始输出(${raw.length}): ${raw.take(1000)}")
        // 工具意图轮的 text 本来就为空，不能再触发空内容重试——那会白白多打一次 API。
        if (!webSearch && blank(raw)) {
            android.util.Log.w(TAG, "模型返回空内容，保持 JSON 模式重试一次；raw=${raw.take(400)}")
            val retryPayload = payload + injectedNote(
                "上一轮没有产出可解析的 JSON 正文。请直接输出一个完整的 JSON 对象，" +
                    "必须包含 text 字段并写出给对方看的回答；本轮不要再调用工具，" +
                    "也不要说插件工具调用失败——如果前面已有工具结果，就根据结果回答。",
            )
            raw = call(retryPayload, true)
            android.util.Log.d(TAG, "空内容重试后(${raw.length}): ${raw.take(1000)}")
            if (blank(raw)) {
                // 两次都只剩空格：这个模型在该 response_format 下出不来正文。
                // 关掉 response_format，但**不能放弃 JSON 工具协议**——否则模型改说自然语言，
                // web_search 这类需要工具的意图就永远调不出来。
                android.util.Log.w(TAG, "JSON 模式连续空内容，关闭 response_format 再试一次")
                raw = call(
                    payload + injectedNote(
                        "上一轮没有输出内容。请直接输出一个完整的 JSON 对象（不要代码围栏），" +
                            "必须包含 text 字段写出给对方看的回答。用户若要表格、查路线/位置、" +
                            "联网搜索，请在 tool_calls 数组里给出 invoke，" +
                            "name 用上面列过的工具名——你有这些能力，别用文字推脱或假装完成。",
                    ),
                    json = false,
                )
                android.util.Log.d(TAG, "无 response_format 降级后(${raw.length}): ${raw.take(1000)}")
            }
        }

        // 占位符回显：模型把历史里的 `[图片]` / `[文件]` 当正文原样吐回来（实测传过 md 后会模仿）。
        // 这类回复没有任何可上屏内容，不能落库成气泡。带上增强提示词强制重生成一次；
        // 只有真正附了 file/image 的回复才不算回显——那种是模型真的在发文件。
        /**
         * 是否为Echo。
         *
         * @param s s
         * @return Boolean 类型结果
         */
        fun isEcho(s: String): Boolean {
            val p = ChatReply.parse(s)
            return p.toolCalls.isEmpty() && p.files.isEmpty() && p.images.isEmpty() &&
                PlaceholderEcho.isEcho(p.text)
        }
        if (!webSearch && isEcho(raw)) {
            android.util.Log.w(TAG, "模型回显附件占位符，增强提示词强制重生成；raw=${raw.take(400)}")
            val echoNote = PromptTemplates.snippet("placeholder_retry").trim()
            raw = call(payload + injectedNote(echoNote), true)
            android.util.Log.d(TAG, "占位回显重试后(${raw.length}): ${raw.take(1000)}")
            // 重试仍回显 / 空：关闭 response_format 再要一次，避免被 JSON 模式卡在占位符上。
            if (isEcho(raw) || blank(raw)) {
                android.util.Log.w(TAG, "回显重试无效，关闭 response_format 再试一次")
                raw = call(payload + injectedNote(echoNote), json = false)
                android.util.Log.d(TAG, "回显无格式降级后(${raw.length}): ${raw.take(1000)}")
                if (isEcho(raw) || blank(raw)) throw AiException.EmptyOutput
            }
        }
        return raw
    }

    /**
     * 发送层：可恢复失败（网络 / 服务端 / 限流 / 空输出）自动再打一次，带增强提示词，
     * 只追加到请求尾部、不打穿稳定 system 前缀。Key 错误 / 余额不足 / 参数错误 /
     * 用户取消一律不重试——那些重试只会再扣一次请求、拿到同一个错。
     *
     * @return 成功返回原文；重生成后仍失败返回 null，调用方直接收尾（原因已由气泡说明）。
     */
    private suspend fun requestWithRegenerate(
        conversationId: Long,
        endpoint: AiEndpointConfig,
        payload: List<ChatMessage>,
        webSearch: Boolean,
        trace: MutableList<ToolTraceEntry> = mutableListOf(),
    ): String? {
        for (attempt in 0..AiFailurePolicy.MAX_REGENERATE) {
            try {
                return requestReplyWithTools(conversationId, endpoint, payload, webSearch, trace)
            } catch (e: AiException) {
                if (e == AiException.Cancelled) throw e
                if (attempt >= AiFailurePolicy.MAX_REGENERATE || !AiFailurePolicy.retryable(e)) throw e
                android.util.Log.w(
                    TAG, "发送失败(${e.javaClass.simpleName})，增强提示词自动重生成；" +
                        "reason=${AiFailurePolicy.reason(e)}",
                )
                _generation.value = GenerationState(generating = true)
                _noticeBubbles.value = emptyList()
                val retryPayload = payload + injectedNote(
                    AiFailurePolicy.regenerateNote(AiFailurePolicy.reason(e)),
                )
                return requestReplyWithTools(conversationId, endpoint, retryPayload, webSearch, trace)
            }
        }
        return null
    }

    /**
     * 发送失败后在消息流里留一条居中的灰色说明（role=system → [MessageAdapter] 的居中样式）。
     *
     * 只活在 UI 层的临时气泡：不写库、不进 [buildPayload]、不进摘要，下次发送时清空。
     * 这样用户能看到为什么这条没回，又不会把故障塞进角色记忆里反复污染上下文。
     */
    private fun publishFailureBubble(e: Throwable, conversationId: Long) {
        val text = "发送失败：${AiFailurePolicy.reason(e)}"
        _noticeBubbles.value = listOf(
            MessageEntity(
                id = -100L,
                conversationId = conversationId,
                role = "system",
                content = text,
                createdAt = System.currentTimeMillis(),
            ),
        )
        _generation.value = GenerationState()
    }

    /**
     * 用户明确要求联网时，加一条上下文提示引导模型调用 web_search 插件工具。
     * 不再走服务端 deepseek_web_search（与 JSON Output 互斥，会废掉插件工具协议）。
     */
    private fun withSearchPluginHint(payload: List<ChatMessage>, input: String): List<ChatMessage> {
        if (!WebSearchTrigger.matches(input)) return payload
        val index = payload.indexOfLast { it.role == "user" }
        if (index < 0) return payload
        val hint = "\n\n[系统提示：用户要求联网搜索，请调用 web_search 工具获取最新信息；" +
            "不要只说我帮你查一下而不调用工具，也不要回答无法联网。]"
        return payload.toMutableList().also {
            val current = payload[index]
            it[index] = current.copy(content = current.content.trimEnd() + hint)
        }
    }

    /**
     * 一次调用拆出的多条气泡：正文里的空行（双换行）就是一次连发。
     * 第一条立刻落（带附件），后面每条隔约 0.9 秒再落，像真人连着发微信。
     */
    private suspend fun persistReply(
        companion: CompanionEntity,
        conversationId: Long,
        reply: ChatReply,
        moodHint: String = "",
        extraFiles: List<ReplyFile> = emptyList(),
    ) {
        val parts = reply.bubbles()
        val body = parts.firstOrNull().orEmpty()
        val generated = saveReplyFiles(reply.files + extraFiles)
        if (body.isBlank() && generated.isEmpty()) {
            _generation.value = GenerationState(error = "AI 未返回内容")
            return
        }
        val messageId = db.messageDao().upsert(
            MessageEntity(
                conversationId = conversationId,
                role = "assistant",
                content = body,
                attachmentIds = generated.joinToString(",") { it.toString() },
                moodHint = moodHint,
            ),
        )
        generated.forEach { id ->
            db.attachmentDao().getById(id)?.let {
                db.attachmentDao().upsert(it.copy(messageId = messageId))
            }
        }
        db.conversationDao().touch(conversationId)

        // 用户已经退出这个会话时，消息算未读并给一条系统通知；还在聊天页就不打扰。
        // 用本轮自己的 companion，不读 activeCompanion：后台生成期间可能已经切到别的角色。
        if (!ConversationPresence.isShowingSingle(companion.id)) {
            db.companionDao().addUnread(companion.id)
            appContext?.let {
                ConversationNotifier.notifySingle(
                    context = it,
                    companionId = companion.id,
                    companionName = companion.name,
                    content = body.ifBlank { "发来了 ${generated.size} 个文件" },
                    avatarRef = companion.avatarUri,
                )
            }
        }

        // 连发段：只落正文，不再重复带附件 / 关系变化 / 情绪提示
        parts.drop(1).forEach { part ->
            delay(900)
            db.messageDao().upsert(
                MessageEntity(conversationId = conversationId, role = "assistant", content = part),
            )
            db.conversationDao().touch(conversationId)
        }
    }

    /**
     * JSON 里的 `file` 数组落成本地附件卡片。
     *
     * 本期只收纯文本（模型不生成 docx / pdf）；文件名做路径清洗，
     * 内容上限 20 万字，避免一份超大输出把数据库和列表拖垮。
     */
    /**
     * 理科人设与工具箱本轮调用记录：插件设置 report_enabled 打开时，把本轮完整工具调用与结果
     * 生成一份 Markdown 文件，随回复气泡一起落库，点开即可看到每一步的参数与返回。
     *
     * @param trace 本轮所有工具调用记录（含其他插件，按 pluginId 过滤）
     * @param userInput 本轮用户提问，写进文档开头
     */
    private suspend fun calculatorReportFiles(
        trace: List<ToolTraceEntry>,
        userInput: String,
    ): List<ReplyFile> {
        val entries = trace.filter { it.pluginId == CALCULATOR_PLUGIN_ID }
        if (entries.isEmpty()) return emptyList()
        val manager = pluginManager() ?: return emptyList()
        val setting = manager.settingsOf(CALCULATOR_PLUGIN_ID)["report_enabled"]
        // 缺省按开启处理，与 manifest 的默认值一致；只有显式关闭才不输出。
        if (setting == "false" || setting == "0") return emptyList()
        val markdown = ToolTrace.render(
            title = "理科人设与工具箱 · 工具调用记录",
            entries = entries,
            intro = "记录本轮对话里理科人设与工具箱的完整工具调用与结果，按调用顺序排列。",
            userInput = userInput,
        )
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
        return listOf(ReplyFile("理科人设与工具箱-工具调用记录-$stamp.md", markdown))
    }

    private suspend fun saveReplyFiles(files: List<ReplyFile>): List<Long> =
        withContext(Dispatchers.IO) {
            val ctx = appContext ?: return@withContext emptyList()
            files.mapIndexedNotNull { index, file ->
                runCatching {
                    val dir = File(File(ctx.filesDir, "attachments"), "out_${System.currentTimeMillis()}_$index")
                        .apply { mkdirs() }
                    val safe = file.name
                        .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                        .take(60)
                        .ifBlank { "输出_$index.txt" }
                    val dest = File(dir, safe)
                    dest.writeText(file.content)
                    db.attachmentDao().upsert(
                        AttachmentEntity(
                            localPath = dest.absolutePath,
                            mimeType = if (safe.endsWith(".md", ignoreCase = true)) {
                                "text/markdown"
                            } else {
                                "text/plain"
                            },
                            sizeBytes = dest.length(),
                        ),
                    )
                }.getOrNull()
            }
        }

    /** 把一次关系类型变化写回档案。 */
    private suspend fun commitRelation(
        fresh: CompanionEntity,
        current: com.rabbitc.hanbao.core.relation.RelationProfile,
        updated: com.rabbitc.hanbao.core.relation.RelationProfile,
        note: String,
    ) {
        db.companionDao().upsert(
            fresh.copy(
                personalityJson = RelationCodec.write(fresh.personalityJson, updated),
                updatedAt = System.currentTimeMillis(),
            ),
        )
        android.util.Log.i(
            "Relation",
            "关系变化：${current.displayKindLabel} -> ${updated.displayKindLabel}（$note）",
        )
    }

    /**
     * 把 JSON 里的 `relation` 表态落到实处。
     * 指令从 [ChatReply] 里取，不再扫正文哨兵。
     */
    /** @return 本轮关系是否真的变了。 */
    private suspend fun applyRelationDirective(
        companion: CompanionEntity,
        conversationId: Long,
        directive: RelationDirective?,
    ): Boolean {
        val fresh = db.companionDao().getById(companion.id) ?: return false
        val current = RelationCodec.read(fresh.personalityJson)
        // 角色级不让 Ta 修改关系：仅陪伴类型生效，军师无关系演化
        val locked = PersonaSettings.relationLockAppliesOf(fresh.personalityJson)
        // 升格 / 降格都要看用户近期表态：用本轮自己的会话，不受后台期间切换角色影响
        val recentUserTexts = db.messageDao().getLatest(conversationId, RECENT_RELATION_TEXTS)
            .asReversed()
            .filter { it.role == "user" }
            .map { RelationDirective.parseAndStrip(it.content).first }
        val (updated, note) = RelationRules.apply(
            current, directive, RelationPolicy(locked = locked), recentUserTexts,
        )
        if (updated == current) return false
        commitRelation(fresh, current, updated, note)
        return true
    }

    /**
     * 回复落库后的后台任务：情绪落表（角色级开关）→ 关系演化（角色级开关）→ 滚动摘要（全局固定）。
     *
     * 游戏复盘那一轮只落正文：它不是我和当前角色之间发生的事。
     * 情绪 / 关系开关关闭时分别跳过各自的评价与演化，但**绝不跳过** [persistReply]
     * 与 [SingleChatSummarizer.rollIfDue]——摘要压缩是全局机制，不受角色定位影响。
     */
    private suspend fun afterReply(
        companion: CompanionEntity,
        conversationId: Long,
        skipBackgroundLearning: Boolean,
        rawReply: String,
        userInput: String = "",
        toolTrace: List<ToolTraceEntry> = emptyList(),
    ) {
        android.util.Log.d(TAG, "原始回复(${rawReply.length}): ${rawReply.take(1500)}")
        // 一次解析，正文 / 关系 / 情绪都从这里取，不再各自扫一遍哨兵
        val reply = ChatReply.parse(rawReply)
        android.util.Log.d(
            TAG,
            "ChatReply: text=${reply.text.length} bubbles=${reply.bubbles().size} " +
                "images=${reply.images.size} files=${reply.files.size} " +
                "relation=${reply.relation} mood=${reply.mood}",
        )
        if (reply.displayText.isBlank() && reply.files.isEmpty()) {
            android.util.Log.e(TAG, "解析后正文为空，原始回复=${rawReply.take(1500)}")
        }
        // 生成态的 generating/thinking 保留到 persistReply 之后统一收尾。

        // ---- 角色级机制开关 ----
        // moodHint 只在情绪开启且真的记了事件时才有值；军师 / 关情绪角色不留情绪提示。
        var moodHint = ""
        val moodEnabled = PersonaSettings.moodEnabledOf(companion.personalityJson)
        val relationEnabled = PersonaSettings.relationEnabledOf(companion.personalityJson)

        if (!skipBackgroundLearning && moodEnabled) {
            val now = System.currentTimeMillis()
            val events = db.moodEventDao().getByCompanion(companion.id)
            val profile = MoodProfile.from(companion.personalityJson)

            // 伤害/道歉评价与模型 directive 照常落库；跳过场景只是不读事件表、不写 mood_events
            val state = MoodDynamics.at(events, profile, now)
            // 客户端评价兜底：用户明确伤害/道歉时直接记事件，不等模型自愿填协议。
            // 命中则本轮只记这一条，跳过模型 directive，避免同一轮双重计入。
            val appraised = MoodDynamics.appraiseInput(state, userInput, profile, now)
                ?.copy(companionId = companion.id)
            val event = appraised ?: reply.mood?.let { d ->
                MoodDynamics.applyDirective(state, d, profile, now, events)
                    ?.copy(companionId = companion.id)
            }
            if (event != null) {
                db.moodEventDao().insert(event)
                moodHint = MoodDynamics.at(events + event, profile, now).label
            }
        }

        // 理科人设与工具箱本轮调用记录：按插件设置生成 md 文件，和回复正文挂在同一条消息上。
        val reportFiles = calculatorReportFiles(toolTrace, userInput)
        persistReply(companion, conversationId, reply, moodHint, extraFiles = reportFiles)
        if (skipBackgroundLearning) return

        // 关系演化同样受角色级开关约束：军师或关闭关系的角色不解析/提交 relation 指令
        if (relationEnabled) {
            applyRelationDirective(companion, conversationId, reply.relation)
        }
        // 内部按 moodEnabled 门控，关闭时只清内存态、不跑 MoodDynamics.at
        refreshMood(companion)

        // 单聊滚动摘要：固定全局启用，每溢出推荐轮数更新一次；失败静默，不打断聊天。
        runCatching {
            withContext(Dispatchers.IO) {
                SingleChatSummarizer.rollIfDue(db, resolver, companion, conversationId)
            }
        }
    }

    /** 回到聊天页时补一次：如果关着 app 的这段时间刚好攒够轮数，打开就把摘要补上。 */
    fun maybeRollSummary() {
        val companion = activeCompanion.value ?: return
        val conversationId = selectedConversationId.value
        if (conversationId <= 0L) return
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    SingleChatSummarizer.rollIfDue(db, resolver, companion, conversationId)
                }
            }
        }
    }

    // ---------- 重试 ----------

    /** 重试：删除最后一条 assistant 回复后，重新用最后一条用户消息发起请求。 */
    fun retryLast() {
        if (_generation.value.generating) return
        val history = messages.value
        val lastUser = history.lastOrNull { it.role == "user" } ?: return
        val companion = activeCompanion.value ?: return
        sendJob = viewModelScope.launch {
            history.lastOrNull()?.takeIf { it.role == "assistant" }?.let { db.messageDao().deleteById(it.id) }
            _noticeBubbles.value = emptyList()
            _generation.value = GenerationState(generating = true)
            try {
                refreshMood(companion)
                val endpoint = resolver.resolve(companion)
                val retryImages = currentAttachmentImages(lastUser)
                val payload = buildPayload(
                    companion = companion,
                    conversationId = lastUser.conversationId,
                    userMsgId = lastUser.id,
                    input = lastUser.content,
                    imageGroups = retryImages.first,
                    imageNotes = retryImages.second,
                    files = fileDocsFor(lastUser),
                )
                val toolTrace = mutableListOf<ToolTraceEntry>()
                val reply = requestWithRegenerate(
                    lastUser.conversationId, endpoint,
                    withSearchPluginHint(payload, lastUser.content),
                    webSearch = false,
                    trace = toolTrace,
                ) ?: return@launch
                afterReply(
                    companion,
                    lastUser.conversationId,
                    skipBackgroundLearning = false,
                    rawReply = reply,
                    userInput = lastUser.content,
                    toolTrace = toolTrace,
                )
                _generation.value = GenerationState()
            } catch (e: AiException) {
                if (e == AiException.Cancelled) {
                    _generation.value = GenerationState()
                } else {
                    android.util.Log.e(TAG, "重试失败(${e.javaClass.simpleName})", e)
                    publishFailureBubble(e, lastUser.conversationId)
                }
            } catch (e: Exception) {
                android.util.Log.e(TAG, "重试失败(${e.javaClass.name})", e)
                publishFailureBubble(e, lastUser.conversationId)
            }
        }
    }

    /**
     * 重试时按附件分组读切片：first = 每组 data-url，second = 对应的阅读顺序说明。
     *
     * 优先读切片而非原图，确保重试和首发的像素完全一致，也避免重解长图。
     */
    private suspend fun currentAttachmentImages(message: MessageEntity): Pair<List<List<String>>, List<String>> {
        val ids = message.attachmentIds.split(',').mapNotNull { it.trim().toLongOrNull() }
        if (ids.isEmpty()) return emptyList<List<String>>() to emptyList<String>()
        val rows = db.attachmentDao().getByIds(ids)
        val groups = ArrayList<List<String>>(rows.size)
        val notes = ArrayList<String>(rows.size)
        rows.forEach { a ->
            val urls = AttachmentMedia.imageDataUrls(a)
            if (urls.isNotEmpty()) {
                groups += urls
                notes += AttachmentMedia.imageNote(a)
            }
        }
        return groups to notes
    }

    /** 重试时恢复当前用户消息里服务商解析的文件引用（本地不存文字正文）。 */
    private suspend fun fileDocsFor(message: MessageEntity): List<FileDoc> {
        val ids = message.attachmentIds.split(',').mapNotNull { it.trim().toLongOrNull() }
        if (ids.isEmpty()) return emptyList()
        return db.attachmentDao().getByIds(ids).mapNotNull { a ->
            if (a.remoteFileId.isBlank()) return@mapNotNull null
            val name = a.localPath.substringAfterLast('/')
            FileDoc(name = name, text = "", kind = kindOf(name), remoteFileId = a.remoteFileId)
        }
    }

    // ---------- 消息操作 ----------

    /** 删掉单条消息：用于清理已经糊掉的回复，避免它继续带偏后面的文风。 */
    fun deleteMessage(message: MessageEntity) {
        if (message.id <= 0) return
        viewModelScope.launch { db.messageDao().deleteById(message.id) }
    }

    /** 多选批量删除：一次删掉勾选的消息，失败也不要逐条报错。 */
    fun deleteMessages(ids: List<Long>) {
        if (ids.isEmpty()) return
        viewModelScope.launch { db.messageDao().deleteByIds(ids) }
    }

    /**
     * 清空错误。
     */
    fun clearError() {
        _generation.value = _generation.value.copy(error = "")
    }

    companion object {
        private const val TAG = "AiSend"
        /** load_skill → invoke → 最终回复，再留一次参数错误的重试。 */
        private const val MAX_TOOL_ROUNDS = 4
        private const val MAX_SKILL_INJECT_CHARS = 3_000
        private const val MAX_TOOL_RESULT_CHARS = 6_000
        /** 理科人设与工具箱插件 id：本轮调用记录 md 文件与 report_enabled 设置都按它取。 */
        private const val CALCULATOR_PLUGIN_ID = "calculator"
        /** 消息动作无 direct_reply 时回填输入框的文本上限。 */
        private const val MESSAGE_ACTION_DRAFT_CHARS = 4_000
        /** 判断升格表态 / 明确分手降格时回看的最近消息条数。 */
        private const val RECENT_RELATION_TEXTS = 10
        /**
         * 我去查一下帮你搜搜我给你画个图这种只表态不调用工具的短回复。
         * 覆盖查询类与生成类（画图/图表/表格/小网页）动词，命中后注入强提示再要一次 tool_calls。
         */
        private val PROMISE_PATTERN = Regex(
            "(我|那我|好|好的)?(帮(你|您))?(这就|马上|先)?(去|来|给你|帮你)?" +
                "(查|搜|找|画|做个?|生成|整(个|张)?|弄(个|张)?)" +
                "(一下|一查|一搜|搜搜|查查|查查看|一画|个图|张图|张卡片|个表格|个图|个网页|图|表格|图表)?(吧|哦|呢|嘛)?",
        )

        /** 算不出来、脑子跑不出来、写好脚本让用户自己跑这类计算推脱。 */
        private val COMPUTE_DEFLECT_PATTERN = Regex(
            "(算不出来|跑不出来|不打算.*猜|凭感觉|猜(三个|一个)?大?数|" +
                "脚本.{0,12}(写好|给你|自己跑|直接跑|打印)|" +
                "(自己|直接|本地)(运行|跑)(一下|这个|脚本|代码))",
        )

        /**
         * 构造 ViewModelProvider.Factory。
         * 统一封装依赖注入入口。
         *
         * @param context 上下文
         * @param companionId 角色标识
         */
        fun factory(
            context: Context,
            companionId: Long = 0L,
        ) = object : androidx.lifecycle.ViewModelProvider.Factory {
            /**
             * 创建 ViewModel 实例并注入依赖。
             * 把数据库等共享依赖集中注入，避免各 ViewModel 自行获取。
             *
             * @param modelClass ViewModel 类型
             * @return T 类型结果
             */
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                @Suppress("UNCHECKED_CAST")
                return ChatViewModel(
                    AppDatabase.get(context.applicationContext),
                    companionId,
                    context.applicationContext,
                ) as T
            }
        }
    }
}

/**
 * 读取插件结果里的流程引导协议。
 *
 * 有状态插件在中途误调 start/play 时，返回的不是故障而是
 * 下一步该做什么。这类结果不该在聊天里显示插件调用失败，也不该让模型
 * 把说明转述给用户；宿主把它转成下一轮强提示，直接纠正工具选择。
 * 普通插件不写 `flow_guide`，行为完全不变。
 */
internal fun ToolResult.flowGuide(): String? = runCatching {
    val obj = Json.parseToJsonElement(content).jsonObject
    if (obj["flow_guide"]?.jsonPrimitive?.booleanOrNull != true) return@runCatching null
    obj["guidance"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
}.getOrNull()

/**
 * 插件使用成功的记录文案：落库记录与导出 / 备份里统一用这一条字样。
 */
internal fun toolUsageText(label: String): String = "使用了${label}插件"
