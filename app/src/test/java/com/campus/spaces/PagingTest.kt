package com.campus.spaces

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PagingTest {
    private val loaded = PagedUi((1..100).toList(), total = 120, page = 10)

    @Test fun onlyUserActionsPreemptPolling() {
        assertTrue(LoadPhase.Poll.canStart(LoadPhase.Pull))
        assertTrue(LoadPhase.Poll.canStart(LoadPhase.More))
        assertFalse(LoadPhase.Poll.canStart(LoadPhase.Poll))
        assertFalse(LoadPhase.More.canStart(LoadPhase.Poll))
        assertFalse(LoadPhase.Pull.canStart(LoadPhase.Pull))
    }

    @Test fun pollRefreshesSameScoreContentOnLaterPages() = runBlocking {
        val rows = (1L..11L).map { PublicReview(it, "同学", 4, 5, "旧正文", "2026-12-14") }
        val old = PagedUi(rows, total = rows.size, page = 2)
        val updated = rows.map { if (it.id == 11L) it.copy(content = "已修改") else it }
        val next = old.loadPages(LoadPhase.Poll, id = PublicReview::id) { page, size ->
            CampusPage(updated.drop((page - 1) * size).take(size), updated.size, page, size)
        }
        assertEquals(updated, next.items)
    }

    @Test fun liveAppendIncludesRowsMovedAcrossBoundary() = runBlocking {
        val old = PagedUi((1..10).toList(), total = 20, page = 1)
        val ranked = listOf(20) + (1..19)
        val next = old.loadPages(LoadPhase.More, 10, liveRanking = true, id = Int::toLong) { page, size ->
            assertEquals(1, page)
            assertEquals(20, size)
            CampusPage(ranked, ranked.size, page, size)
        }
        assertEquals(ranked, next.items)
        assertFalse(next.hasMore)
    }

    @Test fun duplicateAcrossBatchesCannotCommitIncompleteLastPage() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                loaded.loadPages(LoadPhase.More, 10, liveRanking = true, id = Int::toLong) { page, size ->
                    CampusPage(if (page == 1) loaded.items else (100..109).toList(), 110, page, size, rankingVersion = "stable")
                }
            }
        }
        assertTrue(loaded.hasMore)
    }

    @Test fun rejectMixedOrMissingVersionsEvenWithUniqueRows() {
        for (version in listOf("changed", null)) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    loaded.loadPages(LoadPhase.More, 10, liveRanking = true, id = Int::toLong) { page, size ->
                        CampusPage(if (page == 1) loaded.items else (102..111).toList(), 120, page, size,
                            rankingVersion = if (page == 1) "original" else version)
                    }
                }
            }
        }
    }

    @Test fun retryRestoresFailedAppendAfterBackgroundPoll() = runBlocking {
        val failed = loaded.spaceFailure(LoadPhase.More, "追加失败")
        assertEquals(loaded.items, failed.items)
        val polled = failed.loadPages(LoadPhase.Poll, 10, liveRanking = true, id = Int::toLong) { page, size ->
            CampusPage(loaded.items, 120, page, size, rankingVersion = "new")
        }
        assertEquals("追加失败", polled.error)
        assertEquals(LoadPhase.More, polled.spaceRetryPhase())
        val next = polled.loadPages(polled.spaceRetryPhase(), 10, liveRanking = true, id = Int::toLong) { page, size ->
            CampusPage(if (page == 1) loaded.items else (101..110).toList(), 120, page, size, rankingVersion = "new")
        }
        assertEquals(11, next.page)
        assertEquals((1..110).toList(), next.items)
        assertNull(next.error)
        assertFalse(next.retryMore)
        assertEquals(LoadPhase.Sync, next.spaceRetryPhase())
        assertEquals(LoadPhase.Initial, PagedUi<Int>().spaceRetryPhase())
    }

    @Test fun pollUpdatesDisabledSpaceBeyondFirstHundredWithSameIdsAndTotal() = runBlocking {
        val rows = (1L..111L).map { MyReview(it, it, "自习室", true, 5, 4, "安静", "APPROVED", null, "2026-12-15", 1) }
        val old = PagedUi(rows, total = rows.size, page = 12)
        val updated = rows.map { if (it.id == 109L) it.copy(spaceEnabled = false) else it }
        val calls = mutableListOf<Pair<Int, Int>>()
        val next = old.loadPages(LoadPhase.Poll, MAX_REVIEW_PAGE_SIZE / PAGE_SIZE, id = MyReview::id) { page, size ->
            calls += page to size
            CampusPage(updated.drop((page - 1) * size).take(size), updated.size, page, size)
        }
        assertEquals(listOf(1 to 100, 11 to 10, 12 to 10), calls)
        assertEquals(updated, next.items)
        assertEquals(12, next.page)
        assertFalse(next.hasMore)
    }

    @Test fun shiftedFirstPageRebuildsBoundaries() = runBlocking {
        val next = loaded.loadPages(LoadPhase.Poll, id = Int::toLong) { page, size ->
            CampusPage(List(size) { (page - 1) * size + it }, 121, page, size)
        }
        assertEquals((0..99).toList(), next.items)
        assertEquals(121, next.total)
    }

    @Test fun pullSyncsAllLoadedPagesAndStopsWhenTotalShrinks() = runBlocking {
        val calls = mutableListOf<Int>()
        val next = loaded.loadPages(LoadPhase.Pull, id = Int::toLong) { page, size ->
            calls += page
            CampusPage(((page - 1) * size + 1..minOf(23, page * size)).toList(), 23, page, size)
        }
        assertEquals(listOf(1, 2, 3), calls)
        assertEquals(3, next.page)
        assertFalse(next.hasMore)
    }

    @Test fun browsePastOneHundredThenRefreshWithoutTruncation() = runBlocking {
        val calls = mutableListOf<Pair<Int, Int>>()
        suspend fun fetch(page: Int, size: Int): CampusPage<Int> {
            calls += page to size
            return CampusPage(((page - 1) * size + 1..page * size).toList(), 120, page, size, rankingVersion = "stable")
        }
        val batch = MAX_SPACE_PAGE_SIZE / PAGE_SIZE
        val next = loaded.loadPages(LoadPhase.More, batch, liveRanking = true, id = Int::toLong, fetch = ::fetch)
        val refreshed = next.loadPages(LoadPhase.Poll, batch, liveRanking = true, id = Int::toLong, fetch = ::fetch)
        assertEquals(listOf(1 to 100, 11 to 10, 1 to 100, 11 to 10), calls)
        assertEquals((1..110).toList(), refreshed.items)
        assertTrue(refreshed.hasMore)
        assertEquals(11, refreshed.page)
    }
}
