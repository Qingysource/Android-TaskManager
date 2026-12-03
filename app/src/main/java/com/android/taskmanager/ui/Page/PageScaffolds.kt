/**
 * 页面骨架合集。
 *
 * 包含：
 * - [PageShell]：普通功能页的“标题区 + 正文 + 整页滚动”骨架；
 * - [DetailCanvasPage]：设备 / 网络详细信息页的“48dp 标题栏 + 分隔线 + 自由工作区”骨架。
 *
 * 两者都只是页面 chrome：不判断页面是否受支持、不取业务数据、不画应用标题栏。
 */
package com.android.taskmanager

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// ============================================================
// 功能页骨架
// ============================================================

/**
 * 功能页统一骨架。
 *
 * 默认形态是"标题行 + 说明 + 正文（整页可滚动）"；
 * 但**各功能页默认不要标题区**（`showHeader = false`）：页面顶部直接就是它该显示的内容
 * （列表、表格、图表）。当前在哪一页由应用标题栏 / 横屏页名行统一指示，页面里再画一遍标题是重复。
 * 唯一保留标题区的是调试页（它的说明文字承担"警告 / 使用须知"的作用）。
 *
 * 可滚动是硬要求：横屏时页面高度会被顶部的 48dp 页名行吃掉一截，
 * 正文稍长就溢出，不给 verticalScroll 用户既看不全也拖不动。
 *
 * @param icon 标题区图标（与导航项一致）；`showHeader = false` 时不需要传
 * @param title 页面名；`showHeader = false` 时不需要传
 * @param subtitle 一句话说明；`showHeader = false` 时不需要传
 * @param showHeader 是否画标题区。默认 false：页面顶部直接是正文内容
 * @param scrollable 正文是否整页纵向滚动（默认 true）。
 *                   详细信息页的表格要"横向 + 纵向"二维滚动，再套一层整页滚动会抢手势、
 *                   高度也会被撑成无限，所以那一页传 false，自己管滚动。
 * @param content 正文；未实现的页面传占位内容即可
 */
@Composable
internal fun PageShell(
    icon: ImageVector? = null,
    title: String = "",
    subtitle: String = "",
    showHeader: Boolean = false,
    scrollable: Boolean = true,
    horizontalPadding: Dp = 24.dp,
    topPadding: Dp = 8.dp,
    bottomPadding: Dp = 24.dp,
    content: @Composable ColumnScope.() -> Unit = {}
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .then(
                if (scrollable) {
                    Modifier.verticalScroll(rememberScrollState())
                } else {
                    Modifier
                }
            )
            // 顶部留白单独收窄：竖屏正文直接接在 TopAppBar（标题 + 搜索框）下面，
            // 原来四面都 24dp 会在标题栏和内容之间空出约 24dp（480dpi 下就是 72px），
            // 看起来像"页面没贴上去"。左右仍保持 24dp，底部也不动。
            .padding(start = horizontalPadding, end = horizontalPadding, top = topPadding, bottom = bottomPadding),

        verticalArrangement = Arrangement.Top,

        horizontalAlignment = Alignment.Start
    ) {

        if (showHeader && title.isNotEmpty()) {

            // 标题行
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {

                icon?.let {

                    Icon(
                        imageVector = it,

                        contentDescription = null,

                        modifier = Modifier.size(28.dp),

                        tint = MaterialTheme.colorScheme.primary
                    )

                    Spacer(
                        modifier = Modifier.width(12.dp)
                    )
                }

                Text(
                    text = title,

                    style = MaterialTheme.typography.headlineSmall,

                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(
                modifier = Modifier.height(8.dp)
            )

            // 一句话说明
            Text(
                text = subtitle,

                style = MaterialTheme.typography.bodyMedium,

                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(
                modifier = Modifier.height(20.dp)
            )
        }

        // 正文
        content()
    }
}

// ============================================================
// 详细信息类页面画布骨架
// ============================================================

/**
 * 详细信息类页面的统一骨架。
 *
 * 两个页共用这一套皮：
 * - 网卡页长按菜单里的「查看网络详细信息(D)」；
 * - 性能页动作区那个「设备详细信息」入口。
 *
 * 它们内容不同、入口也不同，但"长什么样"必须是同一套 —— 顶部 48dp 标题栏
 * （返回箭头 + 页名）、一条分隔线、下面一整块可以自由摆放控件的工作区。
 * 两处各画一遍迟早走形，所以皮抽到这里，页面只决定标题和正文。
 *
 * 工作区现在是空的：只摆一张写着 [cardText] 的小卡片，默认居中，按住能拖到任意位置
 * （位移限制在半宽 / 半高以内，拖不出可视区）。以后要摆真控件，用 [content] 槽位往里加。
 *
 * @param title 标题栏上的页名
 * @param backDescription 返回按钮的无障碍说明（"返回性能页" / AppStrings.s(R.string.common_back) 之类）
 * @param onBack 点返回箭头要做什么（关掉这一页、回到原来的页面）
 * @param cardText 工作区中央那张占位卡片上的字；传空串就不摆卡片
 * @param content 追加到工作区里的内容（以后真控件从这里进来），默认没有
 */
@Composable
internal fun DetailCanvasPage(
    title: String,
    onBack: () -> Unit,
    backDescription: String = AppStrings.s(R.string.common_back),
    cardText: String = AppStrings.s(R.string.common_test_page),
    content: @Composable BoxScope.() -> Unit = {}
) {
    // 控件相对"正中"的位移（dp）：初始都是 0，也就是居中；拖动只改这两个值
    var offsetX by remember { mutableStateOf(0f) }

    var offsetY by remember { mutableStateOf(0f) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
    ) {

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(start = 4.dp, end = 12.dp),

            verticalAlignment = Alignment.CenterVertically
        ) {

            IconButton(onClick = onBack) {

                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,

                    contentDescription = backDescription
                )
            }

            Text(
                text = title,

                style = MaterialTheme.typography.titleMedium,

                fontWeight = FontWeight.SemiBold,

                maxLines = 1,

                overflow = TextOverflow.Ellipsis
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // 工作区：以后的新控件都摆这一层里
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize()
        ) {

            // 位移上限取"半宽 / 半高"：拖动时控件不会跑出可视区
            val limitX = maxWidth.value / 2f

            val limitY = maxHeight.value / 2f

            val density = LocalDensity.current

            if (cardText.isNotEmpty()) {

                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .offset(x = offsetX.dp, y = offsetY.dp)
                        .pointerInput(Unit) {

                            detectDragGestures { change, dragAmount ->

                                change.consume()

                                val dx = dragAmount.x / density.density

                                val dy = dragAmount.y / density.density

                                offsetX = (offsetX + dx).coerceIn(-limitX, limitX)

                                offsetY = (offsetY + dy).coerceIn(-limitY, limitY)
                            }
                        }
                ) {

                    Surface(
                        shape = RoundedCornerShape(8.dp),

                        color = MaterialTheme.colorScheme.surfaceVariant,

                        tonalElevation = 2.dp
                    ) {

                        Text(
                            text = cardText,

                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),

                            style = MaterialTheme.typography.bodyLarge,

                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            content()
        }
    }
}
