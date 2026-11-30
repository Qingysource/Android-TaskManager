package com.android.taskmanager.service

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 页面自己的视图存档。
 *
 * 和 `detail_view.json` 一样，这些文件只属于对应页面，不塞进 settings.json：
 * 设置页不显示、不管理它们，"重置所有设置"也不会顺手抹掉用户调好的列布局。
 *
 * 位置：files/config/Users.json、files/config/Process.json、files/config/AppHistory.json
 * 写入：先写 .tmp，再 rename；失败只返回 false，不让页面崩。
 */

private const val PAGE_CONFIG_DIR = "config"

private const val PAGE_TMP_SUFFIX = ".tmp"

private fun pageConfigFile(context: Context, fileName: String): File =
    File(File(context.filesDir, PAGE_CONFIG_DIR), fileName)

private fun readPageConfig(context: Context, fileName: String): JSONObject? = try {
    val file = pageConfigFile(context, fileName)
    if (file.exists()) JSONObject(file.readText(Charsets.UTF_8)) else null
} catch (_: Exception) {
    null
}

private fun writePageConfig(context: Context, fileName: String, json: JSONObject): Boolean {

    return try {

        val target = pageConfigFile(context, fileName)
        val dir = target.parentFile ?: return false

        if (!dir.exists() && !dir.mkdirs()) return false

        val tmp = File(dir, fileName + PAGE_TMP_SUFFIX)

        tmp.writeText(json.toString(2), Charsets.UTF_8)

        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }

        true

    } catch (_: Exception) {
        false
    }
}

// ============================================================
// 应用历史记录页：可见列 + 列宽
// ============================================================

object AppHistoryViewStore {

    /** 页面专属存档：files/config/AppHistory.json。 */
    const val FILE_NAME = "AppHistory.json"

    private const val KEY_VISIBLE_COLUMNS = "visible_columns"

    private const val KEY_COLUMN_WIDTHS = "column_widths"

    data class State(
        val visibleColumns: Set<String>,
        val columnWidths: Map<String, Int>
    )

    fun filePath(context: Context): File = pageConfigFile(context, FILE_NAME)

    /**
     * 读可见列和列宽。没有存档、文件坏了、存档里一个认识的列都没有时，
     * 立即把默认值写盘——下次打开还是默认布局。
     *
     * @param knownColumns 当前列定义里存在的 id
     * @param defaultVisible 首次打开 / 存档丢失时的默认可见列（含固定列）
     * @param defaultWidths 每一列出厂宽度
     * @param minWidth 可拖动的最小宽度
     * @param maxWidth 可拖动的最大宽度
     */
    fun load(
        context: Context,
        knownColumns: Set<String>,
        defaultVisible: Set<String>,
        defaultWidths: Map<String, Int>,
        minWidth: Int,
        maxWidth: Int
    ): State {

        val fallback = defaultVisible
            .filter { it in knownColumns }
            .ifEmpty { knownColumns.toSet() }
            .toSet()

        val json = readPageConfig(context, FILE_NAME)

        var changed = json == null

        val rawVisible = json?.optJSONArray(KEY_VISIBLE_COLUMNS)?.let { array ->

            (0 until array.length())
                .mapNotNull { index ->
                    array.optString(index).takeIf { it.isNotBlank() }
                }
        }

        val saved = rawVisible
            ?.filter { it in knownColumns }
            ?.toSet()
            ?: emptySet()

        if (saved.isEmpty()) {
            changed = true
        } else if (rawVisible != null && rawVisible.size != saved.size) {
            changed = true
        }

        val visible = if (saved.isEmpty()) fallback else saved

        val rawWidths = json?.optJSONObject(KEY_COLUMN_WIDTHS)

        val widths = LinkedHashMap<String, Int>(knownColumns.size)

        knownColumns.forEach { column ->

            val fallbackWidth = defaultWidths[column] ?: 0

            val savedWidth = rawWidths?.optInt(column, -1) ?: -1

            if (savedWidth !in minWidth..maxWidth) changed = true

            widths[column] = if (savedWidth in minWidth..maxWidth) savedWidth else fallbackWidth
        }

        val state = State(visible, widths)

        if (changed) save(context, state)

        return state
    }

