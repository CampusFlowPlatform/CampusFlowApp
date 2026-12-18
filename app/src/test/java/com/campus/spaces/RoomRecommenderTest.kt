package com.campus.spaces

import kotlinx.coroutines.*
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

    @Test fun temperatureOnlyFallsBackToLocalEvidence() = kotlinx.coroutines.runBlocking {
        val local = resolvePreferences({ listOf(PreferenceEvidence(StudyAspect.HEAT, 0, 4)) }) {
            listOf(review("没有插座", facility = 1))
        }
        assertTrue(local.any { it.aspect == StudyAspect.POWER })
        assertTrue(local.any { it.aspect == StudyAspect.HEAT && it.aversion == 4 })
    }

    @Test fun laterPageCanSupplyTheOnlyVacancy() = kotlinx.coroutines.runBlocking {
        val rows = loadCandidatePages { page ->
            val items = if (page == 1) (1L..100L).map { room(it, 40) } else listOf(room(101))
            CampusPage(items, 101, page, 100, rankingVersion = "stable")
        }
        assertEquals("101", recommend(rows).recommendedRoomId)
    }

    @Test fun newerFullRoomExpiresRecommendationButOlderSnapshotCannot() {
        val card = room(1)
        val result = checkNotNull(RoomRecommender.recommend(listOf(card), emptyList(), 1000))
        val full = card.copy(status = card.status.copy(people = 40))
        assertTrue(result.invalidatedBy(full))
        assertFalse(result.invalidatedBy(full.copy(status = full.status.copy(calculatedAt = "2026-12-12T09:00:04Z"))))
        assertTrue(result.invalidatedBy(card.copy(openNow = false)))
        assertFalse(result.invalidatedBy(card))
    }

    @Test fun typicalNoiseOverridesInstantaneousSpikes() {
        fun sample(id: Long, typical: Double, instant: Double) = room(id, noise = typical).let {
            it.copy(status = it.status.copy(noise = instant))
        }
        val result = recommend(listOf(sample(1, 68.0, 35.0), sample(2, 40.0, 82.0)))
        assertEquals("2", result.recommendedRoomId)
        assertTrue(result.reason.contains("40.0 dB"))
    }

    @Test fun validationSurvivesPollAndCancelsOnReplacement() = runBlocking {
        val validation = RecommendationValidation(this)
        val response = CompletableDeferred<Unit>()
        var calls = 0
        var updates = 0
        val poll = launch {
            validation.start { calls++; response.await(); updates++ }
            awaitCancellation()
        }
        yield()
        poll.cancelAndJoin()
        validation.start { calls++ }
        response.complete(Unit)
        yield()
        assertEquals(1, calls)
        assertEquals(1, updates)
        validation.start { awaitCancellation() }
        yield()
        validation.cancel()
        validation.start { updates++ }
        yield()
        assertEquals(2, updates)
    }

    @Test fun emptyListRemovalRequiresNewerServerTime() = runBlocking {
        val result = checkNotNull(RoomRecommender.recommend(listOf(room(1)), emptyList(), 1000))
        suspend fun removed(time: String?) = PagedUi<SpaceCard>().loadPages(
            LoadPhase.Poll, liveRanking = true, id = { it.space.id }
        ) { page, size -> CampusPage(emptyList(), 0, page, size, calculatedAt = time) }
            .copy(receivedAt = 99000).confirmsRemoval(result)
        assertFalse(removed(null))
        assertFalse(removed("2026-12-12T09:00:04Z"))
        assertTrue(removed("2026-12-12T09:00:06Z"))
    }

    @Test fun freshSamplesRenewUnchangedRoomAndOfflineInvalidatesIt() {
        val card = room(1, noise = 40.0)
        val result = checkNotNull(RoomRecommender.recommend(listOf(card), emptyList(), 1000))
        val sample = "2026-12-12T09:00:05Z"
        val newer = card.copy(receivedAtElapsed = 6000, status = card.status.copy(
            calculatedAt = "2026-12-12T09:00:10Z", peopleUpdatedAt = sample, noiseUpdatedAt = sample))
        val updated = checkNotNull(result.reconcile(newer, 6000))
        assertEquals(16000L, updated.validThroughElapsed)
        assertTrue(updated === updated.reconcile(card, 6000))
        assertNull(updated.reconcile(newer.copy(status = newer.status.copy(deviceState = "OFFLINE")), 6000))
        val unchanged = newer.copy(receivedAtElapsed = 8000, status = card.status.copy(calculatedAt = newer.status.calculatedAt))
        assertEquals(result.validThroughElapsed, result.reconcile(unchanged, 8000)?.validThroughElapsed)
    }

    @Test fun pagingRejectsAbsentBlankOrChangedVersion() = runBlocking {
        suspend fun read(first: String?, second: String?) = loadCandidatePages { page ->
            CampusPage(listOf(room(page.toLong())), 2, page, 1, rankingVersion = if (page == 1) first else second)
        }
        for ((first, second) in listOf(null to null, " " to " ", "v1" to null, "v1" to "v2")) {
            assertTrue(runCatching { read(first, second) }.exceptionOrNull() is IllegalStateException)
        }
        assertEquals(1, loadCandidatePages { CampusPage(listOf(room(1)), 1, 1, 1) }.size)
    }

    @Test fun sensorDeadlinesAdvanceIndependentlyDespiteLatency() {
        val card = room(1, noise = 40.0)
        val initial = checkNotNull(RoomRecommender.recommend(listOf(card), emptyList(), 1000))
        fun observed(people: String?, noise: String?) = checkNotNull(initial.reconcile(
            card.copy(receivedAtElapsed = 8000, status = card.status.copy(
                calculatedAt = "2026-12-12T09:00:10Z", peopleUpdatedAt = people, noiseUpdatedAt = noise)), 8000))
        val fresh = "2026-12-12T09:00:05Z"
        val people = observed(fresh, card.status.noiseUpdatedAt)
        assertEquals(11000L, people.noiseValidThroughElapsed)
        assertEquals(18000L, people.peopleValidThroughElapsed)
        val noise = observed(card.status.peopleUpdatedAt, fresh)
        assertEquals(11000L, noise.peopleValidThroughElapsed)
        assertEquals(18000L, noise.noiseValidThroughElapsed)
        assertEquals(10000L, observed("2026-12-12T08:59:59Z", fresh).validThroughElapsed)
    }

    // 只替换网络边界，真实运行 ViewModel 的轮询、独立补查、画像读取与重排。
    private inner class Scenario(val paged: Boolean = false) : CampusRepository {
        var now = 1000L
        val model = CampusViewModel({ now }, Dispatchers.Unconfined, Dispatchers.Unconfined)
        var failList = false
        var disabled = false
        var full = false
        var authorized = true
        var gate: CompletableDeferred<Unit>? = null
        val candidateGate = CompletableDeferred<Unit>()
        val listGate = CompletableDeferred<Unit>()
        var blockCandidates = false
        var blockList = false
        var recovered = false
        var staleFullList = false
        var checks = 0
        val ready get() = (model.recommendation as RecommendationUi.Ready).result

        init {
            model.attachRepository("first", this)
            model.applyFilters(SpaceFilters(type = "CLASSROOM", latitude = 30.0, longitude = 120.0))
            model.requestRoomRecommendation()
        }

        override suspend fun spaces(filters: SpaceFilters, page: Int, pageSize: Int): CampusPage<SpaceCard> {
            val fullAtStart = staleFullList
            if (filters.openOnly && blockCandidates) candidateGate.await()
            if (!filters.openOnly && blockList) listGate.await()
            if (!filters.openOnly && failList) throw java.io.IOException("列表不可用")
            if (paged) {
                val items = (1L..30L).take(pageSize).map { id ->
                    val card = room(id, if (id == 30L) 1 else 40)
                    if (recovered) card.copy(status = card.status.copy(calculatedAt = "2026-12-12T09:00:07Z"))
                    else card
                }
                return CampusPage(items, 30, page, pageSize)
            }
            // 故意保留旧空位，验证详情确认满员后不会被候选接口选回。
            val first = room(1, if (!filters.openOnly && fullAtStart) 40 else 1)
            val rows = listOf(if (recovered && filters.openOnly)
                first.copy(status = first.status.copy(calculatedAt = "2026-12-12T09:00:07Z")) else first, room(2, 20))
            return CampusPage(rows, rows.size, page, pageSize)
        }

        override suspend fun detail(id: Long, filters: SpaceFilters): SpaceCard {
            checks++
            gate?.await()
            if (disabled) throw com.campus.auth.ApiFailure(409, "已停用", "SPACE_DISABLED")
            val card = room(id, if (full && (paged || id == 1L)) 40 else 1)
            return if (recovered) card.copy(status = card.status.copy(calculatedAt = "2026-12-12T09:00:07Z")) else card
        }

        override suspend fun studyPreferences() = if (authorized)
            listOf(PreferenceEvidence(StudyAspect.ROOMINESS, 5, 0)) else emptyList()
        override suspend fun myReviews(status: String, page: Int, pageSize: Int) =
            CampusPage<MyReview>(emptyList(), 0, page, pageSize)
        override suspend fun publicReviews(id: Long, page: Int) = error("不应请求评价")
        override suspend fun ownReview(id: Long) = error("不应请求评价")
        override suspend fun withdrawReview(id: Long, version: Long) = error("不应撤回")
        override suspend fun saveReview(id: Long, environment: Int, facility: Int, content: String, version: Long) =
            error("不应提交")
    }

    @Test fun failedPollStillDetectsFullRoomAndRechecksAuthorization() {
        val s = Scenario()
        assertTrue(s.ready.fromProfile)
        s.failList = true
        s.model.refreshVisible()
        s.authorized = false
        s.full = true
        s.model.refreshVisible()
        assertEquals(2L, s.ready.room.id)
        assertEquals(2, s.checks)
        assertFalse(s.ready.fromProfile)
        assertTrue(s.ready.preferences.isEmpty())
        s.model.clear()
    }

    @Test fun disabledRoomTriggersReplacementFromListOrDetail() {
        for (inDetail in listOf(false, true)) {
            val s = Scenario()
            s.disabled = true
            s.failList = true
            if (inDetail) {
                s.model.openDetail(1)
                s.model.backToList()
            } else s.model.refreshVisible()
            assertEquals(2L, s.ready.room.id)
            s.model.clear()
        }
    }

    @Test fun pendingValidationCannotCrossSessionOrFilterChange() {
        for (account in listOf(false, true)) {
            val s = Scenario()
            s.failList = true
            val response = CompletableDeferred<Unit>()
            s.gate = response
            s.model.refreshVisible()
            s.model.refreshVisible()
            assertEquals(1, s.checks)
            if (account) s.model.attachRepository("second", s)
            else s.model.applyFilters(s.model.filters.copy(name = "新筛选"))
            s.disabled = true
            response.complete(Unit)
            assertEquals(RecommendationUi.Idle, s.model.recommendation)
            s.model.clear()
        }
    }

    @Test fun profileDeadlineForcesNewAuthorizationCheck() {
        val s = Scenario()
        s.authorized = false
        s.now += 60000
        s.model.tick()
        assertFalse(s.ready.fromProfile)
        s.model.clear()
    }

    @Test fun disabledDuringCandidateLoadingCannotWin() {
        val s = Scenario()
        s.blockCandidates = true
        s.model.requestRoomRecommendation()
        assertEquals(RecommendationUi.Loading, s.model.recommendation)
        s.disabled = true
        s.model.openDetail(1)
        s.model.backToList()
        s.candidateGate.complete(Unit)
        assertEquals(2L, s.ready.room.id)
        s.model.clear()
    }

    @Test fun onlyListStartedAfterDisableCanRestoreRoom() {
        val s = Scenario()
        s.blockList = true
        s.model.refreshVisible()
        s.disabled = true
        s.model.openDetail(1)
        s.model.backToList()
        s.listGate.complete(Unit)
        s.model.requestRoomRecommendation()
        assertEquals(2L, s.ready.room.id)
        s.disabled = false
        s.model.refreshVisible()
        s.model.requestRoomRecommendation()
        assertEquals(1L, s.ready.room.id)
        s.model.clear()
    }

    @Test fun lateListFailureCannotValidateReplacement() {
        val s = Scenario()
        s.failList = true
        s.blockList = true
        s.model.refreshVisible()
        s.disabled = true
        s.model.openDetail(1)
        s.model.backToList()
        assertEquals(2L, s.ready.room.id)
        s.listGate.complete(Unit)
        assertEquals(1, s.checks)
        assertEquals(2L, s.ready.room.id)
        s.model.clear()
    }

    @Test fun olderSampleThenOriginalCannotRenewDeadline() {
        val card = room(1, noise = 40.0)
        val initial = checkNotNull(RoomRecommender.recommend(listOf(card), emptyList(), 1000))
        val old = "2026-12-12T08:59:59Z"
        val rollback = card.copy(receivedAtElapsed = 5000, status = card.status.copy(
            calculatedAt = "2026-12-12T09:00:06Z", peopleUpdatedAt = old, noiseUpdatedAt = old))
        val prior = checkNotNull(initial.reconcile(rollback, 5000))
        val restored = card.copy(receivedAtElapsed = 8000, status = card.status.copy(
            calculatedAt = "2026-12-12T09:00:07Z"))
        val current = checkNotNull(prior.reconcile(restored, 8000))
        assertEquals(prior.peopleValidThroughElapsed, current.peopleValidThroughElapsed)
        assertEquals(prior.noiseValidThroughElapsed, current.noiseValidThroughElapsed)
    }

    @Test fun profileExpiryDuringDetailRefresh() {
        val s = Scenario()
        val pending = CompletableDeferred<Unit>()
        s.gate = pending
        s.model.openDetail(1)
        s.authorized = false
        s.now += 60000
        s.model.tick()
        s.disabled = true
        pending.complete(Unit)
        assertFalse(s.ready.fromProfile)
        assertEquals(2L, s.ready.room.id)
        s.model.clear()
    }

    @Test fun pendingCandidateCannotCrossAccountChange() {
        val s = Scenario()
        s.blockCandidates = true
        s.model.requestRoomRecommendation()
        assertEquals(RecommendationUi.Loading, s.model.recommendation)
        s.model.attachRepository("second", s)
        s.candidateGate.complete(Unit)
        assertEquals(RecommendationUi.Idle, s.model.recommendation)
        s.model.clear()
    }

    @Test fun recoveredRoomOutsideLoadedPagesCanReenterRecommendation() {
        val s = Scenario(paged = true)
        assertEquals(30L, s.ready.room.id)
        assertEquals(10, s.model.spaces.items.size)
        s.full = true
        s.model.refreshVisible()
        assertEquals(RecommendationUi.Empty, s.model.recommendation)
        s.full = false
        s.recovered = true
        s.model.requestRoomRecommendation()
        assertEquals(30L, s.ready.room.id)
        assertEquals(10, s.model.spaces.items.size)
        s.model.clear()
    }

    @Test fun olderUnavailableResponseCannotOverrideNewerRecovery() {
        val s = Scenario()
        s.disabled = true
        s.model.openDetail(1)
        s.model.backToList()
        assertEquals(2L, s.ready.room.id)
        s.staleFullList = true
        s.blockList = true
        s.model.refreshVisible()
        s.disabled = false
        s.recovered = true
        s.model.requestRoomRecommendation()
        assertEquals(1L, s.ready.room.id)
        s.listGate.complete(Unit)
        assertEquals(1, s.model.spaces.items.first().status.people)
        assertEquals(1L, s.ready.room.id)
        s.model.clear()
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
            40, people, people?.div(40.0), noise, noise, noise?.let {
                when { it < 45 -> 5; it < 55 -> 4; it < 65 -> 3; it < 75 -> 2; else -> 1 }
            }, "VALID", "VALID", "ONLINE",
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
