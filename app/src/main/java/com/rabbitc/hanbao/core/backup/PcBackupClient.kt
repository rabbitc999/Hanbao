package com.rabbitc.hanbao.core.backup

import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 中转站备份（备份到中转站 / 从中转站加载备份）的局域网客户端。电脑端即中转站服务端。
 *
 * 电脑端是 CLI 的 `hanbao-cli --sync` 服务（HanbaoCli 的 backup.rs）；协议是一行文本头 + 原始字节，
 * 而不是 JSON 帧——备份文件可能有几百 MB，不能整个塞进一帧。
 *
 * 手机上只发/收已经由 [BackupManager] 自动加密好的 `.bak`（format 2）：
 * 不需要备份密码，密码不上网，中转站端也不需要备份密码或数据库密码、不需要理解聊天数据。
 * 备份地址主机与分发的 API KEY（`sk-hb-...`）取自手机端选中的憨包中转站服务：
 * 上传头为 `UPLOAD\t<KEY>\t<大小>\t<文件名>`、下载头为 `DOWNLOAD\t<KEY>`，
 * 中转站按 KEY 落到独立目录，不同 KEY 互不可见；空 KEY 走旧协议读写公共备份目录。
 */
object PcBackupClient {

    // ---- 协议参数与结果 ----
    /** 与 Rust 服务默认端口保持一致。 */
    const val DEFAULT_PORT = 28302
    /** 分发 API KEY 前缀，与 HanbaoCli 的 apikeys.rs 一致。 */
    private const val API_KEY_PREFIX = "sk-hb-"
    private const val MAX_API_KEY_CHARS = 256
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val IO_TIMEOUT_MS = 120_000
    private const val MAX_STATUS_CHARS = 8_192
    private const val MAX_FILE_BYTES = 4L * 1024 * 1024 * 1024
    /** 列表最多接收的条数，与中转站服务端上限一致。 */
    private const val MAX_LIST_ENTRIES = 500

    /** 局域网备份操作的结果：是否成功、提示文案以及下载得到的临时文件。 */
    data class Result(
        val ok: Boolean,
        val message: String,
        val fileName: String = "",
        /** 下载成功时指向手机上的临时文件；上传成功时为 null。 */
        val file: File? = null,
    )

    /** 中转站上的一份备份文件信息。 */
    data class BackupEntry(
        val name: String,
        val size: Long,
        val modifiedEpochSecs: Long,
    )

    /** 读取中转站备份列表的结果。 */
    data class ListResult(
        val ok: Boolean,
        val message: String = "",
        val entries: List<BackupEntry> = emptyList(),
    )

