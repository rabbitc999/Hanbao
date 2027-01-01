package com.rabbitc.hanbao.ui.favorites

import com.rabbitc.hanbao.core.data.db.FavoriteEntity
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** 收藏筛选纯逻辑：关键词同时匹配正文与发送者，今天/本周/本月按本地日历窗口计算并可与关键词组合。 */
class FavoritesFilterTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    /** 固定现在：2026-12-08 10:00（本地时间），避免测试依赖运行时刻。 */
    private val now = LocalDateTime.of(2026, 12, 8, 10, 0)
        .atZone(zone).toInstant().toEpochMilli()

    /**
     * 把固定年份的月日与小时换算成毫秒时间戳，供时间窗口筛选使用。
     *
     * @param month 月份
     * @param day 日期
     * @param hour 小时
     */
    private fun at(month: Int, day: Int, hour: Int) =
        LocalDateTime.of(2026, month, day, hour, 0).atZone(zone).toInstant().toEpochMilli()

    /**
     * 构造一条收藏记录，编号同时用作原消息编号。
     *
     * @param id 收藏编号
     * @param content 收藏正文
     * @param sender 原发送者名称
     * @param savedAt 收藏时间，同时用作创建时间
     */
    private fun favorite(
        id: Long,
        content: String,
        sender: String = "糖糖",
        savedAt: Long,
    ) = FavoriteEntity(
        id = id,
        messageId = id,
        conversationId = 1,
        senderName = sender,
        content = content,
        createdAt = savedAt,
        savedAt = savedAt,
    )

    private val items = listOf(
        favorite(1, "今天新收的日落", savedAt = at(12, 8, 9)),
        favorite(2, "昨天说的南沙", savedAt = at(12, 7, 23)),
        favorite(3, "上周的海边", savedAt = at(12, 2, 12)),
        favorite(4, "上个月的地铁", savedAt = at(11, 1, 8)),
        favorite(5, "二十天前的梦", savedAt = at(11, 20, 12)),
    )

    @Test
    fun `blank query and all time keeps everything`() {
        assertEquals(5, FavoritesFilter.apply(items, "", FavoritesFilter.TIME_ALL, now, zone).size)
    }

    @Test
    fun `content search matches body and sender`() {
        val byBody = FavoritesFilter.apply(items, "日落", FavoritesFilter.TIME_ALL, now, zone)
        assertEquals(listOf(1L), byBody.map { it.id })

        val bySender = FavoritesFilter.apply(items, "糖", FavoritesFilter.TIME_ALL, now, zone)
        assertEquals(5, bySender.size)
    }

    @Test
    fun `today uses local calendar day not now minus 24h`() {
        val today = FavoritesFilter.apply(items, "", FavoritesFilter.TIME_TODAY, now, zone)
        // 昨晚 23:00 收藏的不算今天，今天 0 点之后的才算
        assertEquals(listOf(1L), today.map { it.id })
    }

    @Test
    fun `week and month windows`() {
        val week = FavoritesFilter.apply(items, "", FavoritesFilter.TIME_WEEK, now, zone)
        assertEquals(listOf(1L, 2L, 3L), week.map { it.id })

        val month = FavoritesFilter.apply(items, "", FavoritesFilter.TIME_MONTH, now, zone)
        assertEquals(listOf(1L, 2L, 3L, 5L), month.map { it.id })
    }

    @Test
    fun `keyword and time combine`() {
        val result = FavoritesFilter.apply(items, "南沙", FavoritesFilter.TIME_TODAY, now, zone)
        assertEquals(emptyList<Long>(), result.map { it.id })
    }
}
