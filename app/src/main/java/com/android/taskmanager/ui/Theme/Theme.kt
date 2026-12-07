/**
 * ============================================================
 * 应用主题（配色装配）
 * ============================================================
 *
 * 配色方案移植自 Eynnzerr/TelemetryCleaner 的 ui/theme/Theme.kt 与 Color.kt：
 * 每个颜色都是预先定义好的一整套 Material 3 浅色 / 深色色板，而不是按种子色临时计算。
 * 这样色板和设置页预览、实际界面颜色能严格一致。
 *
 * 规则（按优先级从高到低）：
 * 1. 强调色 = `system` 且设备为 Android 12+ → 使用系统壁纸动态取色（Monet）；
 *    取色失败或低版本 → 回落青绿色板（与参考实现一致）。
 * 2. 强调色 = 具体色板 → 绕过 Monet，直接使用该色板对应的浅 / 深色方案。
 * 3. 深浅模式仍由「应用主题」决定：`system` 跟随系统，`light` / `dark` 强制对应模式。
 * 4. 非法值 → 当成 `system`，不让一个脏值把界面搞成空白。
 *
 * 为什么主题状态放在一个进程级可变状态里，而不是塞进 Activity：
 * - 主界面（MainActivity）和浮窗（UIService 里的 ComposeView）是同一进程里的两处界面，
 *   主题切换必须同时生效，否则"点一下深色，浮窗还是白的"；
 * - 设置页改值走的是 UIService，Service 拿不到 Activity，
 *   写这个状态就等于同时通知了两处，两边各自重组，不需要重启应用。
 */
package com.android.taskmanager

import com.android.taskmanager.SettingsCatalog

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView

import androidx.core.view.WindowCompat

// ============================================================
// 主题取值（与 SettingsCatalog.THEMES 一一对应）
// ============================================================

/** 跟随系统的深浅色，并优先使用动态取色。 */
const val THEME_MODE_SYSTEM: String = SettingsCatalog.THEME_SYSTEM

/** 强制浅色。 */
const val THEME_MODE_LIGHT: String = SettingsCatalog.THEME_LIGHT

/** 强制深色。 */
const val THEME_MODE_DARK: String = SettingsCatalog.THEME_DARK

/**
 * 主题状态的进程内共享状态。
 *
 * 写入口只有启动初始化与设置变更两条链路：
 * - MainActivity.onCreate（启动时用设置快照初始化 mode / color）；
 * - UIService.applyTheme / applyAppColor（设置页改值时实时切换）。
 *
 * 读入口是所有 Compose 界面：TaskManagerTheme 默认读这里的值，
 * 值一变，读它的界面自动重组——不需要重启应用，也不需要额外的广播。
 */
internal object ThemeState {

    /** 当前主题模式（取值见上方三个常量）。 */
    val mode = mutableStateOf(THEME_MODE_SYSTEM)

    /** 当前强调色（取值见 SettingsCatalog.COLORS）。 */
    val color = mutableStateOf(SettingsCatalog.COLOR_SYSTEM)

    /**
     * 表格强调颜色：进程页 / 用户页的统计热度格是否固定使用旧版醒目蓝。
     *
     * 写入口与主题一样（启动初始化 + 设置变更）；两个页面读它后自动重组，
     * 不需要重启应用。其它页面不读这个值。
     */
    val tableAccentColor = mutableStateOf(false)
}

/**
 * 把任意字符串收敛成三个合法主题模式之一。
 *
 * 非法值（空串 / 手改配置写的别的词）一律当"使用系统设置"：
 * 主题是纯外观项，不值得为它报错或阻断启动。
 */
internal fun normalizeThemeMode(raw: String?): String {
    return when (raw) {
        THEME_MODE_LIGHT -> THEME_MODE_LIGHT

        THEME_MODE_DARK -> THEME_MODE_DARK

        else -> THEME_MODE_SYSTEM
    }
}

/** 把任意字符串收敛成合法的强调色 code；非法值当"跟随系统"。 */
internal fun normalizeThemeColor(raw: String?): String {
    if (raw == "blue_grey") {
        return SettingsCatalog.COLOR_SLATE
    }

    return if (raw != null && raw in SettingsCatalog.COLORS) raw else SettingsCatalog.COLOR_SYSTEM
}

// ============================================================
// 配色方案（照搬 TelemetryCleaner）
// ============================================================

