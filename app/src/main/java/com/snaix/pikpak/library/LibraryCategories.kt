package com.snaix.pikpak.library

// Shelf order is shared by the home page, filters and manual classification.
internal enum class LibraryCategory {
    All, Films, Series, Anime, Variety, Concerts, Documentaries, Unclassified, Nsfw;

    companion object {
        val shelves = entries.filterNot { it == All }
        val publicShelves = shelves.filterNot { it == Unclassified || it == Nsfw }
    }
}

// TMDB has a Music genre but no dedicated Concert genre. A soundtrack or musical
// alone is not evidence of a live performance.
private val concertTitle = Regex(
    """演唱會|演唱会|巡迴演出|巡回演出|コンサート|ライブツアー|콘서트|\b(?:concert film|in concert|concert tour|tour live)\b""",
    RegexOption.IGNORE_CASE,
)

private val liveTitle = Regex("""\b(?:concerts?|live (?:at|in|from)|world tour|eras tour)\b""", RegexOption.IGNORE_CASE)
private val concertKeywords = setOf(
    "concert film", "live concert", "concert performance", "live music performance", "concert footage", "music concert",
)

internal fun concertKeyword(name: String, music: Boolean) =
    name.lowercase() in concertKeywords || (music && name.equals("concert", true))

internal fun classifyShelf(
    ids: Set<Int>, names: List<String>?, title: String, original: String?, concert: Boolean,
): LibraryCategory? {
    // Older cache entries contain only translated names. Keep them useful offline.
    fun genre(id: Int, vararg aliases: String) = id in ids ||
        (ids.isEmpty() && names.orEmpty().any { name -> aliases.any { name.equals(it, true) } })
    fun titled(pattern: Regex) = pattern.containsMatchIn(title) || original?.let(pattern::containsMatchIn) == true
    return when {
        concert || titled(concertTitle) || (genre(10402, "Music", "音乐", "音樂", "音楽", "음악") && titled(liveTitle)) ->
            LibraryCategory.Concerts
        genre(99, "Documentary", "纪录", "紀錄", "纪录片", "紀錄片", "記錄片", "ドキュメンタリー", "다큐멘터리") ->
            LibraryCategory.Documentaries
        genre(16, "Animation", "动画", "動畫", "动漫", "動漫", "アニメーション", "애니메이션") ->
            LibraryCategory.Anime
        genre(10764, "Reality", "真人秀", "实境秀", "實境秀", "综艺", "綜藝", "リアリティ", "리얼리티") ||
            genre(10767, "Talk", "脱口秀", "脫口秀", "访谈", "訪談", "トーク", "토크") ->
            LibraryCategory.Variety
        else -> null
    }
}
