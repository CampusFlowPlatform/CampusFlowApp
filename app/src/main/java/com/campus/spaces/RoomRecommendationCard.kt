package com.campus.spaces

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.EaseOutCubic
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.campus.ui.theme.CampusComponents
import com.campus.ui.theme.CampusIcon
import com.campus.ui.theme.CampusPrimaryButton
import com.campus.ui.theme.CampusSpacing
import com.campus.ui.theme.CampusSymbol
import com.campus.ui.theme.CampusTonalButton

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RoomRecommendationCard(
    state: RecommendationUi,
    onRequest: () -> Unit,
    onOpenRoom: (Long) -> Unit,
) {
    // 卡片内部缓出切换状态，筛选栏和下方列表仍可正常操作。
    Crossfade(state, animationSpec = tween(easing = EaseOutCubic), label = "roomRecommendation") { visible ->
        if (visible is RecommendationUi.Error) {
            ErrorPanel(visible.message, onRequest, enabled = visible == state)
        } else {
            CampusPanel(Modifier.testTag("room_recommendation_card")) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CampusSpacing.Small),
                ) {
                    CampusIcon(
                        CampusSymbol.Star,
                        Modifier.size(CampusComponents.SmallIcon),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        if (visible is RecommendationUi.Ready) visible.result.recommendation.headline else "自习推荐",
                        Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                when (visible) {
                    RecommendationUi.Idle -> {
                        CampusTonalButton(onClick = onRequest, enabled = visible == state) { Text("为我推荐") }
                    }
                    RecommendationUi.Loading -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CampusSpacing.Small),
                    ) {
                        LoadingIndicator(Modifier.size(CampusSpacing.MinimumTouchTarget))
                        SupportingText("正在查找有空位的教室")
                    }
                    RecommendationUi.Empty -> {
                        SupportingText("暂时没有已确认空位的教室。")
                        CampusTonalButton(onClick = onRequest, enabled = visible == state) { Text("再查一次") }
                    }
                    RecommendationUi.Expired -> {
                        SupportingText("推荐使用的实时读数已过期。")
                        CampusTonalButton(onClick = onRequest, enabled = visible == state) { Text("更新推荐") }
                    }
                    is RecommendationUi.Ready -> {
                        val recommendation = visible.result.recommendation
                        Text(
                            visible.result.room.name,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${visible.result.source} · 匹配度 ${recommendation.matchScore}%",
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Text(
                            visible.result.details,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            recommendation.reason,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 5,
                            overflow = TextOverflow.Ellipsis,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(CampusSpacing.Small),
                            verticalArrangement = Arrangement.spacedBy(CampusSpacing.ExtraSmall),
                        ) {
                            recommendation.highlightTags.forEach { StatusChip(it) }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(CampusSpacing.Small),
                            verticalArrangement = Arrangement.spacedBy(CampusSpacing.Small),
                        ) {
                            CampusPrimaryButton(
                                onClick = { onOpenRoom(visible.result.room.id) },
                                enabled = visible == state,
                            ) { Text("查看详情") }
                            CampusTonalButton(onClick = onRequest, enabled = visible == state) { Text("重新推荐") }
                        }
                    }
                    is RecommendationUi.Error -> Unit
                }
            }
        }
    }
}
