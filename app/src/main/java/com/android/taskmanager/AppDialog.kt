/**
 * ============================================================
 * 对话框的"窗口无关"外壳
 * ============================================================
 *
 * 普通 Activity 页面继续用 Material3 的 AlertDialog；
 * 悬浮窗（TYPE_APPLICATION_OVERLAY / TYPE_ACCESSIBILITY_OVERLAY）没有 Activity
 * 的窗口令牌，AlertDialog 底层会另开一个 TYPE_APPLICATION 窗口，addView 时抛
 * WindowManager.BadTokenException（token null is not for an application），
 * 表现就是"一长按就崩"。
 *
 * 这里按宿主自动分流：
 * - 普通页面 -> AlertDialog，保持原有系统弹窗手感；
 * - 浮窗页面 -> 在当前 Compose 窗口里画遮罩 + 卡片，不创建任何新窗口。
 *
 * 页面不需要自己传 hostedInOverlay：浮窗内容树在 OverlayPageFrame 里通过
 * [LocalHostedInOverlay] 统一声明，所有子页面自动继承。
 */
package com.android.taskmanager

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

/**
 * 当前 Compose 树是否由悬浮窗承载。
 *
 * 浮窗页面全部为 true；普通 Activity 页面为 false。
 * 只用于决定"弹窗怎么画"，不影响任何业务逻辑。
 */
internal val LocalHostedInOverlay = staticCompositionLocalOf { false }

/** 在浮窗内容树里声明"当前是悬浮窗"，子页面自动继承。 */
@Composable
internal fun ProvideOverlayHost(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalHostedInOverlay provides true) {
        content()
    }
}

/**
 * 与 Material3 AlertDialog 同名参数的兼容外壳。
 *
 * 只覆盖本项目实际用到的槽位：title / text / confirmButton / dismissButton。
 * 普通页面直接转给 AlertDialog；浮窗里改画当前窗口内的遮罩卡片。
 */
@Composable
internal fun AppAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null
) {
    if (!LocalHostedInOverlay.current) {
        AlertDialog(
            onDismissRequest = onDismissRequest,
            confirmButton = confirmButton,
            modifier = modifier,
            dismissButton = dismissButton,
            title = title,
            text = text
        )

        return
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            // 浮窗里有些页面在「页面正文」之前就发出了对话框（应用历史记录、服务页就是），
            // 同一父布局里后发出的正文会把先发出的遮罩卡片盖住：看着菜单在，点击却打在表格上。
            // 用 zIndex 把对话框提到所有同级页面内容之上，绘制和命中测试都按这个顺序走。
            .zIndex(20f)
            .background(Color.Black.copy(alpha = 0.55f))
            .clickable {
                onDismissRequest()
            }
            // 浮窗右下/底部有 10dp 的缩放把手，它比页面内容更晚绘制，会压住最下面一条。
            // 对话框内容整体让开这一条，避免最末按钮或最末条目正好落在把手下面。
            .padding(end = 10.dp, bottom = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = modifier
                .widthIn(min = 220.dp, max = 360.dp)
                .padding(16.dp)
                .clickable(
                    interactionSource = null,
                    indication = null
                ) {
                    // 吃掉卡片内的点击，避免穿透到遮罩后被当成"取消"
                }
        ) {
            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .heightIn(max = 520.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                title?.let { slot ->
                    Box(Modifier.fillMaxWidth()) { slot() }
                }

                if (text != null) {
                    // 正文自己滚动；这里只给有限的剩余高度。
                    // 不能在正文外面再套一层 verticalScroll：菜单正文内部已经限高滚动，
                    // 两层嵌套会让内层吃掉手势，底部条目滚不上来、点不到。
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            text()
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                ) {
                    dismissButton?.invoke()

                    confirmButton()
                }
            }
        }
    }
}
