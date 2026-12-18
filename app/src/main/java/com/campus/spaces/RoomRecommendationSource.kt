package com.campus.spaces

import android.os.SystemClock
import com.campus.auth.ApiFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

internal val SpaceFilters.allowsRoomRecommendation: Boolean
    get() = hasLocation && !hasPlannedTime && (type.isEmpty() || type in recommendationRoomTypes)

internal data class RecommendationInput(
    val candidates: List<SpaceCard>,
    val preferences: List<PreferenceEvidence>,
    val fromProfile: Boolean,
) {
    fun rank(excluded: Set<Long>, now: Long) = RoomRecommender.recommend(
        candidates.filterNot { it.space.id in excluded }, preferences, now, fromProfile)
}

internal suspend fun CampusRepository.loadRoomRecommendation(filters: SpaceFilters): RecommendedRoom? =
    withContext(Dispatchers.Default) {
        loadRecommendationInput(filters).rank(emptySet(), SystemClock.elapsedRealtime())
    }

internal suspend fun CampusRepository.loadRecommendationInput(
    filters: SpaceFilters,
    clock: () -> Long = SystemClock::elapsedRealtime,
    worker: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default,
): RecommendationInput =
    withContext(worker) {
        // 每次重排重新读取当前授权范围内的画像，不复用上一次推荐的 AI 偏好。
        var fromProfile = false
        val preferences = resolvePreferences({
            studyPreferences().also { fromProfile = it.any { item -> item.aspect.canMatch } }
        }) {
            myReviews("", 1, MAX_SPACE_RESULTS).items
        }
        val types = if (filters.type.isEmpty()) recommendationRoomTypes else setOf(filters.type)
        val candidates = coroutineScope {
            types.map { type ->
                async {
                    // 接口按稳定距离分页，避免实时评分变动导致候选跨页跳动。
                    val current = filters.copy(type = type, openOnly = true, sort = "DISTANCE")
                    loadCandidatePages { page ->
                        val result = spaces(current, page, MAX_SPACE_PAGE_SIZE)
                        val receivedAt = clock()
                        result.copy(items = result.items.map { it.copy(receivedAtElapsed = receivedAt) })
                    }
                }
            }.awaitAll().flatten().distinctBy { it.space.id }
        }
        RecommendationInput(candidates, preferences, fromProfile)
    }

// 按距离和 ID 的稳定顺序遍历，跨页集合变化时拒绝用残缺数据生成推荐。
internal suspend fun loadCandidatePages(fetch: suspend (Int) -> CampusPage<SpaceCard>): List<SpaceCard> {
    val first = fetch(1)
    val rows = mutableListOf<SpaceCard>()
    var page = first
    var index = 1
    do {
        check(page.page == index && page.pageSize in 1..MAX_SPACE_PAGE_SIZE &&
            page.pageSize == first.pageSize && page.total == first.total &&
            page.rankingVersion == first.rankingVersion &&
            page.items.size == minOf(page.pageSize, first.total - rows.size)) {
            "候选空间已变化，请刷新重试"
        }
        rows.addAll(page.items)
        if (rows.size == first.total) break
        check(!first.rankingVersion.isNullOrBlank()) { "缺少跨页排序版本，请刷新重试" }
        page = fetch(++index)
    } while (true)
    check(rows.distinctBy { it.space.id }.size == rows.size) { "候选空间重复，请刷新重试" }
    return rows
}

internal suspend fun resolvePreferences(
    loadProfile: suspend () -> List<PreferenceEvidence>,
    loadHistory: suspend () -> List<MyReview>,
): List<PreferenceEvidence> {
    // 读取后端已生成的画像，推荐请求本身不触发模型推理。
    val profile = try {
        loadProfile()
    } catch (failure: ApiFailure) {
        if (failure.status in listOf(401, 403)) throw failure
        emptyList()
    } catch (_: java.io.IOException) {
        emptyList()
    } catch (_: org.json.JSONException) {
        emptyList()
    }
    // 兼容未部署、未生成及关闭画像的环境，只读取最近一页评价。
    return profile.takeIf { items -> items.any { it.aspect.canMatch } } ?: run {
        val history = loadHistory().distinctBy { it.id }
        // 温度线索只作说明，不能替代可用于排序的本地偏好。
        (inferStudyPreferences(history) + profile).distinctBy { it.aspect }
    }
}
