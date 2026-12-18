package com.campus.spaces

import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import com.campus.auth.ApiFailure
import com.campus.auth.CampusAccount
import com.campus.auth.HttpAuthRepository
import kotlinx.coroutines.*

enum class CampusTab { Discover, Reviews, Management, Profile }

internal sealed interface RecommendationUi {
    data object Idle : RecommendationUi
    data object Loading : RecommendationUi
    data object Empty : RecommendationUi
    data object Expired : RecommendationUi
    data class Ready(val result: RecommendedRoom) : RecommendationUi
    data class Error(val message: String) : RecommendationUi
}

data class EditorUi(
    val spaceId: Long, val spaceName: String, val review: MyReview? = null,
    val spaceEnabled: Boolean = true, val environment: Int = 0, val facility: Int = 0,
    val content: String = "", val loading: Boolean = true, val busy: Boolean = false,
    val error: String? = null, val notice: String? = null, val conflict: Boolean = false,
    val confirmWithdraw: Boolean = false, val confirmDiscard: Boolean = false,
    val ready: Boolean = false,
) {
    val dirty: Boolean get() = environment != (review?.environment ?: 0) ||
        facility != (review?.facility ?: 0) || content != (review?.content ?: "")
}

// 独立于列表轮询，慢请求不被下一轮抢占。更换推荐或销毁页面时由所属作用域取消。
internal class RecommendationValidation(private val scope: CoroutineScope) {
    private var job: Job? = null

    fun start(block: suspend CoroutineScope.() -> Unit) {
        if (job?.isActive == true) return
        job = scope.launch(start = CoroutineStart.LAZY, block = block)
        job?.start()
    }

    fun cancel() {
        job?.cancel()
        job = null
    }
}

internal fun PagedUi<SpaceCard>.confirmsRemoval(room: RecommendedRoom): Boolean =
    page > 0 && !hasMore && items.none { it.space.id == room.room.id } &&
        (calculatedAtMillis ?: Long.MIN_VALUE) > (parseInstant(room.snapshot.status.calculatedAt) ?: Long.MAX_VALUE)

private val Exception.spaceDisabled: Boolean
    get() = this is ApiFailure && status == 409 && code == "SPACE_DISABLED"

