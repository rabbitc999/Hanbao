package com.rabbitc.hanbao.ui.provider

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rabbitc.hanbao.core.ai.AiEndpointConfig
import com.rabbitc.hanbao.core.ai.AiPropertyOverride
import com.rabbitc.hanbao.core.ai.AiException
import com.rabbitc.hanbao.core.ai.ChatMessage
import com.rabbitc.hanbao.core.ai.AiClient
import com.rabbitc.hanbao.core.ai.BalanceInfo
import com.rabbitc.hanbao.core.ai.ProviderApiClient
import com.rabbitc.hanbao.core.ai.RemoteModel
import com.rabbitc.hanbao.core.ai.RelayDetector
import com.rabbitc.hanbao.core.data.ProviderNames
import com.rabbitc.hanbao.core.data.ProviderPresets
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.data.db.AiProviderEntity
import com.rabbitc.hanbao.core.security.AndroidApiKeyVault
import com.rabbitc.hanbao.ui.DbViewModelFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**伙伴能力配置页业务逻辑：增删改、设默认、测试连接。 */
class ProvidersViewModel(private val db: AppDatabase) : ViewModel() {

    // ---- 数据源与测试状态 ----
    private val vault = AndroidApiKeyVault()
    private val client = AiClient()

    val providers = db.aiProviderDao().observeAll()

    /**
     * 一次测试的状态。
     *
     * 结果只用 Toast 呈现一次，所以 [seq] 每次测试递增：UI 靠它区分这是一次新结果
     * 和回到前台重新订阅时拿到的旧值，否则来回切页面会重复弹同一条 Toast。
     * [providerId] 让卡片知道自己是不是正在被测试（按钮显示测试中…）。
     */
    data class TestState(
        val running: Boolean = false,
        val result: String = "",
        val ok: Boolean = false,
        val providerId: Long = 0L,
        val seq: Long = 0L,
    )

    private val _test = MutableStateFlow(TestState())
    val test: StateFlow<TestState> = _test

    private var testSeq = 0L

    // ---- 配置读取与保存 ----
    /** 唯一发包点：递增 seq 这件事不能让调用方各自去记得。 */
    private fun publishTest(state: TestState) {
        testSeq += 1
        _test.value = state.copy(seq = testSeq)
    }

    /** 编辑页加载单条配置（id = 0 表示新建）。 */
    fun load(id: Long, onLoaded: (AiProviderEntity?) -> Unit) {
        if (id <= 0L) {
            onLoaded(null)
            return
        }
        viewModelScope.launch { onLoaded(db.aiProviderDao().getById(id)) }
    }

    /**
     * 保存数据到持久层，成功后把带新 id 的实体回传 [onDone]。
     *
     * 编辑页改为自动保存后，首次落库会新建记录；只有把新 id 回填给页面，
     * 后续防抖触发的保存才能更新同一条服务，而不是反复插入新服务。
     *
     * @param existing existing
     * @param name name
     * @param baseUrl baseUrl
     * @param model model
     * @param apiKey 服务商密钥（留空表示沿用已有配置）
     * @param maxTokens maxTokens
     * @param vision vision
     * @param webSearch web搜索
     * @param fileParsing 文件Parsing
     * @param relay 是否存为中转站模式（protocol = RELAY），不校验地址准不准
     * @param uniqueName 是否在落库前做名称互斥（与其它服务重名时追加数字后缀，退出编辑页时开启）
     */
    fun save(
        existing: AiProviderEntity?,
        name: String,
        baseUrl: String,
        model: String,
        apiKey: String,
        maxTokens: Int,
        vision: Boolean,
        webSearch: Boolean,
        fileParsing: Boolean,
        speechRecognition: Boolean,
        speechSynthesis: Boolean,
        relay: Boolean = false,
        uniqueName: Boolean = false,
        onDone: (AiProviderEntity) -> Unit,
    ) {
        viewModelScope.launch {
            val keyRef = if (apiKey.isNotBlank()) vault.encrypt(apiKey) else existing?.apiKeyRef.orEmpty()
            // 换 Key 时清理旧密钥
            if (apiKey.isNotBlank() && existing?.apiKeyRef?.isNotBlank() == true) vault.remove(existing.apiKeyRef)
            val finalName = if (uniqueName) {
                val others = db.aiProviderDao().getAll()
                    .filter { it.id != (existing?.id ?: 0L) }
                    .map { it.name }
                ProviderNames.unique(name, others)
            } else {
                name.trim()
            }
            val entity = AiProviderEntity(
                id = existing?.id ?: 0,
                name = finalName,
                protocol = if (relay) ProviderPresets.RELAY_PROTOCOL else "OPENAI_COMPATIBLE",
                baseUrl = baseUrl.trim(),
                model = model.trim(),
                maxOutputTokens = maxTokens,
                // 保留列以维持 Room schema 稳定，保存时恒为 false
                streaming = false,
                supportsVision = vision,
                supportsWebSearch = webSearch,
                supportsFileParsing = fileParsing,
                supportsSpeechRecognition = speechRecognition,
                supportsSpeechSynthesis = speechSynthesis,
                // 音色已迁到角色设置，服务商上的旧列保留原值以维持 schema 不变
                ttsVoice = existing?.ttsVoice.orEmpty(),
                apiKeyRef = keyRef,
                isDefault = existing?.isDefault ?: false,
                createdAt = existing?.createdAt ?: System.currentTimeMillis(),
            )
            val id = db.aiProviderDao().upsert(entity)
            val currentDefault = db.aiProviderDao().getDefault()
            // 自动保存新建的第一条服务顺手设为默认，避免用户填完却没有任何服务被选中。
            if (currentDefault == null) db.aiProviderDao().setDefault(id)
            onDone(entity.copy(id = id))
        }
    }

