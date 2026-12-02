package com.kaixin233.wifiautoreset

/**
 * 把随身 WiFi 的 CGI JSON 转成可读的 key-value 条目。
 *
 * 纯 Kotlin 实现、零 Android 依赖：JUnit 跑在 JVM 上拿不到 org.json，
 * 而固件返回的只是简单扁平 JSON（偶尔一层嵌套），自己解析足够且可单测。
 */
object DeviceStatusParser {

    data class Item(val label: String, val value: String, val failed: Boolean = false)

    /** 常见字段的中文名；未命中的字段保留原始 key，保证不丢信息。 */
    private val LABELS = mapOf(
        "battery" to "电量",
        "battery_level" to "电量",
        "batterypercent" to "电量",
        "power" to "电量",
        "signal" to "信号",
        "signal_strength" to "信号",
        "csq" to "信号",
        "rssi" to "信号",
        "online" to "在线设备",
        "onlinenum" to "在线设备",
        "online_num" to "在线设备",
        "devicenum" to "在线设备",
        "device_num" to "在线设备",
        "usernum" to "在线设备",
        "user_num" to "在线设备",
        "uptime" to "运行时长",
        "runtime" to "运行时长",
        "worktime" to "运行时长",
        "model" to "型号",
        "devicemodel" to "型号",
        "device_model" to "型号",
        "product" to "型号",
        "version" to "固件版本",
        "firmwareversion" to "固件版本",
        "firmware_version" to "固件版本",
        "swversion" to "固件版本",
        "sw_version" to "固件版本",
        "software_version" to "固件版本",
        "sn" to "序列号",
        "imei" to "IMEI",
        "iccid" to "ICCID",
        "operator" to "运营商",
        "simoperator" to "运营商",
        "sim_operator" to "运营商",
        "networktype" to "网络制式",
        "network_type" to "网络制式",
        "wanip" to "WAN IP",
        "wan_ip" to "WAN IP",
        "ip" to "IP 地址",
        "ssid" to "WiFi 名称",
        "wifiname" to "WiFi 名称",
        "wifi_name" to "WiFi 名称",
        "temp" to "温度",
        "temperature" to "温度",
    )

    private val META_KEYS = setOf("result", "msg", "message", "code", "ret", "error")

    /**
     * 解析固件 JSON。result/msg 只用于判定成功失败，不作为普通条目展示。
     * 嵌套对象展开一层，键名用「父.子」参与中文标签匹配。
     */
    fun parse(raw: String?): List<Item> {
        if (raw.isNullOrBlank()) return listOf(Item("状态", "无响应", true))
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return listOf(Item("状态", trimmed.take(120), false))

        val pairs = parseObject(trimmed)
            ?: return listOf(Item("状态", "格式无法识别", true))

        val result = pairs.firstOrNull { it.first.equals("result", true) }?.second
        if (result in setOf("1", "fail", "false", "error")) {
            val msg = pairs.firstOrNull { it.first.equals("msg", true) }?.second.orEmpty()
            val suffix = if (msg.isNotBlank()) "：$msg" else ""
            return listOf(Item("结果", "读取失败$suffix", true))
        }

        val items = mutableListOf<Item>()
        for ((key, value) in pairs) {
            if (key.lowercase() in META_KEYS) continue
            if (value.startsWith("{")) {
                val nested = parseObject(value)
                if (nested != null) {
                    for ((childKey, childValue) in nested) {
                        items += Item(labelOf("$key.$childKey", childKey), formatValue(childValue))
                    }
                }
                continue
            }
            items += Item(labelOf(key, key), formatValue(value))
        }
        if (items.isEmpty()) items += Item("状态", "设备未返回可显示的字段", true)
        return items
    }

    private fun labelOf(fullKey: String, fallback: String): String {
        val lower = fullKey.lowercase()
        LABELS[lower]?.let { return it }
        return LABELS[lower.substringAfterLast('.')] ?: fallback
    }

    private fun formatValue(value: String): String =
        value.trim().trim('"').ifBlank { "—" }

    /** 只取一层键值；嵌套对象/数组作为原始字符串保留，交给调用方展开。 */
    private fun parseObject(json: String): List<Pair<String, String>>? {
        val body = json.trim()
        if (body.length < 2 || body.first() != '{' || body.last() != '}') return null
        val inner = body.substring(1, body.length - 1)
        val result = mutableListOf<Pair<String, String>>()
        var i = 0
        while (i < inner.length) {
            while (i < inner.length && (inner[i].isWhitespace() || inner[i] == ',')) i++
            if (i >= inner.length) break
            val (key, afterKey) = readString(inner, i) ?: break
            var p = afterKey
            while (p < inner.length && inner[p].isWhitespace()) p++
            if (p >= inner.length || inner[p] != ':') break
            p++
            while (p < inner.length && inner[p].isWhitespace()) p++
            val (value, afterValue) = readValue(inner, p) ?: break
            result += key to value
            i = afterValue
        }
        return result
    }

    private fun readString(s: String, start: Int): Pair<String, Int>? {
        if (start >= s.length || s[start] != '"') return null
        val sb = StringBuilder()
        var i = start + 1
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    'n' -> sb.append('\n')
                    't' -> sb.append('\t')
                    else -> sb.append(s[i + 1])
                }
                i += 2
                continue
            }
            if (c == '"') return sb.toString() to i + 1
            sb.append(c)
            i++
        }
        return null
    }

    private fun readValue(s: String, start: Int): Pair<String, Int>? {
        if (start >= s.length) return null
        return when (s[start]) {
            '"' -> readString(s, start)
            '{', '[' -> {
                val open = s[start]
                val close = if (open == '{') '}' else ']'
                var depth = 0
                var i = start
                var inString = false
                var escaped = false
                while (i < s.length) {
                    val c = s[i]
                    if (inString) {
                        if (escaped) escaped = false
                        else if (c == '\\') escaped = true
                        else if (c == '"') inString = false
                    } else {
                        when (c) {
                            '"' -> inString = true
                            open -> depth++
                            close -> {
                                depth--
                                if (depth == 0) return s.substring(start, i + 1) to i + 1
                            }
                        }
                    }
                    i++
                }
                null
            }
            else -> {
                var i = start
                while (i < s.length && s[i] != ',' && s[i] != '}' && !s[i].isWhitespace()) i++
                s.substring(start, i) to i
            }
        }
    }
}
