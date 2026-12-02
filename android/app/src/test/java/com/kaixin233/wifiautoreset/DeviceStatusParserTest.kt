package com.kaixin233.wifiautoreset

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 设备状态解析：验证中文标签映射、失败判定、嵌套展开与异常输入兜底。 */
class DeviceStatusParserTest {

    @Test
    fun flatJson_mapsKnownKeysAndSkipsMeta() {
        val items = DeviceStatusParser.parse(
            """{"result":"0","msg":"ok","battery":"85%","csq":"-67","onlineNum":3,"uptime":"2h13m"}""",
        )
        assertEquals(4, items.size)
        assertEquals("电量", items[0].label)
        assertEquals("85%", items[0].value)
        assertEquals("信号", items[1].label)
        assertEquals("-67", items[1].value)
        assertEquals("在线设备", items[2].label)
        assertEquals("3", items[2].value)
        assertEquals("运行时长", items[3].label)
        assertFalse(items.any { it.label in setOf("result", "msg") })
    }

    @Test
    fun failedResult_returnsSingleFailedItemWithMessage() {
        val items = DeviceStatusParser.parse("""{"result":"1","msg":"api not found"}""")
        assertEquals(1, items.size)
        assertEquals("结果", items[0].label)
        assertTrue(items[0].value.contains("读取失败"))
        assertTrue(items[0].value.contains("api not found"))
        assertTrue(items[0].failed)
    }

    @Test
    fun nestedObject_isFlattenedOneLevel() {
        val items = DeviceStatusParser.parse(
            """{"result":"0","deviceInfo":{"model":"MiFi-281F","swVersion":"1.2.3"}}""",
        )
        assertEquals(2, items.size)
        assertEquals("型号", items[0].label)
        assertEquals("MiFi-281F", items[0].value)
        assertEquals("固件版本", items[1].label)
        assertEquals("1.2.3", items[1].value)
    }

    @Test
    fun unknownKey_keepsOriginalName() {
        val items = DeviceStatusParser.parse("""{"result":"0","fooBar":"xyz"}""")
        assertEquals(1, items.size)
        assertEquals("fooBar", items[0].label)
        assertEquals("xyz", items[0].value)
    }

    @Test
    fun escapedString_isUnescaped() {
        val items = DeviceStatusParser.parse("""{"result":"0","ssid":"My\"WiFi"}""")
        assertEquals("My\"WiFi", items[0].value)
    }

    @Test
    fun blankAndNonJson_inputAreSafe() {
        assertTrue(DeviceStatusParser.parse(null)[0].failed)
        assertTrue(DeviceStatusParser.parse("")[0].failed)
        val plain = DeviceStatusParser.parse("plain text response")
        assertEquals("状态", plain[0].label)
        assertEquals("plain text response", plain[0].value)
        assertFalse(plain[0].failed)
    }

    @Test
    fun emptyObject_returnsFailedPlaceholder() {
        val items = DeviceStatusParser.parse("""{"result":"0","msg":"ok"}""")
        assertEquals(1, items.size)
        assertTrue(items[0].failed)
    }
}
