package com.rabbitc.hanbao.core.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本机大模型档位目录：体积递增、校验锚点与适配分档。 */
class LocalModelCatalogTest {

    @Test
    fun `全档位按体积从小到大且id唯一`() {
        val specs = LocalModelCatalog.SPECS
        assertEquals(8, specs.size)
        assertEquals(specs.size, specs.map { it.id }.toSet().size)
        assertEquals("qwen35-0.8b", specs.first().id)
        assertEquals("qwen35-397b-a17b", specs.last().id)
        for (i in 1 until specs.size) {
            assertTrue(specs[i].totalBytes > specs[i - 1].totalBytes)
        }
    }

    @Test
    fun `每个分片都有字节数与sha256且文件名不带目录`() {
        for (spec in LocalModelCatalog.SPECS) {
            assertTrue(spec.files.isNotEmpty())
            for (f in spec.files) {
                assertTrue(f.bytes > 0)
                assertEquals(64, f.sha256.length)
                assertTrue(f.fileName.isNotBlank())
                assertTrue(f.fileName.contains(".gguf"))
                assertTrue(!f.fileName.contains('/'))
            }
            assertEquals(spec.files.first(), spec.mainFile)
        }
    }

    @Test
    fun `多分片档位的合计等于各分片之和`() {
        val moe = LocalModelCatalog.byId("qwen35-122b-a10b")!!
        assertTrue(moe.split)
        assertEquals(3, moe.files.size)
        assertEquals(76_536_964_608L, moe.totalBytes)

        val huge = LocalModelCatalog.byId("qwen35-397b-a17b")!!
        assertTrue(huge.split)
        assertEquals(6, huge.files.size)
        assertEquals(244_093_630_912L, huge.totalBytes)
    }

    @Test
    fun `下载地址镜像优先并包含仓库内路径`() {
        val spec = LocalModelCatalog.byId("qwen35-2b")!!
        val urls = LocalModelCatalog.downloadUrls(spec, spec.mainFile)
        assertEquals(2, urls.size)
        assertTrue(urls[0].startsWith("https://hf-mirror.com/unsloth/Qwen3.5-2B-GGUF/resolve/main/"))
        assertTrue(urls[1].startsWith("https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/"))
        assertTrue(urls[0].endsWith("Qwen3.5-2B-Q4_K_M.gguf"))

        val moe = LocalModelCatalog.byId("qwen35-122b-a10b")!!
        assertTrue(
            LocalModelCatalog.downloadUrls(moe, moe.mainFile).first()
                .endsWith("Q4_K_M/Qwen3.5-122B-A10B-Q4_K_M-00001-of-00003.gguf"),
        )
    }

    @Test
    fun `适配等级按整机内存门槛划分`() {
        val small = LocalModelCatalog.byId("qwen35-0.8b")!!
        assertEquals(LocalModelFit.RECOMMENDED, LocalModelCatalog.fitFor(small, 4096))
        assertEquals(LocalModelFit.HEAVY, LocalModelCatalog.fitFor(small, 1600))
        assertEquals(LocalModelFit.UNSUPPORTED, LocalModelCatalog.fitFor(small, 1024))

        val big = LocalModelCatalog.byId("qwen35-9b")!!
        assertEquals(LocalModelFit.RUNNABLE, LocalModelCatalog.fitFor(big, 16384))
        assertEquals(LocalModelFit.HEAVY, LocalModelCatalog.fitFor(big, 10240))
        assertEquals(LocalModelFit.UNSUPPORTED, LocalModelCatalog.fitFor(big, 4096))
        assertEquals(LocalModelFit.UNKNOWN, LocalModelCatalog.fitFor(big, 0))
    }

    @Test
    fun `字节数与规格文案可读`() {
        assertEquals("507 MB", LocalModelCatalog.formatBytes(532_517_120L))
        assertEquals("1.2 GB", LocalModelCatalog.formatBytes(1_280_835_840L))
        assertEquals("300 MB", LocalModelCatalog.formatBytes(300L * 1024 * 1024))
        assertEquals(
            "Qwen3.5-2B · Q4_K_M · 1.2 GB",
            LocalModelCatalog.summary(LocalModelCatalog.byId("qwen35-2b")!!),
        )
        assertTrue(LocalModelCatalog.summary(LocalModelCatalog.byId("qwen35-122b-a10b")!!).contains("3 个分片"))
    }
}
