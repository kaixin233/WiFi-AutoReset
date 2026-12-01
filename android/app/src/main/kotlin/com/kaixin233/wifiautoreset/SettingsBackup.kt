package com.kaixin233.wifiautoreset

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * 设置导入导出：把唯一的 SharedPreferences 文件序列化为 JSON，使用系统文件选择器，
 * 不引入任何第三方依赖。导入时按 JSON 中的实际类型还原，未知键忽略。
 */
object SettingsBackup {
    private const val KEY_VERSION = "_backup_version"
    private const val VERSION = 1

    /** 导出当前全部偏好设置到用户选择的文件。 */
    fun export(context: Context, uri: Uri): String {
        val prefs = AlarmScheduler.prefs(context)
        val json = JSONObject().put(KEY_VERSION, VERSION)
        prefs.all.forEach { (key, value) ->
            when (value) {
                is String -> json.put(key, value)
                is Boolean -> json.put(key, value)
                is Int -> json.put(key, value)
                is Long -> json.put(key, value)
                is Float -> json.put(key, value.toDouble())
                is Set<*> -> json.put(key, JSONArray(value.map { it.toString() }))
            }
        }
        val stream = context.contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("无法写入所选文件")
        stream.use {
            it.write(json.toString(2).toByteArray(Charsets.UTF_8))
            it.flush()
        }
        return "已导出 ${prefs.all.size} 项设置"
    }

    /** 从用户选择的 JSON 文件还原设置，返回还原条目数。 */
    fun import(context: Context, uri: Uri): String {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("无法读取所选文件")
        val text = stream.use { it.bufferedReader(Charsets.UTF_8).readText() }
        val json = JSONObject(text)
        val editor = AlarmScheduler.prefs(context).edit()
        val keys = json.keys()
        var count = 0
        while (keys.hasNext()) {
            val key = keys.next()
            if (key == KEY_VERSION) continue
            val value = json.get(key)
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Double -> editor.putLong(key, value.toLong())
                is JSONArray -> {
                    val set = (0 until value.length()).map { value.getString(it) }.toSet()
                    editor.putStringSet(key, set)
                }
                else -> continue
            }
            count++
        }
        editor.apply()
        return "已导入 $count 项设置"
    }
}
