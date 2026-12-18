package com.campus.spaces

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

internal data class RoomRecommendation(
    val recommendedRoomId: String,
    val matchScore: Int,
    val inferredPreferences: List<String>,
    val headline: String,
    val reason: String,
    val highlightTags: List<String>,
) {
    fun toJson(): String = JSONObject()
        .put("recommended_room_id", recommendedRoomId)
        .put("match_score", matchScore)
        .put("inferred_preferences", JSONArray(inferredPreferences))
        .put("headline", headline)
        .put("reason", reason)
        .put("highlight_tags", JSONArray(highlightTags))
        .toString()
}

internal data class RecommendedRoom(
    val room: Space,
    val snapshot: SpaceCard,
    val preferences: List<PreferenceEvidence>,
    val fromProfile: Boolean,
    val recommendation: RoomRecommendation,
    val peopleValidThroughElapsed: Long,
    val noiseValidThroughElapsed: Long?,
    val maxPeopleSample: Long = parseInstant(snapshot.status.peopleUpdatedAt) ?: Long.MIN_VALUE,
    val maxNoiseSample: Long = parseInstant(snapshot.status.noiseUpdatedAt) ?: Long.MIN_VALUE,
    val source: String = "综合推荐",
    val details: String = "",
) {
    val validThroughElapsed get() = minOf(peopleValidThroughElapsed, noiseValidThroughElapsed ?: Long.MAX_VALUE)
}

// 只用同一空间更新的服务端快照作废推荐，避免乱序回包和单纯时间戳变化造成闪烁。
internal fun RecommendedRoom.invalidatedBy(latest: SpaceCard): Boolean {
    if (room.id != latest.space.id) return false
    val old = snapshot.status
    val new = latest.status
    if ((parseInstant(new.calculatedAt) ?: Long.MAX_VALUE) <
        (parseInstant(old.calculatedAt) ?: Long.MIN_VALUE)) return false
    return !latest.openNow || latest.space != room || new.people != old.people ||
        new.capacity != old.capacity || new.deviceState != old.deviceState ||
        !new.recent(new.peopleUpdatedAt, new.peopleState, 0) ||
        new.peopleState != old.peopleState || new.source != old.source ||
        new.typicalNoise != old.typicalNoise || new.quietLevel != old.quietLevel ||
        new.noiseState != old.noiseState || latest.summary != snapshot.summary
}

// 原对象表示忽略旧响应，null 表示需重新排序。按最新采样时间计算剩余寿命，避免轮询续活旧读数。
internal fun RecommendedRoom.reconcile(latest: SpaceCard, now: Long): RecommendedRoom? {
    if (room.id != latest.space.id) return this
    val time = parseInstant(latest.status.calculatedAt) ?: return null
    val oldTime = parseInstant(snapshot.status.calculatedAt) ?: return null
    if (time < oldTime) return this
    if (invalidatedBy(latest)) return null
    if (time == oldTime) return this
    val refreshed = RoomRecommender.recommend(listOf(latest), preferences, now, fromProfile) ?: return null
    if (refreshed.recommendation != recommendation || refreshed.details != details) return null
    // 两路传感器独立续期。旧采样不能借另一项更新或传输延迟延长寿命。
    fun deadline(old: String?, new: String?, maximum: Long, limit: Long, next: Long): Long {
        val delta = (parseInstant(new) ?: return minOf(limit, next)) -
            (parseInstant(old) ?: return next)
        // 回退后恢复到历史同一采样不属于新上报，不能放宽已收紧的截止时间。
        return if ((parseInstant(new) ?: Long.MIN_VALUE) > maximum) next else minOf(limit + minOf(delta, 0L), next)
    }
    val before = snapshot.status
    val after = latest.status
    return refreshed.copy(
        maxPeopleSample = maxOf(maxPeopleSample, refreshed.maxPeopleSample),
        maxNoiseSample = maxOf(maxNoiseSample, refreshed.maxNoiseSample),
        peopleValidThroughElapsed = deadline(before.peopleUpdatedAt, after.peopleUpdatedAt, maxPeopleSample,
            peopleValidThroughElapsed, refreshed.peopleValidThroughElapsed),
        noiseValidThroughElapsed = refreshed.noiseValidThroughElapsed?.let { next ->
            deadline(before.noiseUpdatedAt, after.noiseUpdatedAt, maxNoiseSample, noiseValidThroughElapsed ?: next, next)
        },
    ).takeIf { it.validThroughElapsed >= now }
}

