package com.android.taskmanager

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/** 表格列宽取值范围，所有可拖动表头共用。 */
internal const val TABLE_COLUMN_MIN_WIDTH_DP = 48
internal const val TABLE_COLUMN_MAX_WIDTH_DP = 420

/** 手指落在列边界左右多大范围内就开始拖宽。 */
internal const val TABLE_COLUMN_RESIZE_TOUCH_DP = 18

/**
 * 表头列宽拖动。
 *
 * [widthsDp] 按当前可见列从左到右排列；按在某一列右边界附近开始横拖，
 * 只改那一列，回调参数是该列在列表里的下标。没过触摸阈值不消费事件，
 * 横向滚动和表头点击 / 长按照常工作。
 */
@Composable
internal fun Modifier.tableColumnResize(
    widthsDp: List<Int>,
    minWidthDp: Int = TABLE_COLUMN_MIN_WIDTH_DP,
    maxWidthDp: Int = TABLE_COLUMN_MAX_WIDTH_DP,
    onWidthChange: (index: Int, widthDp: Int) -> Unit,
    onWidthCommit: (index: Int, widthDp: Int) -> Unit
): Modifier {

    val density = LocalDensity.current

    val latestWidths by rememberUpdatedState(widthsDp)

    // 拖动协程只启动一次，回调必须取最新一版；否则连续拖两列时后一列会拿旧宽度覆盖前一列。
    val currentWidthChange by rememberUpdatedState(onWidthChange)
    val currentWidthCommit by rememberUpdatedState(onWidthCommit)

    val resizeTouchPx = with(density) { TABLE_COLUMN_RESIZE_TOUCH_DP.dp.toPx() }

    return this.pointerInput(Unit) {

        awaitEachGesture {

            val down = awaitFirstDown(requireUnconsumed = false)

            var hitIndex = -1
            var hitStartWidth = 0
            var boundary = 0f

            latestWidths.forEachIndexed { index, widthDp ->
                boundary += widthDp.dp.toPx()
                if (hitIndex < 0 && abs(down.position.x - boundary) <= resizeTouchPx) {
                    hitIndex = index
                    hitStartWidth = widthDp
                }
            }

            val index = hitIndex
            if (index < 0) return@awaitEachGesture

            var accumulatedDx = 0f
            var dragging = false
            var width = hitStartWidth

            while (true) {

                val event = awaitPointerEvent()

                val change = event.changes.firstOrNull { it.id == down.id } ?: break

                if (change.changedToUpIgnoreConsumed()) break

                accumulatedDx += change.positionChange().x

                if (!dragging && abs(accumulatedDx) > viewConfiguration.touchSlop) {
                    dragging = true
                }

                if (dragging) {

                    width = (hitStartWidth + accumulatedDx / density.density)
                        .toInt()
                        .coerceIn(minWidthDp, maxWidthDp)

                    currentWidthChange(index, width)

                    change.consume()
                }
            }

            if (dragging) currentWidthCommit(index, width)
        }
    }
}

/** 列边界竖线：既分隔列，也提示这条线就是拖宽把手。 */
@Composable
internal fun Modifier.tableColumnDividers(widthsDp: List<Int>): Modifier {

    val dividerColor = MaterialTheme.colorScheme.outlineVariant

    return this.drawBehind {

        val stroke = 1.dp.toPx()

        var edge = 0f

        widthsDp.forEachIndexed { index, widthDp ->

            edge += widthDp.dp.toPx()

            if (index != widthsDp.lastIndex && edge <= size.width) {
                drawLine(
                    color = dividerColor,
                    start = Offset(edge - stroke / 2f, 0f),
                    end = Offset(edge - stroke / 2f, size.height),
                    strokeWidth = stroke
                )
            }
        }
    }
}
