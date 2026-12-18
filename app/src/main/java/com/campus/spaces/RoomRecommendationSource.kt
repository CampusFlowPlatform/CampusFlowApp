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

internal suspend fun CampusRepository.loadRoomRecommendation(filters: SpaceFilters): RecommendedRoom? =
    withContext(Dispatchers.Default) {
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
                    // 每种类型仅比较最近的 100 个开放空间，避免请求随数据量增长。
                    val result = spaces(current, 1, MAX_SPACE_RESULTS)
                    val receivedAt = SystemClock.elapsedRealtime()
                    result.items.map { it.copy(receivedAtElapsed = receivedAt) }
                }
            }.awaitAll().flatten().distinctBy { it.space.id }
        }
        RoomRecommender.recommend(candidates, preferences, SystemClock.elapsedRealtime(), fromProfile)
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
    return profile.ifEmpty {
        val history = loadHistory().distinctBy { it.id }
        inferStudyPreferences(history)
    }
}
