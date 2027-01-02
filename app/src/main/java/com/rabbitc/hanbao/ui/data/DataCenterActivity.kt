package com.rabbitc.hanbao.ui.data

import android.net.Uri
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.widget.Toast
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.activity.viewModels
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.core.backup.ImportStrategy
import com.rabbitc.hanbao.core.backup.PcBackupClient
import com.rabbitc.hanbao.core.data.db.AiProviderEntity
import com.rabbitc.hanbao.databinding.DialogPasswordBinding
import com.rabbitc.hanbao.databinding.ActivityDataCenterBinding
import com.rabbitc.hanbao.ui.MetroInsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 数据中心：固定全量导出为加密 `.bak`，导入前预览并选择合并 / 副本 / 覆盖三种策略。
 */
class DataCenterActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDataCenterBinding

    private val vm: DataCenterViewModel by viewModels { DataCenterViewModel.factory(this) }

    /** 中转站备份端口与所选憨包中转站服务记住上次用的，换 Wi-Fi 后不用重选。 */
    private val pcPrefs by lazy { getSharedPreferences("local_ui", MODE_PRIVATE) }

    /** 可选的憨包中转站服务列表与当前选中的那一个；备份地址与 API KEY 都取自所选服务。 */
    private var relayServices: List<AiProviderEntity> = emptyList()
    private var selectedService: AiProviderEntity? = null

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        vm.launch {
            try {
                val message = vm.collectAndEncrypt(
                    binding.passwordInput.text.toString(),
                    uri,
                )
                // 成功只弹一次 Toast，不占页面上方的提示位；失败仍留给红色错误行。
                Toast.makeText(this@DataCenterActivity, message, Toast.LENGTH_LONG).show()
                vm.ui.value = DataCenterViewModel.UiState()
            } catch (e: Exception) {
                vm.ui.value = DataCenterViewModel.UiState(message = "导出失败：${e.message}", isError = true)
            }
        }
    }

    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) askPassword(uri)
    }

    /** 解密预览页只回传策略；信封仍在 DataCenterViewModel 里，导入继续由数据中心执行。 */
    private val previewLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) {
            resetImport()
            return@registerForActivityResult
        }
        val strategy = runCatching {
            ImportStrategy.valueOf(result.data?.getStringExtra(BackupPreviewActivity.EXTRA_STRATEGY).orEmpty())
        }.getOrNull()
        if (strategy == null) {
            resetImport()
            vm.ui.value = DataCenterViewModel.UiState(message = "导入策略无效，已取消", isError = true)
        } else {
            runImport(strategy)
        }
    }

    /** 中转站备份选择页回传选中的文件名；取消则什么都不做。 */
    private val backupPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val fileName = result.data?.getStringExtra(RelayBackupPickerActivity.EXTRA_FILE_NAME).orEmpty()
        if (fileName.isBlank()) return@registerForActivityResult
        loadBackupFromRelay(fileName)
    }

    /**
     * 初始化页面：设置主题、加载布局、绑定视图与监听器。
     * 主题必须在 inflate 前套用，否则 ?attr/ 颜色会定型错误。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        // 先套配色再 super.onCreate()：布局一 inflate，?attr/ 就定型了
        ThemeStyle.applyTo(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        binding = ActivityDataCenterBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            // 本地导出密码与中转站备份端口都在本页表单里，底部要同时避让导航栏与输入法。
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            v.setPadding(bars.left, 0, bars.right, maxOf(bars.bottom, ime))
            insets
        }
        MetroInsets.padHead(binding.headBar)
        binding.btnBack.setOnClickListener { finish() }

        binding.btnExport.setOnClickListener { launchExport() }
        binding.btnChooseFile.setOnClickListener { importLauncher.launch(arrayOf("*/*")) }
        binding.passwordInput.doAfterTextChanged {
            binding.btnExport.isEnabled = (it?.length ?: 0) >= 6
        }

        // 旧版本手填的电脑地址已废弃，地址改由所选憨包中转站服务的 Base URL 推导
        pcPrefs.edit().remove(KEY_PC_HOST_LEGACY).apply()
        binding.pcPortInput.setText(
            pcPrefs.getInt(KEY_PC_PORT, PcBackupClient.DEFAULT_PORT).toString(),
        )
        binding.pcPortInput.doAfterTextChanged { renderPcService() }
        binding.btnChoosePcService.setOnClickListener { chooseRelayService() }
        binding.btnBackupToPc.setOnClickListener { backupToPc() }
        binding.btnLoadFromPc.setOnClickListener { loadFromPc() }

        observe()
    }

    /**
     * 从别的页面回来时重新读取憨包中转站服务，刚添加或改名改地址的服务能立刻选到。
     */
    override fun onResume() {
        super.onResume()
        refreshRelayServices()
    }

    /**
     * 重新读取憨包中转站服务并恢复上次选择：服务被删除时清掉选择；
     * 只有一个憨包中转站服务且从未选过时自动选中它，少点一次。
     */
    private fun refreshRelayServices() {
        lifecycleScope.launch {
            val services = vm.relayServices()
            relayServices = services
            val savedId = pcPrefs.getLong(KEY_PC_SERVICE_ID, 0L)
            val saved = services.firstOrNull { it.id == savedId }
            val fallback = if (saved == null && savedId == 0L && services.size == 1) services.first() else null
            val chosen = saved ?: fallback
            if (chosen != null && chosen.id != savedId) {
                pcPrefs.edit().putLong(KEY_PC_SERVICE_ID, chosen.id).apply()
            }
            if (chosen == null && savedId != 0L) {
                pcPrefs.edit().remove(KEY_PC_SERVICE_ID).apply()
            }
            selectedService = chosen
            renderPcService()
        }
    }

    /** 刷新所选服务的展示文案：显示服务名与由 Base URL 推导出的备份地址。 */
    private fun renderPcService() {
        val service = selectedService
        if (service == null) {
            binding.pcServiceValue.text = if (relayServices.isEmpty()) {
                "还没有憨包中转站服务，请先到伙伴能力里添加"
            } else {
                "未选择，点下方按钮选择憨包中转站服务"
            }
            return
        }
        val host = PcBackupClient.hostOf(service.baseUrl)
        val port = binding.pcPortInput.text?.toString()?.trim().orEmpty()
        binding.pcServiceValue.text = if (host == null) {
            "已选：${service.name}（Base URL 无效，请先在伙伴能力里修改）"
        } else {
            "已选：${service.name}（备份地址 $host:$port）"
        }
    }

    /**
     * 订阅 LiveData/StateFlow 的变化以刷新界面。
     */
    private fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    vm.ui.collect { state ->
                        binding.busyBar.isVisible = state.busy
                        binding.btnExport.isEnabled = !state.busy && binding.passwordInput.text.length >= 6
                        // 状态提示统一用 Toast，不再占页面顶部的位置；弹完就清空，避免重放
                        if (state.message.isNotEmpty()) {
                            Toast.makeText(
                                this@DataCenterActivity,
                                state.message,
                                if (state.isError) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
                            ).show()
                            vm.ui.value = state.copy(message = "")
                        }
                    }
                }
            }
        }
    }

    // ---------- 导出 ----------

    /**
     * 启动导出。
     */
    private fun launchExport() {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        exportLauncher.launch("hanbao_$stamp.bak")
    }

    // ---------- 中转站备份 ----------

    /** 一次中转站备份的目标：主机名取自所选服务的 Base URL，端口沿用端口输入框。 */
    private data class BackupTarget(val host: String, val port: Int)

    /**
     * 校验所选憨包中转站服务与端口，返回备份目标。
     * 地址不再手填：主机取所选服务 Base URL 的主机名，端口默认 28302 可改并按上次记住。
     *
     * @return 校验通过的备份目标；未选服务或填写不对时返回 null 并提示
     */
    private fun backupTarget(): BackupTarget? {
        val service = selectedService
        if (service == null) {
            toast("请先选择憨包中转站服务")
            return null
        }
        val host = PcBackupClient.hostOf(service.baseUrl)
        if (host == null) {
            toast("所选中转站服务的 Base URL 无效，请先在伙伴能力里补上")
            return null
        }
        if (isLocalOnlyHost(host)) {
            toast("所选服务地址是手机本机，请在该服务里填电脑的局域网 IP")
            return null
        }
        val port = binding.pcPortInput.text?.toString()?.trim()?.toIntOrNull()
        if (port == null || port !in 1..65535) {
            toast("端口不对")
            return null
        }
        pcPrefs.edit().putLong(KEY_PC_SERVICE_ID, service.id).putInt(KEY_PC_PORT, port).apply()
        return BackupTarget(host, port)
    }

    /**
     * 取所选服务已加密保存的 API KEY；没填或解密失败时用错误提示说明原因并返回 null。
     *
     * @param service 所选中转站服务
     * @return 明文 API KEY，仅在内存中交给备份客户端
     */
    private suspend fun serviceApiKey(service: AiProviderEntity): String? {
        if (service.apiKeyRef.isBlank()) {
            vm.ui.value = DataCenterViewModel.UiState(
                message = "所选服务没有填写 API KEY，请先在伙伴能力里补上",
                isError = true,
            )
            return null
        }
        val key = vm.decryptKey(service)
        if (key == null) {
            vm.ui.value = DataCenterViewModel.UiState(
                message = "所选服务的 API KEY 解密失败，请到伙伴能力里重填一次",
                isError = true,
            )
            return null
        }
        return key
    }

    /**
     * 选择中转站服务：单选已添加的憨包中转站服务，选定后记住，备份地址和 API KEY 都取自它。
     */
    private fun chooseRelayService() {
        val services = relayServices
        if (services.isEmpty()) {
            toast("还没有憨包中转站服务，请先到伙伴能力里添加")
            return
        }
        val labels = services.map { service ->
            val host = PcBackupClient.hostOf(service.baseUrl)
            if (host == null) "${service.name}（Base URL 无效）" else "${service.name}（$host）"
        }.toTypedArray()
        MaterialAlertDialogBuilder(this, R.style.Theme_Companion_Dialog)
            .setTitle("选择憨包中转站服务")
            .setItems(labels) { _, which ->
                val chosen = services[which]
                selectedService = chosen
                pcPrefs.edit().putLong(KEY_PC_SERVICE_ID, chosen.id).apply()
                renderPcService()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 备份到中转站：直接生成一份全部角色 + 全部会话 / 消息的自动加密临时包（format 2），
     * 再走 TCP 发给选中的憨包中转站服务（地址主机取该服务的 Base URL，API KEY 用该服务保存的那把）。
     * 手机自动加密，不需要备份密码；中转站端也不需要备份密码或数据库密码。
     */
    private fun backupToPc() {
        val service = selectedService
        if (service == null) {
            toast("请先选择憨包中转站服务")
            return
        }
        val target = backupTarget() ?: return
        vm.launch {
            var temp: File? = null
            try {
                val apiKey = serviceApiKey(service) ?: return@launch
                vm.ui.value = vm.ui.value.copy(message = "正在生成全部数据备份…", isError = false)
                val file = vm.exportAutoToFile()
                temp = file
                vm.ui.value = vm.ui.value.copy(message = "正在发送到中转站…", isError = false)
                val result = withContext(Dispatchers.IO) {
                    PcBackupClient.upload(target.host, target.port, file, apiKey)
                }
                if (!result.ok) {
                    vm.ui.value = DataCenterViewModel.UiState(message = result.message, isError = true)
                    return@launch
                }
                Toast.makeText(
                    this@DataCenterActivity,
                    "已备份到中转站：${result.fileName}",
                    Toast.LENGTH_LONG,
                ).show()
                vm.ui.value = DataCenterViewModel.UiState()
            } catch (e: Exception) {
                vm.ui.value = DataCenterViewModel.UiState(
                    message = "备份到中转站失败：${e.message}",
                    isError = true,
                )
            } finally {
                temp?.delete()
            }
        }
    }

    /**
     * 从中转站加载备份：先校验所选服务与端口，再打开备份选择页列出该服务名下的全部备份；
     * 用户选中一份后由 [loadBackupFromRelay] 下载并继续预览 / 导入。
     */
    private fun loadFromPc() {
        val service = selectedService
        if (service == null) {
            toast("请先选择憨包中转站服务")
            return
        }
        val target = backupTarget() ?: return
        backupPickerLauncher.launch(
            RelayBackupPickerActivity.intent(
                this,
                service.id,
                service.name,
                target.host,
                target.port,
            ),
        )
    }

    /**
     * 下载选中的那一份中转站备份：自动加密备份（format 2）直接解密进入预览，
     * 旧版用备份密码加密的备份仍弹密码框兼容。
     *
     * @param fileName 备份选择页回传的备份文件名
     */
    private fun loadBackupFromRelay(fileName: String) {
        val service = selectedService
        if (service == null) {
            toast("请先选择憨包中转站服务")
            return
        }
        val target = backupTarget() ?: return
        vm.launch {
            var temp: File? = null
            try {
                val apiKey = serviceApiKey(service) ?: return@launch
                vm.ui.value = vm.ui.value.copy(message = "正在从中转站加载…", isError = false)
                val destination = File(cacheDir, "pc_load_${System.currentTimeMillis()}.bak")
                temp = destination
                val result = withContext(Dispatchers.IO) {
                    PcBackupClient.download(target.host, target.port, destination, apiKey, fileName)
                }
                if (!result.ok) {
                    vm.ui.value = DataCenterViewModel.UiState(message = result.message, isError = true)
                    return@launch
                }
                val file = result.file ?: destination
                temp = null // 文件交给自动解密或旧版密码弹窗处理，各自负责清理
                vm.ui.value = DataCenterViewModel.UiState()
                Toast.makeText(
                    this@DataCenterActivity,
                    "已从中转站加载：${result.fileName}",
                    Toast.LENGTH_LONG,
                ).show()
                if (vm.isAutoBackupFile(file)) {
                    try {
                        val preview = vm.readPreviewAutoFromFile(file)
                        file.delete()
                        previewLauncher.launch(BackupPreviewActivity.intent(this@DataCenterActivity, preview))
                    } catch (e: Exception) {
                        file.delete()
                        resetImport()
                        vm.ui.value = DataCenterViewModel.UiState(
                            message = "读取失败：${e.message}",
                            isError = true,
                        )
                    }
                } else {
                    askPasswordForFile(file)
                }
            } catch (e: Exception) {
                vm.ui.value = DataCenterViewModel.UiState(
                    message = "从中转站加载失败：${e.message}",
                    isError = true,
                )
            } finally {
                temp?.delete()
            }
        }
    }

    /**
     * 弹出密码输入框，解密旧版用备份密码加密的中转站备份。
     * 新备份已自动加密，无需走这里。
     *
     * @param file file
     */
    private fun askPasswordForFile(file: File) {
        val d = DialogPasswordBinding.inflate(layoutInflater)
        MaterialAlertDialogBuilder(this, R.style.Theme_Companion_Dialog)
            .setTitle("输入备份密码")
            .setView(d.root)
            .setPositiveButton("解密预览") { _, _ ->
                val password = d.passwordInput.text.toString()
                vm.launch {
                    try {
                        val preview = vm.readPreviewFromFile(file, password)
                        file.delete()
                        previewLauncher.launch(BackupPreviewActivity.intent(this@DataCenterActivity, preview))
                    } catch (e: Exception) {
                        file.delete()
                        resetImport()
                        vm.ui.value = DataCenterViewModel.UiState(
                            message = "读取失败：${e.message}",
                            isError = true,
                        )
                    }
                }
            }
            .setNegativeButton("取消") { _, _ -> file.delete() }
            .setOnCancelListener { file.delete() }
            .show()
    }

    /** 回环 / 通配地址只指向手机自己或“所有网卡”，不能作为电脑目标。 */
    private fun isLocalOnlyHost(host: String): Boolean {
        val value = host.trim().lowercase()
        return value == "localhost" || value == "::1" || value == "[::1]" ||
            value == "0.0.0.0" || value.startsWith("127.")
    }

    /**
     * toast相关处理。
     *
     * @param text 文本内容
     */
    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    // ---------- 导入 ----------

    /**
     * 弹出密码输入框，校验后继续导入备份。
     *
     * @param uri 资源 URI
     */
    private fun askPassword(uri: Uri) {
        val d = DialogPasswordBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this, R.style.Theme_Companion_Dialog)
            .setTitle("输入备份密码")
            .setView(d.root)
            .setPositiveButton("解密预览") { _, _ ->
                val password = d.passwordInput.text.toString()
                vm.launch {
                    try {
                        val preview = vm.readPreview(uri, password, this)
                        previewLauncher.launch(BackupPreviewActivity.intent(this@DataCenterActivity, preview))
                    } catch (e: Exception) {
                        resetImport()
                        vm.ui.value = DataCenterViewModel.UiState(message = "读取失败：${e.message}", isError = true)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.show()
    }

    /**
     * run导入相关处理。
     *
     * @param strategy strategy
     */
    private fun runImport(strategy: ImportStrategy) {
        val label = when (strategy) {
            ImportStrategy.MERGE -> "合并数据"
            ImportStrategy.COPY -> "新建副本"
            ImportStrategy.OVERWRITE -> "覆盖全部"
        }
        vm.launch {
            try {
                vm.runImport(strategy)
                Toast.makeText(this@DataCenterActivity, "导入完成（$label）", Toast.LENGTH_LONG).show()
                vm.ui.value = DataCenterViewModel.UiState()
            } catch (e: Exception) {
                vm.ui.value = DataCenterViewModel.UiState(message = "导入失败：${e.message}", isError = true)
            }
        }
    }

    /**
     * 重置导入。
     */
    private fun resetImport() {
        vm.importState.value = DataCenterViewModel.ImportState()
    }

    /**
     * 页面或视图销毁时释放资源、解绑监听。
     * 防止监听器持有引用造成泄漏。
     */
    override fun onDestroy() {
        super.onDestroy()
    }

    companion object {
        /** 旧版本手填电脑地址的偏好键，升级后清掉；地址改由所选憨包中转站服务推导。 */
        private const val KEY_PC_HOST_LEGACY = "pc_backup_host"
        private const val KEY_PC_PORT = "pc_backup_port"
        /** 上次选中的憨包中转站服务 id；0 表示还没选过。 */
        private const val KEY_PC_SERVICE_ID = "pc_backup_service_id"

        /**
         * 构造启动本页的 Intent。
         * 统一入口，避免各处散落 Intent 拼装。
         *
         * @param context 上下文
         * @return Intent 类型结果
         */
        fun intent(context: Context): Intent = Intent(context, DataCenterActivity::class.java)
    }
}
