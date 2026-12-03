package com.kaixin233.wifiautoreset

import android.content.Context
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * 随身 WiFi（Marvell / LTE Wireless Router mifi 固件）的轻量控制客户端。
 *
 * 固件特征（2026-11 实机抓包确认）：
 * - /xml_action.cgi 是唯一有效端点，/cgi/xml_action.cgi 返回 404。
 * - 固件当前对读接口不强制校验 Authorization，但写接口保留标准 Digest 头以兼容。
 * - challenge 从 login.cgi 的 WWW-Authenticate 头获取。
 */
object MifiClient {
    private const val BASE = "http://192.168.1.1"
    private const val USER = "admin"
    private const val PASSWORD = "admin"
    /** Digest 签名与 Authorization 头里的 uri 必须与真实请求路径一致。 */
    private const val URI = "/xml_action.cgi"

    private val counter = AtomicInteger(1)

    private data class Challenge(val realm: String, val nonce: String, val qop: String)

    class ApiException(message: String, val httpCode: Int = -1) : IOException(message)

    /**
     * 在任何请求 / 探测前调用：把连接固定到当前 WiFi 的 Network。
     * 不调用时 WifiRoute 会退回系统默认路由，在「WiFi 无互联网 + 蜂窝在线」时会连错网卡。
     */
    fun attach(context: Context) = WifiRoute.refresh(context)

    /** 统一入口：所有 HTTP 连接都必须经过 WifiRoute，不能直接 URL.openConnection()。 */
    private fun open(url: String): HttpURLConnection = WifiRoute.open(url)

