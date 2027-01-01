package com.rabbitc.hanbao.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/** 本地 Kokoro 语音合成模型的文件清单与就绪判断回归。 */
class KokoroModelTest {

    @Test
    fun `manifest has sixteen files with exact total bytes`() {
        assertEquals(16, KokoroModel.FILES.size)
        assertEquals(159_613_450L, KokoroModel.TOTAL_BYTES)
        assertEquals(KokoroModel.TOTAL_BYTES, KokoroModel.FILES.sumOf { it.bytes })
        assertEquals(16, KokoroModel.FILES.map { it.path }.toSet().size)
    }

    @Test
    fun `only model weights and voices carry sha256`() {
        val hashed = KokoroModel.FILES.filter { it.sha256 != null }
        assertEquals(listOf(KokoroModel.VOICES_NAME, KokoroModel.MODEL_NAME), hashed.map { it.path })
        for (spec in hashed) {
            assertEquals(64, spec.sha256!!.length)
            assertTrue(spec.sha256!!.all { it in "0123456789abcdef" })
        }
    }

    @Test
    fun `download urls prefer mirror then origin`() {
        val spec = KokoroModel.FILES.last()
        val urls = KokoroModel.urlsFor(spec)
        assertEquals(2, urls.size)
        assertTrue(urls[0].startsWith("https://hf-mirror.com/"))
        assertTrue(urls[1].startsWith("https://huggingface.co/"))
        assertTrue(urls.all { it.endsWith("/" + spec.path) })
    }

    @Test
    fun `isReady requires every file with exact size`() {
        val root = Files.createTempDirectory("kokoro-model-test").toFile()
        try {
            assertFalse(KokoroModel.isReady(root))

            // 逐个建文件，缺少任意一个都不能算就绪
            for (spec in KokoroModel.FILES) {
                val file = File(root, spec.path)
                file.parentFile?.mkdirs()
                RandomAccessFile(file, "rw").use { it.setLength(spec.bytes) }
                if (spec != KokoroModel.FILES.last()) {
                    assertFalse("缺文件时不应就绪：" + spec.path, KokoroModel.isReady(root))
                }
            }
            assertTrue(KokoroModel.isReady(root))

            // 字节数对不上也不算就绪
            val smallest = File(root, KokoroModel.FILES.first().path)
            RandomAccessFile(smallest, "rw").use { it.setLength(KokoroModel.FILES.first().bytes - 1) }
            assertFalse(KokoroModel.isReady(root))
        } finally {
            root.deleteRecursively()
        }
    }
}