/** 参考实现的青绿色板：在没有动态取色时也是默认外观。 */
private val TealLightColorScheme = lightColorScheme(
    primary = Color(0xFF1E6551),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFADF0D6),
    onPrimaryContainer = Color(0xFF002116),
    secondary = Color(0xFF4B6359),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD8E8DD),
    onSecondaryContainer = Color(0xFF15261F),
    tertiary = Color(0xFF3F6286),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFD6E4FF),
    onTertiaryContainer = Color(0xFF152D4A),
    surface = Color(0xFFF7FBF7),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF0F6F1),
    surfaceContainer = Color(0xFFEAF0EB),
    surfaceContainerHigh = Color(0xFFE4EAE5),
    surfaceContainerHighest = Color(0xFFDDE4DF),
    onSurface = Color(0xFF191F1B),
    onSurfaceVariant = Color(0xFF414A44)
)

private val TealDarkColorScheme = darkColorScheme(
    primary = Color(0xFF91D3BA),
    onPrimary = Color(0xFF003829),
    primaryContainer = Color(0xFF00513E),
    onPrimaryContainer = Color(0xFFADF0D6),
    secondary = Color(0xFFB3CCC0),
    onSecondary = Color(0xFF1E352C),
    secondaryContainer = Color(0xFF334A3F),
    onSecondaryContainer = Color(0xFFCFE9D9),
    tertiary = Color(0xFFA7CBEF),
    onTertiary = Color(0xFF0A3354),
    tertiaryContainer = Color(0xFF2B425E),
    onTertiaryContainer = Color(0xFFD3E4FF),
    surface = Color(0xFF111713),
    surfaceContainerLowest = Color(0xFF0C120E),
    surfaceContainerLow = Color(0xFF191F1B),
    surfaceContainer = Color(0xFF1D241F),
    surfaceContainerHigh = Color(0xFF272E29),
    surfaceContainerHighest = Color(0xFF313934),
    onSurface = Color(0xFFE0E6E1),
    onSurfaceVariant = Color(0xFFBFC9C2)
)

/** 青绿：原始浅 / 深色板。 */
private val TealSchemes = TealLightColorScheme to TealDarkColorScheme

/** 蓝色：紫罗兰三级色。 */
private val BlueSchemes = presetSchemes(
    lightPrimary = Color(0xFF345CA6),
    lightContainer = Color(0xFFD9E2FF),
    lightTertiary = Color(0xFF705575),
    lightTertiaryContainer = Color(0xFFFAD8FD),
    darkPrimary = Color(0xFFAEC6FF),
    darkContainer = Color(0xFF19437D),
    darkTertiary = Color(0xFFDDBCE0),
    darkTertiaryContainer = Color(0xFF573E5C)
)

/** 紫色：玫瑰珊瑚三级色。 */
private val PurpleSchemes = presetSchemes(
    lightPrimary = Color(0xFF6B4FA2),
    lightContainer = Color(0xFFEBDCFF),
    lightTertiary = Color(0xFF834C64),
    lightTertiaryContainer = Color(0xFFFFD8E6),
    darkPrimary = Color(0xFFD4BBFF),
    darkContainer = Color(0xFF533788),
    darkTertiary = Color(0xFFF6B2CD),
    darkTertiaryContainer = Color(0xFF68354C)
)

/** 琥珀：鼠尾草绿三级色。 */
private val AmberSchemes = presetSchemes(
    lightPrimary = Color(0xFF805613),
    lightContainer = Color(0xFFFFDFAD),
    lightTertiary = Color(0xFF47664A),
    lightTertiaryContainer = Color(0xFFC9ECC9),
    darkPrimary = Color(0xFFF3BF69),
    darkContainer = Color(0xFF604000),
    darkTertiary = Color(0xFFADD0AE),
    darkTertiaryContainer = Color(0xFF304E34)
)

/** 绿色：青蓝三级色。 */
private val GreenSchemes = presetSchemes(
    lightPrimary = Color(0xFF386A20),
    lightContainer = Color(0xFFD4F0B9),
    lightTertiary = Color(0xFF19686B),
    lightTertiaryContainer = Color(0xFFA8EFF2),
    darkPrimary = Color(0xFFA4D789),
    darkContainer = Color(0xFF22520B),
    darkTertiary = Color(0xFF8CD3D6),
    darkTertiaryContainer = Color(0xFF004F52)
)

/** 青色：靛蓝三级色。 */
private val CyanSchemes = presetSchemes(
    lightPrimary = Color(0xFF006878),
    lightContainer = Color(0xFFB2EBF6),
    lightTertiary = Color(0xFF4E5E8A),
    lightTertiaryContainer = Color(0xFFD9E2FF),
    darkPrimary = Color(0xFF7CD4E5),
    darkContainer = Color(0xFF004E5B),
    darkTertiary = Color(0xFFB7C7F9),
    darkTertiaryContainer = Color(0xFF364670)
)