    fun save(context: Context, visibleColumns: Set<String>, columnWidths: Map<String, Int>): Boolean {

        if (visibleColumns.isEmpty()) return false

        val json = JSONObject()

        val array = JSONArray()

        visibleColumns.forEach { array.put(it) }

        json.put(KEY_VISIBLE_COLUMNS, array)

        val widthObject = JSONObject()

        columnWidths.forEach { (column, width) -> widthObject.put(column, width) }

        json.put(KEY_COLUMN_WIDTHS, widthObject)

        return writePageConfig(context, FILE_NAME, json)
    }

    fun save(context: Context, state: State): Boolean =
        save(context, state.visibleColumns, state.columnWidths)
}

// ============================================================
// 服务页：可见列 + 列宽
// ============================================================

object ServicesViewStore {

    /** 页面专属存档：files/config/Services.json。 */
    const val FILE_NAME = "Services.json"

    private const val KEY_VISIBLE_COLUMNS = "visible_columns"

    private const val KEY_COLUMN_WIDTHS = "column_widths"

    data class State(
        val visibleColumns: Set<String>,
        val columnWidths: Map<String, Int>
    )

    fun filePath(context: Context): File = pageConfigFile(context, FILE_NAME)

    fun load(
        context: Context,
        knownColumns: Set<String>,
        defaultVisible: Set<String>,
        defaultWidths: Map<String, Int>,
        minWidth: Int,
        maxWidth: Int
    ): State {

        val fallback = defaultVisible
            .filter { it in knownColumns }
            .ifEmpty { knownColumns.toSet() }
            .toSet()

        val json = readPageConfig(context, FILE_NAME)

        var changed = json == null

        val rawVisible = json?.optJSONArray(KEY_VISIBLE_COLUMNS)?.let { array ->

            (0 until array.length())
                .mapNotNull { index -> array.optString(index).takeIf { it.isNotBlank() } }
        }

        val saved = rawVisible
            ?.filter { it in knownColumns }
            ?.toSet()
            ?: emptySet()

        if (saved.isEmpty()) {
            changed = true
        } else if (rawVisible != null && rawVisible.size != saved.size) {
            changed = true
        }

        val visible = if (saved.isEmpty()) fallback else saved

        val rawWidths = json?.optJSONObject(KEY_COLUMN_WIDTHS)

        val widths = LinkedHashMap<String, Int>(knownColumns.size)

        knownColumns.forEach { column ->

            val fallbackWidth = defaultWidths[column] ?: 0

            val savedWidth = rawWidths?.optInt(column, -1) ?: -1

            if (savedWidth !in minWidth..maxWidth) changed = true

            widths[column] = if (savedWidth in minWidth..maxWidth) savedWidth else fallbackWidth
        }

        val state = State(visible, widths)

        if (changed) save(context, state)

        return state
    }

    fun save(context: Context, visibleColumns: Set<String>, columnWidths: Map<String, Int>): Boolean {

        if (visibleColumns.isEmpty()) return false

        val json = JSONObject()

        val array = JSONArray()

        visibleColumns.forEach { array.put(it) }

        json.put(KEY_VISIBLE_COLUMNS, array)

        val widthObject = JSONObject()

        columnWidths.forEach { (column, width) -> widthObject.put(column, width) }

        json.put(KEY_COLUMN_WIDTHS, widthObject)

        return writePageConfig(context, FILE_NAME, json)
    }

    fun save(context: Context, state: State): Boolean =
        save(context, state.visibleColumns, state.columnWidths)
}

// ============================================================
// 用户页：可见列 + 列宽 + 资源值模式
// ============================================================

object UsersViewStore {

    /** 页面专属存档：files/config/Users.json。 */
    const val FILE_NAME = "Users.json"

    private const val KEY_VISIBLE_COLUMNS = "visible_columns"

    private const val KEY_COLUMN_WIDTHS = "column_widths"

    private const val KEY_RESOURCE_MODES = "resource_modes"

    private const val FIXED_USER_COLUMN = "USER"

    data class State(
        val visibleColumns: Set<String>,
        val columnWidths: Map<String, Int>,
        val resourceModes: Map<String, String>
    )

    fun filePath(context: Context): File = pageConfigFile(context, FILE_NAME)

