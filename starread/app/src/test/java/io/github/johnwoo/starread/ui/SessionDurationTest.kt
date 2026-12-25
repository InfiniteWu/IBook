package io.github.johnwoo.starread.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionDurationTest {
    @Test
    fun `seconds round up to at least one minute`() {
        assertEquals("1 分", formatSessionDuration(0))
        assertEquals("1 分", formatSessionDuration(1))
        assertEquals("1 分", formatSessionDuration(59))
    }

    @Test
    fun `full minutes are exact`() {
        assertEquals("1 分", formatSessionDuration(60))
        assertEquals("6 分", formatSessionDuration(359))
    }

    @Test
    fun `partial minutes round up`() {
        assertEquals("2 分", formatSessionDuration(61))
        assertEquals("7 分", formatSessionDuration(400))
    }

    @Test
    fun `hours carry over`() {
        // 3599s = 59.98 分 → 进位取整 60 分 = 1 时
        assertEquals("1 时", formatSessionDuration(3599))
        assertEquals("1 时", formatSessionDuration(3600))
        assertEquals("1 时 1 分", formatSessionDuration(3660))
    }
}