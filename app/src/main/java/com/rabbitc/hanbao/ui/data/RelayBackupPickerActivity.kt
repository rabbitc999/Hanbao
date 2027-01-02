package com.rabbitc.hanbao.ui.data

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.backup.PcBackupClient
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.security.AndroidApiKeyVault
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.databinding.ActivityRelayBackupPickerBinding
import com.rabbitc.hanbao.databinding.ItemRelayBackupBinding
import com.rabbitc.hanbao.ui.MetroInsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 从憨包中转站加载备份前先选一份：列出所选服务（按 API KEY 隔离目录）里的全部 `.bak`，
 * 按修改时间倒序展示文件名、大小与时间；点一份把文件名回传给数据中心去下载、解密并导入。
 *
 * 所选服务的 API KEY 在这里从 Keystore 引用解密，只随请求头发给中转站，不落盘也不打日志。
 */
class RelayBackupPickerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityRelayBackupPickerBinding
    private val db: AppDatabase by lazy { AppDatabase.get(applicationContext) }
    private val vault = AndroidApiKeyVault()

    /**
     * 初始化页面：设置主题、加载布局、绑定视图并拉取备份列表。
     * 主题必须在 inflate 前套用，否则 ?attr/ 颜色会定型错误。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeStyle.applyTo(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityRelayBackupPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }
        MetroInsets.padHead(binding.headBar)
        binding.btnBack.setOnClickListener { finish() }
        binding.btnRetry.setOnClickListener { loadBackups() }

        val serviceName = intent.getStringExtra(EXTRA_SERVICE_NAME).orEmpty()
        val host = intent.getStringExtra(EXTRA_HOST).orEmpty()
        val port = intent.getIntExtra(EXTRA_PORT, PcBackupClient.DEFAULT_PORT)
        binding.serviceHint.text = if (serviceName.isNotBlank()) {
            "服务：$serviceName（$host:$port）"
        } else {
            "$host:$port"
        }
        loadBackups()
    }

    /** 读取所选服务的 API KEY 并拉取备份列表；加载期间只显示进度条。 */
    private fun loadBackups() {
        val providerId = intent.getLongExtra(EXTRA_PROVIDER_ID, 0L)
        val host = intent.getStringExtra(EXTRA_HOST).orEmpty()
        val port = intent.getIntExtra(EXTRA_PORT, PcBackupClient.DEFAULT_PORT)
        showLoading()
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                val provider = db.aiProviderDao().getById(providerId)
                    ?: return@withContext PcBackupClient.ListResult(false, "找不到所选中转站服务，请返回重选")
                if (provider.apiKeyRef.isBlank()) {
                    return@withContext PcBackupClient.ListResult(false, "所选服务没有填写 API KEY，请先在伙伴能力里补上")
                }
                val key = vault.decrypt(provider.apiKeyRef)?.trim().orEmpty()
                if (key.isEmpty()) {
                    return@withContext PcBackupClient.ListResult(false, "所选服务的 API KEY 解密失败，请到伙伴能力里重填一次")
                }
                PcBackupClient.list(host, port, key)
            }
            if (outcome.ok) {
                if (outcome.entries.isEmpty()) {
                    showState("这个服务在中转站还没有备份", retry = false)
                } else {
                    renderList(outcome.entries)
                }
            } else {
                showState(outcome.message.ifBlank { "读取备份列表失败" }, retry = true)
            }
        }
    }

    /** 按修改时间倒序（服务端已排好）渲染备份卡片，点一份回传文件名并结束本页。 */
    private fun renderList(entries: List<PcBackupClient.BackupEntry>) {
        binding.progressBar.isVisible = false
        binding.stateBox.isVisible = false
        binding.listContainer.removeAllViews()
        binding.listScroll.isVisible = true
        val inflater = LayoutInflater.from(this)
        entries.forEach { entry ->
            val item = ItemRelayBackupBinding.inflate(inflater, binding.listContainer, false)
            item.backupName.text = entry.name
            item.backupMeta.text = "${formatSize(entry.size)} · ${formatTime(entry.modifiedEpochSecs)}"
            item.root.setOnClickListener { pick(entry.name) }
            binding.listContainer.addView(item.root)
        }
    }

    /** 选中一份备份：把文件名回传给数据中心。 */
    private fun pick(fileName: String) {
        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_FILE_NAME, fileName))
        finish()
    }

    /** 显示加载中。 */
    private fun showLoading() {
        binding.progressBar.isVisible = true
        binding.listScroll.isVisible = false
        binding.stateBox.isVisible = false
    }

    /** 显示空列表或出错提示；出错时允许重试。 */
    private fun showState(message: String, retry: Boolean) {
        binding.progressBar.isVisible = false
        binding.listScroll.isVisible = false
        binding.listContainer.removeAllViews()
        binding.stateBox.isVisible = true
        binding.stateText.text = message
        binding.btnRetry.isVisible = retry
    }

    /** 字节数按 KB / MB 取一位小数展示。 */
    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    /** 修改时间 Unix 秒转成本地 `yyyy-MM-dd HH:mm`；缺失时标注时间未知。 */
    private fun formatTime(epochSecs: Long): String {
        if (epochSecs <= 0L) return "时间未知"
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(epochSecs * 1000))
    }

    companion object {
        /** 回传给数据中心的结果键：用户选中的备份文件名。 */
        const val EXTRA_FILE_NAME = "fileName"
        private const val EXTRA_PROVIDER_ID = "providerId"
        private const val EXTRA_SERVICE_NAME = "serviceName"
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PORT = "port"

        /**
         * 构造启动本页的 Intent。
         *
         * @param context 上下文
         * @param providerId 所选憨包中转站服务 id（用于读回加密保存的 API KEY）
         * @param serviceName 所选服务名称（仅用于顶部展示）
         * @param host 由服务 Base URL 推导出的备份主机
         * @param port 备份端口
         * @return Intent 类型结果
         */
        fun intent(
            context: Context,
            providerId: Long,
            serviceName: String,
            host: String,
            port: Int,
        ): Intent = Intent(context, RelayBackupPickerActivity::class.java)
            .putExtra(EXTRA_PROVIDER_ID, providerId)
            .putExtra(EXTRA_SERVICE_NAME, serviceName)
            .putExtra(EXTRA_HOST, host)
            .putExtra(EXTRA_PORT, port)
    }
}
