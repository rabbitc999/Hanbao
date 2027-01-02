package com.rabbitc.hanbao.core.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** 备份格式版本：本地手动密码（format 1）与中转站备份自动加密（format 2）。 */
class BackupFormatTest {

    private fun sample() = BackupEnvelope(
        appVersion = "1.0.0",
        exportedAt = 42L,
    )

    @Test
    fun `auto encrypted backup round trips without backup password`() {
        val out = ByteArrayOutputStream()
        val bytesWritten = BackupManager.encryptAutoBackup(sample(), out)
        val bytes = out.toByteArray()
        assertEquals(bytes.size.toLong(), bytesWritten)
        assertEquals(BackupManager.MAGIC, String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals(BackupManager.AUTO_FORMAT_VERSION, bytes[4].toInt())
        // 自动格式标记可识别，且密文里不出现明文。
        assertTrue(BackupManager.isAutoFormatBackup(bytes.inputStream()))
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("1.0.0"))

        // 解密不依赖备份密码：传空串也能还原同一信封。
        val decoded = BackupManager.decryptBackup(bytes.inputStream(), "")
        assertEquals("1.0.0", decoded.appVersion)
        assertEquals(42L, decoded.exportedAt)
    }

    @Test
    fun `manual password backup still requires the right password`() {
        val out = ByteArrayOutputStream()
        BackupManager.encryptBackup(sample(), "123456", BackupManager.FORMAT_VERSION, out)
        val bytes = out.toByteArray()
        assertEquals(BackupManager.FORMAT_VERSION, bytes[4].toInt())
        assertFalse(BackupManager.isAutoFormatBackup(bytes.inputStream()))

        val decoded = BackupManager.decryptBackup(bytes.inputStream(), "123456")
        assertEquals("1.0.0", decoded.appVersion)
        var failed = false
        try {
            BackupManager.decryptBackup(bytes.inputStream(), "654321")
        } catch (_: BackupException) {
            failed = true
        }
        assertTrue("错误密码必须被拒绝", failed)
    }

    @Test
    fun `invalid magic is rejected and not treated as auto format`() {
        val junk = "NOPE1".toByteArray()
        assertFalse(BackupManager.isAutoFormatBackup(junk.inputStream()))
        var failed = false
        try {
            BackupManager.decryptBackup(junk.inputStream(), "")
        } catch (_: BackupException) {
            failed = true
        }
        assertTrue(failed)
    }
}