    // ---- 模型与余额查询 ----
    /**
     * 拉服务商模型列表。Key 优先用输入框里新填的；留空则解密已有配置。
     * 新服务还没保存时也能用，方便先选模型再保存。
     */
    suspend fun loadModels(
        baseUrl: String,
        apiKeyInput: String,
        existing: AiProviderEntity?,
    ): Result<List<RemoteModel>> {
        val key = resolveKey(apiKeyInput, existing)
            ?: return Result.failure(AiException.Auth("API Key 未配置或解密失败，请重新填写"))
        if (baseUrl.isBlank()) {
            return Result.failure(AiException.BadRequest("请先填写 API Base URL"))
        }
        return runCatching { ProviderApiClient.listModels(baseUrl, key) }
    }

    /**
     * 加载Balance。
     *
     * @param baseUrl baseUrl
     * @param apiKeyInput 用户填写的密钥（留空表示沿用已有配置）
     * @param existing existing
     * @param balanceUrl balanceUrl
     * @return Result<BalanceInfo> 类型结果
     */
    suspend fun loadBalance(
        baseUrl: String,
        apiKeyInput: String,
        existing: AiProviderEntity?,
        balanceUrl: String? = null,
    ): Result<BalanceInfo> {
        val key = resolveKey(apiKeyInput, existing)
            ?: return Result.failure(AiException.Auth("API Key 未配置或解密失败，请重新填写"))
        if (baseUrl.isBlank()) {
            return Result.failure(AiException.BadRequest("请先填写 API Base URL"))
        }
        return runCatching { ProviderApiClient.fetchBalance(baseUrl, key, balanceUrl) }
    }

    /**
     * 解析Key。
     *
     * @param apiKeyInput 用户填写的密钥（留空表示沿用已有配置）
     * @param existing existing
     * @return String? 类型结果
     */
    private fun resolveKey(apiKeyInput: String, existing: AiProviderEntity?): String? {
        if (apiKeyInput.isNotBlank()) return apiKeyInput.trim()
        val ref = existing?.apiKeyRef.orEmpty()
        if (ref.isBlank()) return null
        return vault.decrypt(ref)?.takeIf { it.isNotBlank() }
    }

    // ---- 删除与默认设置 ----
    /**
     * 删除数据。
     *
     * @param provider provider
     */
    fun delete(provider: AiProviderEntity) {
        viewModelScope.launch {
            if (provider.apiKeyRef.isNotBlank()) vault.remove(provider.apiKeyRef)
            db.aiProviderDao().delete(provider.id)
        }
    }

