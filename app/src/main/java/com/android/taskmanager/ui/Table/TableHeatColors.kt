package com.android.taskmanager

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

/**
 * 统计格热度底色。
 *
 * 默认跟随时设置页的强调色：深色主题把 primaryContainer 往 primary 拉 35%，
 * 浅色主题直接用 primary，透明度随占用从 0.04 到 0.60。
 *
 * 打开「表格强调颜色」后，改用旧版进程页 / 用户页那支固定蓝，
 * 透明度按旧公式 0.07 + 0.29 * fraction 铺满整格——颜色更醒目、更容易扫读。
 * 这个开关只被进程页和用户页消费，其它页面不受影响。
 */
@Composable
fun tableHeatColor(fraction: Float?): Color {

    if (fraction == null) return Color.Transparent

    val f = fraction.coerceIn(0f, 1f)

    if (ThemeState.tableAccentColor.value) {
        return TableAccentBlue.copy(alpha = 0.07f + 0.29f * f)
    }

    val scheme = MaterialTheme.colorScheme

    val base = if (scheme.surface.luminance() < 0.5f) {
        lerp(scheme.primaryContainer, scheme.primary, 0.35f)
    } else {
        scheme.primary
    }

    // 0 只留一层很淡的底，避免整列 0.0% 也铺成一条明显的色带；
    // 一旦有实际占用，起点直接到 0.16，低占用也能看出颜色。
    val alpha = if (f <= 0f) 0.04f else 0.16f + 0.44f * f

    return base.copy(alpha = alpha)
}

/** 旧版进程页 / 用户页共用的固定强调蓝，也作为通知图标的蓝色配色。 */
internal val TableAccentBlue = Color(0xFF1E88E5)
