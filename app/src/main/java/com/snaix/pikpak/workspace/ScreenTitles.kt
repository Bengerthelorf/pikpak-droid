package com.snaix.pikpak.workspace

import java.text.Normalizer
import java.util.Locale

internal enum class ScreenKind { Film, Episode, Special, Ova, Oad, Collection }

internal data class ScreenPart(
    val kind: ScreenKind,
    val season: Int? = null,
    val episode: Int? = null,
    val lastEpisode: Int? = null,
) {
    val hasEpisodeRange get() = kind == ScreenKind.Collection && season != null && episode != null &&
        lastEpisode != null && lastEpisode > episode
}

internal data class ScreenTitle(
    val original: String,
    val title: String,
    val year: Int?,
    val part: ScreenPart?,
    val confident: Boolean,
    val height: Int?,
    val codec: String?,
    val releaseGroup: String?,
)

private const val NUMBER = "[0-9]{1,3}"
private const val EAST_NUMBER = "[0-9零〇一二两兩三四五六七八九十百]{1,4}"
private const val DELIMITER = """[\s\[\](){}_-]"""
private const val YEAR = "(?:18|19|20|21)[0-9]{2}"
internal val mediaExtension = Regex("""(?i)\.(?:mp4|mkv|avi|mov|webm|wmv|m4v|ts|rmvb|flv|mpeg|mpg|m2ts)$""")
private val filenameDot = Regex("""(?<!\d)\.|\.(?!\d\b)|(?<=\d{3})\.""")
private val leadingGroup = Regex("""^\s*\[([^\[\]]{1,80})]\s*(?=\S)""")
private val releaseSuffix = Regex("""(?i)\s*-\s*([a-z][a-z0-9_-]{1,24})$""")
private val heightTag = Regex("""(?i)(?:^|$DELIMITER)(4320|2160|1440|1080|720|576|540|480|360)[pi](?=$DELIMITER|$)""")
private val codecTag = Regex("""(?i)(?:^|$DELIMITER)([xh][ ._-]?26[456]|HEVC|AVC|VVC|AV1|VP[89]|MPEG[ ._-]?2)(?=$DELIMITER|$)""")
private val sourceTag = Regex("""(?i)(?:^|$DELIMITER)(?:WEB[ -]?(?:DL|RIP)|Blu[ -]?Ray|BDRIP|HDTV|DVDRIP|REMUX|UHD|[248]K|10BIT)(?=$DELIMITER|$)""")
private val releaseYear = Regex("""(?:^|[\s(\[])($YEAR)(?=[\s)\]]|$)""")
private val yearBrackets = Regex("""\(\s*($YEAR)\s*\)|\[\s*($YEAR)\s*]""")
private val filmReleaseSuffix = Regex("""(?i)\s*\[(?:IA|DCPRIP|YTS|NF|BD|WEB[- ]?DL|BLU[- ]?RAY|REMUX)(?=[\s\]])[^\[\]]*]\s*""")
private val filmPartSuffix = Regex("""(?i)\s+[-–]\s*(?:pt\.?|part)\s*([1-9][0-9]?)$""")
private val filmEditionSuffix = Regex("""(\(\s*$YEAR\s*\)|\[\s*$YEAR\s*])\s*\[([^\[\]]+)]$""")
private val editionTitleSeparator = Regex("""\s+\+\s+""")
private val fullSeason = Regex("""(?i)(?<![\p{L}\d])S($NUMBER)\s*E($NUMBER)(?:\s*(?:E|[-–]\s*E?)\s*($NUMBER))?(?![\p{L}\d])""")
private val namedSeason = Regex("""(?i)\b(?:season|saison|temporada)\s*($NUMBER)\s*(?:[-–]\s*)?(?:episode|épisode|episodio|ep\.?|e)\s*($NUMBER)(?![\p{L}\d])""")
private val crossSeason = Regex("""(?i)\b($NUMBER)\s*x\s*($NUMBER)(?:\s*[-–]\s*($NUMBER))?(?![\p{L}\d])""")
private val eastSeason = Regex("""第?\s*($EAST_NUMBER)\s*(?:季|期|シーズン)\s*[-– ]*第?\s*($EAST_NUMBER)\s*(?:集|話|话|回)""")
private val eastEpisode = Regex("""第\s*($EAST_NUMBER)\s*(?:集|話|话|回)""")
private val seasonOnly = Regex("""(?i)\b(?:S|Season\s+|Saison\s+|Temporada\s+)($NUMBER)\b|第?\s*($EAST_NUMBER)\s*(?:季|期)""")
private val special = Regex("""(?i)\b(SP(?:ecial)?|OVA|OAD)(?:\s*($NUMBER))?\b|(?:特别篇|特別篇|特別編|番外(?:篇)?)(?:\s*($EAST_NUMBER))?""")
private val collection = Regex("""(?i)(?:\b(?:complete(?:\s+series)?|batch|collection|全集)\b|全集|合集|全\s*$EAST_NUMBER\s*(?:集|話|话))""")
private val openEpisode = Regex("""(?i)\b(?:episode|épisode|episodio|folge|EP?|cap[ií]tulo)\s*[ ._-]*($NUMBER)(?:\s*[-–]\s*($NUMBER))?(?![\p{L}\d])""")
private val dashedEpisode = Regex("""(?:\s+[-–]\s*|\[)($NUMBER)(?:\s*[-–]\s*($NUMBER))?(?:v[2-9])?(?=\s|]|$)""", RegexOption.IGNORE_CASE)
private val releaseGroupTag = Regex("""(?i)^(?:$YEAR|\d+|(?:\d+[pi]|AV1|HEVC|[xh]26[456]|WEB[- ]?DL|BluRay|[248]K)(?:\b.*)?)$""")
private val adjoiningFraction = Regex("""(?<=\p{Nd})[¼-¾⅐-⅞]""")
private val fractionTitle = Regex("""\d+(?: \d+)?[/⁄]\d+""")

