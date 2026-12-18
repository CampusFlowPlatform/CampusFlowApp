package com.campus.spaces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomRecommenderTest {
    @Test fun emptyProfileUsesRecentReviewsOnlyWhenNeeded() = kotlinx.coroutines.runBlocking {
        val history = listOf(review("太吵了，没法专心", environment = 1))
        val fallback = resolvePreferences({ emptyList() }) { history }
        assertTrue(fallback.any { it.aspect == StudyAspect.QUIET && it.aversion > 0 })
        assertEquals(fallback, resolvePreferences({ fallback }) { error("已有画像无需读取评价") })
    }

    @Test fun coldStartCombinesVacancyNoiseAndPublishedRatings() {
        val winner = room(id = 2, people = 8, noise = 35.0, rating = 4.8)
        val candidates = listOf(
            room(id = 1, people = 7, noise = 55.0, rating = 5.0),
            room(id = 3, people = 8, noise = 35.0, rating = 3.0),
            room(id = 4, people = 16, noise = 35.0, rating = 4.8),
            winner,
        )

        val result = recommend(candidates)

        assertEquals("2", result.recommendedRoomId)
        assertTrue(result.inferredPreferences.isEmpty())
        assertEquals(listOf("空余32座", "像安静的房间", "综合评分4.8/5"), result.highlightTags)
        assertTrue(result.reason.contains("32个空位"))
        assertContract(result)
    }

    @Test fun confirmedQuietWinsAgainstNoisyOrUnknownWhenUserDislikesNoise() {
        val result = recommend(
            listOf(
                room(id = 1, people = 0, noise = 60.0, rating = 5.0),
                room(id = 2, people = 0, noise = null, rating = 5.0),
                room(id = 3, people = 36, noise = 52.0),
            ),
            listOf(review("太吵了，没法专心", environment = 1, facility = 5)),
        )

        assertEquals("3", result.recommendedRoomId)
        assertEquals(listOf("避开嘈杂环境"), result.inferredPreferences)
        assertTrue(result.reason.contains("环境安静"))
        assertTrue(result.reason.contains("像窗外的雨声（约 52.0 dB）"))
        assertContract(result)
    }

    @Test fun usesAspectRatingsAndDetectsNegationWithoutClaimingTemperature() {
        val result = recommend(
            listOf(room(id = 1, people = 0), room(id = 2, people = 4, facilities = listOf("POWER", "AC"))),
            listOf(
                review("很安静，但是空调太冷。没有插座。", environment = 1, facility = 2),
                review("人少、插座多、也不太吵。", id = 2),
            ),
        )

        assertEquals("2", result.recommendedRoomId)
        assertEquals(listOf("避开无插座教室", "避开过冷环境", "偏好安静"), result.inferredPreferences)
        assertTrue(result.reason.contains("配有插座"))
        assertFalse(result.reason.contains("室温"))
        assertFalse(result.highlightTags.any { "温度" in it || "空调" in it })
        assertContract(result)
    }

    @Test fun unavailableRoomsCannotWinAndMissingNoiseIsNeverDescribed() {
        val closed = room(id = 1, people = 0).copy(openNow = false)
        val offline = room(id = 2, people = 0).let { it.copy(status = it.status.copy(deviceState = "OFFLINE")) }
        val full = room(id = 3, people = 40)
        val unknown = room(id = 4, people = null)
        val nonHardware = room(id = 5, people = 0).let { it.copy(status = it.status.copy(source = "OTHER")) }
        val library = room(id = 6, people = 0).let { it.copy(space = it.space.copy(type = "LIBRARY")) }
        val candidate = room(id = 7, people = 14, noise = 31.0).let {
            it.copy(status = it.status.copy(noiseUpdatedAt = "2026-12-12T08:59:59Z"))
        }
        val rejected = listOf(closed, offline, full, unknown, nonHardware, library)
        val preferences = listOf(PreferenceEvidence(StudyAspect.COLD, liking = 0, aversion = 4))
        val now = 11_000L

        assertNull(RoomRecommender.recommend(rejected, preferences, now))
        val selection = RoomRecommender.recommend(rejected + candidate, preferences, now)
        assertNotNull(selection)
        checkNotNull(selection)
        assertEquals(now, selection.validThroughElapsed)
        val result = selection.recommendation
        assertEquals("7", result.recommendedRoomId)
        assertEquals(listOf("避开过冷环境"), result.inferredPreferences)
        assertEquals(listOf("空余26座", "开放中"), result.highlightTags)
        assertFalse(result.reason.contains("dB"))
        assertContract(result)
        assertNull(RoomRecommender.recommend(listOf(candidate), preferences, now + 1))
    }

    @Test fun withdrawnReviewsDoNotInfluenceMatchingAndTiesUseStableIds() {
        val history = listOf(review("没座位，空调太冷，太吵。", environment = 1).copy(status = "WITHDRAWN"))
        val result = recommend(listOf(room(id = 9), room(id = 4)), history)

        assertEquals("4", result.recommendedRoomId)
        assertTrue(result.inferredPreferences.isEmpty())
        assertContract(result)
    }

    @Test fun storedModelPreferenceChangesSelectionUsingLatestRoomFacts() {
        val candidates = listOf(
            room(id = 1, people = 5, noise = 40.0),
            room(id = 2, people = 16, noise = 49.0, facilities = listOf("POWER")),
        )
        val modelProfile = listOf(PreferenceEvidence(StudyAspect.POWER, liking = 0, aversion = 5))

        assertEquals("1", recommend(candidates).recommendedRoomId)
        val ranked = checkNotNull(RoomRecommender.recommend(candidates, modelProfile, 1_000, true))
        assertEquals("AI 个性化推荐", ranked.source)
        assertTrue(ranked.details.contains("100 m"))
        val result = ranked.recommendation
        assertEquals("2", result.recommendedRoomId)
        assertTrue(result.highlightTags.containsAll(listOf("配有插座", "空余24座")))
        assertContract(result)
    }

    private fun recommend(candidates: List<SpaceCard>, history: List<MyReview> = emptyList()) =
        checkNotNull(RoomRecommender.recommend(candidates, inferStudyPreferences(history), nowElapsed = 1_000)).recommendation

    private fun assertContract(result: RoomRecommendation) {
        assertTrue(result.matchScore in 0..100)
        assertTrue(result.inferredPreferences.size <= 3)
        assertTrue(result.headline.length <= 15)
        assertTrue(result.reason.length in 30..50)
        assertTrue(result.highlightTags.size in 2..3)
    }

    private fun review(content: String, environment: Int = 5, facility: Int = 5, id: Long = 1) =
        MyReview(id, id, "教室", true, environment, facility, content, "APPROVED", null, "", 1)

    private fun room(
        id: Long,
        people: Int? = 10,
        noise: Double? = null,
        rating: Double? = null,
        facilities: List<String> = emptyList(),
    ): SpaceCard {
        val sampled = "2026-12-12T09:00:00Z"
        val status = SpaceStatus(
            40, people, people?.div(40.0), noise, noise, null, "VALID", "VALID", "ONLINE",
            sampled, sampled, "2026-12-12T09:00:05Z", 15, "HARDWARE",
        )
        val space = Space(id, "教学楼 $id", "CLASSROOM", "", 40, "", "", "", true, facilities, "")
        return SpaceCard(
            space, status, distance = 100.0, score = 50.0,
            openNow = true, reasons = emptyList(), receivedAtElapsed = 1_000,
            summary = if (rating == null) ReviewSummary() else ReviewSummary(1, rating, rating),
        )
    }
}
