package com.rabbitc.hanbao.core.data.db

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 旧编号数据库或无法判定的旧库门禁判定。 */
class LegacyResetGateTest {

    @Test
    fun `only legacy or unreadable databases need reset`() {
        assertTrue(AppDatabase.needsLegacyReset(-1))
        assertTrue(AppDatabase.needsLegacyReset(3))
        assertTrue(AppDatabase.needsLegacyReset(20))
        assertTrue(AppDatabase.needsLegacyReset(26))
        assertFalse(AppDatabase.needsLegacyReset(0))
        assertFalse(AppDatabase.needsLegacyReset(1))
        assertFalse(AppDatabase.needsLegacyReset(AppDatabase.CURRENT_VERSION))
    }
}
