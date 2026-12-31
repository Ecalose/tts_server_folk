package com.github.jing332.common.utils

import com.github.jing332.common.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeoutWatchdogStateTest {

    @Test
    fun noTimeoutLogNeverRestarts() {
        val s = TimeoutWatchdogState()
        s.onLog(LogLevel.INFO, "hello", now = 1_000L)
        assertFalse(s.shouldRestart(now = 100_000L, thresholdMs = 10_000L))
        assertEquals(0L, s.lastTimeoutAt)
    }

    @Test
    fun warnTimeoutLogArmsState() {
        val s = TimeoutWatchdogState()
        s.onLog(LogLevel.WARN, "超时：请求失败", now = 5_000L)
        assertEquals(5_000L, s.lastTimeoutAt)
        assertFalse(s.shouldRestart(now = 14_999L, thresholdMs = 10_000L))
        assertTrue(s.shouldRestart(now = 15_000L, thresholdMs = 10_000L))
    }

    @Test
    fun nonWarnOrNonKeywordDoesNotArm() {
        val s = TimeoutWatchdogState()
        s.onLog(LogLevel.INFO, "超时重试成功", now = 1_000L)
        s.onLog(LogLevel.WARN, "其它警告", now = 1_000L)
        assertEquals(0L, s.lastTimeoutAt)
        assertFalse(s.shouldRestart(now = 1_000_000L, thresholdMs = 10_000L))
    }

    @Test
    fun anyLogAfterTimeoutClearsState() {
        val s = TimeoutWatchdogState()
        s.onLog(LogLevel.WARN, "超时", now = 5_000L)
        s.onLog(LogLevel.INFO, "重试中", now = 6_000L)
        assertFalse(s.shouldRestart(now = 1_000_000L, thresholdMs = 10_000L))
        assertEquals(0L, s.lastTimeoutAt)
    }

    @Test
    fun zeroThresholdDisablesRestartButKeepsState() {
        val s = TimeoutWatchdogState()
        s.onLog(LogLevel.WARN, "超时", now = 5_000L)
        assertFalse(s.shouldRestart(now = 1_000_000L, thresholdMs = 0L))
        assertEquals(5_000L, s.lastTimeoutAt)
    }
}
