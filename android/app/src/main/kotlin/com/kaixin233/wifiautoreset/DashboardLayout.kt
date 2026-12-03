package com.kaixin233.wifiautoreset

/**
 * 横屏两列布局的分配逻辑（纯 Kotlin，不依赖 Android，便于 JVM 单测）。
 *
 * 仪表盘五张卡高度差异很大（定时+智能那张约为网速卡的三倍），按序号简单对半分会一列很长、
 * 一列很短。这里按预估高度贪心：依次把每张卡放进当前累计高度最小的列，既保持卡片原有顺序，
 * 又让两列视觉高度接近。
 */
object DashboardLayout {

    /**
     * @param weights 每张卡的相对高度权重，索引即卡片在竖屏中的顺序。
     * @param columns 目标列数，非正数按 1 列处理。
     * @return 每列包含的卡片索引列表，长度为 columns。
     */
    fun assignColumns(weights: List<Int>, columns: Int = 2): List<List<Int>> {
        val n = columns.coerceAtLeast(1)
        val result = MutableList(n) { mutableListOf<Int>() }
        val totals = MutableList(n) { 0 }
        weights.forEachIndexed { index, weight ->
            var target = 0
            for (c in 1 until n) {
                if (totals[c] < totals[target]) target = c
            }
            result[target].add(index)
            totals[target] += weight.coerceAtLeast(0)
        }
        return result.map { it.toList() }
    }

    /** 单列（竖屏）时不做任何重排，返回原始顺序。 */
    fun singleColumn(count: Int): List<Int> = (0 until count).toList()
}
