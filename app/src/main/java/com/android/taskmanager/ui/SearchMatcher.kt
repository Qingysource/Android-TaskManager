/**
 * 页面搜索的统一匹配口径。
 *
 * 所有页面的搜索框都走这里，避免每页各写一套：
 * - 字段：进程名 / PID / 发布者（包名）等，由调用方传进来；
 * - 关键字按空白拆成多个词，所有词都要在某个字段里出现（多词是"与"关系）；
 * - 忽略大小写；空关键字视为不过滤。
 *
 * 注意：不要把「用户 ID」「用户名」这类分组字段传给这里。用户页搜 "1" 时
 * 应该匹配所有用户下 PID / 名称 / 包名含 1 的进程，而不是只留下 uid=1。
 */
package com.android.taskmanager

import java.util.Locale

object SearchMatcher {

    fun matches(query: String, vararg fields: String?): Boolean {

        val tokens = query
            .trim()
            .lowercase(Locale.ROOT)
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }

        if (tokens.isEmpty()) return true

        val haystacks = fields.mapNotNull { field ->
            val lower = field?.lowercase(Locale.ROOT)
            if (lower.isNullOrEmpty()) null else lower
        }

        return tokens.all { token -> haystacks.any { it.contains(token) } }
    }
}
