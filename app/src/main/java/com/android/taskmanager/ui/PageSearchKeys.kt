/**
 * 各页在搜索接口里的稳定 key。
 *
 * 不能用界面标题做 key：标题会随语言变，切语言后搜索词会“丢”，
 * 页面按中文 key 读、MainActivity 按英文标题写，也就永远搜不出来。
 *
 * 这些值是内部协议，不显示给用户；改名要同时改 MainActivity 与页面。
 */
package com.android.taskmanager

object PageSearchKeys {

    const val PROCESSES = "processes"
    const val PERFORMANCE = "performance"
    const val APP_HISTORY = "app_history"
    const val STARTUP = "startup_apps"
    const val USERS = "users"
    const val DETAILS = "details"
    const val SERVICES = "services"
    const val DEBUG = "debug"
    const val SETTINGS = "settings"
}