    /**
     * 读整份用户页视图状态。
     *
     * - 没有存档 / 文件坏了 / 可见列全不认识：用 [defaultVisible]、[defaultWidths]、
     *   [defaultResourceModes] 并立即写盘；
     * - 存档只有一部分字段：缺的字段按默认补，并写回完整状态；
     * - 可见列始终包含固定的 USER 列；
     * - 列宽只认 [minWidth]..[maxWidth] 内的值，坏值退回该列出厂宽度。
     */
    fun load(
        context: Context,
        knownColumns: Set<String>,
        defaultVisible: Set<String>,
        defaultWidths: Map<String, Int>,
        defaultResourceModes: Map<String, String>,
        minWidth: Int,
        maxWidth: Int
    ): State {

        val fallbackVisible = defaultVisible
            .filter { it in knownColumns }
            .ifEmpty { knownColumns.toSet() }
            .toMutableSet()

        if (FIXED_USER_COLUMN in knownColumns) fallbackVisible.add(FIXED_USER_COLUMN)

        val json = readPageConfig(context, FILE_NAME)

        var changed = json == null

        val rawVisible = json?.optJSONArray(KEY_VISIBLE_COLUMNS)?.let { array ->

            (0 until array.length())
                .mapNotNull { index ->
                    array.optString(index).takeIf { it.isNotBlank() }
                }
        }

        val visible = rawVisible
            ?.filter { it in knownColumns }
            ?.toMutableSet()
            ?: mutableSetOf()

        if (visible.isEmpty()) {
            changed = true
            visible.addAll(fallbackVisible)
        } else if (rawVisible != null && rawVisible.size != visible.size) {
            changed = true
        }

        if (FIXED_USER_COLUMN in knownColumns) {
            if (FIXED_USER_COLUMN !in visible) changed = true
            visible.add(FIXED_USER_COLUMN)
        }

        val rawWidths = json?.optJSONObject(KEY_COLUMN_WIDTHS)

        val widths = HashMap<String, Int>(knownColumns.size)

        knownColumns.forEach { column ->

            val fallback = defaultWidths[column] ?: 0

            val saved = rawWidths?.optInt(column, -1) ?: -1

            if (saved !in minWidth..maxWidth) changed = true

            val width = if (saved in minWidth..maxWidth) saved else fallback

            widths[column] = width
        }

        val rawModes = json?.optJSONObject(KEY_RESOURCE_MODES)

        val modes = HashMap<String, String>(defaultResourceModes.size)

        defaultResourceModes.forEach { (kind, fallback) ->

            val saved = rawModes?.optString(kind, "").orEmpty()

            val mode = if (saved == "percent" || saved == "value") saved else fallback

            modes[kind] = mode

            if (saved != mode) changed = true
        }

        val state = State(visible, widths, modes)

        if (changed) save(context, state)

        return state
    }

    fun save(
        context: Context,
        visibleColumns: Set<String>,
        columnWidths: Map<String, Int>,
        resourceModes: Map<String, String>
    ): Boolean {

        if (visibleColumns.isEmpty()) return false

        val json = JSONObject()

        val columnArray = JSONArray()

        visibleColumns.forEach { columnArray.put(it) }

        json.put(KEY_VISIBLE_COLUMNS, columnArray)

        val widthObject = JSONObject()

        columnWidths.forEach { (column, width) -> widthObject.put(column, width) }

        json.put(KEY_COLUMN_WIDTHS, widthObject)

        val modeObject = JSONObject()

        resourceModes.forEach { (kind, mode) -> modeObject.put(kind, mode) }

        json.put(KEY_RESOURCE_MODES, modeObject)

        return writePageConfig(context, FILE_NAME, json)
    }

    fun save(context: Context, state: State): Boolean =
        save(context, state.visibleColumns, state.columnWidths, state.resourceModes)
}

// ============================================================
// 进程页：可见列 + 资源值显示方式
// ============================================================

object ProcessViewStore {

    /** 页面专属存档：files/config/Process.json。 */
    const val FILE_NAME = "Process.json"

    private const val KEY_VISIBLE_COLUMNS = "visible_columns"

    private const val KEY_RESOURCE_MODES = "resource_modes"

    /** 名称列是表格骨架，不出现在列选择里，也永远不能被取消。 */
    private const val FIXED_NAME_COLUMN = "NAME"

