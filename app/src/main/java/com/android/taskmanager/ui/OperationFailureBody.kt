package com.android.taskmanager

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * 「无法完成该操作。」对话框的统一正文。
 *
 * 与详细信息页的失败提示完全一致：22dp 红底圆形叹号 + 小一号原因文字。
 * 所有结果通知类失败都用这一个，别再各页各写一份、把图标漏掉。
 */
@Composable
internal fun OperationFailureBody(reason: String) {

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {

        // 不依赖图标库：任何主题下都是红底白叹号
        Box(
            modifier = Modifier
                .width(22.dp)
                .height(22.dp)
                .background(
                    color = MaterialTheme.colorScheme.error,
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "!",

                color = MaterialTheme.colorScheme.onError,

                style = MaterialTheme.typography.labelLarge,

                fontWeight = FontWeight.Bold
            )
        }

        // 比标题小一号：标题是结论，这句是原因
        Text(
            text = reason,

            style = MaterialTheme.typography.bodySmall,

            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
