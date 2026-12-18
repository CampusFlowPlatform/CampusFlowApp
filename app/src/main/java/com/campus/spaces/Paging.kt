package com.campus.spaces

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class LoadPhase { Idle, Initial, Pull, Poll, More, Sync }

data class PagedUi<T>(
    val items: List<T> = emptyList(), val total: Int = 0, val page: Int = 0,
    val phase: LoadPhase = LoadPhase.Idle, val error: String? = null,
    val receivedAt: Long = 0, val warnings: List<String> = emptyList(),
    val retryMore: Boolean = false, val calculatedAtMillis: Long? = null,
) {
    val loading get() = phase != LoadPhase.Idle
    val hasMore get() = page * PAGE_SIZE < total
}

internal fun PagedUi<*>.spaceRetryPhase() = when {
    page == 0 -> LoadPhase.Initial
    retryMore && hasMore -> LoadPhase.More
    else -> LoadPhase.Sync
}

// 后台轮询只能刷新已浏览范围，不能清除用户尚未重试的追加失败。
internal fun <T> PagedUi<T>.spaceFailure(request: LoadPhase, message: String) =
    copy(phase = LoadPhase.Idle, error = message,
        retryMore = request == LoadPhase.More || (request == LoadPhase.Poll && retryMore))

data class DetailUi(
    val card: SpaceCard? = null, val phase: LoadPhase = LoadPhase.Idle,
    val error: String? = null, val receivedAt: Long = 0,
) {
    val loading get() = phase != LoadPhase.Idle
}

// 用户操作可抢占静默轮询，其他并发请求保持互斥。
internal fun LoadPhase.canStart(next: LoadPhase) =
    this == LoadPhase.Idle || (this == LoadPhase.Poll && next != LoadPhase.Poll)

// 按已浏览的逻辑页数同步。空间接口单次最多取 100 条，超出部分继续按偏移对齐分批请求。
internal suspend fun <T> PagedUi<T>.loadPages(
    request: LoadPhase,
    batchPages: Int = 1,
    liveRanking: Boolean = false,
    id: (T) -> Long,
    fetch: suspend (Int, Int) -> CampusPage<T>,
): PagedUi<T> {
    val append = request == LoadPhase.More
    val target = if (append) page + 1 else page.coerceAtLeast(1)
    // 实时排序会跨页移动记录。追加时从头重取目标范围，100 条以内只需一次请求。
    val reuse = append && !liveRanking
    var offset = if (reuse) page else 0
    val rows = if (reuse) items.toMutableList() else mutableListOf()
    val notices = linkedSetOf<String>()
    var count = -1
    var earliest: Long? = null
    var rankingVersion: String? = null
    do {
        currentCoroutineContext().ensureActive()
        val batch = if (offset == 0) minOf(target, batchPages)
            else if (target - offset >= batchPages && offset % batchPages == 0) batchPages else 1
        val result = fetch(offset / batch + 1, batch * PAGE_SIZE)
        currentCoroutineContext().ensureActive()
        if (liveRanking && offset > 0 && count != result.total)
            error("空间数量已变化，请刷新重试")
        // 只有跨请求拼接才要求版本。单批仍兼容未升级的服务端。
        if (liveRanking) {
            // 完整集合只有在所有分页都晚于推荐时才能证明空间已移除，空页也保留时间。
            val time = parseInstant(result.calculatedAt)
            earliest = if (offset == 0) time else earliest?.let { prior -> time?.let { minOf(prior, it) } }
            if (offset == 0) rankingVersion = result.rankingVersion
            else if (rankingVersion.isNullOrBlank() || rankingVersion != result.rankingVersion)
                error("无法确认空间排序一致，请重试")
        }
        count = result.total
        notices += result.warnings
        rows += result.items
        offset += batch
    } while (offset < target && offset * PAGE_SIZE < count)
    val lastPage = ((count - 1).coerceAtLeast(0) / PAGE_SIZE) + 1
    val unique = rows.distinctBy(id).take(count)
    // 跨批次排序漂移时保留上次完整列表与页码，由下次轮询或用户重试恢复。
    if (liveRanking && unique.size != minOf(target * PAGE_SIZE, count))
        error("空间排序已变化，请刷新重试")
    val next = PagedUi(unique, count, minOf(offset, lastPage), warnings = notices.toList(), calculatedAtMillis = earliest)
    return if (liveRanking && request == LoadPhase.Poll && retryMore && next.hasMore)
        next.copy(error = error, retryMore = true) else next
}
