package com.kaixin233.wifiautoreset

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.URL

/**
 * 把发往随身 WiFi 网关（192.168.1.1）的 HTTP 请求固定路由到当前 WiFi 的 Network。
 *
 * 关键背景：随身 WiFi 被云控限速 / 断流时，Android 会判定该 WiFi「无互联网」，
 * 把默认网络切到蜂窝数据。此时 `URL.openConnection()` 会把 192.168.1.1 的请求
 * 发到移动数据上，必然连不上；于是固件指纹探测失败，手动重置被判「非 MiFi-281F」。
 * 这恰恰发生在最需要手动重置的时刻。
 *
 * 因此不能只看 `activeNetwork`，必须遍历 `allNetworks` 找到仍已连接的 WiFi Network，
 * 并用 `Network.openConnection()` 强制走它。
 */
internal object WifiRoute {

    @Volatile
    private var bound: Network? = null

    /** 找到当前已连接的 WiFi Network；没有则返回 null。 */
    fun find(context: Context): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        @Suppress("DEPRECATION")
        return try {
            cm.allNetworks.firstOrNull { network ->
                val caps = cm.getNetworkCapabilities(network)
                caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 连着 WiFi 就返回 true，即使系统把默认网络切到了蜂窝。 */
    fun isConnected(context: Context): Boolean = find(context) != null

    /** 每次请求前刷新，避免网络切换后沿用已失效的 Network。 */
    fun refresh(context: Context) {
        bound = find(context)
    }

    fun clear() {
        bound = null
    }

    /** 优先走已绑定的 WiFi Network；Network 失效时回退到系统默认路由。 */
    fun open(url: String): HttpURLConnection {
        val network = bound
        if (network != null) {
            try {
                return network.openConnection(URL(url)) as HttpURLConnection
            } catch (_: Exception) {
                // Network 已断开（例如设备重启瞬间），退回默认路由再试一次。
            }
        }
        @Suppress("DEPRECATION")
        return URL(url).openConnection() as HttpURLConnection
    }
}