    /** 仅更新构建期预置服务的五项能力开关，其余字段（含名称、地址、模型、密钥）保持原样。 */
    suspend fun saveCapabilities(
        provider: AiProviderEntity,
        vision: Boolean,
        webSearch: Boolean,
        fileParsing: Boolean,
        speechRecognition: Boolean,
        speechSynthesis: Boolean,
    ) {
        db.aiProviderDao().upsert(
            provider.copy(
                supportsVision = vision,
                supportsWebSearch = webSearch,
                supportsFileParsing = fileParsing,
                supportsSpeechRecognition = speechRecognition,
                supportsSpeechSynthesis = speechSynthesis,
            ),
        )
    }

    /**
     * 设置Default。
     *
     * @param id 标识
     */
    fun setDefault(id: Long) {
        viewModelScope.launch { db.aiProviderDao().setDefault(id) }
    }

    // ---- 连接测试与工厂 ----
    /** 测试连接：发送一条最小请求验证 Key / Base URL / 模型可用；本机模型行直接试一次本机推理。 */
    fun testConnection(provider: AiProviderEntity) {
        // 同一时间只跑一次：Toast 没有位置感，两个并发结果会互相盖掉。
        if (_test.value.running) return
        viewModelScope.launch {
            publishTest(TestState(running = true, providerId = provider.id))
            val local = provider.protocol == com.rabbitc.hanbao.core.local.LocalLlmProtocol.PROTOCOL
            val key = if (provider.apiKeyRef.isNotBlank()) vault.decrypt(provider.apiKeyRef).orEmpty() else ""
            if (!local && key.isBlank()) {
                publishTest(TestState(result = "API Key 未配置", ok = false, providerId = provider.id))
                return@launch
            }
            if (local && !com.rabbitc.hanbao.core.NativeFeatures.hasLocalLlm()) {
                publishTest(TestState(result = "连接失败：当前安装包不含本机大模型运行库", ok = false, providerId = provider.id))
                return@launch
            }
            if (local && (provider.baseUrl.isBlank() || !java.io.File(provider.baseUrl).isFile)) {
                publishTest(TestState(result = "连接失败：本机模型文件不存在，请重新下载", ok = false, providerId = provider.id))
                return@launch
            }
            val config = AiEndpointConfig(
                baseUrl = provider.baseUrl,
                model = provider.model,
                // 连通性测试只验证端点与密钥，温度和思考模式都是角色的单一属性，这里用中性默认值。
                temperature = AiPropertyOverride.DEFAULT_TEMPERATURE,
                // 本机模型生成慢，给 256 上限够它说一句测试语
                maxOutputTokens = if (local) 256 else 64,
                apiKey = key,
                supportsVision = provider.supportsVision,
                localModelPath = if (local) provider.baseUrl else null,
                relay = provider.protocol == ProviderPresets.RELAY_PROTOCOL,
            )
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    client.completeChat(config, listOf(ChatMessage("user", "回复连接成功四个字")))
                }
            }
            // 非中转站模式的连通成功后顺手自动探测一次，命中就在结果里点明是中转站
            val detectedRelay = outcome.isSuccess && !config.relay && withContext(Dispatchers.IO) {
                runCatching { RelayDetector.detect(config, force = true) }.getOrDefault(false)
            }
            // 结果直接进 Toast，文案按一两行能读完来写，不再有常驻标签承接长句。
            val state = outcome.fold(
                onSuccess = {
                    if (it.isBlank()) {
                        TestState(
                            result = "连接成功，但模型没回文字：可能思考模式耗尽了输出上限",
                            ok = false,
                            providerId = provider.id,
                        )
                    } else {
                        val prefix = if (detectedRelay) "连接成功，已识别为憨包中转站" else "连接成功"
                        TestState(result = "$prefix：${it.take(30)}", ok = true, providerId = provider.id)
                    }
                },
                onFailure = {
                    val msg = (it as? AiException)?.message ?: it.message
                    TestState(result = "连接失败：$msg", ok = false, providerId = provider.id)
                },
            )
            publishTest(state)
        }
    }

    companion object {
        /**
         * 构造 ViewModelProvider.Factory。
         * 统一封装依赖注入入口。
         *
         * @param context 上下文
         */
        fun factory(context: Context) = DbViewModelFactory(context) { ProvidersViewModel(it) }
    }
}
