package com.kaixin233.wifiautoreset

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 目标网络校验与失败原因文案的纯逻辑测试（零 Android 依赖）。 */
class TargetCheckTest {

    private val bound = "a4:12:34:56:78:90"

    @Test
    fun bssid_notBound_isAlwaysAllowed() {
        assertEquals(BssidVerdict.NOT_BOUND, bssidCheck("", null))
        assertEquals(BssidVerdict.NOT_BOUND, bssidCheck("  ", "any"))
    }

    @Test
    fun bssid_exactMatch_isAllowed() {
        assertEquals(BssidVerdict.MATCH, bssidCheck(bound, bound))
    }

    @Test
    fun bssid_caseInsensitiveMatch_isAllowed() {
        assertEquals(BssidVerdict.MATCH, bssidCheck(bound, bound.uppercase()))
    }

    @Test
    fun bssid_differentDevice_isRejected() {
        assertEquals(BssidVerdict.MISMATCH, bssidCheck(bound, "bc:de:f0:12:34:56"))
        assertFalse(allowsFingerprintFallback(BssidVerdict.MISMATCH))
    }

    @Test
    fun bssid_unreadable_isNotTreatedAsMismatch() {
        // 回归：v2.18.1 之前 null.equals(bound) 直接判为不匹配，导致手动重置永远失败。
        assertEquals(BssidVerdict.UNREADABLE, bssidCheck(bound, null))
        assertEquals(BssidVerdict.UNREADABLE, bssidCheck(bound, ""))
        assertEquals(BssidVerdict.UNREADABLE, bssidCheck(bound, "  "))
    }

    @Test
    fun bssid_unreadable_fallsBackToFingerprint() {
        // 无权限 / 系统不返回 BSSID 时降级为固件指纹，而不是一票否决。
        assertTrue(allowsFingerprintFallback(bssidCheck(bound, null)))
        assertTrue(allowsFingerprintFallback(bssidCheck(bound, null)))
        assertTrue(allowsFingerprintFallback(BssidVerdict.NOT_BOUND))
        assertTrue(allowsFingerprintFallback(BssidVerdict.MATCH))
    }

    @Test
    fun probeResult_mapsToIssue() {
        assertEquals(TargetIssue.NONE, probeIssue(ProbeResult.OK))
        assertEquals(TargetIssue.PROBE_TIMEOUT, probeIssue(ProbeResult.TIMEOUT))
        assertEquals(TargetIssue.PROBE_NO_CHALLENGE, probeIssue(ProbeResult.NO_CHALLENGE))
        assertEquals(TargetIssue.PROBE_WRONG_REALM, probeIssue(ProbeResult.WRONG_REALM))
        assertEquals(TargetIssue.PROBE_ERROR, probeIssue(ProbeResult.ERROR))
    }

    @Test
    fun failureMessages_areActionable() {
        assertTrue(targetIssueMessage(TargetIssue.NO_WIFI).contains("WiFi"))
        assertTrue(targetIssueMessage(TargetIssue.BSSID_MISMATCH).contains("绑定"))
        assertTrue(targetIssueMessage(TargetIssue.PROBE_TIMEOUT).contains("超时"))
        assertTrue(targetIssueMessage(TargetIssue.PROBE_NO_CHALLENGE).contains("重启"))
        assertTrue(targetIssueMessage(TargetIssue.PROBE_WRONG_REALM).contains("MiFi-281F"))
        assertTrue(targetIssueMessage(TargetIssue.PROBE_ERROR).isNotBlank())
        assertEquals("", targetIssueMessage(TargetIssue.NONE))
    }

    @Test
    fun failureMessage_includesDetail() {
        val text = targetIssueMessage(TargetIssue.BSSID_MISMATCH, "（已绑定 $bound）")
        assertTrue(text.contains(bound))
    }

    @Test
    fun targetCheck_factories() {
        assertTrue(TargetCheck.ok().ok)
        assertEquals(TargetIssue.NONE, TargetCheck.ok().issue)
        val failed = TargetCheck.fail(TargetIssue.PROBE_TIMEOUT)
        assertFalse(failed.ok)
        assertEquals(TargetIssue.PROBE_TIMEOUT, failed.issue)
    }
}
