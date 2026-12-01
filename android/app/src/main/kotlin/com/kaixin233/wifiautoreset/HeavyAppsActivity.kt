package com.kaixin233.wifiautoreset

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

/**
 * 大流量应用选择：仅在智能辅助逐秒采样时用于识别前台应用，
 * 不做常驻监听。系统应用默认隐藏，仅列出用户安装的应用。
 */
class HeavyAppsActivity : Activity() {

    private lateinit var packages: List<String>
    private lateinit var listView: ListView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_heavy_apps)
        title = "大流量应用"

        val status = findViewById<TextView>(R.id.text_usage_status)
        status.text = if (ForegroundApps.isGranted(this)) {
            "使用情况访问：已授权"
        } else {
            "使用情况访问：未授权（需授权才能识别前台应用）"
        }
        findViewById<Button>(R.id.btn_usage_access).setOnClickListener {
            ForegroundApps.openSettings(this)
        }

        val selected = SmartScheduler.heavyPackages(this)
        val installed = packageManager.getInstalledPackages(0)
            .filter { (it.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM == 0 }
            .mapNotNull { info ->
                val label = info.applicationInfo?.loadLabel(packageManager)?.toString()
                    ?: info.packageName
                info.packageName to label
            }
            .sortedBy { it.second }

        packages = installed.map { it.first }
        val labels = installed.map { it.second }
        listView = findViewById(R.id.list_apps)
        listView.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_multiple_choice,
            android.R.id.text1,
            labels,
        )
        listView.choiceMode = ListView.CHOICE_MODE_MULTIPLE
        selected.forEach { pkg ->
            val index = packages.indexOf(pkg)
            if (index >= 0) listView.setItemChecked(index, true)
        }
        listView.onItemClickListener =
            AdapterView.OnItemClickListener { _, _, position, _ ->
                listView.setItemChecked(position, !listView.isItemChecked(position))
            }

        findViewById<Button>(R.id.btn_save_apps).setOnClickListener {
            val chosen = mutableSetOf<String>()
            for (i in packages.indices) {
                if (listView.isItemChecked(i)) chosen.add(packages[i])
            }
            SmartScheduler.setHeavyPackages(this, chosen)
            Toast.makeText(this, "已保存 ${chosen.size} 个大流量应用", Toast.LENGTH_SHORT).show()
            finish()
        }
        findViewById<View>(R.id.btn_clear_apps).setOnClickListener {
            for (i in packages.indices) listView.setItemChecked(i, false)
        }
    }

    override fun onResume() {
        super.onResume()
        findViewById<TextView>(R.id.text_usage_status).text =
            if (ForegroundApps.isGranted(this)) "使用情况访问：已授权"
            else "使用情况访问：未授权（需授权才能识别前台应用）"
    }
}
