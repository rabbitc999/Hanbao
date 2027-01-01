package com.rabbitc.hanbao.ui.onboarding

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rabbitc.hanbao.CompanionApp
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.theme.ThemeStyle

/**
 * 旧库数据处置页：数据库版本从 v1 重新起算，旧编号数据库不再兼容，
 * 进入主程序前先让用户确认是否舍弃旧数据。
 *
 * 确认后删掉数据库文件并补跑应用初始化，再进启动页；
 * 取消则直接退出，全程不打开 Room，避免旧版本库找不到迁移路径而崩溃。
 */
class LegacyResetActivity : AppCompatActivity() {

    // ---- 旧库确认流程 ----
    /**
     * 初始化页面：套主题并弹出不可取消的确认框。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeStyle.applyTo(this)
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawableResource(android.R.color.white)
        supportActionBar?.hide()

        val version = intent.getIntExtra(EXTRA_VERSION, -1)
        val detail = if (version > 0) "检测到旧版本数据（v$version）" else "检测到无法识别的旧版本数据"
        MaterialAlertDialogBuilder(this, R.style.Theme_Companion_Dialog)
            .setTitle("需要更新数据格式")
            .setMessage(
                "$detail，新版本的数据结构已从 v1 重新起算，无法继续使用这份旧数据。\n\n" +
                    "是否舍弃旧数据并继续使用？舍弃后原有角色、聊天记录和设置将无法恢复。",
            )
            .setPositiveButton("舍弃旧数据，继续") { _, _ ->
                AppDatabase.deleteDatabaseFiles(this)
                (application as? CompanionApp)?.initializeAfterDatabaseReady()
                startActivity(Intent(this, SplashActivity::class.java))
                finish()
            }
            .setNegativeButton("先不更新，退出") { _, _ ->
                finishAffinity()
            }
            .setCancelable(false)
            .show()
    }

    // ---- 启动参数 ----
    companion object {
        /** 旧库版本号；-1 表示文件存在但读不出版本。 */
        const val EXTRA_VERSION = "legacyDbVersion"
    }
}
