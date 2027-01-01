package com.rabbitc.hanbao.core.plugin

import android.content.Context
import android.net.Uri
import com.rabbitc.hanbao.lua.jni.LuaState
import com.rabbitc.hanbao.core.data.db.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * 从 SAF 选中的 zip 导入插件到 `filesDir/plugins/<id>/`。
 *
 * 解压前做两项校验：条目不能逃逸目标目录；manifest 必须存在且 id 合法。
 * id 与系统内置插件冲突时一律禁止导入；与已安装用户插件冲突时返回 [ImportResult.Conflict]
 * 交由 UI 询问是否覆盖，确认后以 overwrite=true 重入。
 */
object PluginInstaller {

    // ---- 导入结果与冲突判定 ----
    /** 导入结果：成功 / 用户插件 id 冲突待确认 / 失败。 */
    sealed interface ImportResult {
        /** 导入成功，[message] 为可展示的提示。 */
        data class Installed(val message: String) : ImportResult
        /** 与本机已有用户插件 id 冲突，需用户确认是否覆盖。 */
        data class Conflict(val id: String, val name: String) : ImportResult
        /** 导入失败及原因。 */
        data class Failed(val message: String) : ImportResult

        /** 供 Toast 直接展示的提示文案。 */
        fun displayText(): String = when (this) {
            is Installed -> message
            is Conflict -> "已存在同名插件 $name（$id），需要确认是否覆盖"
            is Failed -> message
        }
    }

    /**
     * 导入冲突判定（纯函数，便于单测）：
     * 系统内置插件 id 永远禁止导入；已安装用户插件 id 在未确认覆盖时提示冲突。
     */
    internal fun importConflict(
        id: String,
        builtinIds: Set<String>,
        installedDirs: Set<String>,
        overwrite: Boolean = false,
    ): String? = when {
        id in builtinIds -> "系统已内置该插件（$id），禁止导入"
        id in installedDirs && !overwrite -> "已存在同名插件（$id），请确认是否覆盖"
        else -> null
    }

    // ---- 入口源码预编译 ----
    /**
     * 导入期把入口源码即时编译成字节码。
     *
     * 只处理 `.lua` 入口（已是 `.luac` 视为用户自带字节码，原样保留）。编译用一个短命
     * LuaState——编译只解析源码、不执行插件逻辑，无需注入公共库或注册 host_*。
     * 任何异常都降级返回 null 保留源码：字节码加速是优化，不该让一个语法特殊的插件装不上。
     * 模块文件刻意不动：它们经 `host_read_asset` 的 UTF-8 文本通道读取，装二进制会损坏。
     */
    private fun compileEntry(root: File, manifest: PluginManifest): String? {
        val entry = manifest.entry
        if (!entry.endsWith(".lua")) return null
        val source = File(root, entry)
        if (!source.isFile) return null
        return runCatching {
            val bytecode = LuaState().use { lua ->
                lua.compile(source.readText(Charsets.UTF_8), "=$entry")
            }
            val outName = entry.removeSuffix(".lua") + ".luac"
            val out = File(root, outName)
            FileOutputStream(out).use { it.write(bytecode) }
            source.delete()
            outName
        }.onFailure { runCatching { File(root, entry.removeSuffix(".lua") + ".luac").delete() } }
            .getOrNull()
    }

    // ---- zip 导入主流程 ----
    /**
     * 导入。
     * @param context 上下文
     * @param uri 输入参数 uri
     * @param overwrite 用户插件同 id 时是否已获用户确认覆盖；系统内置插件不受此参数影响
     */
    suspend fun import(
        context: Context,
        uri: Uri,
        overwrite: Boolean = false,
    ): ImportResult = withContext(Dispatchers.IO) {
        var cache: File? = null
        var temp: File? = null
        try {
            cache = File(context.cacheDir, "plugin-import-${System.currentTimeMillis()}.zip")
            context.contentResolver.openInputStream(uri)!!.use { input ->
                FileOutputStream(cache!!).use { output -> input.copyTo(output) }
            }
            val root = File(context.filesDir, "plugins")
            root.mkdirs()
            temp = File(root, ".import-${System.currentTimeMillis()}")
            temp!!.mkdirs()
            ZipInputStream(cache!!.inputStream()).use { zip ->
                var entry: ZipEntry?
                while (zip.nextEntry.also { entry = it } != null) {
                    val name = entry!!.name
                    if (name.startsWith("/") || name.contains("..") || name.contains("\\")) {
                        throw IllegalArgumentException("zip 含非法路径: $name")
                    }
                    val target = File(temp, name)
                    if (entry!!.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { zip.copyTo(it) }
                    }
                    zip.closeEntry()
                }
            }
            val manifestFile = PluginManifest.findFile(temp!!)
                ?: run {
                    // 兼容 zip 外层多包了一层目录
                    temp!!.listFiles()?.filter { it.isDirectory }
                        ?.mapNotNull { PluginManifest.findFile(it) }
                        ?.firstOrNull()
                }
                ?: throw IllegalArgumentException("zip 里找不到 manifest.toml / manifest.json")
            val manifest = PluginManifest.load(manifestFile)
            require(manifest.id.matches(Regex("[a-zA-Z0-9._-]+"))) { "插件 id 非法" }
            val id = manifest.id
            val builtinIds = context.assets.list("plugins")?.toSet().orEmpty()
            val installedDirs = root.listFiles { it.isDirectory && !it.name.startsWith(".") }
                ?.map { it.name }?.toSet().orEmpty()
            val conflict = importConflict(id, builtinIds, installedDirs, overwrite)
            if (conflict != null) {
                if (id in builtinIds) return@withContext ImportResult.Failed("导入失败：$conflict")
                return@withContext ImportResult.Conflict(id, manifest.name)
            }
            val sourceRoot = manifestFile.parentFile!!
            // 导入期即时编译：把入口 .lua 编成 .luac，运行时直接装载字节码，省去首次解析。
            // 只编入口、不编 require 的模块——模块走 host_read_asset 文本通道，二进制会损坏。
            val compiledEntry = compileEntry(sourceRoot, manifest)
            val finalManifest = if (compiledEntry != null) {
                PluginManifest.updateEntry(manifestFile, compiledEntry)
                manifest.copy(entry = compiledEntry)
            } else manifest
            val dest = File(root, id)
            if (dest.exists()) dest.deleteRecursively()
            require(sourceRoot.renameTo(dest)) { "安装失败：无法移动目录" }
            // 把开关状态登记进 plugin_state（默认关，用户自己去列表开）
            AppDatabase.get(context).pluginStateDao().put(
                PluginStateEntity(id, false, finalManifest.version)
            )
            ImportResult.Installed("已导入 ${finalManifest.name}（默认关闭）")
        } catch (t: Throwable) {
            ImportResult.Failed("导入失败：${t.message}")
        } finally {
            runCatching { cache?.delete() }
            runCatching { temp?.deleteRecursively() }
        }
    }
}
