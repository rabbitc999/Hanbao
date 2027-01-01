package com.rabbitc.hanbao.core.prompt.template

/**
 * 提示词模板的加载入口。
 *
 * 提示词模板的唯一真相源在仓库根目录 `prompt/`；构建前由 `tools/sync_prompts.py`
 * （Gradle 的 `syncPrompts` 任务）同步到 `src/main/assets/prompts/`，随 APK 作为资产打包。
 * APK 运行时由 [com.rabbitc.hanbao.CompanionApp] 在启动时注入 AssetManager 读取器，
 * 从 `assets/prompts/` 下的模板文件读；本地 JVM 单测没有 Android 环境，回落到 classpath
 * （Gradle 已把同一份 assets 挂进 test 资源）读同名模板。两条路径读的是同一份文件。
 */
object PromptTemplates {

    // ---- 引擎与加载器状态 ----
    private val engine = TemplateEngine { name -> load(name) }
    private val cache = HashMap<String, String>()

    /** Android 资产读取器：参数是资产内路径（如 prompts/xxx.tmpl），读不到返回 null。 */
    @Volatile
    private var assetLoader: ((String) -> String?)? = null

    // ---- 对外入口 ----
    /**
     * 注入 Android 资产读取器；[com.rabbitc.hanbao.CompanionApp] 启动时调用一次。
     * 注入后清掉缓存，避免旧加载路径的内容残留在进程里。
     *
     * @param loader 按资产路径返回 UTF-8 文本的读取器
     */
    fun installAssetLoader(loader: (String) -> String?) {
        assetLoader = loader
        synchronized(cache) { cache.clear() }
    }

    /** 按模板名渲染；[model] 见 [TemplateEngine.render]。 */
    fun render(name: String, model: Map<String, Any?>): String = engine.render(name, model)

    /** 取一段模板原文（给不想走渲染的兼容入口用）。 */
    fun snippet(name: String): String = load(name)

    // ---- 模板读取与回退 ----
    /**
     * 加载。
     * @param name 名称
     */
    private fun load(name: String): String = synchronized(cache) {
        cache.getOrPut(name) {
            val assetPath = "prompts/$name.tmpl"
            val text = assetLoader?.invoke(assetPath) ?: loadFromClasspath(name)
                ?: error("缺少提示词模板：$assetPath")
            // 统一成 LF：Windows 检出（core.autocrlf）可能带 CRLF，
            // 渲染结果就会被 CRLF 污染，与 RuntimeTimeContext.HEADER 等按 \n 断言的常量不一致。
            text.replace("\r\n", "\n")
        }
    }

    /**
     * 本地 JVM 单测的回退读取：优先按 `prompts/xxx.tmpl` 找，找不到再按资源根直接找。
     * Gradle 把 `src/main/assets/prompts` 挂成 test 资源根，所以文件名在 classpath 根部。
     */
    private fun loadFromClasspath(name: String): String? {
        val loader = PromptTemplates::class.java.classLoader ?: return null
        val candidates = listOf("prompts/$name.tmpl", "$name.tmpl")
        for (path in candidates) {
            loader.getResourceAsStream(path)?.use { stream ->
                return stream.readBytes().toString(Charsets.UTF_8)
            }
        }
        return null
    }
}