    data class State(
        val visibleColumns: Set<String>,
        val resourceModes: Map<String, String>
    )

    fun filePath(context: Context): File = pageConfigFile(context, FILE_NAME)

    /**
     * 读进程页视图状态。
     *
     * - 没有存档 / 文件坏了 / 一个认识的列都没有：用默认可见列并立即写盘；
     * - 存档里少了 NAME：补回来后写盘；
     * - 资源值模式只认 `value` / `percent`，其余退回默认。
     */
    fun load(
        context: Context,
        knownColumns: Set<String>,
        defaultVisible: Set<String>,
        defaultResourceModes: Map<String, String>
    ): State {

        val fallbackVisible = defaultVisible
            .filter { it in knownColumns }
            .ifEmpty { knownColumns.toSet() }
            .toMutableSet()

        if (FIXED_NAME_COLUMN in knownColumns) fallbackVisible.add(FIXED_NAME_COLUMN)

        val json = readPageConfig(context, FILE_NAME)

        var changed = json == null

        val rawVisible = json?.optJSONArray(KEY_VISIBLE_COLUMNS)?.let { array ->

            (0 until array.length())
                .mapNotNull { index ->
                    array.optString(index).takeIf { it.isNotBlank() }
                }
        }

        val visible = rawVisible
            ?.filter { it in knownColumns }
            ?.toMutableSet()
            ?: mutableSetOf()

        if (visible.isEmpty()) {
            changed = true
            visible.addAll(fallbackVisible)
        } else if (rawVisible != null && rawVisible.size != visible.size) {
            changed = true
        }

        if (FIXED_NAME_COLUMN in knownColumns) {
            if (FIXED_NAME_COLUMN !in visible) changed = true
            visible.add(FIXED_NAME_COLUMN)
        }

        val rawModes = json?.optJSONObject(KEY_RESOURCE_MODES)

        val modes = HashMap<String, String>(defaultResourceModes.size)

        defaultResourceModes.forEach { (kind, fallback) ->

            val saved = rawModes?.optString(kind, "").orEmpty()

            val mode = if (saved == "percent" || saved == "value") saved else fallback

            modes[kind] = mode

            if (saved != mode) changed = true
        }

        val state = State(visible, modes)

        if (changed) save(context, state)

        return state
    }

    fun save(
        context: Context,
        visibleColumns: Set<String>,
        resourceModes: Map<String, String>
    ): Boolean {

        if (visibleColumns.isEmpty()) return false

        val json = JSONObject()

        val columnArray = JSONArray()

        visibleColumns.forEach { columnArray.put(it) }

        json.put(KEY_VISIBLE_COLUMNS, columnArray)

        val modeObject = JSONObject()

        resourceModes.forEach { (kind, mode) -> modeObject.put(kind, mode) }

        json.put(KEY_RESOURCE_MODES, modeObject)

        return writePageConfig(context, FILE_NAME, json)
    }

    fun save(context: Context, state: State): Boolean =
        save(context, state.visibleColumns, state.resourceModes)
}

// ============================================================
// 启动应用页：可见列 + 列宽 + 本应用记录下来的禁用时刻
// ============================================================

object StartupViewStore {

    /** 页面专属存档：files/config/Startup.json。 */
    const val FILE_NAME = "Startup.json"

    private const val KEY_VISIBLE_COLUMNS = "visible_columns"

    private const val KEY_COLUMN_WIDTHS = "column_widths"

    private const val KEY_DISABLED_AT = "disabled_at"

    private val lock = Any()

    data class State(
        val visibleColumns: Set<String>,
        val disabledAt: Map<String, Long>,
        val columnWidths: Map<String, Int>
    )

    fun filePath(context: Context): File = pageConfigFile(context, FILE_NAME)

