package com.rabbitc.hanbao.core.prompt.template

import org.junit.Assert.assertEquals
import org.junit.Test

/** 模板引擎纯逻辑：变量渲染、分支真值、循环元数据、包含与注释的处理。 */
class TemplateEngineTest {

    /**
     * 用内存模板表渲染主模板，便于直接断言变量、分支与包含结果。
     *
     * @param template 主模板正文
     * @param model 渲染用的数据模型
     * @param snippets 按名称提供的被包含模板
     */
    private fun render(
        template: String,
        model: Map<String, Any?>,
        snippets: Map<String, String> = emptyMap(),
    ): String = TemplateEngine { name ->
        if (name == "main") template else snippets[name] ?: error("缺少模板：$name")
    }.render("main", model)

    @Test
    fun `variables render and missing values become empty`() {
        val text = render(
            "hi {{ user.name }} {{ missing.path }}!",
            mapOf("user" to mapOf("name" to "糖糖")),
        )
        assertEquals("hi 糖糖 !", text)
    }

    @Test
    fun `if else uses truthiness`() {
        val template = "{% if a %}A{% else %}B{% endif %}{% if b %}B{% endif %}"
        assertEquals("AB", render(template, mapOf("a" to true, "b" to "x")))
        assertEquals("B", render(template, mapOf("a" to "", "b" to emptyList<Any>())))
        assertEquals("A", render(template, mapOf("a" to listOf(1), "b" to 0)))
    }

    @Test
    fun `for loop exposes loop metadata and item fields`() {
        val template =
            "{% for m in list %}{{ loop_index }}:{{ m.k }}:{{ m.v }}{% if loop_last %}!{% endif %};{% endfor %}"
        val model = mapOf(
            "list" to listOf(
                mapOf("k" to "a", "v" to 1),
                mapOf("k" to "b", "v" to 2),
            ),
        )
        assertEquals("0:a:1;1:b:2!;", render(template, model))
    }

    @Test
    fun `include and comments`() {
        val text = render(
            "{# 这段注释不会输出 #}{% include \"snippet\" %}",
            emptyMap(),
            mapOf("snippet" to "included"),
        )
        assertEquals("included", text)
    }

    @Test
    fun `nested include can use the same model`() {
        val text = render(
            "{% include \"outer\" %}",
            mapOf("name" to "小雪"),
            mapOf("outer" to "hi {{ name }} {% include \"inner\" %}", "inner" to "!"),
        )
        assertEquals("hi 小雪 !", text)
    }
}