/** 玫瑰：暖陶土三级色。 */
private val RoseSchemes = presetSchemes(
    lightPrimary = Color(0xFF9B3F63),
    lightContainer = Color(0xFFFFD8E6),
    lightTertiary = Color(0xFF7F5634),
    lightTertiaryContainer = Color(0xFFFFDCC2),
    darkPrimary = Color(0xFFFFB0CB),
    darkContainer = Color(0xFF7C2849),
    darkTertiary = Color(0xFFF2BC93),
    darkTertiaryContainer = Color(0xFF633F20)
)

/** 橙色：橄榄琥珀三级色。 */
private val OrangeSchemes = presetSchemes(
    lightPrimary = Color(0xFF994612),
    lightContainer = Color(0xFFFFDCC7),
    lightTertiary = Color(0xFF65602B),
    lightTertiaryContainer = Color(0xFFECE5A3),
    darkPrimary = Color(0xFFFFB68B),
    darkContainer = Color(0xFF793100),
    darkTertiary = Color(0xFFD0C989),
    darkTertiaryContainer = Color(0xFF4D4816)
)

/** 灰蓝：淡紫三级色。 */
private val SlateSchemes = presetSchemes(
    lightPrimary = Color(0xFF485E7B),
    lightContainer = Color(0xFFD3E4FF),
    lightTertiary = Color(0xFF6A5779),
    lightTertiaryContainer = Color(0xFFF1DAFF),
    darkPrimary = Color(0xFFB0C8E8),
    darkContainer = Color(0xFF304662),
    darkTertiary = Color(0xFFD6BEE5),
    darkTertiaryContainer = Color(0xFF523F60)
)

/** 按色板 code 取对应的浅 / 深色方案。 */
private fun schemesOf(color: String): Pair<ColorScheme, ColorScheme> = when (color) {
    SettingsCatalog.COLOR_BLUE -> BlueSchemes
    SettingsCatalog.COLOR_PURPLE -> PurpleSchemes
    SettingsCatalog.COLOR_AMBER -> AmberSchemes
    SettingsCatalog.COLOR_GREEN -> GreenSchemes
    SettingsCatalog.COLOR_CYAN -> CyanSchemes
    SettingsCatalog.COLOR_ROSE -> RoseSchemes
    SettingsCatalog.COLOR_ORANGE -> OrangeSchemes
    SettingsCatalog.COLOR_SLATE -> SlateSchemes

    // SYSTEM 在没有动态取色时也回落到青绿，和参考实现一致
    else -> TealSchemes
}

/**
 * 从预设生成完整的一套 Material 3 色板。
 *
 * 背景、表面、描边都由主色与前景色插值得到，保证切换颜色时整页观感统一；
 * 三级色只用于点缀，不覆盖主色。
 */
private fun presetSchemes(
    lightPrimary: Color,
    lightContainer: Color,
    lightTertiary: Color,
    lightTertiaryContainer: Color,
    darkPrimary: Color,
    darkContainer: Color,
    darkTertiary: Color,
    darkTertiaryContainer: Color
): Pair<ColorScheme, ColorScheme> =
    presetScheme(
        primary = lightPrimary,
        primaryContainer = lightContainer,
        inversePrimary = darkPrimary,
        tertiary = lightTertiary,
        tertiaryContainer = lightTertiaryContainer,
        darkTheme = false
    ) to presetScheme(
        primary = darkPrimary,
        primaryContainer = darkContainer,
        inversePrimary = lightPrimary,
        tertiary = darkTertiary,
        tertiaryContainer = darkTertiaryContainer,
        darkTheme = true
    )

/** 构造预设色板的完整表面色与强调色角色。 */
private fun presetScheme(
    primary: Color,
    primaryContainer: Color,
    inversePrimary: Color,
    tertiary: Color,
    tertiaryContainer: Color,
    darkTheme: Boolean
): ColorScheme {
    val base = if (darkTheme) darkColorScheme() else lightColorScheme()
    val foreground = if (darkTheme) Color(0xFFE6E6EA) else Color(0xFF191B1F)
    val neutral = if (darkTheme) Color(0xFF111216) else Color(0xFFFFFFFF)
    val surface = lerp(neutral, primary, if (darkTheme) 0.02f else 0.028f)
    val secondary = lerp(primary, foreground, 0.32f)
    val secondaryContainer = lerp(surface, primaryContainer, 0.62f)
    val onAccent = if (darkTheme) lerp(Color.Black, primary, 0.18f) else Color.White
    val onTertiary = if (darkTheme) lerp(Color.Black, tertiary, 0.18f) else Color.White
    val onPrimaryContainer = lerp(foreground, primary, 0.22f)
    val onTertiaryContainer = lerp(foreground, tertiary, 0.22f)

    return base.copy(
        primary = primary,
        onPrimary = onAccent,
        primaryContainer = primaryContainer,
        onPrimaryContainer = onPrimaryContainer,
        inversePrimary = inversePrimary,
        secondary = secondary,
        onSecondary = onAccent,
        secondaryContainer = secondaryContainer,
        onSecondaryContainer = foreground,
        tertiary = tertiary,
        onTertiary = onTertiary,
        tertiaryContainer = tertiaryContainer,
        onTertiaryContainer = onTertiaryContainer,
        background = surface,
        onBackground = foreground,
        surface = surface,
        onSurface = foreground,
        onSurfaceVariant = lerp(foreground, surface, 0.28f),
        surfaceVariant = lerp(surface, foreground, 0.12f),
        surfaceTint = primary,
        surfaceContainerLowest = if (darkTheme) Color(0xFF0C0D10) else Color.White,
        surfaceContainerLow = lerp(surface, foreground, if (darkTheme) 0.045f else 0.032f),
        surfaceContainer = lerp(surface, foreground, if (darkTheme) 0.075f else 0.055f),
        surfaceContainerHigh = lerp(surface, foreground, if (darkTheme) 0.105f else 0.08f),
        surfaceContainerHighest = lerp(surface, foreground, if (darkTheme) 0.14f else 0.105f),
        outline = lerp(foreground, surface, 0.52f),
        outlineVariant = lerp(foreground, surface, if (darkTheme) 0.78f else 0.84f)
    )
}

