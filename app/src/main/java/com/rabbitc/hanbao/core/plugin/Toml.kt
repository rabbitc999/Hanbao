package com.rabbitc.hanbao.core.plugin

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * TOML 子集解析器：把插件的 `manifest.toml` 转成 JSON，供既有反序列化链路复用。
 *
 * 为什么只做子集而不引第三方库：Android 端离线构建没有可用的 TOML 依赖；插件清单只用到
 * 键值、数组、行内表、嵌套表与 `[[array.of.tables]]` 这些 TOML 1.0 基础语法，自解析可以避免
 * 引入新依赖，同时把两端（CLI 用 `toml` crate、构建用 Python `tomllib`）的字段口径锁死。
 *
 * 支持：# 注释、[table] / [[array-of-tables]]、点分键、基本/字面字符串（含三引号多行与
 * \n / \t / \uXXXX 转义）、布尔、整数、浮点数、行内数组与行内表。不支持日期时间与异形表，
 * 插件清单与文案表均不需要。
 */
object Toml {
    // ---- TOML 主解析入口 ----
    /** 把 TOML 文本解析为等价 JSON 字符串（键顺序保留，中文不转义）。 */
    fun toJson(text: String): String {
        val root = LinkedHashMap<String, Any?>()
        var current: MutableMap<String, Any?> = root
        var pos = 0
        while (pos < text.length) {
            pos = skipBlank(text, pos, stopAtNewline = true)
            if (pos >= text.length) break
            when (text[pos]) {
                '#', '\n', '\r' -> pos = skipToEol(text, pos)
                '[' -> {
                    val arrayTable = text.startsWith("[[", pos)
                    val closeChar = if (arrayTable) "]]" else "]"
                    val end = text.indexOf(closeChar, pos + if (arrayTable) 2 else 1)
                    require(end >= 0) { "TOML 表头未闭合（位置 $pos）" }
                    val name = text.substring(pos + if (arrayTable) 2 else 1, end)
                    val path = name.split('.').map { it.trim().trim('"', '\'') }
                    require(path.all { it.isNotBlank() }) { "TOML 表头路径非法：$name" }
                    current = root.navigateTable(path, arrayTable)
                    pos = skipToEol(text, end + closeChar.length)
                }
                else -> {
                    val keyResult = parseKey(text, pos)
                    pos = skipInline(text, keyResult.second)
                    require(pos < text.length && text[pos] == '=') { "TOML 行缺少等号（位置 $pos）" }
                    val valueResult = parseValue(text, pos + 1)
                    pos = skipToEol(text, valueResult.second)
                    val keys = keyResult.first
                    var node = current
                    for (k in 0 until keys.lastIndex) {
                        val child = node[keys[k]]
                        require(child == null || child is MutableMap<*, *>) { "TOML 键冲突：${keys[k]}" }
                        if (child == null) node[keys[k]] = LinkedHashMap<String, Any?>()
                        @Suppress("UNCHECKED_CAST")
                        node = node[keys[k]] as MutableMap<String, Any?>
                    }
                    node[keys.last()] = valueResult.first
                }
            }
        }
        return JSON.encodeToString(toElement(root))
    }

    private val JSON = Json { encodeDefaults = true }

    // ---- 空白与行尾跳过 ----
    /** 跳过空白与注释；[stopAtNewline] 为 true 时停在换行前，便于逐行解析。 */
    private fun skipBlank(text: String, from: Int, stopAtNewline: Boolean): Int {
        var i = from
        while (i < text.length) {
            val c = text[i]
            if (c == ' ' || c == '\t') {
                i++
            } else if (c == '#') {
                while (i < text.length && text[i] != '\n') i++
            } else if (c == '\n' || c == '\r') {
                if (stopAtNewline) break
                i++
            } else {
                break
            }
        }
        return i
    }

    /** 跳过行内的空格与制表符，用于等号两侧与键路径中的空白。 */
    private fun skipInline(text: String, from: Int): Int {
        var i = from
        while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
        return i
    }

    /** 跳到下一行开头，用于消费行尾注释与换行。 */
    private fun skipToEol(text: String, from: Int): Int {
        var i = from
        while (i < text.length && text[i] != '\n') i++
        return if (i < text.length) i + 1 else i
    }

    // ---- 键与值解析 ----
    /** 解析键路径：裸键（字母数字/-/_）或引号键，支持点分。 */
    private fun parseKey(text: String, from: Int): Pair<List<String>, Int> {
        var i = skipInline(text, from)
        val parts = mutableListOf<String>()
        while (true) {
            val c = text.getOrNull(i)
            if (c == '"' || c == '\'') {
                val (value, next) = parseString(text, i)
                parts += value as String
                i = next
            } else {
                val start = i
                while (i < text.length && text[i] != '.' && text[i] != '=' &&
                    text[i] != ' ' && text[i] != '\t' && text[i] != '\n' && text[i] != '\r'
                ) i++
                require(i > start) { "TOML 键为空（位置 $start）" }
                parts += text.substring(start, i)
            }
            i = skipInline(text, i)
            if (text.getOrNull(i) == '.') {
                i = skipInline(text, i + 1)
            } else {
                break
            }
        }
        return parts to i
    }

    /** 解析值：字符串 / 布尔 / 数字 / 行内数组 / 行内表 / 裸串容错。 */
    private fun parseValue(text: String, from: Int): Pair<Any?, Int> {
        val i = skipInline(text, from)
        return when (text.getOrNull(i)) {
            '"', '\'' -> parseString(text, i)
            '[' -> parseArray(text, i)
            '{' -> parseInlineTable(text, i)
            else -> {
                var end = i
                while (end < text.length && text[end] != '\n' && text[end] != '\r' &&
                    text[end] != '#' && text[end] != ',' && text[end] != ']' && text[end] != '}'
                ) end++
                val raw = text.substring(i, end).trim()
                val value = when (raw) {
                    "true" -> true
                    "false" -> false
                    else -> raw.toLongOrNull() ?: raw.toDoubleOrNull() ?: raw
                }
                value to end
            }
        }
    }