class CampusViewModel internal constructor(
    private val clock: () -> Long,
    private val dispatcher: CoroutineDispatcher,
    private val worker: CoroutineDispatcher,
) : ViewModel() {
    constructor() : this(SystemClock::elapsedRealtime, Dispatchers.Main.immediate, Dispatchers.Default)

    // 画像接口不提供授权到期时间，客户端最多复用一分钟，空间续期不能延长授权。
    private var profileDeadline = 0L
    var tab by mutableStateOf(CampusTab.Discover)
        private set
    var filters by mutableStateOf(SpaceFilters())
        private set
    var spaces by mutableStateOf(PagedUi<SpaceCard>())
        private set
    var detail by mutableStateOf(DetailUi())
        private set
    var selectedId by mutableStateOf<Long?>(null)
        private set
    var published by mutableStateOf(PagedUi<PublicReview>())
        private set
    var reviews by mutableStateOf(PagedUi<MyReview>())
        private set
    var reviewFilter by mutableStateOf("")
        private set
    var editor by mutableStateOf<EditorUi?>(null)
        private set
    var sessionExpired by mutableStateOf(false)
        private set
    var nowElapsed by mutableLongStateOf(clock())
        private set
    private var recommendationState by mutableStateOf<RecommendationUi>(RecommendationUi.Idle)
    internal val recommendation by derivedStateOf(structuralEqualityPolicy()) {
        val state = recommendationState
        if (state is RecommendationUi.Ready && nowElapsed > state.result.validThroughElapsed)
            RecommendationUi.Expired else state
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var repository: CampusRepository? = null
    private var session: String? = null
    private var generation = 0
    private var spaceJob: Job? = null
    private var detailJob: Job? = null
    private var reviewJob: Job? = null
    private var publicJob: Job? = null
    private var editorJob: Job? = null
    private var searchJob: Job? = null
    // 用单调递增的请求序号隔离停用前已发出的列表与详情，避免同毫秒回包误判。
    private var observationSequence = 0L
    private data class Observation(
        val sequence: Long, val card: SpaceCard?, val available: Boolean,
        val calculatedAt: Long?, val candidate: Boolean = false,
    )
    private val observations = mutableMapOf<Long, Observation>()

    // 恢复后仍保留序号。较早发出的满员响应不能覆盖之后确认的空位。
    private fun observe(
        card: SpaceCard, request: Long, candidate: Boolean = false,
        available: Boolean = RoomRecommender.isAvailable(card, clock()),
        time: Long? = parseInstant(card.status.calculatedAt),
    ): Boolean {
        val id = card.space.id
        val old = observations[id]
        if (old != null && request <= old.sequence) return false
        val previousTime = old?.calculatedAt
        if (previousTime != null && (time == null || time < previousTime ||
            (candidate && old?.available == false && available && time == previousTime))) return false
        observations[id] = Observation(if (available) request else ++observationSequence, card, available, time, candidate)
        return true
    }

    private fun latestStatus(row: SpaceCard): SpaceCard {
        val latest = observations[row.space.id]?.card ?: return row
        return row.copy(status = latest.status, openNow = latest.openNow,
            receivedAtElapsed = latest.receivedAtElapsed)
    }

    private fun disable(id: Long, request: Long): Boolean {
        val old = observations[id]
        if (old != null && request <= old.sequence && old.available && !old.candidate) return false
        observations[id] = Observation(++observationSequence, old?.card, false, old?.calculatedAt)
        return true
    }

    private var recommendationJob: Job? = null
    private val validation = RecommendationValidation(scope)

    fun attach(account: CampusAccount, client: HttpAuthRepository) {
        val key = account.username + "|" + client.hashCode()
        if (session != key) attachRepository(key, HttpCampusRepository(client))
    }

    internal fun attachRepository(key: String, repo: CampusRepository) {
        clear()
        session = key
        repository = repo
        refreshSpaces()
    }

    fun clear() {
        generation++
        observations.clear()
        listOf(spaceJob, detailJob, reviewJob, publicJob, editorJob, searchJob).forEach { it?.cancel() }
        clearRecommendation()
        repository = null
        session = null
        spaces = PagedUi()
        detail = DetailUi()
        published = PagedUi()
        reviews = PagedUi()
        filters = SpaceFilters()
        reviewFilter = ""
        selectedId = null
        editor = null
        tab = CampusTab.Discover
        sessionExpired = false
    }

    fun selectTab(value: CampusTab) {
        if (editor?.busy == true) return
        selectedId = null
        detailJob?.cancel()
        publicJob?.cancel()
        detail = DetailUi()
        published = PagedUi()
        tab = value
        if (value == CampusTab.Reviews && reviews.page == 0) refreshReviews()
        if (value == CampusTab.Discover) refreshSpaces(LoadPhase.Poll)
    }

    fun tick() {
        nowElapsed = clock()
        val ready = recommendationState as? RecommendationUi.Ready ?: return
        if (ready.result.fromProfile && nowElapsed >= profileDeadline) {
            validation.cancel()
            recommendationState = RecommendationUi.Expired
            if (tab == CampusTab.Discover) requestRoomRecommendation()
        }
    }
    fun elapsed(receivedAt: Long) = ((nowElapsed - receivedAt).coerceAtLeast(0) / 1000)

    fun refreshVisible() {
        if (repository == null) return
        if (selectedId != null) refreshDetail(LoadPhase.Poll)
        else when (tab) {
            CampusTab.Discover -> {
                // 补查不等待本轮列表响应，持续失败或慢请求也不能阻断推荐校验。
                val ready = recommendationState as? RecommendationUi.Ready
                val independent = ready != null && (spaces.error != null || spaces.loading ||
                    spaces.items.none { it.space.id == ready.result.room.id })
                if (ready != null && independent) validateOutsideList(ready)
                refreshSpaces(LoadPhase.Poll, validationRequested = independent)
            }
            CampusTab.Reviews -> if (editor == null) refreshReviews(LoadPhase.Poll)
            CampusTab.Profile, CampusTab.Management -> Unit
        }
    }

    fun search(value: String) {
        filters = filters.copy(name = value.take(120))
        clearRecommendation()
        searchJob?.cancel()
        spaceJob?.cancel()
        spaces = PagedUi(phase = if (filters.hasLocation) LoadPhase.Initial else LoadPhase.Idle)
        // 搜索防抖并取消旧请求；请求完成前复核筛选快照，避免旧结果覆盖新条件。
        searchJob = scope.launch {
            delay(400)
            searchJob = null
            refreshSpaces()
        }
    }

    fun applyFilters(value: SpaceFilters) {
        searchJob?.cancel()
        spaceJob?.cancel()
        if (value != filters) clearRecommendation()
        filters = value
        spaces = PagedUi()
        refreshSpaces()
    }

    private fun refreshSpaces(request: LoadPhase = LoadPhase.Initial, validationRequested: Boolean = false) {
        val repo = repository ?: return
        if (!filters.hasLocation || searchJob?.isActive == true) return
        val old = spaces
        if (spaceJob?.isActive == true && !old.phase.canStart(request)) return
        if (request == LoadPhase.More && !old.hasMore) return
        spaceJob?.cancel()
        val snapshot = filters
        val epoch = generation
        val readyAtRequest = recommendationState as? RecommendationUi.Ready
        val sequence = ++observationSequence
        spaces = old.copy(phase = request, error = old.error.takeIf { request == LoadPhase.Poll })
        spaceJob = scope.launch {
            try {
                val next = old.loadPages(request, batchPages = MAX_SPACE_PAGE_SIZE / PAGE_SIZE, liveRanking = true, id = { it.space.id }) { page, size ->
                    val result = repo.spaces(snapshot, page, size)
                    val received = clock()
                    result.copy(items = result.items.map { it.copy(receivedAtElapsed = received) })
                }
                ensureActive()
                if (epoch == generation && snapshot == filters) {
                    // 旧列表仍可提供分页顺序，但不得把较新的实时状态覆盖回去。
                    val rows = next.items.map { row ->
                        if (observe(row, sequence)) row else latestStatus(row)
                    }
                    spaces = next.copy(items = rows, receivedAt = clock())
                    reconcileRecommendation(refresh = true)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                ensureActive()
                if (epoch == generation && snapshot == filters) {
                    spaces = old.spaceFailure(request, messageFor(failure))
                    // 同一轮补查可能已经替换了推荐，失败回调不能再校验新推荐。
                    if (!validationRequested && selectedId == null && readyAtRequest != null &&
                        recommendationState === readyAtRequest) validateOutsideList(readyAtRequest)
                }
            }
        }
    }

    private fun reconcileRecommendation(refresh: Boolean = false) {
        val ready = recommendationState as? RecommendationUi.Ready ?: return
        val room = ready.result
        val listed = spaces.items.firstOrNull { it.space.id == room.room.id }
        val latest = observations[room.room.id]?.card
        if (latest != null) applyObservation(ready, latest, refresh)
        val active = recommendationState as? RecommendationUi.Ready ?: return
        if (listed != null || spaces.page == 0) return
        if (spaces.confirmsRemoval(active.result)) {
            invalidateRecommendation(refresh)
        } else if (selectedId != active.result.room.id) {
            validateOutsideList(active)
        }
    }

    private fun invalidateRecommendation(refresh: Boolean, excludedId: Long? = null) {
        validation.cancel()
        recommendationState = RecommendationUi.Expired
        if (refresh) startRecommendation(excludedId)
    }

    private fun applyObservation(ready: RecommendationUi.Ready, current: SpaceCard, refresh: Boolean) {
        val updated = ready.result.reconcile(current, clock())
        if (updated == null) {
            // 详情已确认不可用时，本轮即使候选接口仍返回旧空位，也不能立即选回。
            val excluded = current.space.id.takeUnless { RoomRecommender.isAvailable(current, clock()) }
            invalidateRecommendation(refresh, excluded)
        } else if (updated !== ready.result) {
            validation.cancel()
            recommendationState = RecommendationUi.Ready(updated)
        }
    }

    private fun validateOutsideList(ready: RecommendationUi.Ready) {
        val repo = repository ?: return
        val epoch = generation
        val snapshot = filters
        fun current() = generation == epoch && filters == snapshot && recommendationState === ready
        validation.start {
            val sequence = ++observationSequence
            val card = try {
                repo.detail(ready.result.room.id, snapshot)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ensureActive()
                if (current()) {
                    if (failure.spaceDisabled) {
                        if (!disable(ready.result.room.id, sequence)) return@start
                        startRecommendation(ready.result.room.id)
                    }
                    else recommendationState = RecommendationUi.Error(messageFor(failure))
                }
                return@start
            }
            ensureActive()
            if (current()) {
                val observed = card.copy(receivedAtElapsed = clock())
                if (!observe(observed, sequence)) return@start
                applyObservation(ready, observed, true)
            }
        }
    }

    fun loadMoreSpaces() = refreshSpaces(LoadPhase.More)
    fun retrySpaces() = refreshSpaces(spaces.spaceRetryPhase())

    internal fun refreshDiscover() {
        refreshSpaces(LoadPhase.Pull)
        if (recommendationState != RecommendationUi.Idle) requestRoomRecommendation()
    }

    internal fun requestRoomRecommendation() = startRecommendation(null)

    private fun startRecommendation(excludedId: Long?) {
        val repo = repository ?: return
        val snapshot = filters
        if (!snapshot.allowsRoomRecommendation || recommendationJob?.isActive == true) return
        val epoch = generation
        validation.cancel()
        val requestedAt = clock()
        recommendationState = RecommendationUi.Loading
        recommendationJob = scope.launch {
            try {
                val sequence = ++observationSequence
                val input = repo.loadRecommendationInput(snapshot, clock, worker)
                ensureActive()
                if (epoch != generation || snapshot != filters) return@launch
                // 完整候选集也能确认未浏览分页的恢复。当前轮明确失效的空间不接受同轮旧空位。
                val excluded = listOfNotNull(excludedId).toMutableSet()
                // 多页候选的时间解析和传感器校验放到后台，只在主线程合并观测顺序。
                val facts = withContext(worker) {
                    input.candidates.map { card ->
                        RoomRecommender.isAvailable(card, clock()) to parseInstant(card.status.calculatedAt)
                    }
                }
                ensureActive()
                input.candidates.forEachIndexed { index, card ->
                    val (available, time) = facts[index]
                    if (card.space.id != excludedId) observe(card, sequence, true, available, time)
                }
                spaces = spaces.copy(items = spaces.items.map(::latestStatus))
                var result: RecommendedRoom?
                do {
                    observations.filterValues { !it.available }.keys.forEach { excluded.add(it) }
                    val blocked = excluded.toSet()
                    result = withContext(worker) { input.rank(blocked, clock()) }
                    ensureActive()
                } while (result != null && observations[result.room.id]?.available == false)
                // 筛选、评价或账号变更后取消旧请求，防止已失效的推荐覆盖当前界面。
                ensureActive()
                if (epoch == generation && snapshot == filters) {
                    tick()
                    profileDeadline = requestedAt + 60_000L
                    if (result?.fromProfile == true && nowElapsed >= profileDeadline) {
                        recommendationState = RecommendationUi.Expired
                        return@launch
                    }
                    recommendationState = result?.let { RecommendationUi.Ready(it) } ?: RecommendationUi.Empty
                    reconcileRecommendation()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ensureActive()
                if (epoch == generation && snapshot == filters)
                    recommendationState = RecommendationUi.Error(messageFor(failure))
            }
        }
    }

    internal fun openRecommendedRoom(roomId: Long) {
        tick()
        val current = recommendation as? RecommendationUi.Ready ?: return
        if (current.result.room.id == roomId) openDetail(roomId)
    }

    private fun clearRecommendation() {
        validation.cancel()
        recommendationJob?.cancel()
        recommendationState = RecommendationUi.Idle
    }

    fun openDetail(id: Long) {
        selectedId = id
        detailJob?.cancel()
        publicJob?.cancel()
        detail = DetailUi()
        published = PagedUi()
        refreshDetail(LoadPhase.Initial)
    }

    fun backToList() {
        if (editor != null) { closeEditor(); return }
        selectedId = null
        detailJob?.cancel()
        publicJob?.cancel()
        detail = DetailUi()
        published = PagedUi()
    }

    fun pullDetail() = refreshDetail(LoadPhase.Pull)
    fun retryDetail() = refreshDetail(if (detail.card == null) LoadPhase.Initial else LoadPhase.Sync)

    private fun refreshDetail(request: LoadPhase) {
        val id = selectedId ?: return
        val repo = repository ?: return
        if (!detail.phase.canStart(request) && request != LoadPhase.Sync) return
        detailJob?.cancel()
        val epoch = generation
        detail = detail.copy(phase = request, error = detail.error.takeIf { request == LoadPhase.Poll })
        val sequence = ++observationSequence
        detailJob = scope.launch {
            try {
                val card = repo.detail(id, filters)
                ensureActive()
                if (epoch != generation || selectedId != id) return@launch
                val received = clock()
                val observed = card.copy(receivedAtElapsed = received)
                val accepted = if (observe(observed, sequence)) observed else latestStatus(observed)
                detail = DetailUi(accepted, receivedAt = accepted.receivedAtElapsed)
                reconcileRecommendation(refresh = true)
                // 同分修改正文或重新审核不会改变均分，每次轮询都同步已浏览的公开评价。
                refreshPublic(request)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                ensureActive()
                if (epoch == generation && selectedId == id) {
                    if (failure.spaceDisabled) {
                        if (!disable(id, sequence)) {
                            detail = detail.copy(phase = LoadPhase.Idle)
                            return@launch
                        }
                        detail = DetailUi(error = messageFor(failure))
                        if ((recommendationState as? RecommendationUi.Ready)?.result?.room?.id == id)
                            startRecommendation(id)
                        return@launch
                    }
                    detail = detail.copy(phase = LoadPhase.Idle, error = messageFor(failure))
                    if (request != LoadPhase.Poll) refreshPublic(request)
                }
            }
        }
    }

    fun refreshPublic(request: LoadPhase = LoadPhase.Sync) {
        val id = selectedId ?: return
        val repo = repository ?: return
        val old = published
        if (request == LoadPhase.More && !old.hasMore) return
        if (!old.phase.canStart(request) && request != LoadPhase.Sync && request != LoadPhase.Pull) return
        publicJob?.cancel()
        val epoch = generation
        published = old.copy(phase = request, error = old.error.takeIf { request == LoadPhase.Poll })
        publicJob = scope.launch {
            try {
                val next = old.loadPages(request, id = PublicReview::id) { page, _ -> repo.publicReviews(id, page) }
                if (epoch == generation && selectedId == id) {
                    published = next
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                ensureActive()
                if (epoch == generation && selectedId == id)
                    published = old.copy(phase = LoadPhase.Idle, error = messageFor(failure))
            }
        }
    }

    fun changeReviewFilter(value: String) {
        reviewJob?.cancel()
        reviewFilter = value
        reviews = PagedUi()
        refreshReviews()
    }

    fun refreshReviews(request: LoadPhase = LoadPhase.Initial) {
        val repo = repository ?: return
        val old = reviews
        if (reviewJob?.isActive == true && !old.phase.canStart(request)) return
        if (request == LoadPhase.More && !old.hasMore) return
        reviewJob?.cancel()
        val epoch = generation
        val filter = reviewFilter
        reviews = old.copy(phase = request, error = old.error.takeIf { request == LoadPhase.Poll })
        reviewJob = scope.launch {
            try {
                // 空间停用不会改变评价 ID 或总数，轮询按 ReviewQuery 上限同步全部已浏览页。
                val next = old.loadPages(request, batchPages = MAX_REVIEW_PAGE_SIZE / PAGE_SIZE, id = MyReview::id) { page, size ->
                    repo.myReviews(filter, page, size)
                }
                if (epoch == generation && filter == reviewFilter) reviews = next
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                ensureActive()
                if (epoch == generation && filter == reviewFilter)
                    reviews = old.copy(phase = LoadPhase.Idle, error = messageFor(failure))
            }
        }
    }

    fun openEditor(id: Long, name: String) {
        if (editor?.busy == true) return
        editorJob?.cancel()
        editor = EditorUi(id, name)
        reloadEditor()
    }

    fun reloadEditor() {
        val current = editor ?: return
        val repo = repository ?: return
        if (editorJob?.isActive == true) return
        val epoch = generation
        editor = current.copy(loading = true, error = null)
        editorJob = scope.launch {
            try {
                val value = repo.ownReview(current.spaceId)
                if (epoch == generation && editor?.spaceId == current.spaceId) {
                    val review = value.review
                    if (!ReviewRules.isOlder(editor?.review, review))
                        editor = EditorUi(current.spaceId, current.spaceName, review, value.spaceEnabled,
                            review?.environment ?: 0, review?.facility ?: 0, review?.content.orEmpty(), loading = false, ready = true)
                    else editor = editor?.copy(loading = false)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (epoch == generation && editor?.spaceId == current.spaceId)
                    editor = editor?.copy(loading = false, error = messageFor(failure))
            }
        }
    }

    fun edit(environment: Int? = null, facility: Int? = null, content: String? = null) {
        val value = editor ?: return
        if (value.busy || value.loading || !value.ready || !value.spaceEnabled || value.conflict) return
        editor = value.copy(environment = environment ?: value.environment,
            facility = facility ?: value.facility, content = content?.take(500) ?: value.content,
            error = null, notice = null)
    }

    fun saveReview(withdraw: Boolean = false) {
        val value = editor ?: return
        val repo = repository ?: return
        if (value.busy || value.loading || !value.ready || value.conflict) return
        if (!withdraw && !value.spaceEnabled) return
        if (!withdraw) ReviewRules.validation(value.environment, value.facility, value.content)?.let {
            editor = value.copy(error = it); return
        }
        val epoch = generation
        editor = value.copy(busy = true, error = null, notice = null, confirmWithdraw = false)
        editorJob = scope.launch {
            try {
                val saved = if (withdraw) repo.withdrawReview(value.spaceId, value.review?.version ?: 0)
                    else repo.saveReview(value.spaceId, value.environment, value.facility, value.content, value.review?.version ?: 0)
                if (epoch == generation && editor?.spaceId == value.spaceId) {
                    clearRecommendation()
                    editor = value.copy(review = saved, environment = saved.environment, facility = saved.facility,
                        content = saved.content, busy = false, confirmWithdraw = false,
                        notice = if (withdraw) "评价已撤回，不再公开或参与均分" else "评价已提交，等待审核")
                    reviewJob?.cancel()
                    refreshReviews(LoadPhase.Sync)
                    refreshDetail(LoadPhase.Sync)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (epoch == generation && editor?.spaceId == value.spaceId)
                    editor = editor?.copy(busy = false, error = messageFor(failure),
                        conflict = failure is ApiFailure && failure.status == 409)
            }
        }
    }

    fun askWithdraw() { editor = editor?.copy(confirmWithdraw = true) }
    fun cancelWithdraw() { editor = editor?.copy(confirmWithdraw = false) }
    fun closeEditor(discard: Boolean = false) {
        val value = editor ?: return
        if (value.busy) return
        if (value.dirty && !discard) editor = value.copy(confirmDiscard = true)
        else { editorJob?.cancel(); editor = null }
    }
    fun cancelDiscard() { editor = editor?.copy(confirmDiscard = false) }

    private fun messageFor(failure: Exception): String {
        if (failure is ApiFailure && failure.status == 401) sessionExpired = true
        return failure.message ?: "加载失败，请重试"
    }

    override fun onCleared() {
        scope.cancel()
        super.onCleared()
    }
}