internal fun normalizeScreenText(value: String): String = Normalizer.normalize(
    adjoiningFraction.replace(value) { " ${it.value}" }, Normalizer.Form.NFKC,
)

internal fun isFractionTitle(value: String): Boolean = fractionTitle.matches(value)

internal fun ScreenTitle.filmEditionTitle(): ScreenTitle? {
    if (part?.kind != ScreenKind.Film || year == null) return null
    val stem = normalizeScreenText(original).replace(mediaExtension, "").trimEnd()
    val suffix = filmEditionSuffix.find(stem) ?: return null
    val titles = suffix.groupValues[2].split(editionTitleSeparator)
    if (titles.size < 2) return null
    val yearEnd = checkNotNull(suffix.groups[1]).range.last + 1
    val main = parseScreenTitle(stem.take(yearEnd))
    if (main.part?.kind != ScreenKind.Film || !main.confident || main.year != year) return null
    // A multi-title edition can repeat the main film under its shorter title.
    val key = screenTitleKey(main.title)
    val namesMainFilm = titles.map(::screenTitleKey).any { title ->
        title == key || (' ' in title && key.endsWith(" $title"))
    }
    return copy(title = main.title, part = main.part, confident = true).takeIf { namesMainFilm }
}

internal fun parseScreenTitle(fileName: String): ScreenTitle {
    val stem = normalizeScreenText(fileName)
        .replace(mediaExtension, "").replace(filenameDot, " ").replace('_', ' ').trim()
    val partSuffix = filmPartSuffix.find(stem)?.takeIf { yearBrackets.containsMatchIn(stem.take(it.range.first)) }
    val titleStem = partSuffix?.let { stem.take(it.range.first) } ?: stem
    val prefix = leadingGroup.find(titleStem)?.takeIf { !releaseGroupTag.matches(it.groupValues[1]) }
    val body = if (prefix == null) titleStem else titleStem.substring(prefix.range.last + 1)
    val height = heightTag.find(body)?.groupValues?.get(1)?.toInt()
    val codec = codecTag.find(body)?.groupValues?.get(1)?.uppercase(Locale.ROOT)
        ?.filter(Char::isLetterOrDigit)?.let {
            when (it) {
                "X264", "H264", "AVC" -> "H.264"
                "X265", "H265", "HEVC" -> "HEVC"
                "X266", "H266", "VVC" -> "VVC"
                "MPEG2" -> "MPEG-2"
                else -> it
            }
        }
    val technicalStart = listOfNotNull(heightTag.find(body), codecTag.find(body), sourceTag.find(body))
        .minOfOrNull { it.range.first }
    val suffix = if (technicalStart != null) releaseSuffix.find(body)?.groupValues?.get(1)
        ?.takeUnless { releaseGroupTag.matches(it) } else null
    val exact = fullSeason.find(body) ?: namedSeason.find(body) ?: crossSeason.find(body) ?: eastSeason.find(body)
    val extra = special.find(body)
    val pack = collection.find(body)
    val open = eastEpisode.find(body) ?: openEpisode.find(body) ?: dashedEpisode.find(body)
    val season = seasonOnly.find(body)
    val marker = listOfNotNull(exact, extra, pack, open, season).minByOrNull { it.range.first }
    var before = body.take(listOfNotNull(marker?.range?.first, technicalStart).minOrNull() ?: body.length)
    val yearMatch = yearBrackets.findAll(before).lastOrNull() ?: releaseYear.findAll(before).lastOrNull()
        ?.takeIf { it.range.last >= before.trimEnd().lastIndex - 1 && it.range.first > 0 }
    val year = yearMatch?.groupValues?.drop(1)?.firstOrNull(String::isNotBlank)?.toIntOrNull()
    if (yearMatch != null) {
        val suffixAfterYear = body.substring(yearMatch.range.last + 1)
        before = if (yearBrackets.matches(yearMatch.value) && filmReleaseSuffix.matches(suffixAfterYear)) {
            before.take(yearMatch.range.first)
        } else before.removeRange(yearMatch.range)
    }
    val title = before.trim(' ', '-', '–', '[', ']', '(', ')').ifEmpty { stem }
    val part = when {
        pack != null -> ScreenPart(ScreenKind.Collection, exact?.number(1) ?: season?.firstNumber(), exact?.number(2), exact?.number(3))
        exact != null -> {
            val seasonNo = exact.number(1)
            val episode = exact.number(2)
            val end = exact.number(3)
            when {
                end != null -> ScreenPart(ScreenKind.Collection, seasonNo, episode, end)
                seasonNo == 0 -> ScreenPart(ScreenKind.Special, season = 0, episode = episode)
                else -> ScreenPart(ScreenKind.Episode, seasonNo, episode)
            }
        }
        extra != null -> ScreenPart(
            when (extra.groupValues[1].uppercase(Locale.ROOT)) {
                "OVA" -> ScreenKind.Ova
                "OAD" -> ScreenKind.Oad
                else -> ScreenKind.Special
            }, episode = extra.number(2) ?: extra.number(3),
        )
        open != null -> ScreenPart(if (open.number(2) == null) ScreenKind.Episode else ScreenKind.Collection,
            episode = open.number(1), lastEpisode = open.number(2))
        season != null -> ScreenPart(ScreenKind.Collection, season.firstNumber())
        year != null -> ScreenPart(ScreenKind.Film, episode = partSuffix?.number(1))
        else -> null
    }
    val confident = before.any(Char::isLetterOrDigit) && when (part?.kind) {
        ScreenKind.Film -> before.any(Char::isLetter) || (yearBrackets.matches(yearMatch?.value.orEmpty()) && isFractionTitle(title))
        ScreenKind.Episode -> exact != null && part.episode != null
        ScreenKind.Special, ScreenKind.Ova, ScreenKind.Oad -> part.episode != null
        ScreenKind.Collection -> exact != null && part.hasEpisodeRange
        null -> false
    }
    return ScreenTitle(fileName, title, year, part, confident, height, codec, prefix?.groupValues?.get(1) ?: suffix)
}

private fun MatchResult.number(index: Int): Int? = if (index < groups.size) groups[index]?.value?.screenNumber() else null

private fun MatchResult.firstNumber(): Int? = number(1) ?: number(2)

internal fun String.screenNumber(): Int? {
    toIntOrNull()?.let { return it }
    var sum = 0
    var digit: Int? = null
    for (letter in this) {
        when (letter) {
            '十', '百' -> {
                sum += (digit ?: 1) * if (letter == '十') 10 else 100
                digit = null
            }
            else -> {
                val parsed = "零一二三四五六七八九".indexOf(letter)
                digit = when {
                    parsed >= 0 -> parsed
                    letter == '〇' -> 0
                    letter == '两' || letter == '兩' -> 2
                    else -> return null
                }
            }
        }
    }
    return sum + (digit ?: 0)
}

internal fun screenTitleKey(value: String): String = normalizeScreenText(value)
    .lowercase(Locale.ROOT).replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()
