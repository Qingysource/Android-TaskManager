package com.android.taskmanager

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.android.taskmanager.service.UIService

/**
 * 搜索有输入、但当前页过滤后一行都没有时的统一空状态。
 *
 * 版式按参考图：标题 / 一行说明 / 空一行 / 蓝色可点击的「重置筛选器」。
 * 点重置时同时清 UIService 里的过滤词和 MainActivity 的搜索输入框。
 */
@Composable
fun SearchNoResultsState(
    hint: String,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 460.dp)
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = AppStrings.s(R.string.search_no_results_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )

            Spacer(Modifier.height(8.dp))

            Text(
                text = hint,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            // 与参考图一致：说明和重置之间空一行
            Spacer(Modifier.height(24.dp))

            TextButton(
                onClick = onReset,
                contentPadding = PaddingValues(
                    start = 0.dp,
                    end = 8.dp,
                    top = 2.dp,
                    bottom = 8.dp
                )
            ) {
                Text(
                    text = AppStrings.s(R.string.search_reset_filters),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

/** 页面点「重置筛选器」的统一入口：清服务端过滤词，再请求宿主清标题栏输入框。 */
fun resetPageSearch(pageKey: String) {
    UIService.instanceOrNull()?.setPageSearchQuery(pageKey, "")
    PageSearchClearBus.requestClear(pageKey)
}
