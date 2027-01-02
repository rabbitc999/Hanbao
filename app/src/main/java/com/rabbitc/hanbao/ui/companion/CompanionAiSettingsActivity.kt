package com.rabbitc.hanbao.ui.companion

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.NativeFeatures
import com.rabbitc.hanbao.core.ai.AiPropertyOverride
import com.rabbitc.hanbao.core.ai.AiServiceResolver
import com.rabbitc.hanbao.core.ai.ModalityToggle
import com.rabbitc.hanbao.core.ai.OpenAiCompatibleClient
import com.rabbitc.hanbao.core.ai.RelayDetector
import com.rabbitc.hanbao.core.companion.PersonaSettings
import com.rabbitc.hanbao.core.data.ProviderCatalog
import com.rabbitc.hanbao.core.data.ProviderPresets
import com.rabbitc.hanbao.core.data.db.AiProviderEntity
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.summary.ChatSummarySettings
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.core.voice.KokoroModel
import com.rabbitc.hanbao.core.voice.KokoroVoices
import com.rabbitc.hanbao.core.voice.RelayAudioCatalog
import com.rabbitc.hanbao.databinding.ActivityCompanionAiSettingsBinding
import com.rabbitc.hanbao.ui.AutoSaveText
import com.rabbitc.hanbao.ui.MetroInsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 伙伴能力设置页：从角色编辑页拆出的独立二级页，只管大脑、耳朵、嘴巴与记忆压缩思考。
 *
 * 为什么单独成页：角色编辑页同时承载基本信息、性格与关系，再把十几组服务芯片与音色
 * 铺在同一屏会让表单过长，也给换模型 / 换音色这类高频操作带来滚动成本。
 *
 * 保存边界：改动即存，只更新 [CompanionEntity] 的 AI 列与 `personalityJson` 里的
 * [ChatSummarySettings.JSON_KEY_THINKING] / [PersonaSettings.KEY_MOUTH_VOICE] 两键，
 * 用读 -> 改 -> 写回 JSON 对象的方式保留性格、关系、提示词增强等未知与既有字段；
 * 主编辑页返回时重新读取本角色，避免旧草稿覆盖本页写入的值。
 */
class CompanionAiSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCompanionAiSettingsBinding
    private lateinit var db: AppDatabase
    private var companionId: Long = 0L
    private var providers: List<AiProviderEntity> = emptyList()

    /** 回填期间关掉自动保存，避免程序化 setText / isChecked 写库。 */
    private var loading = true
    /** 串行化落库，避免防抖与即时控件同帧读改写同一条角色记录。 */
    private val writeLock = Mutex()

    // ---- AI 字段草稿 ----
    /** 角色绑定大脑服务 id；0 = 全局默认。 */
    private var providerId: Long = 0L
    /** 角色耳朵（ASR 服务）：0 = 与大脑一致，-1 = 不使用，>0 = 指定服务。 */
    private var earProviderId: Long = AiServiceResolver.INHERIT_BRAIN
    /** 角色眼睛开关：开 = 跟随大脑做图片识别，关 = 不使用。 */
    private var eyeEnabled: Boolean = true
    /** 角色手掌开关：开 = 跟随大脑做文件解析，关 = 不使用。 */
    private var handEnabled: Boolean = true
    /** 角色嘴巴（语音合成服务）：0 = 与大脑一致，-1 = 系统默认，>0 = 指定服务。 */
    private var mouthProviderId: Long = AiServiceResolver.INHERIT_BRAIN
    /** 角色嘴巴的音色 id；空 = 跟随服务商目录默认音色。 */
    private var mouthVoice: String = ""
    /** 是否选中了音色标签末尾的自定义项。 */
    private var mouthVoiceCustom: Boolean = false
    /** 中转站拉取到的音色选项，键为服务 id 与 Base URL，避免串服务。 */
    private var relayVoiceOptions: List<Pair<String, String>> = emptyList()
    private var relayVoicesKey: String = ""
    /** 角色自己的单一 AI 属性：深度思考 0 / 2 与感情温度 0.0..2.0。 */
    private var aiThinkingMode = 0
    private var aiTemperature = AiPropertyOverride.DEFAULT_TEMPERATURE
    /** 角色专属压缩时开启思考：默认关，只影响本角色摘要归纳。 */
    private var summaryThinking: Boolean = ChatSummarySettings.DEFAULT_THINKING

    /** 音色自定义输入框防抖保存；其它控件改动也走同一条自动保存路径。 */
    private val autoSave = AutoSaveText(
        lifecycleScope,
        enabled = { !loading },
    ) {
        save()
    }

    // ---- 入口与初始化 ----
    companion object {
        const val EXTRA_COMPANION_ID = "companion_id"

        /**
         * 构造启动本页的 Intent。
         *
         * @param context 上下文
         * @param companionId 角色 id
         * @return Intent 类型结果
         */
        fun intent(context: Context, companionId: Long): Intent =
            Intent(context, CompanionAiSettingsActivity::class.java)
                .putExtra(EXTRA_COMPANION_ID, companionId)
    }

    /**
     * 初始化页面：先套主题再 inflate，绑定视图与监听后异步回填角色档案。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeStyle.applyTo(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityCompanionAiSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        MetroInsets.padRoot(binding.root, withIme = true)
        MetroInsets.padHead(binding.headBar)
        db = AppDatabase.get(this)
        companionId = intent.getLongExtra(EXTRA_COMPANION_ID, 0L)
        binding.btnBack.setOnClickListener { finish() }

        // ---- 监听绑定 ----
        binding.aiTempSlider.addOnChangeListener { _, value, fromUser ->
            aiTemperature = value.toDouble()
            binding.aiTempValue.text = "%.2f".format(value)
            if (fromUser) autoSave.trigger()
        }
        binding.aiThinkingGroup.setOnCheckedChangeListener { _, checked ->
            if (loading) return@setOnCheckedChangeListener
            aiThinkingMode = if (checked) 2 else 0
            autoSave.trigger()
        }
        binding.eyeEnabledSwitch.setOnCheckedChangeListener { _, checked ->
            if (loading) return@setOnCheckedChangeListener
            eyeEnabled = checked
            autoSave.trigger()
        }
        binding.handEnabledSwitch.setOnCheckedChangeListener { _, checked ->
            if (loading) return@setOnCheckedChangeListener
            handEnabled = checked
            autoSave.trigger()
        }
        binding.summaryThinkingSwitch.setOnCheckedChangeListener { _, checked ->
            if (loading) return@setOnCheckedChangeListener
            summaryThinking = checked
            autoSave.trigger()
        }
        binding.mouthVoiceInput.doAfterTextChanged { editable ->
            if (loading) return@doAfterTextChanged
            if (mouthVoiceCustom) {
                mouthVoice = editable?.toString().orEmpty().trim()
                autoSave.trigger()
            }
        }
        autoSave.watch(binding.mouthVoiceInput)
        lifecycleScope.launch { load() }
    }

    /**
     * 回到前台时核对本地音色就绪状态与中转站配置是否变化。
     * 用户可能刚从伙伴能力页下载了 Kokoro 模型或改了中转站，这里重铺音色提示与选项。
     */
    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized && !loading) {
            if (mouthProviderId == AiServiceResolver.LOCAL_TTS) {
                renderMouthVoiceChips()
            } else {
                relayVoicesKey = ""
                relayVoiceOptions = emptyList()
                loadRelayVoicesIfNeeded()
            }
            syncMouthVoiceVisibility()
        }
    }

    /** 退出前补写尚未到防抖时机的最后一笔改动。 */
    override fun onPause() {
        autoSave.flush()
        super.onPause()
    }

    // ---- 加载回填 ----
    /** 读取当前角色与服务列表，回填全部 AI 控件；角色不存在时直接退出。 */
    private suspend fun load() {
        loading = true
        providers = withContext(Dispatchers.IO) { db.aiProviderDao().getAll() }
        val c = withContext(Dispatchers.IO) { db.companionDao().getById(companionId) }
        if (c == null) {
            Toast.makeText(this@CompanionAiSettingsActivity, "角色不存在", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val props = AiPropertyOverride.resolve(c.aiTemperature, c.aiThinkingMode)
        aiTemperature = props.temperature
        aiThinkingMode = props.thinkingMode
        providerId = c.boundProviderId
        earProviderId = c.earProviderId
        // 眼睛 / 手掌只保留开关语义：落库的 -1 表示关闭，其余一律按开启处理。
        eyeEnabled = ModalityToggle.isEnabled(c.eyeProviderId)
        handEnabled = ModalityToggle.isEnabled(c.handProviderId)
        mouthProviderId = c.mouthProviderId
        mouthVoice = PersonaSettings.mouthVoiceOf(c.personalityJson)
        summaryThinking = ChatSummarySettings.thinkingOf(c.personalityJson)

        binding.aiTempSlider.value = aiTemperature.toFloat()
        binding.aiTempValue.text = "%.2f".format(aiTemperature)
        binding.aiThinkingGroup.isChecked = aiThinkingMode == 2
        binding.eyeEnabledSwitch.isChecked = eyeEnabled
        binding.handEnabledSwitch.isChecked = handEnabled
        binding.summaryThinkingSwitch.isChecked = summaryThinking
        buildProviderChips()
        buildModalityChips()
        renderMouthVoiceChips()
        loadRelayVoicesIfNeeded()
        loading = false
    }

    // ---- 落库 ----
    /**
     * 只更新本角色的 AI 字段与两个 personalityJson 键，串行写避免并发互相覆盖。
     * 用 JSON 对象合并而不是整份重编：性格、关系、提示词增强等字段原样保留。
     */
    private suspend fun save() {
        if (loading) return
        writeLock.withLock {
            val current = withContext(Dispatchers.IO) { db.companionDao().getById(companionId) }
                ?: return@withLock
            val updatedJson = mergePersonalityFields(
                current.personalityJson,
                ChatSummarySettings.JSON_KEY_THINKING to JsonPrimitive(summaryThinking),
                PersonaSettings.KEY_MOUTH_VOICE to JsonPrimitive(mouthVoice.trim()),
            )
            val savedTemp = aiTemperature.coerceIn(0.0, OpenAiCompatibleClient.MAX_TEMPERATURE)
            val savedEye = ModalityToggle.providerId(eyeEnabled)
            val savedHand = ModalityToggle.providerId(handEnabled)
            val changed = updatedJson != current.personalityJson ||
                current.boundProviderId != providerId ||
                current.earProviderId != earProviderId ||
                current.eyeProviderId != savedEye ||
                current.handProviderId != savedHand ||
                current.mouthProviderId != mouthProviderId ||
                current.aiTemperature != savedTemp ||
                current.aiThinkingMode != aiThinkingMode
            if (!changed) return@withLock
            val updated = current.copy(
                personalityJson = updatedJson,
                boundProviderId = providerId,
                earProviderId = earProviderId,
                eyeProviderId = savedEye,
                handProviderId = savedHand,
                mouthProviderId = mouthProviderId,
                aiOverrideEnabled = false,
                aiTemperature = savedTemp,
                aiThinkingMode = aiThinkingMode,
                aiFileParsingOverride = -1,
                updatedAt = System.currentTimeMillis(),
            )
            runCatching {
                withContext(Dispatchers.IO) { db.companionDao().upsert(updated) }
            }.onFailure {
                Toast.makeText(
                    applicationContext,
                    "伙伴能力设置保存失败：${it.message}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /** 合并 personalityJson 的指定键，坏 JSON 按空对象起头，不抛异常打断编辑。 */
    private fun mergePersonalityFields(
        raw: String,
        vararg fields: Pair<String, JsonPrimitive>,
    ): String {
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: JsonObject(emptyMap())
        val merged = LinkedHashMap(obj)
        fields.forEach { (key, value) -> merged[key] = value }
        return JsonObject(merged).toString()
    }

    // ---- 大脑与感官芯片 ----
    /** 构建大脑服务单选芯片；裁剪包不展示没有运行库的本机大模型选项。 */
    private fun buildProviderChips() {
        binding.providerGroup.removeAllViews()
        val visibleProviders = if (NativeFeatures.hasLocalLlm()) {
            providers
        } else {
            providers.filter { it.protocol != com.rabbitc.hanbao.core.local.LocalLlmProtocol.PROTOCOL }
        }
        val names = listOf("默认") + visibleProviders.map { it.name }
        val ids = listOf(0L) + visibleProviders.map { it.id }
        names.forEachIndexed { index, name ->
            val chip = newChip(binding.providerGroup, name)
            chip.isChecked = ids[index] == providerId
            chip.setOnClickListener {
                for (i in 0 until binding.providerGroup.childCount) {
                    (binding.providerGroup.getChildAt(i) as? Chip)?.isChecked =
                        binding.providerGroup.getChildAt(i) === chip
                }
                providerId = ids[index]
                if (mouthProviderId == AiServiceResolver.INHERIT_BRAIN) {
                    renderMouthVoiceChips(resetIfUnavailable = true)
                    loadRelayVoicesIfNeeded()
                }
                autoSave.trigger()
            }
            binding.providerGroup.addView(chip)
        }
    }

    /**
     * 构建耳朵 / 嘴巴两组服务选择芯片。
     * 眼睛和手掌在本页是开关，跟随大脑或不使用，因此不铺芯片；
     * 已选中的服务即使后来关掉能力也保留选项，避免静默丢配置。
     */
    private fun buildModalityChips() {
        val hasOnnx = NativeFeatures.hasOnnx()
        // 耳朵的 -1 是不指定在线识别、优先用已下载的本地 SenseVoice，所以标本地；
        // 嘴巴的 -1 是 Android 系统默认合成，仍标系统，两者不能共用同一个文案。
        val earNoneLabel = if (hasOnnx) "本地" else "不使用"
        val mouthNoneLabel = if (hasOnnx) "系统" else "不使用"
        buildModalityChipGroup(
            group = binding.earProviderGroup,
            current = earProviderId,
            capable = { it.supportsSpeechRecognition },
            noneLabel = earNoneLabel,
            noneFirst = true,
        ) { earProviderId = it }
        buildModalityChipGroup(
            group = binding.mouthProviderGroup,
            current = mouthProviderId,
            capable = { it.supportsSpeechSynthesis },
            noneLabel = mouthNoneLabel,
            noneFirst = true,
            includeLocal = hasOnnx,
        ) {
            mouthProviderId = it
            renderMouthVoiceChips(resetIfUnavailable = true)
            loadRelayVoicesIfNeeded()
        }
    }

    /**
     * 铺一组感官服务单选芯片；点击即更新状态并触发自动保存。
     * 手动维护单选，不用 ChipGroup 的 checkedStateListener，避免回填程序化 isChecked 误触发保存。
     */
    private fun buildModalityChipGroup(
        group: ChipGroup,
        current: Long,
        capable: (AiProviderEntity) -> Boolean,
        noneLabel: String = "不使用",
        noneFirst: Boolean = false,
        includeLocal: Boolean = false,
        onPick: (Long) -> Unit,
    ) {
        group.removeAllViews()
        val defaults = buildList {
            if (noneFirst) {
                add(noneLabel to AiServiceResolver.DISABLED)
                if (includeLocal) add("本地" to AiServiceResolver.LOCAL_TTS)
                add("和大脑一致" to AiServiceResolver.INHERIT_BRAIN)
            } else {
                add("和大脑一致" to AiServiceResolver.INHERIT_BRAIN)
                if (includeLocal) add("本地" to AiServiceResolver.LOCAL_TTS)
                add(noneLabel to AiServiceResolver.DISABLED)
            }
        }
        val options = defaults + providers.filter { capable(it) || it.id == current }.map { it.name to it.id }
        options.forEach { (label, id) ->
            val chip = newChip(group, label)
            chip.isChecked = id == current
            chip.setOnClickListener {
                for (i in 0 until group.childCount) {
                    (group.getChildAt(i) as? Chip)?.isChecked = group.getChildAt(i) === chip
                }
                onPick(id)
                autoSave.trigger()
            }
            group.addView(chip)
        }
    }

    /** 用统一的 item_chip_qq 样式建一颗芯片并分配 id。 */
    private fun newChip(group: ChipGroup, text: String): Chip {
        val chip = layoutInflater.inflate(R.layout.item_chip_qq, group, false) as Chip
        chip.id = View.generateViewId()
        chip.text = text
        return chip
    }

    /** 当前嘴巴实际对应的服务：默认跟随大脑（角色绑定服务或全局默认），系统 / 本地 / 无服务返回 null。 */
    private fun mouthProviderForUi(): AiProviderEntity? {
        val targetId = when (mouthProviderId) {
            AiServiceResolver.DISABLED, AiServiceResolver.LOCAL_TTS -> return null
            AiServiceResolver.INHERIT_BRAIN ->
                if (providerId > 0) providerId else providers.firstOrNull { it.isDefault }?.id ?: return null
            else -> mouthProviderId
        }
        return providers.firstOrNull { it.id == targetId }
    }

    // ---- 嘴巴音色 ----
    /**
     * 按角色当前嘴巴服务铺音色标签。
     * 本地铺 Kokoro 中文音色芯片；在线铺目录音色并在末尾固定自定义项；
     * 中转站的音色由 /relay/audio/models 异步回填。
     *
     * @param resetIfUnavailable 服务商切换后旧音色不再适用时，重置为新服务的默认音色
     */
    private fun renderMouthVoiceChips(resetIfUnavailable: Boolean = false) {
        val local = mouthProviderId == AiServiceResolver.LOCAL_TTS
        val provider = if (local) null else mouthProviderForUi()
        val enabled = local || (provider != null && provider.supportsSpeechSynthesis)
        binding.mouthVoiceLabel.isVisible = enabled
        binding.mouthVoiceGroup.isVisible = enabled
        binding.mouthVoiceHint.isVisible = local && !KokoroModel.isReady(this)
        if (!enabled) {
            binding.mouthVoiceInput.isVisible = false
            return
        }
        val options: List<Pair<String, String>> = if (local) {
            KokoroVoices.VOICES.map { it.id to it.label }
        } else if (provider != null && isRelayProvider(provider)) {
            relayVoiceOptions
        } else {
            ProviderCatalog.ttsVoicesFor(provider!!.name, provider.baseUrl).map { it.id to it.label }
        }
        val allowCustom = !local
        val desired = mouthVoice.trim()
        if ((resetIfUnavailable || local) && desired.isNotEmpty() && options.none { it.first == desired }) {
            mouthVoice = ""
        }
        val current = mouthVoice.trim()
        val matched = options.firstOrNull { it.first == current }
        binding.mouthVoiceGroup.removeAllViews()

        val voiceChips = options.map { (id, label) ->
            val chip = newChip(binding.mouthVoiceGroup, label)
            chip.setOnClickListener {
                selectSingleMouthVoiceChip(chip)
                mouthVoiceCustom = false
                mouthVoice = id
                syncMouthVoiceVisibility()
                if (!loading) autoSave.trigger()
            }
            binding.mouthVoiceGroup.addView(chip)
            id to chip
        }
        var customChip: Chip? = null
        if (allowCustom) {
            val chip = newChip(binding.mouthVoiceGroup, "自定义")
            chip.setOnClickListener {
                selectSingleMouthVoiceChip(chip)
                mouthVoiceCustom = true
                syncMouthVoiceVisibility()
                if (binding.mouthVoiceInput.text.toString().isBlank()) {
                    binding.mouthVoiceInput.setText(mouthVoice)
                }
                if (!loading) autoSave.trigger()
                binding.mouthVoiceInput.requestFocus()
            }
            binding.mouthVoiceGroup.addView(chip)
            customChip = chip
        }

        val useCustom = allowCustom && (
            (current.isNotEmpty() && matched == null) ||
                (options.isEmpty() && current.isEmpty())
            )
        mouthVoiceCustom = useCustom
        if (useCustom && customChip != null) {
            selectSingleMouthVoiceChip(customChip)
            mouthVoice = current
            if (binding.mouthVoiceInput.text.toString() != current) {
                binding.mouthVoiceInput.setText(current)
            }
        } else {
            val targetId = matched?.first
                ?: if (local) KokoroVoices.DEFAULT_ID else options.firstOrNull()?.first
            if (targetId == null) {
                syncMouthVoiceVisibility()
                return
            }
            val chip = voiceChips.first { it.first == targetId }.second
            selectSingleMouthVoiceChip(chip)
            mouthVoice = targetId
            if (binding.mouthVoiceInput.text.isNotEmpty()) binding.mouthVoiceInput.setText("")
        }
        syncMouthVoiceVisibility()
    }

    /** 服务是否按中转站处理：显式选中转站模式，或地址已被自动检测为憨包中转站。 */
    private fun isRelayProvider(provider: AiProviderEntity): Boolean =
        provider.protocol == ProviderPresets.RELAY_PROTOCOL || RelayDetector.isRelay(provider.baseUrl)

    /**
     * 嘴巴选中转站时，异步拉取电脑端的音色清单并重铺芯片。
     * 显式中转站模式直接拉清单；其它地址先自动探测 /relay/status，确认是憨包中转站后再拉；
     * 复用端点 Bearer token，拉取失败或清单为空时保留自定义输入，不打断角色编辑。
     */
    private fun loadRelayVoicesIfNeeded() {
        val provider = mouthProviderForUi() ?: return
        if (!provider.supportsSpeechSynthesis) return
        val key = "${provider.id}:${provider.baseUrl}"
        if (relayVoicesKey == key && isRelayProvider(provider)) return
        lifecycleScope.launch {
            val endpoint = withContext(Dispatchers.IO) {
                AiServiceResolver(db).resolveByProviderId(provider.id)
            } ?: return@launch
            if (!endpoint.relay && !RelayDetector.detect(endpoint)) return@launch
            val models = RelayAudioCatalog.fetch(endpoint) ?: return@launch
            if (!isActive) return@launch
            relayVoicesKey = key
            relayVoiceOptions = models.ttsVoices.map { it.id to it.label }
            renderMouthVoiceChips()
        }
    }

    /** 嘴巴选系统或服务不支持语音合成时隐藏整块音色设置；本地模型未下载时显示提示行。 */
    private fun syncMouthVoiceVisibility() {
        val local = mouthProviderId == AiServiceResolver.LOCAL_TTS
        val provider = if (local) null else mouthProviderForUi()
        val enabled = local || (provider != null && provider.supportsSpeechSynthesis)
        binding.mouthVoiceLabel.isVisible = enabled
        binding.mouthVoiceGroup.isVisible = enabled
        binding.mouthVoiceHint.isVisible = local && !KokoroModel.isReady(this)
        binding.mouthVoiceInput.isVisible = enabled && mouthVoiceCustom
    }

    /** 手动维护音色芯片单选，避免程序化回填触发 ChipGroup 监听。 */
    private fun selectSingleMouthVoiceChip(target: Chip) {
        for (i in 0 until binding.mouthVoiceGroup.childCount) {
            (binding.mouthVoiceGroup.getChildAt(i) as? Chip)?.isChecked =
                binding.mouthVoiceGroup.getChildAt(i) === target
        }
    }
}