    // ---- 字符串解析 ----
    /** 解析基本/字面字符串，含三引号多行与转义。 */
    private fun parseString(text: String, from: Int): Pair<Any?, Int> {
        val quote = text[from]
        val triple = text.startsWith(quote.toString().repeat(3), from)
        val delim = quote.toString().repeat(if (triple) 3 else 1)
        var i = from + delim.length
        if (triple && text.getOrNull(i) == '\n') i++
        if (triple && text.startsWith("\r\n", i)) i += 2
        val out = StringBuilder()
        while (i < text.length) {
            if (text.startsWith(delim, i)) return out.toString() to i + delim.length
            val c = text[i]
            if (quote == '"' && c == '\\') {
                val e = text.getOrNull(i + 1) ?: break
                when (e) {
                    'b' -> out.append('\b')
                    't' -> out.append('\t')
                    'n' -> out.append('\n')
                    'f' -> out.append('\u000C')
                    'r' -> out.append('\r')
                    '"' -> out.append('"')
                    '\\' -> out.append('\\')
                    'u' -> {
                        val hex = text.substring(i + 2, minOf(i + 6, text.length))
                        val code = hex.toIntOrNull(16)
                        if (code != null) out.appendCodePoint(code) else out.append(e)
                        i += 6
                        continue
                    }
                    'U' -> {
                        val hex = text.substring(i + 2, minOf(i + 10, text.length))
                        val code = hex.toIntOrNull(16)
                        if (code != null) out.appendCodePoint(code) else out.append(e)
                        i += 10
                        continue
                    }
                    '\n', '\r' -> if (triple) {
                        i = skipBlank(text, i + 1, stopAtNewline = false)
                        continue
                    } else out.append(e)
                    else -> out.append(e)
                }
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        throw IllegalArgumentException("TOML 字符串未闭合（位置 $from）")
    }

    // ---- 数组与行内表 ----
    /** 解析行内数组 `[...]`。 */
    private fun parseArray(text: String, from: Int): Pair<MutableList<Any?>, Int> {
        var i = from + 1
        val out = mutableListOf<Any?>()
        while (true) {
            i = skipBlank(text, i, stopAtNewline = false)
            if (i >= text.length) throw IllegalArgumentException("TOML 数组未闭合")
            if (text[i] == ']') return out to i + 1
            val (value, next) = parseValue(text, i)
            out += value
            i = skipBlank(text, next, stopAtNewline = false)
            if (text.getOrNull(i) == ',') i++
        }
    }

    /** 解析行内表 `{...}`。 */
    private fun parseInlineTable(text: String, from: Int): Pair<MutableMap<String, Any?>, Int> {
        var i = from + 1
        val out = LinkedHashMap<String, Any?>()
        while (true) {
            i = skipBlank(text, i, stopAtNewline = false)
            if (i >= text.length) throw IllegalArgumentException("TOML 行内表未闭合")
            if (text[i] == '}') return out to i + 1
            val (keys, afterKey) = parseKey(text, i)
            i = skipInline(text, afterKey)
            require(text.getOrNull(i) == '=') { "TOML 行内表缺少等号" }
            val (value, next) = parseValue(text, i + 1)
            var node: MutableMap<String, Any?> = out
            for (k in 0 until keys.lastIndex) {
                @Suppress("UNCHECKED_CAST")
                node = (node[keys[k]] as? MutableMap<String, Any?>)
                    ?: LinkedHashMap<String, Any?>().also { node[keys[k]] = it }
            }
            node[keys.last()] = value
            i = skipBlank(text, next, stopAtNewline = false)
            if (text.getOrNull(i) == ',') i++
        }
    }

    // ---- 表路径定位与 JSON 转换 ----
    /** 沿表路径定位；`[[array]]` 在数组末尾追加一个新对象并返回。 */
    private fun MutableMap<String, Any?>.navigateTable(path: List<String>, arrayTable: Boolean): MutableMap<String, Any?> {
        var map: MutableMap<String, Any?> = this
        for (idx in path.indices) {
            val key = path[idx]
            val last = idx == path.lastIndex
            if (last && arrayTable) {
                @Suppress("UNCHECKED_CAST")
                val arr = (map[key] as? MutableList<Any?>)
                    ?: mutableListOf<Any?>().also { map[key] = it }
                val entry = LinkedHashMap<String, Any?>()
                arr.add(entry)
                return entry
            }
            val existing = map[key]
            if (existing is MutableList<*>) {
                @Suppress("UNCHECKED_CAST")
                val tail = (existing as MutableList<Any?>).lastOrNull() as? MutableMap<String, Any?>
                    ?: throw IllegalArgumentException("TOML 数组表为空：$key")
                map = tail
            } else if (existing is MutableMap<*, *>) {
                @Suppress("UNCHECKED_CAST")
                map = existing as MutableMap<String, Any?>
            } else {
                val child = LinkedHashMap<String, Any?>()
                map[key] = child
                map = child
            }
        }
        return map
    }

    /** 把内部 Map/List 结构转成 kotlinx.serialization 的 JsonElement。 */
    private fun toElement(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Map<*, *> -> buildJsonObject {
            value.forEach { (k, v) -> put(k.toString(), toElement(v)) }
        }
        is List<*> -> buildJsonArray { value.forEach { add(toElement(it)) } }
        else -> JsonPrimitive(value.toString())
    }
}
