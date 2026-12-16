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

class CampusViewModel : ViewModel() {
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
    var nowElapsed by mutableLongStateOf(SystemClock.elapsedRealtime())
        private set
    private var recommendationState by mutableStateOf<RecommendationUi>(RecommendationUi.Idle)
    internal val recommendation by derivedStateOf(structuralEqualityPolicy()) {
        val state = recommendationState
        if (state is RecommendationUi.Ready && nowElapsed > state.result.validThroughElapsed)
            RecommendationUi.Expired else state
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var repository: CampusRepository? = null
    private var session: String? = null
    private var generation = 0
    private var spaceJob: Job? = null
    private var detailJob: Job? = null
    private var reviewJob: Job? = null
    private var publicJob: Job? = null
    private var editorJob: Job? = null
    private var searchJob: Job? = null
    private var recommendationJob: Job? = null

    fun attach(account: CampusAccount, client: HttpAuthRepository) {
        val key = account.username + "|" + client.hashCode()
        if (session == key) return
        clear()
        session = key
        repository = HttpCampusRepository(client)
        refreshSpaces()
    }

    fun clear() {
        generation++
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

    fun tick() { nowElapsed = SystemClock.elapsedRealtime() }
    fun elapsed(receivedAt: Long) = ((nowElapsed - receivedAt).coerceAtLeast(0) / 1000)

    fun refreshVisible() {
        if (repository == null) return
        if (selectedId != null) refreshDetail(LoadPhase.Poll)
        else when (tab) {
            CampusTab.Discover -> refreshSpaces(LoadPhase.Poll)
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

    private fun refreshSpaces(request: LoadPhase = LoadPhase.Initial) {
        val repo = repository ?: return
        if (!filters.hasLocation || searchJob?.isActive == true) return
        val old = spaces
        if (spaceJob?.isActive == true && !old.phase.canStart(request)) return
        if (request == LoadPhase.More && !old.hasMore) return
        spaceJob?.cancel()
        val snapshot = filters
        val epoch = generation
        spaces = old.copy(phase = request, error = old.error.takeIf { request == LoadPhase.Poll })
        spaceJob = scope.launch {
            try {
                val next = old.loadPages(request, batchPages = MAX_SPACE_PAGE_SIZE / PAGE_SIZE, liveRanking = true, id = { it.space.id }) { page, size ->
                    val result = repo.spaces(snapshot, page, size)
                    val received = SystemClock.elapsedRealtime()
                    result.copy(items = result.items.map { it.copy(receivedAtElapsed = received) })
                }
                if (epoch == generation && snapshot == filters)
                    spaces = next.copy(receivedAt = SystemClock.elapsedRealtime())
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                ensureActive()
                if (epoch == generation && snapshot == filters)
                    spaces = old.spaceFailure(request, messageFor(failure))
            }
        }
    }

    fun loadMoreSpaces() = refreshSpaces(LoadPhase.More)
    fun retrySpaces() = refreshSpaces(spaces.spaceRetryPhase())

    internal fun refreshDiscover() {
        refreshSpaces(LoadPhase.Pull)
        if (recommendationState != RecommendationUi.Idle) requestRoomRecommendation()
    }

    internal fun requestRoomRecommendation() {
        val repo = repository ?: return
        val snapshot = filters
        if (!snapshot.allowsRoomRecommendation || recommendationJob?.isActive == true) return
        val epoch = generation
        recommendationState = RecommendationUi.Loading
        recommendationJob = scope.launch {
            try {
                val result = repo.loadRoomRecommendation(snapshot)
                // 筛选、评价或账号变更后取消旧请求，防止已失效的推荐覆盖当前界面。
                ensureActive()
                if (epoch == generation && snapshot == filters) {
                    tick()
                    recommendationState = result?.let { RecommendationUi.Ready(it) } ?: RecommendationUi.Empty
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
        detailJob = scope.launch {
            try {
                val card = repo.detail(id, filters)
                ensureActive()
                if (epoch != generation || selectedId != id) return@launch
                detail = DetailUi(card, receivedAt = SystemClock.elapsedRealtime())
                // 同分修改正文或重新审核不会改变均分，每次轮询都同步已浏览的公开评价。
                refreshPublic(request)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                ensureActive()
                if (epoch == generation && selectedId == id) {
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
