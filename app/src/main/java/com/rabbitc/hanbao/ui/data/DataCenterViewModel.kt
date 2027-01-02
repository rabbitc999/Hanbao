package com.rabbitc.hanbao.ui.data

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rabbitc.hanbao.core.backup.BackupEnvelope
import com.rabbitc.hanbao.core.backup.BackupException
import com.rabbitc.hanbao.core.backup.BackupManager
import com.rabbitc.hanbao.core.backup.PcBackupClient
import com.rabbitc.hanbao.core.backup.ImportPreview
import com.rabbitc.hanbao.core.backup.ImportStrategy
import com.rabbitc.hanbao.core.companion.CustomTraitCatalog
import com.rabbitc.hanbao.core.companion.CustomTraitsStore
import com.rabbitc.hanbao.core.data.ProviderPresets
import com.rabbitc.hanbao.core.data.db.AiProviderEntity
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.security.AndroidApiKeyVault
import com.rabbitc.hanbao.ui.DbViewModelFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 数据中心业务逻辑：加密导出、导入预览与三种导入策略。 */
class DataCenterViewModel(private val db: AppDatabase, private val context: Context) : ViewModel() {

    // ---- 状态与任务作用域 ----
    private val manager get() = BackupManager(db)
    private val vault = AndroidApiKeyVault()

    /**
     * UiState 类。
     */
    data class UiState(
        val busy: Boolean = false,
        val message: String = "",
        val isError: Boolean = false,
    )

    val ui = MutableStateFlow(UiState())

    /** 供 UI 层启动异步任务。 */
    fun launch(block: suspend () -> Unit) {
        viewModelScope.launch {
            ui.value = ui.value.copy(busy = true)
            try {
                block()
            } finally {
                ui.value = ui.value.copy(busy = false)
            }
        }
    }

    /**
     * ImportState 类。
     */
    data class ImportState(
        val envelope: BackupEnvelope? = null,
        val preview: ImportPreview? = null,
    )

    val importState = MutableStateFlow(ImportState())

    // ---- 加密导出 ----
    /**
     * collectAndEncrypt相关处理。
     *
     * @param password password
     * @param target 目标
     * @return String 类型结果
     */
    suspend fun collectAndEncrypt(password: String, target: Uri): String =
        withContext(Dispatchers.IO) {
            val traits = CustomTraitsStore.load(context)
            val envelope = manager.collectEnvelope(traits)
            context.contentResolver.openOutputStream(target)?.use { out ->
                val bytes = manager.writeEncrypted(envelope, password, out)
                return@withContext "导出成功：${envelope.companions.size} 个角色，${envelope.messages.size} 条消息（${bytes / 1024} KB）"
            } ?: throw BackupException("无法写入目标文件")
        }

    // ---- 解密预览 ----
    /**
     * 读取预览。
     *
     * @param source source
     * @param password password
     * @param context 上下文
     * @return ImportPreview 类型结果
     */
    suspend fun readPreview(source: Uri, password: String, context: Context): ImportPreview = withContext(Dispatchers.IO) {
        val envelope = context.contentResolver.openInputStream(source)?.use { manager.readEncrypted(it, password) }
            ?: throw BackupException("无法读取文件")
        val preview = manager.preview(envelope)
        importState.value = ImportState(envelope, preview)
        preview
    }

    /**
     * 中转站备份用的自动加密整包临时文件（format 2）：全量导出但不需要备份密码，
     * 内容和本地导出完全一致（不含 AI 配置）。电脑端只经手密文，也不需要密码。
     */
    suspend fun exportAutoToFile(): File = withContext(Dispatchers.IO) {
        // 电脑端服务按 .bak 后缀识别备份，内部临时文件与手动导出保持一致。
        val file = File(context.cacheDir, "pc_backup_${System.currentTimeMillis()}.bak")
        val traits = CustomTraitsStore.load(context)
        file.outputStream().use { out ->
            manager.writeAutoEncrypted(manager.collectEnvelope(traits), out)
        }
        file
    }

    /** 判断从中转站加载的备份文件是否为自动加密格式（format 2），旧版密码备份仍走密码弹窗。 */
    suspend fun isAutoBackupFile(file: File): Boolean = withContext(Dispatchers.IO) {
        file.inputStream().use { manager.isAutoFormat(it) }
    }

    /** 从中转站加载：自动加密备份直接解密预览，不再询问备份密码。 */
    suspend fun readPreviewAutoFromFile(file: File): ImportPreview = withContext(Dispatchers.IO) {
        val envelope = file.inputStream().use { manager.readEncrypted(it, "") }
        val preview = manager.preview(envelope)
        importState.value = ImportState(envelope, preview)
        preview
    }

    /** 从中转站加载（旧版密码加密备份）：走同一条解密 / 预览 / 导入链路。 */
    suspend fun readPreviewFromFile(file: File, password: String): ImportPreview = withContext(Dispatchers.IO) {
        val envelope = file.inputStream().use { manager.readEncrypted(it, password) }
        val preview = manager.preview(envelope)
        importState.value = ImportState(envelope, preview)
        preview
    }

    // ---- 中转站备份：从已添加的憨包中转站服务取地址与 API KEY ----
    /** 可供中转站备份选择的憨包中转站服务（protocol = RELAY），按创建顺序返回。 */
    suspend fun relayServices(): List<AiProviderEntity> = withContext(Dispatchers.IO) {
        db.aiProviderDao().getAll().filter { it.protocol == ProviderPresets.RELAY_PROTOCOL }
    }

    /** 解密所选服务的 API KEY：只在内存里交给备份客户端，不落盘也不打日志。 */
    suspend fun decryptKey(provider: AiProviderEntity): String? = withContext(Dispatchers.IO) {
        val ref = provider.apiKeyRef
        if (ref.isBlank()) return@withContext null
        vault.decrypt(ref)?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** 从中转站服务的 Base URL 自动发现备份端口；老版本 CLI 不支持时返回 null，由调用方回落默认端口。 */
    suspend fun discoverBackupPort(baseUrl: String): Int? = withContext(Dispatchers.IO) {
        PcBackupClient.discoverBackupPort(baseUrl)
    }

    // ---- 执行导入与工厂 ----
    /**
     * run导入相关处理。
     *
     * @param strategy strategy
     */
    suspend fun runImport(strategy: ImportStrategy) {
        val envelope = importState.value.envelope ?: throw BackupException("没有待导入的备份")
        manager.import(envelope, strategy)
        // 自定义性格标签目录存在 SharedPreferences，导入层拿不到 Context，由这里补上。
        if (envelope.customTraits.traits.isNotEmpty()) {
            val merged = if (strategy == ImportStrategy.MERGE) {
                val local = CustomTraitsStore.load(context).traits
                val localLabels = local.map { it.label }.toSet()
                CustomTraitCatalog(
                    local + envelope.customTraits.traits.filterNot { it.label in localLabels },
                )
            } else envelope.customTraits
            CustomTraitsStore.save(context, merged)
        }
        importState.value = ImportState()
    }

    companion object {
        /**
         * 构造 ViewModelProvider.Factory。
         * 统一封装依赖注入入口。
         *
         * @param context 上下文
         */
        fun factory(context: Context) = DbViewModelFactory(context) {
            DataCenterViewModel(it, context.applicationContext)
        }
    }
}