    // ---- 上传与下载 ----
    /** 备份端口发现超时：局域网很快，失败就回落默认端口，不拖慢界面。 */
    private const val DISCOVERY_TIMEOUT_MS = 3_000L
    private val discoveryClient = OkHttpClient.Builder()
        .connectTimeout(DISCOVERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(DISCOVERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * 从憨包中转站服务的 Base URL 自动发现备份 TCP 端口：
     * 请求 `{root}/relay/backup` 取 `data.port`（免 Bearer，只回开关与端口，不含密钥）。
     * 老版本 CLI 没有该接口或网络异常时返回 null，调用方回落 [DEFAULT_PORT]。
     */
    fun discoverBackupPort(baseUrl: String): Int? {
        val root = com.rabbitc.hanbao.core.ai.ProviderCapabilityBridge.relayRoot(baseUrl) ?: return null
        val request = Request.Builder().url("$root/relay/backup").get().build()
        return runCatching {
            discoveryClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null
                parseBackupPort(resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    /** 纯解析 `/relay/backup` 响应里的 `data.port`，范围 1..65535，便于单测。 */
    fun parseBackupPort(raw: String): Int? = runCatching {
        val data = json.parseToJsonElement(raw).jsonObject["data"]?.jsonObject ?: return null
        data["port"]?.jsonPrimitive?.intOrNull?.takeIf { it in 1..65535 }
    }.getOrNull()

    /**
     * 从憨包中转站服务的 Base URL 中取备份主机名（不含端口）；
     * 没写协议头的地址按 `http://` 解析，地址为空或解析不出主机时返回 null。
     * 纯函数，供手机端不再手填电脑地址后从所选服务推导主机，便于单测。
     */
    fun hostOf(baseUrl: String): String? {
        val raw = baseUrl.trim()
        if (raw.isEmpty()) return null
        val withScheme = if (raw.contains("://")) raw else "http://$raw"
        return runCatching {
            java.net.URI(withScheme).host
                ?.trim()
                ?.removeSurrounding("[", "]")
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /**
     * 读取中转站上该作用域（API KEY）下的备份列表，按修改时间倒序。
     * 与上传/下载共用同一行协议：发送 `LIST` 或 `LIST\t<KEY>`，服务端回首行 `OK\t<数量>`，
     * 随后每行 `文件名\t字节数\t修改时间Unix秒`。异常收敛成 `ok=false`。
     */
    fun list(
        host: String,
        port: Int,
        apiKey: String = "",
        timeoutMs: Int = IO_TIMEOUT_MS,
    ): ListResult {
        if (host.isBlank()) return ListResult(false, "缺少中转站地址")
        if (port !in 1..65535) return ListResult(false, "端口不对")
        val key = normalizeApiKey(apiKey) ?: return ListResult(false, API_KEY_INVALID_MESSAGE)
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host.trim(), port), CONNECT_TIMEOUT_MS)
                socket.soTimeout = timeoutMs
                val out = BufferedOutputStream(socket.getOutputStream(), BUFFER_SIZE)
                val command = if (key.isEmpty()) "LIST\n" else "LIST\t$key\n"
                out.write(command.toByteArray(Charsets.UTF_8))
                out.flush()

                val input = socket.getInputStream()
                val header = readLine(input)
                if (!header.startsWith("OK\t")) {
                    throw IOException(header.removePrefix("ERR\t").ifBlank { "中转站没有返回备份列表" })
                }
                val count = header.removePrefix("OK\t").trim().toIntOrNull()
                    ?: throw IOException("中转站返回的备份数量不可用")
                if (count < 0 || count > MAX_LIST_ENTRIES) {
                    throw IOException("中转站返回的备份数量超出范围")
                }
                val entries = ArrayList<BackupEntry>(count)
                repeat(count) {
                    val parts = readLine(input).split('\t')
                    val name = parts.getOrNull(0).orEmpty()
                    if (name.isNotBlank()) {
                        entries += BackupEntry(
                            name = name,
                            size = parts.getOrNull(1)?.toLongOrNull() ?: 0L,
                            modifiedEpochSecs = parts.getOrNull(2)?.toLongOrNull() ?: 0L,
                        )
                    }
                }
                ListResult(true, "", entries)
            }
        }.getOrElse { ListResult(false, "从中转站读取备份列表失败：${friendly(it)}") }
    }

    /**
     * 上传一份自动加密的备份。
     *
     * `apiKey` 为空时走旧协议（公共目录）；携带分发 KEY 时按 KEY 独立存储，不同 KEY 互不可见。
     * 成功时 [Result.fileName] 是中转站实际保存的文件名（可能因重名加了序号）。
     * 网络/IO 异常收敛成 `ok=false`，UI 只负责展示 [Result.message]。
     */
    fun upload(
        host: String,
        port: Int,
        file: File,
        apiKey: String = "",
        timeoutMs: Int = IO_TIMEOUT_MS,
    ): Result {
        if (host.isBlank()) return Result(false, "缺少中转站地址")
        if (port !in 1..65535) return Result(false, "端口不对")
        if (!file.isFile) return Result(false, "备份文件不存在")
        if (file.length() <= 0L) return Result(false, "备份文件是空的")
        if (file.length() > MAX_FILE_BYTES) return Result(false, "备份文件超过 4 GB")
        val key = normalizeApiKey(apiKey) ?: return Result(false, API_KEY_INVALID_MESSAGE)

        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host.trim(), port), CONNECT_TIMEOUT_MS)
                socket.soTimeout = timeoutMs

                val out = BufferedOutputStream(socket.getOutputStream(), BUFFER_SIZE)
                val name = safeUploadName(file.name)
                val header = if (key.isEmpty()) {
                    "UPLOAD\t${file.length()}\t$name\n"
                } else {
                    "UPLOAD\t$key\t${file.length()}\t$name\n"
                }
                out.write(header.toByteArray(Charsets.UTF_8))
                file.inputStream().use { input -> input.copyTo(out, BUFFER_SIZE) }
                out.flush()

                val status = readLine(socket.getInputStream())
                if (status.startsWith("OK\t")) {
                    Result(true, "已备份到中转站", status.removePrefix("OK\t").ifBlank { name })
                } else {
                    throw IOException(status.removePrefix("ERR\t").ifBlank { "中转站返回了未知结果" })
                }
            }
        }.getOrElse { Result(false, "备份到中转站失败：${friendly(it)}") }
    }

    /**
     * 下载中转站上的一份 `.bak`。
     *
     * `apiKey` 为空时读公共目录；携带分发 KEY 时只读该 KEY 的独立目录。
     * `fileName` 为空时取最新一份，非空时只下载该作用域里指定文件名的备份（需要携带 API KEY）。
     * 先写 `.part`，完整收到后再改名，避免把半截文件交给解密器。
     */
    fun download(
        host: String,
        port: Int,
        destination: File,
        apiKey: String = "",
        fileName: String = "",
        timeoutMs: Int = IO_TIMEOUT_MS,
    ): Result {
        if (host.isBlank()) return Result(false, "缺少中转站地址")
        if (port !in 1..65535) return Result(false, "端口不对")
        val key = normalizeApiKey(apiKey) ?: return Result(false, API_KEY_INVALID_MESSAGE)
        val wanted = normalizeFileName(fileName) ?: return Result(false, FILE_NAME_INVALID_MESSAGE)
        if (wanted.isNotEmpty() && key.isEmpty()) return Result(false, "指定备份文件需要携带 API KEY")

        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host.trim(), port), CONNECT_TIMEOUT_MS)
                socket.soTimeout = timeoutMs

                val out = BufferedOutputStream(socket.getOutputStream(), BUFFER_SIZE)
                val command = when {
                    wanted.isEmpty() && key.isEmpty() -> "DOWNLOAD\n"
                    wanted.isEmpty() -> "DOWNLOAD\t$key\n"
                    else -> "DOWNLOAD\t$key\t$wanted\n"
                }
                out.write(command.toByteArray(Charsets.UTF_8))
                out.flush()

                val header = readLine(socket.getInputStream())
                if (!header.startsWith("OK\t")) {
                    throw IOException(header.removePrefix("ERR\t").ifBlank { "中转站没有可加载的备份" })
                }
                val parts = header.split('\t')
                val size = parts.getOrNull(1)?.toLongOrNull()
                    ?: throw IOException("中转站返回的文件大小不可用")
                if (size <= 0L || size > MAX_FILE_BYTES) {
                    throw IOException("备份文件大小超出范围")
                }
                val name = parts.getOrNull(2).orEmpty().ifBlank { "backup.bak" }
                val target = destination
                target.parentFile?.mkdirs()
                val part = File(target.path + ".part")
                part.delete()

                try {
                    part.outputStream().use { output ->
                        copyExactly(socket.getInputStream(), output, size)
                    }
                    if (part.length() != size) throw IOException("备份文件不完整")
                    if (target.exists()) target.delete()
                    if (!part.renameTo(target)) throw IOException("无法保存到手机缓存")
                    Result(true, "已从中转站加载", safeDownloadName(name), target)
                } catch (e: Exception) {
                    part.delete()
                    throw e
                }
            }
        }.getOrElse { Result(false, "从中转站加载失败：${friendly(it)}") }
    }

    // ---- 字节流与文件名处理 ----
    /**
     * 按字节数精确复制。
     * @param input 输入
     * @param output 输出
     * @param size 输入参数 size
     */
    private fun copyExactly(input: InputStream, output: java.io.OutputStream, size: Long) {
        val buffer = ByteArray(BUFFER_SIZE)
        var remaining = size
        while (remaining > 0) {
            val want = minOf(buffer.size.toLong(), remaining).toInt()
            val read = input.read(buffer, 0, want)
            if (read < 0) throw IOException("中转站提前断开了连接")
            if (read == 0) continue
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    /** 按字节读到换行；不能用 BufferedReader，否则会把后面的文件内容一起读走。 */
    private fun readLine(input: InputStream): String {
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() < MAX_STATUS_CHARS) {
            val value = input.read()
            if (value < 0) throw IOException("中转站提前断开了连接")
            if (value == '\n'.code) return bytes.toString("UTF-8")
            if (value != '\r'.code) bytes.write(value)
        }
        throw IOException("中转站返回的响应过长")
    }

    /**
     * 生成安全的上传文件名。
     * @param raw 原始输入
     */
    private fun safeUploadName(raw: String): String {
        val cleaned = raw.map { ch ->
            if (ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-') ch else '_'
        }.joinToString("")
        val name = cleaned.ifBlank { "backup.bak" }
        return if (name.endsWith(".bak", ignoreCase = true)) name else "$name.bak"
    }

    /**
     * 生成安全的下载文件名。
     * @param raw 原始输入
     */
    private fun safeDownloadName(raw: String): String {
        val name = File(raw).name.map { ch ->
            if (ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-') ch else '_'
        }.joinToString("")
        return name.ifBlank { "backup.bak" }
    }

    // ---- 协议头参数校验 ----
    /**
     * 规范化请求头里的 API KEY：空表示走公共备份目录；
     * 非空必须以 sk-hb- 开头且不含空白/控制字符/制表符，避免破坏行协议。
     */
    private fun normalizeApiKey(raw: String): String? {
        val key = raw.trim()
        if (key.isEmpty()) return ""
        if (!key.startsWith(API_KEY_PREFIX) || key.length > MAX_API_KEY_CHARS) return null
        if (key.any { it.isWhitespace() || it.isISOControl() }) return null
        return key
    }

    private const val API_KEY_INVALID_MESSAGE = "所选服务的 API KEY 无效"

    /** 下载指定备份时校验文件名：空串表示取最新；非空只允许字母数字与 `._-` 且以 `.bak` 结尾。 */
    private fun normalizeFileName(raw: String): String? {
        val name = raw.trim()
        if (name.isEmpty()) return ""
        if (name.length > 200 || name.contains("..")) return null
        val validChars = name.all { ch ->
            (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') ||
                ch == '.' || ch == '_' || ch == '-'
        }
        if (!validChars || !name.endsWith(".bak", ignoreCase = true)) return null
        return name
    }

    private const val FILE_NAME_INVALID_MESSAGE = "备份文件名无效"

    // ---- 错误提示 ----
    /**
     * 生成可读的友好名称。
     * @param error 输入参数 error
     */
    private fun friendly(error: Throwable): String = when (error) {
        is SocketTimeoutException -> "连接中转站超时，检查所选服务地址、端口和防火墙"
        is ConnectException -> "连不上中转站，确认电脑端服务已启动且在同一 Wi-Fi"
        is UnknownHostException -> "找不到这个中转站地址"
        else -> error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    }

    private const val BUFFER_SIZE = 64 * 1024
}