/** 色板预览的三色：主色 / 主色容器 / 三级色容器，对应色块的上、左下、右下。 */
@Composable
internal fun palettePreviewColors(color: String): Triple<Color, Color, Color> {
    val scheme = resolveColorScheme(
        context = LocalContext.current,
        darkTheme = isSystemInDarkTheme(),
        color = normalizeThemeColor(color)
    )

    return Triple(scheme.primary, scheme.primaryContainer, scheme.tertiaryContainer)
}

// ============================================================
// 装配
// ============================================================

/**
 * 应用主题：包住所有界面内容，向下的页面就能直接用 MaterialTheme.colorScheme。
 *
 * @param mode 主题模式；默认读 [ThemeState.mode]
 * @param color 强调色 code；默认读 [ThemeState.color]
 * @param content 被着色的界面
 */
@Composable
internal fun TaskManagerTheme(
    mode: String = ThemeState.mode.value,
    color: String = ThemeState.color.value,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current

    val darkTheme = when (normalizeThemeMode(mode)) {
        THEME_MODE_DARK -> true

        THEME_MODE_LIGHT -> false

        // 跟随系统的深 / 浅色开关
        else -> isSystemInDarkTheme()
    }

    MaterialTheme(
        colorScheme = resolveColorScheme(
            context = context,
            darkTheme = darkTheme,
            color = normalizeThemeColor(color)
        ),
        content = content
    )

    // 状态栏 / 导航栏的图标明暗跟着主题走：深色主题要浅色图标，否则图标会和背景糊在一起。
    // 浮窗里的 ComposeView 没有 Activity 窗口，这里自然跳过（浮窗本来就没有状态栏）。
    SyncSystemBarAppearance(darkTheme = darkTheme)
}

/**
 * 决定这一帧到底用哪套颜色：
 * - 具体色板 → 直接用该色板预设的浅 / 深色方案，绕过 Monet；
 * - 「跟随系统」→ Android 12+ 优先动态取色，失败或低版本回落青绿。
 *
 * 失败不抛异常：纯外观取色失败不能把界面搞崩。
 */
private fun resolveColorScheme(context: Context, darkTheme: Boolean, color: String): ColorScheme {
    if (color == SettingsCatalog.COLOR_SYSTEM && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val dynamic = runCatching {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }.getOrNull()

        if (dynamic != null) {
            return dynamic
        }
    }

    val (light, dark) = schemesOf(color)

    return if (darkTheme) dark else light
}

/**
 * 把系统栏图标的明暗对齐当前主题。
 *
 * 只改"图标是深还是浅"，不动栏的颜色与布局，所以不会影响现有的边距与横竖屏表现。
 * 任何 ROM 抛异常都吞掉：这是纯外观细节，不能因为它让界面崩。
 */
@Composable
private fun SyncSystemBarAppearance(darkTheme: Boolean) {
    val view = LocalView.current

    // 编辑态 / 预览态没有真实窗口，跳过
    if (view.isInEditMode) {
        return
    }

    val window = view.context.findActivity()?.window ?: return

    SideEffect {
        runCatching {
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !darkTheme

                isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }
}

/** 从一个 Context 往上找 Activity（Compose 里的 Context 常常是包裹过的）。 */
private fun Context.findActivity(): Activity? {
    var current: Context? = this

    while (current != null) {
        if (current is Activity) {
            return current
        }

        current = (current as? ContextWrapper)?.baseContext
    }

    return null
}
