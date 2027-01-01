package com.rabbitc.hanbao.core.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 模型文件下载与校验的共用工具，供本地语音识别与本地语音合成两个下载器复用。
 *
 * 每个文件先写同目录下的 `.part`，按服务端是否支持 Range 决定续传或从头重写；
 * 下载完成后校验字节数，配置了 SHA-256 时再整文件校验，通过才原子改名成正式文件。
 * 同一实例同一时刻只跑一个文件的下载，[cancel] 会取消正在进行的请求。
 */
internal class ModelFileDownloader {

    // ---- 网络与取消 ----
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var activeCall: Call? = null

    /** 取消进行中的下载请求；已落盘的 .part 保留，下次继续断点续传。 */
    fun cancel() {
        activeCall?.cancel()
    }

    // ---- 下载入口 ----
    /**
     * 依次尝试候选地址下载单个文件。
     *
     * @param urls 候选下载地址，按顺序尝试，失败换下一个镜像
     * @param target 正式文件路径
     * @param expectedBytes 期望字节数
     * @param expectedSha256 期望 SHA-256；传 null 时只校验字节数
     * @param resume 是否允许从已有 .part 断点续传
     * @param onProgress 当前文件已落盘的字节数
     */
    suspend fun fetch(
        urls: List<String>,
        target: File,
        expectedBytes: Long,
        expectedSha256: String?,
        resume: Boolean,
        onProgress: (Long) -> Unit,
    ) {
        var lastError: Throwable? = null
        for (url in urls) {
            try {
                fetchFrom(url, target, expectedBytes, expectedSha256, resume, onProgress)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: ModelDownloadException("下载失败，请稍后重试")
    }

    /** 从单个地址下载；失败抛给上层换下一个镜像，已写入的 .part 保留给下一镜像续传。 */
    private suspend fun fetchFrom(
        url: String,
        target: File,
        expectedBytes: Long,
        expectedSha256: String?,
        resume: Boolean,
        onProgress: (Long) -> Unit,
    ) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory) parent.mkdirs()
        val part = File(parent, target.name + ".part")
        var offset = if (resume && part.isFile) part.length() else 0L
        if (offset > expectedBytes) {
            part.delete()
            offset = 0L
        }
        if (offset == expectedBytes && resume && part.isFile) {
            commit(part, target, expectedBytes, expectedSha256)
            onProgress(expectedBytes)
            return
        }
        val request = Request.Builder()
            .url(url)
            .apply { if (resume && offset > 0L) header("Range", "bytes=$offset-") }
            .build()
        val call = client.newCall(request)
        activeCall = call
        try {
            call.execute().use { response ->
                if (response.code == 416) {
                    // 断点越界：清掉旧 part，下次点击从头再来
                    part.delete()
                    throw ModelDownloadException("断点已失效，请重新下载")
                }
                if (!response.isSuccessful) {
                    throw ModelDownloadException("下载服务暂时不可用（HTTP ${response.code}），请稍后重试")
                }
                val append = resume && offset > 0L && response.code == 206
                if (!append) offset = 0L
                val body = response.body ?: throw ModelDownloadException("下载失败，请稍后重试")
                var written = offset
                FileOutputStream(part, append).use { out ->
                    val input = body.byteStream()
                    val buf = ByteArray(BUFFER_BYTES)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                        onProgress(written.coerceAtMost(expectedBytes))
                    }
                }
                if (written != expectedBytes) {
                    throw ModelDownloadException("下载中断，请检查网络后重试")
                }
            }
        } finally {
            if (activeCall === call) activeCall = null
        }
        commit(part, target, expectedBytes, expectedSha256)
    }

    /** 校验并通过后把 .part 改名为正式文件；校验失败删掉 .part 防止下次拿坏文件续传。 */
    private fun commit(part: File, target: File, expectedBytes: Long, expectedSha256: String?) {
        val sizeOk = part.length() == expectedBytes
        val hashOk = expectedSha256 == null || sha256Hex(part).equals(expectedSha256, ignoreCase = true)
        if (!sizeOk || !hashOk) {
            part.delete()
            throw ModelDownloadException("模型文件校验失败，请重新下载")
        }
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
    }

}

/** 分块计算文件 SHA-256，不把整文件读进内存。 */
internal fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(BUFFER_BYTES)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
    }
    return digest.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
}

/** 下载失败时给用户看的原因，与网络异常区分开径直展示。 */
internal class ModelDownloadException(message: String) : IOException(message)

private const val BUFFER_BYTES = 64 * 1024