internal val recommendationRoomTypes = setOf("CLASSROOM", "STUDY_ROOM")

internal object RoomRecommender {
    // 与后端 quietLevel 一致，4、5 级对应近期典型音量低于 55 dB。
    private const val MIN_QUIET_LEVEL = 4
    private const val LOW_FREE_RATE = 0.20
    private const val MAX_PREFERENCES = 3
    private const val MAX_TAGS = 3
    private const val MAX_REASON_LENGTH = 50
    private const val MIN_REASON_LENGTH = 30

    fun recommend(
        candidates: List<SpaceCard>,
        preferences: List<PreferenceEvidence>,
        nowElapsed: Long,
        fromProfile: Boolean = false,
    ): RecommendedRoom? {
        val profile = preferences
            .sortedWith(compareByDescending<PreferenceEvidence> { it.weight }.thenByDescending { it.aversion })
            .distinctBy { it.label }
        val best = candidates.asSequence()
            .mapNotNull { it.availableAt(nowElapsed) }
            .map { rank(it, profile) }
            .minWithOrNull(
                // 先比较已知雷区，再比较证据缺口和匹配度，避免高分掩盖明确差评项。
                compareBy<RankedRoom> { it.avoidanceCost }
                    .thenBy { it.unknownRisk }
                    .thenByDescending { it.score }
                    .thenBy { it.candidate.card.distance.takeIf { d -> d.isFinite() && d >= 0 } ?: Double.MAX_VALUE }
                    .thenBy { it.candidate.card.space.id },
            ) ?: return null

        val candidate = best.candidate
        val match = profile.firstOrNull { candidate.supports(it.aspect) }?.aspect
        val supportingFact = candidate.supportingFact(match)
        val freeSeats = candidate.freeSeats
        val roomType = spaceTypes[candidate.card.space.type].orEmpty()
        val opening = if (match == null) "这间空间现在开放，当前还有${freeSeats}个空位。"
            else "你在意${match.topic}。这里当前还有${freeSeats}个空位。"
        val withFact = supportingFact?.let { opening.dropLast(1) + "，$it。" }
        val reason = withFact?.takeIf { it.length <= MAX_REASON_LENGTH } ?: opening

        return RecommendedRoom(
            room = candidate.card.space,
            snapshot = candidate.card,
            preferences = preferences,
            fromProfile = fromProfile,
            source = when {
                profile.none { it.aspect.canMatch } -> "综合推荐"
                fromProfile -> "AI 个性化推荐"
                else -> "本地个性化推荐"
            },
            details = listOfNotNull(
                candidate.card.distance.takeIf { it.isFinite() && it >= 0 }?.let { "距你约 ${it.roundToInt()} m" },
                candidate.noise?.let { "近期典型音量" + noiseScene(it) } ?: "暂无有效声音读数",
            ).joinToString(" · "),
            recommendation = RoomRecommendation(
                recommendedRoomId = candidate.card.space.id.toString(),
                matchScore = (best.score * 100).roundToInt().coerceIn(0, 100),
                inferredPreferences = profile.take(MAX_PREFERENCES).map { it.label },
                headline = when {
                    match == StudyAspect.QUIET -> "给你找了间安静$roomType"
                    match == StudyAspect.POWER -> "这间${roomType}有插座"
                    else -> "这间${roomType}还有空位"
                },
                reason = if (reason.length < MIN_REASON_LENGTH) {
                    reason + "可以点开看看位置，再决定要不要过去。"
                } else reason,
                highlightTags = listOfNotNull(
                    "空余${freeSeats}座",
                    candidate.facilityTag(match),
                    candidate.noise?.takeIf { candidate.supports(StudyAspect.QUIET) }?.let(::noiseScene),
                    candidate.rating?.takeIf { it >= 4.0 }?.let { "综合评分${decimal(it)}/5" },
                    "开放中",
                ).take(MAX_TAGS),
            ),
            peopleValidThroughElapsed = candidate.peopleUntil,
            noiseValidThroughElapsed = candidate.noiseUntil,
        )
    }

