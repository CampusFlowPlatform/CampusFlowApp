package com.campus.spaces

internal const val STRONG_AVERSION = 3

internal enum class StudyAspect(
    val topic: String,
    val preferenceLabel: String,
    val aversionLabel: String,
    positive: String,
    negative: String,
    val facility: String? = null,
) {
    QUIET(
        "环境安静", "偏好安静", "避开嘈杂环境",
        "不怎么吵|不太吵|不吵|没有噪[音声]|没什么噪[音声]|安静|清静",
        "没那么安静|不算安静|不(?:是很|是特别|够|太)?安静|吵|太闹|嘈杂|喧闹|噪[音声](?:太|很)?大",
    ),
    ROOMINESS(
        "座位是否宽裕", "偏好人少", "避开拥挤教室",
        "人(?:很|挺|较|比较|特别|非常)?少|不(?:太|算)?拥挤|不太挤|不挤|空位(?:很多|不少|充足|多)|有空位|座位(?:很多|充足|多)",
        "人(?:太|很|真|挺|特别|非常)多|拥挤|太挤|很挤|没(?:有)?(?:什么)?(?:空?位(?:置)?|座位|地方坐)|满座|坐满|找不到(?:空位|座位)",
    ),
    POWER(
        "能不能充电", "看重插座", "避开无插座教室",
        "插座(?:很多|很足|充足|够用|多)|有插座|方便充电|充电方便",
        "没(?:有)?插座|无插座|找不到插座|插座(?:太少|很少|不够|坏了)|不能充电|充电不方便",
        "POWER",
    ),
    WIFI(
        "能不能联网", "看重网络", "在意网络体验",
        "网络(?:很稳|稳定|很好|流畅)|网速(?:很快|快)|有(?:网络|无线网|wifi)",
        "没(?:有)?(?:网络|无线网|wifi)|无(?:网络|无线网|wifi)|网速(?:太慢|很慢)|网络(?:不稳定|太差|很差)|连不上网",
        "WIFI",
    ),
    AC(
        "有没有空调", "看重空调", "避开无空调教室",
        "有空调|空调(?:很好用|好用|管用)",
        "没(?:有)?空调|无空调|空调(?:坏了|不能用|不管用)",
        "AC",
    ),
    COLD("是否太冷", "在意室温", "避开过冷环境", "不太冷|温度刚好|室温舒适", "太冷|很冷|冷得|冻得|冻死|温度太低"),
    HEAT("是否太热", "在意室温", "避开过热环境", "不太热|温度刚好|室温舒适", "太热|很热|热得|闷热|温度太高"),
    ;

    private val positivePhrases = Regex(positive, RegexOption.IGNORE_CASE)
    private val negativePhrases = Regex(negative, RegexOption.IGNORE_CASE)
    val canMatch get() = this != COLD && this != HEAT

    fun sentiment(clause: String): Int {
        val positive = positivePhrases.find(clause)
        val negative = negativePhrases.find(clause)
        return when {
            positive == null && negative == null -> 0
            // 优先采用覆盖前缀的词组，例如「没有插座」不会被其中的「有插座」抵消。
            negative != null && (positive == null || negative.range.first <= positive.range.first) -> -1
            else -> 1
        }
    }
}

internal data class PreferenceEvidence(val aspect: StudyAspect, val liking: Int, val aversion: Int) {
    val weight get() = liking + aversion
    val label get() = if (aversion >= STRONG_AVERSION) aspect.aversionLabel else aspect.preferenceLabel
}

private val reviewClauseBreak = Regex("[，、。；！？：,.!?;:\\n\\r]|但(?:是)?|不过|然而|只是|就是")

internal fun inferStudyPreferences(history: List<MyReview>): List<PreferenceEvidence> {
    val liking = IntArray(StudyAspect.entries.size)
    val aversion = IntArray(StudyAspect.entries.size)
    for (review in history) {
        if (review.status == "WITHDRAWN" || review.content.isBlank()) continue
        val clauses = review.content.split(reviewClauseBreak).filter { it.isNotBlank() }
        for (aspect in StudyAspect.entries) {
            val rating = if (aspect.facility == null) review.environment else review.facility
            if (rating !in 1..5) continue
            val signals = clauses.map(aspect::sentiment)
            if (1 in signals) liking[aspect.ordinal] += (rating - 2).coerceAtLeast(1)
            if (-1 in signals) aversion[aspect.ordinal] += (5 - rating).coerceAtLeast(1)
        }
    }
    return StudyAspect.entries.map { PreferenceEvidence(it, liking[it.ordinal], aversion[it.ordinal]) }
        .filter { it.weight > 0 }
}