    /**
     * 读页面状态。没有存档 / 文件坏了 / 可见列全不认识时，写入默认列和默认列宽；
     * 禁用时刻是附加状态，读不到就当没有，不影响列布局。
     */
    fun load(
        context: Context,
        knownColumns: Set<String>,
        defaultVisible: Set<String>,
        defaultWidths: Map<String, Int>,
        minWidth: Int,
        maxWidth: Int
    ): State = synchronized(lock) {

        val fallback = defaultVisible
            .filter { it in knownColumns }
            .ifEmpty { knownColumns.toSet() }
            .toSet()

        val json = readPageConfig(context, FILE_NAME)

        var changed = json == null

        val rawVisible = json?.optJSONArray(KEY_VISIBLE_COLUMNS)?.let { array ->

            (0 until array.length())
                .mapNotNull { index -> array.optString(index).takeIf { it.isNotBlank() } }
        }

        val saved = rawVisible
            ?.filter { it in knownColumns }
            ?.toSet()
            ?: emptySet()

        if (saved.isEmpty()) {
            changed = true
        } else if (rawVisible != null && rawVisible.size != saved.size) {
            changed = true
        }

        val visible = if (saved.isEmpty()) fallback else saved

        val disabledAt = readDisabledAt(json)

        val rawWidths = json?.optJSONObject(KEY_COLUMN_WIDTHS)

        val widths = LinkedHashMap<String, Int>(knownColumns.size)

        knownColumns.forEach { column ->

            val fallbackWidth = defaultWidths[column] ?: 0

            val savedWidth = rawWidths?.optInt(column, -1) ?: -1

            if (savedWidth !in minWidth..maxWidth) changed = true

            widths[column] = if (savedWidth in minWidth..maxWidth) savedWidth else fallbackWidth
        }

        val state = State(visible, disabledAt, widths)

        if (changed) writeState(context, visible, widths)

        state
    }

    fun save(
        context: Context,
        visibleColumns: Set<String>,
        columnWidths: Map<String, Int>
    ): Boolean = synchronized(lock) {

        if (visibleColumns.isEmpty()) false
        else writeState(context, visibleColumns, columnWidths)
    }

    /** 记录本应用执行禁用操作的真实时刻；只写这一项，不动可见列和列宽。 */
    fun markDisabled(context: Context, packageName: String, atMs: Long): Boolean =
        synchronized(lock) {

            val json = readPageConfig(context, FILE_NAME) ?: JSONObject()

            val disabled = json.optJSONObject(KEY_DISABLED_AT) ?: JSONObject()

            disabled.put(packageName, atMs)

            json.put(KEY_DISABLED_AT, disabled)

            writePageConfig(context, FILE_NAME, json)
        }

    /** 重新启用时清掉本应用记录的时刻；外部启用的情况不会留下假时间。 */
    fun clearDisabled(context: Context, packageName: String): Boolean =
        synchronized(lock) {

            val json = readPageConfig(context, FILE_NAME) ?: return true

            val disabled = json.optJSONObject(KEY_DISABLED_AT) ?: return true

            if (!disabled.has(packageName)) return true

            disabled.remove(packageName)

            json.put(KEY_DISABLED_AT, disabled)

            writePageConfig(context, FILE_NAME, json)
        }

    fun disabledAt(context: Context, packageName: String): Long? = synchronized(lock) {
        readDisabledAt(readPageConfig(context, FILE_NAME))[packageName]
    }

    /** 一次读出全部禁用时刻，供启动应用页给整张表填值，避免每个包读一遍文件。 */
    fun disabledAtAll(context: Context): Map<String, Long> = synchronized(lock) {
        readDisabledAt(readPageConfig(context, FILE_NAME))
    }

    private fun readDisabledAt(json: JSONObject?): Map<String, Long> {

        val objectValue = json?.optJSONObject(KEY_DISABLED_AT) ?: return emptyMap()

        val result = HashMap<String, Long>(objectValue.length())

        objectValue.keys().forEach { key ->
            val value = objectValue.optLong(key, -1L)
            if (value > 0L) result[key] = value
        }

        return result
    }

    private fun writeState(
        context: Context,
        visibleColumns: Set<String>,
        columnWidths: Map<String, Int>
    ): Boolean {

        val json = readPageConfig(context, FILE_NAME) ?: JSONObject()

        val array = JSONArray()

        visibleColumns.forEach { array.put(it) }

        json.put(KEY_VISIBLE_COLUMNS, array)

        val widthObject = JSONObject()

        columnWidths.forEach { (column, width) -> widthObject.put(column, width) }

        json.put(KEY_COLUMN_WIDTHS, widthObject)

        return writePageConfig(context, FILE_NAME, json)
    }
}
