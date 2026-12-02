package com.kaixin233.wifiautoreset

import android.net.TrafficStats

/**
 * 纯 WiFi 流量读取：系统总计数包含移动数据，若手机同时用 5G 下载，
 * 会把「云控限速」误判成「网速已恢复」。这里用总量减去移动数据，得到近似 WiFi 流量。
 *
 * 兼容性：个别设备不报告移动数据计数（返回 -1），此时回退到总量，保证不崩溃；
 * 计数器出现短暂倒挂（mobile > total）时钳制为 0，避免负数。
 */
object WifiTraffic {

    private fun mobileRx(): Long = TrafficStats.getMobileRxBytes()
    private fun mobileTx(): Long = TrafficStats.getMobileTxBytes()

    /** 纯 WiFi 下行字节；不支持时返回 -1。 */
    fun rx(): Long {
        val total = TrafficStats.getTotalRxBytes()
        if (total < 0) return -1L
        val mobile = mobileRx()
        if (mobile < 0) return total
        return (total - mobile).coerceAtLeast(0L)
    }

    /** 纯 WiFi 上行字节；不支持时返回 -1。 */
    fun tx(): Long {
        val total = TrafficStats.getTotalTxBytes()
        if (total < 0) return -1L
        val mobile = mobileTx()
        if (mobile < 0) return total
        return (total - mobile).coerceAtLeast(0L)
    }

    /** 纯 WiFi 上下行合计；不支持时返回 -1。 */
    fun total(): Long {
        val r = rx()
        val t = tx()
        return if (r < 0 || t < 0) -1L else r + t
    }
}
