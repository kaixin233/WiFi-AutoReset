package com.kaixin233.wifiautoreset

/** 固件指纹探测的细分结果，用于把「为什么失败」说清楚。 */
enum class ProbeResult {
    OK,
    TIMEOUT,
    NO_CHALLENGE,
    WRONG_REALM,
    ERROR,
}

/** 目标网络校验失败的具体原因。 */
enum class TargetIssue {
    NONE,
    NO_WIFI,
    BSSID_MISMATCH,
    PROBE_TIMEOUT,
    PROBE_NO_CHALLENGE,
    PROBE_WRONG_REALM,
    PROBE_ERROR,
}

data class TargetCheck(
    val ok: Boolean,
    val issue: TargetIssue,
    val detail: String = "",
) {
    companion object {
        fun ok(): TargetCheck = TargetCheck(true, TargetIssue.NONE)
        fun fail(issue: TargetIssue, detail: String = ""): TargetCheck =
            TargetCheck(false, issue, detail)
    }
}

/** BSSID 绑定校验的四种结论。UNREADABLE 表示「无法校验」，绝不能当成「不匹配」。 */
enum class BssidVerdict { NOT_BOUND, MATCH, MISMATCH, UNREADABLE }

/**
 * 绑定校验（纯逻辑，便于 JVM 单测）。
 *
 * 历史缺陷：读不到当前 BSSID（权限被系统回收、ROM 不返回、WiFi 无互联网）时，
 * `null.equals(bound)` 为 false，被当成「连到了别的设备」而直接拒绝重置，
 * 用户明明连着随身 WiFi 却永远重置不了。正确做法是降级为固件指纹校验。
 */
fun bssidCheck(bound: String, current: String?): BssidVerdict {
    if (bound.isBlank()) return BssidVerdict.NOT_BOUND
    if (current.isNullOrBlank()) return BssidVerdict.UNREADABLE
    return if (current.equals(bound, ignoreCase = true)) {
        BssidVerdict.MATCH
    } else {
        BssidVerdict.MISMATCH
    }
}

/** 只要不是「明确连到了别的设备」，就允许继续走固件指纹判定。 */
fun allowsFingerprintFallback(verdict: BssidVerdict): Boolean =
    verdict != BssidVerdict.MISMATCH

/** 探测结果 → 失败原因。 */
fun probeIssue(result: ProbeResult): TargetIssue = when (result) {
    ProbeResult.OK -> TargetIssue.NONE
    ProbeResult.TIMEOUT -> TargetIssue.PROBE_TIMEOUT
    ProbeResult.NO_CHALLENGE -> TargetIssue.PROBE_NO_CHALLENGE
    ProbeResult.WRONG_REALM -> TargetIssue.PROBE_WRONG_REALM
    ProbeResult.ERROR -> TargetIssue.PROBE_ERROR
}

/** 失败原因 → 用户可直接照做的中文提示。 */
fun targetIssueMessage(issue: TargetIssue, detail: String = ""): String = when (issue) {
    TargetIssue.NONE -> ""
    TargetIssue.NO_WIFI ->
        "手机当前没有连接任何 WiFi（系统可能已把上网切换到移动数据）。请重新连接随身 WiFi 后重试。"
    TargetIssue.BSSID_MISMATCH ->
        "已绑定的设备与当前 WiFi 的 BSSID 不一致$detail。恢复出厂、设备重启或 2.4G/5G 切换都会改变 BSSID；" +
            "请到「智能检测详细设置」重新绑定，或直接解除绑定。"
    TargetIssue.PROBE_TIMEOUT ->
        "连接 192.168.1.1 超时。设备可能正在重启、被限速到无法响应，或手机把请求发到了移动数据；请稍等 10 秒再试。"
    TargetIssue.PROBE_NO_CHALLENGE ->
        "网关没有返回登录质询头，设备可能正在重启或管理页暂时不可用。请稍等 10 秒再试。"
    TargetIssue.PROBE_WRONG_REALM ->
        "网关返回的固件指纹不是 MiFi-281F$detail。请确认连的是随身 WiFi，而不是家用路由器或同名热点。"
    TargetIssue.PROBE_ERROR ->
        "网关探测失败$detail。请确认手机连着随身 WiFi 且信号正常。"
}
