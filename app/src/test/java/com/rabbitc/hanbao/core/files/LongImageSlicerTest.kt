package com.rabbitc.hanbao.core.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 长图切分几何与 EXIF 方向判定（纯 JVM，不触碰 android.graphics.Bitmap）。
 *
 * 覆盖 1280×6457 插件详情长截图、普通 4:3 图、超长图封顶 6 片与 EXIF 90° 校正。
 */
class LongImageSlicerTest {

    /** 构造带 Exif Orientation 的最小 JPEG 头，供解析单测。 */
    private fun jpegWithOrientation(orientation: Int, littleEndian: Boolean): ByteArray {
        val tiff = java.io.ByteArrayOutputStream()
        tiff.write(if (littleEndian) byteArrayOf(0x49, 0x49) else byteArrayOf(0x4D, 0x4D))
        /** 按指定字节序把 16 位整数写成两字节，供 TIFF 目录字段编码。 */
        fun u16(v: Int): ByteArray = if (littleEndian) {
            byteArrayOf(v.toByte(), (v ushr 8).toByte())
        } else {
            byteArrayOf((v ushr 8).toByte(), v.toByte())
        }
        /** 按指定字节序把 32 位整数写成四字节，供 TIFF 偏移字段编码。 */
        fun u32(v: Int): ByteArray = if (littleEndian) {
            byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())
        } else {
            byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        }
        tiff.write(u16(42))
        tiff.write(u32(8))
        tiff.write(u16(1))
        tiff.write(u16(0x0112))
        tiff.write(u16(3))
        tiff.write(u32(1))
        tiff.write(u16(orientation))
        tiff.write(byteArrayOf(0, 0))
        val payload = tiff.toByteArray()
        val seg = java.io.ByteArrayOutputStream()
        seg.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte()))
        val len = 2 + 6 + payload.size
        seg.write(byteArrayOf((len ushr 8).toByte(), len.toByte()))
        seg.write(byteArrayOf(0x45, 0x78, 0x69, 0x66, 0, 0))
        seg.write(payload)
        return seg.toByteArray()
    }

    // ---- 切分几何与自适应缩放 ----

    @Test
    fun `1280x6457 long screenshot splits into 5 slices with 1280 short edge and 128 overlap`() {
        val plan = LongImageSlicer.plan(1280, 6457)
        assertTrue(plan.sliced)
        assertFalse(plan.truncated)
        assertEquals(5, plan.boxes.size)
        assertTrue(plan.coversLongAxis())
        assertEquals(1280, plan.boxes[0].outWidth)
        assertEquals(1536, plan.boxes[0].outHeight)
        assertEquals(1536, plan.boxes[0].height)
        assertEquals(
            plan.boxes[0].y + plan.boxes[0].height - LongImageSlicer.OVERLAP,
            plan.boxes[1].y,
        )
        assertEquals("【长图，共 5 段，按从上到下顺序拼接】", plan.note)
    }

    @Test
    fun `ordinary 4 by 3 image is not sliced and bounded to 1536`() {
        val plan = LongImageSlicer.plan(1600, 1200)
        assertFalse(plan.sliced)
        assertFalse(plan.truncated)
        assertEquals(1, plan.boxes.size)
        assertEquals(1536, plan.boxes[0].outWidth)
        assertEquals(1152, plan.boxes[0].outHeight)
        assertEquals("", plan.note)
    }

    @Test
    fun `1280x10912 long screenshot adapts scale to cover full height in 6 slices`() {
        val plan = LongImageSlicer.plan(1280, 10_912)
        assertTrue(plan.sliced)
        assertFalse(plan.truncated)
        assertEquals(LongImageSlicer.MAX_SLICES, plan.boxes.size)
        assertTrue(plan.coversLongAxis())
        assertEquals(LongImageSlicer.ADAPT_MAX_SHORT_EDGE, plan.boxes[0].outWidth)
        assertTrue(plan.boxes.all { it.outHeight <= LongImageSlicer.MAX_SLICE_EDGE })
        assertEquals("【长图，共 6 段，按从上到下顺序拼接】", plan.note)
    }

    @Test
    fun `ultra long image caps at 6 slices with truncation note`() {
        // 短边已到触发下限 320、比例 62.5：自适应缩放会把字缩得不可读，只能截断兜底
        val plan = LongImageSlicer.plan(320, 20_000)
        assertTrue(plan.sliced)
        assertTrue(plan.truncated)
        assertEquals(LongImageSlicer.MAX_SLICES, plan.boxes.size)
        assertFalse(plan.coversLongAxis())
        assertTrue(plan.note.contains("仅展示前 6 段"))
    }

    @Test
    fun `horizontal long image slices left to right`() {
        val plan = LongImageSlicer.plan(6457, 1280)
        assertTrue(plan.sliced)
        assertEquals(LongImageSlicer.Axis.HORIZONTAL, plan.axis)
        assertEquals(5, plan.boxes.size)
        assertTrue(plan.coversLongAxis())
        assertTrue(plan.note.contains("从左到右"))
    }

    // ---- EXIF 方向与切片覆盖 ----

    @Test
    fun `exif orientation 90 corrects dimensions before slicing decision`() {
        // 原始 6457×1280 带 EXIF 6（顺时针 90°），校正后是 1280×6457 竖图
        val plan = LongImageSlicer.plan(6457, 1280, orientation = 6)
        assertEquals(1280, plan.width)
        assertEquals(6457, plan.height)
        assertEquals(LongImageSlicer.Axis.VERTICAL, plan.axis)
        assertEquals(5, plan.boxes.size)
        assertEquals(6, LongImageSlicer.exifOrientation(jpegWithOrientation(6, littleEndian = true)))
        assertEquals(8, LongImageSlicer.exifOrientation(jpegWithOrientation(8, littleEndian = false)))
        assertEquals(1, LongImageSlicer.exifOrientation("GIF89a....".toByteArray()))
    }

    @Test
    fun `all slices of non truncated plan cover every pixel of long axis`() {
        val plan = LongImageSlicer.plan(1280, 6457)
        var covered = 0
        plan.boxes.forEachIndexed { index, box ->
            if (index == 0) assertEquals(0, box.y)
            else assertEquals(plan.boxes[index - 1].y + plan.boxes[index - 1].height - LongImageSlicer.OVERLAP, box.y)
            covered = maxOf(covered, box.y + box.height)
        }
        assertEquals(6457, covered)
    }
}