    private fun rank(candidate: AvailableRoom, profile: List<PreferenceEvidence>): RankedRoom {
        val baseline = candidate.freeRate * 0.45 + (candidate.quietness ?: 0.0) * 0.35 +
            (candidate.rating ?: 0.0) / 5.0 * 0.20
        var seenWeight = 0
        var weightedFit = 0.0
        var avoidanceCost = 0
        var unknownRisk = 0
        for (preference in profile) {
            val aspect = preference.aspect
            if (aspect.canMatch) {
                seenWeight += preference.weight
                weightedFit += (candidate.fit(aspect) ?: 0.0) * preference.weight
            }
            if (preference.aversion >= STRONG_AVERSION && aspect.canMatch) {
                when (candidate.avoids(aspect)) {
                    false -> avoidanceCost += preference.aversion
                    null -> unknownRisk += preference.aversion
                    true -> Unit
                }
            }
        }
        val score = if (seenWeight == 0) baseline else {
            val preferenceFit = weightedFit / seenWeight
            val drawback = (avoidanceCost + unknownRisk * 0.5) / seenWeight
            baseline * 0.60 + preferenceFit * 0.40 - drawback * 0.25
        }
        return RankedRoom(candidate, score, avoidanceCost, unknownRisk)
    }

    private data class RankedRoom(
        val candidate: AvailableRoom,
        val score: Double,
        val avoidanceCost: Int,
        val unknownRisk: Int,
    )

    private data class AvailableRoom(
        val card: SpaceCard,
        val freeSeats: Int,
        val noise: Double?,
        val rating: Double?,
        val peopleUntil: Long,
        val noiseUntil: Long?,
    ) {
        val freeRate = freeSeats.toDouble() / card.status.capacity
        val quietness = noise?.let { card.status.quietLevel }?.let { (it - 1) / 4.0 }

        fun fit(aspect: StudyAspect): Double? = when (aspect) {
            StudyAspect.QUIET -> quietness
            StudyAspect.ROOMINESS -> freeRate
            else -> aspect.facility?.let { if (it in card.space.facilities) 1.0 else 0.0 }
        }

        fun avoids(aspect: StudyAspect): Boolean? = when (aspect) {
            StudyAspect.QUIET -> noise?.let { card.status.quietLevel }?.let { it >= MIN_QUIET_LEVEL }
            StudyAspect.ROOMINESS -> freeRate >= LOW_FREE_RATE
            else -> aspect.facility?.let { it in card.space.facilities }
        }

        fun supports(aspect: StudyAspect) = avoids(aspect) == true

        fun facilityTag(aspect: StudyAspect?): String? = when (aspect) {
            StudyAspect.POWER -> "配有插座"
            StudyAspect.WIFI -> "提供网络"
            StudyAspect.AC -> "配有空调"
            else -> null
        }

        fun supportingFact(aspect: StudyAspect?): String? = facilityTag(aspect)
            ?: noise?.takeIf { supports(StudyAspect.QUIET) }?.let { "近期典型音量${noiseScene(it)}（约 ${decimal(it)} dB）" }
            ?: rating?.takeIf { it >= 4.0 }?.let { "公开评价综合${decimal(it)}分" }
    }

    fun isAvailable(card: SpaceCard, nowElapsed: Long) = card.availableAt(nowElapsed) != null

    private fun SpaceCard.availableAt(nowElapsed: Long): AvailableRoom? {
        if (!space.enabled || !openNow || space.type !in recommendationRoomTypes) return null
        if (status.deviceState != "ONLINE" || status.capacity <= 0) return null
        val people = status.people?.takeIf { it in 0 until status.capacity } ?: return null
        val peopleUntil = readingValidThrough(status.peopleUpdatedAt, status.peopleState) ?: return null
        if (peopleUntil < nowElapsed) return null
        val noiseUntil = readingValidThrough(status.noiseUpdatedAt, status.noiseState)
            ?.takeIf { it >= nowElapsed }
        val noise = status.typicalNoise?.takeIf {
            noiseUntil != null && it in 0.0..120.0 && status.quietLevel in 1..5
        }
        val ratings = listOfNotNull(summary.environment, summary.facility).filter { it in 1.0..5.0 }
        return AvailableRoom(
            card = this,
            freeSeats = status.capacity - people,
            noise = noise,
            rating = ratings.takeIf { summary.count > 0 && it.isNotEmpty() }?.average(),
            peopleUntil = peopleUntil,
            noiseUntil = noiseUntil.takeIf { noise != null },
        )
    }

    // 与空间列表使用同一套硬件来源及状态校验，计算毫秒级过期时间供推荐卡刷新。
    private fun SpaceCard.readingValidThrough(sampledAt: String?, state: String): Long? {
        if (!status.recent(sampledAt, state, 0)) return null
        val sampled = parseInstant(sampledAt) ?: return null
        val calculated = parseInstant(status.calculatedAt) ?: return null
        return receivedAtElapsed + status.validitySeconds * 1000L - (calculated - sampled)
    }
}
