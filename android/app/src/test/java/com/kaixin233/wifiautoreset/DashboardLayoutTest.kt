package com.kaixin233.wifiautoreset

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardLayoutTest {

    @Test
    fun emptyWeights_returnsEmptyColumns() {
        assertEquals(listOf(emptyList<Int>(), emptyList<Int>()), DashboardLayout.assignColumns(emptyList()))
    }

    @Test
    fun singleColumn_keepsOriginalOrder() {
        val result = DashboardLayout.assignColumns(listOf(2, 3, 5), 1)
        assertEquals(listOf(listOf(0, 1, 2)), result)
    }

    @Test
    fun nonPositiveColumns_clampedToOne() {
        assertEquals(listOf(listOf(0, 1)), DashboardLayout.assignColumns(listOf(2, 3), 0))
        assertEquals(listOf(listOf(0, 1)), DashboardLayout.assignColumns(listOf(2, 3), -3))
    }

    @Test
    fun fiveCards_balancedByEstimatedHeight() {
        // 卡片 2（定时+智能）最高，会被补进较矮的左列，避免简单对半分导致一列过长。
        val result = DashboardLayout.assignColumns(listOf(2, 4, 6, 3, 2), 2)
        assertEquals(listOf(listOf(0, 2), listOf(1, 3, 4)), result)
    }

    @Test
    fun allCardsAssignedExactlyOnce() {
        val weights = listOf(2, 4, 6, 3, 2, 7, 1)
        val flat = DashboardLayout.assignColumns(weights, 2).flatten().sorted()
        assertEquals((0 until weights.size).toList(), flat)
    }

    @Test
    fun equalWeights_firstColumnWinsTies() {
        assertEquals(
            listOf(listOf(0, 2), listOf(1)),
            DashboardLayout.assignColumns(listOf(1, 1, 1), 2),
        )
    }

    @Test
    fun negativeWeightsTreatedAsZero() {
        val result = DashboardLayout.assignColumns(listOf(-5, 1, 1), 2)
        assertEquals(3, result.flatten().size)
        assertTrue(result.all { it.isNotEmpty() })
    }

    @Test
    fun threeColumns_distributesRoundRobin() {
        assertEquals(
            listOf(listOf(0, 3), listOf(1), listOf(2)),
            DashboardLayout.assignColumns(listOf(1, 1, 1, 1), 3),
        )
    }

    @Test
    fun singleColumnHelper_returnsRange() {
        assertEquals(listOf(0, 1, 2, 3, 4), DashboardLayout.singleColumn(5))
        assertEquals(emptyList<Int>(), DashboardLayout.singleColumn(0))
    }
}