    private fun md5(input: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** 每次请求独立获取 challenge，避免多个请求并发时互相覆盖 realm/nonce。 */
    private fun fetchChallenge(): Challenge {
        val conn = open("$BASE/login.cgi")
        conn.requestMethod = "GET"
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        val header = try {
            conn.getHeaderField("WWW-Authenticate").orEmpty()
        } finally {
            conn.disconnect()
        }
        val realm = Regex("realm=\"([^\"]+)\"").find(header)?.groupValues?.get(1) ?: "Highwmg"
        val nonce = Regex("nonce=\"([^\"]+)\"").find(header)?.groupValues?.get(1) ?: ""
        // 固件可能返回 qop="auth" 或 qop=auth，统一取出 token。
        val qop = Regex("qop=\"?([A-Za-z0-9]+)\"?").find(header)?.groupValues?.get(1) ?: "auth"
        return Challenge(realm, nonce, qop)
    }

    private fun authorization(method: String, challenge: Challenge): String {
        val nc = "%08x".format(counter.getAndIncrement())
        val cnonce = md5("${(0..100000).random()}${System.currentTimeMillis()}").take(16)
        val ha1 = md5("$USER:${challenge.realm}:$PASSWORD")
        val ha2 = md5("$method:$URI")
        val response = md5(
            "$ha1:${challenge.nonce}:$nc:$cnonce:${challenge.qop}:$ha2",
        )
        return "Digest username=\"$USER\", realm=\"${challenge.realm}\", " +
            "nonce=\"${challenge.nonce}\", uri=\"$URI\", response=\"$response\", " +
            "qop=${challenge.qop}, nc=$nc, cnonce=\"$cnonce\""
    }

    /**
     * 串行执行，防止固件侧 nonce 状态被并发请求打乱。
     * 失败时抛出带 HTTP 状态码与响应片段的异常，便于在界面/日志中定位。
     */
    @Synchronized
    private fun request(action: String): String {
        val file = if (action.startsWith("json_")) action else "json_$action"
        // 关键：固件自带 JS 的 callJSON 把时间戳直接拼在 file 参数值末尾（file=json_xxx<毫秒>），
        // 用来防缓存。独立的 &_t= 参数会被固件判为未知 action，返回 {"result":"1","msg":"api not found"}，
        // 这正是此前设备状态/信息/操作全部失效的根因。
        val url = "$BASE$URI?method=get&module=duster&file=$file${System.currentTimeMillis()}"

        var lastError: Exception? = null
        // 固件偶发无响应/连接复位，做一次重试。
        repeat(2) {
            try {
                val challenge = fetchChallenge()
                val conn = open(url)
                conn.requestMethod = "GET"
                conn.setRequestProperty("Authorization", authorization("GET", challenge))
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.instanceFollowRedirects = true
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = try {
                    stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                } finally {
                    conn.disconnect()
                }
                if (code !in 200..299) {
                    throw ApiException(
                        "$file HTTP $code：${text.take(120).ifBlank { "无响应内容" }}",
                        code,
                    )
                }
                if (text.isBlank()) {
                    throw ApiException("$file 返回空内容（HTTP $code）", code)
                }
                // 固件对未知 action 会返回 HTTP 200 但内容是 {"result":"1","msg":"api not found"}。
                // 必须识别为失败，否则界面会把无效数据当作"已更新"，操作也会误报"已执行"。
                if (text.contains("api not found", ignoreCase = true)) {
                    throw ApiException("$file 接口不被固件识别（api not found）", code)
                }
                lastError = null
                return text
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: ApiException("$file 请求失败")
    }

    /** 真·恢复出厂设置：固件中 lt_rm_btnResetFactory 对应的 json_device_restore_factory。 */
    fun factoryReset(): String = request("device_restore_factory")

    /**
     * 只读实时状态（电量 / 信号 / 在线设备数 / 运行时长），对应 json_status_info。
     * 仅按需调用（如重置前确认设备在线、用户手动查看），不做任何轮询。
     */
    fun statusInfo(): String = request("status_info")

    /**
     * 重置前确认设备是否在线且响应正常。用短超时只读探测，异常一律视为不在线。
     * 这样可避免设备已关机 / 重启中仍发送恢复出厂，导致「已执行但设备无反应」。
     */
    fun isDeviceOnline(): Boolean = try {
        val text = statusInfo()
        text.isNotBlank() && !text.contains("api not found", ignoreCase = true)
    } catch (_: Exception) {
        false
    }

    /**
     * 目标设备指纹：MiFi-281F 固件对 login.cgi 返回 realm="Highwmg" 的 Digest challenge。
     * 连到别的 WiFi（或设备重启中）时返回 false，全程不需要定位权限。
     */
    fun isTargetDevice(): Boolean = probeTargetDevice() == ProbeResult.OK

    /**
     * 细分探测结果，供界面把「为什么不能重置」讲清楚。
     *
     * v2.19.0 起超时从 1.5s 放宽到 3s，并做一次重试：随身 WiFi 被限速或重启时
     * 网关响应会明显变慢，1.5s 太容易误判成「不是目标设备」。
     */
    fun probeTargetDevice(): ProbeResult {
        var last = ProbeResult.ERROR
        repeat(2) { attempt ->
            val conn = open("$BASE/login.cgi")
            conn.requestMethod = "GET"
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.instanceFollowRedirects = false
            try {
                val header = conn.getHeaderField("WWW-Authenticate").orEmpty()
                if (header.contains("Highwmg", ignoreCase = true)) return ProbeResult.OK
                val code = conn.responseCode
                last = when {
                    header.isNotBlank() -> ProbeResult.WRONG_REALM
                    code in 200..299 -> ProbeResult.NO_CHALLENGE
                    else -> ProbeResult.ERROR
                }
            } catch (_: SocketTimeoutException) {
                last = ProbeResult.TIMEOUT
            } catch (_: Exception) {
                last = ProbeResult.ERROR
            } finally {
                conn.disconnect()
            }
            if (attempt == 0) {
                try {
                    Thread.sleep(300)
                } catch (_: InterruptedException) {
                    return last
                }
            }
        }
        return last
    }
}
