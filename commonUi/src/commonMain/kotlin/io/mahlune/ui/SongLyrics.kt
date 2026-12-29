package io.mahlune.ui

import kmphttp.HttpStatusException
import kmphttp.KmpHttpClient
import kmphttp.RequestBuilder
import kmphttp.toHttpUrl
import kmphttp.utf8String
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import okio.use
import kotlin.math.abs

/** One word of a line, from character [start] of its text, sung at [atMs]. */
data class LyricWord(val start: Int, val atMs: Long)

/** A line sung from [startMs] to [endMs]; empty [text] is a stretch without singing. */
data class LyricLine(val text: String, val startMs: Long, val endMs: Long, val words: List<LyricWord> = emptyList())

/** A song's lyrics; when not [timed] the lines carry no usable times. */
data class SongLyrics(val lines: List<LyricLine>, val timed: Boolean, val script: LyricScript = LyricScript.AsSung)

/** How the source wrote the lyrics, best first: Hindi and Urdu are read in Roman letters, and only Hindi script converts to them. */
enum class LyricScript { AsSung, Hindi, Urdu }

private fun scriptOf(text: String): LyricScript {
    val letters = text.count { it.isLetter() }
    return when {
        text.count(::isDevanagari) * 2 > letters -> LyricScript.Hindi
        text.any { it in URDU_LETTERS } && text.count { it in '\u0600'..'\u06FF' } * 2 > letters -> LyricScript.Urdu
        else -> LyricScript.AsSung
    }
}

/** Letters Arabic and Persian do not have: their lyrics are left alone. */
private const val URDU_LETTERS = "ٹڈڑںےہھ"

/** The line in Roman letters; its word times stay only when the words still add up to it. */
private fun LyricLine.inRoman(): LyricLine {
    if (text.none(::isDevanagari)) return this
    val roman = romanHindiLine(text)
    if (words.isEmpty()) return copy(text = roman)
    var at = 0
    val parts = words.mapIndexed { i, word -> romanHindi(text.substring(word.start, words.getOrNull(i + 1)?.start ?: text.length)) }
    val timed = words.mapIndexed { i, word -> LyricWord(at, word.atMs).also { at += parts[i].length } }
    return copy(text = roman, words = if (parts.joinToString("").equals(roman, ignoreCase = true)) timed else emptyList())
}

/** Finds a song's lyrics; null when there are none, throws when it could not look. */
fun interface LyricsSource {
    suspend fun find(title: String, artist: String?, durationMs: Long?): SongLyrics?
}

/** Lyrics from LRCLIB (lrclib.net), a free public library. Only the song's title and artist are sent. */
class LrclibLyrics(private val client: KmpHttpClient) : LyricsSource {
    private val found = LinkedHashMap<String, SongLyrics>()

    override suspend fun find(title: String, artist: String?, durationMs: Long?): SongLyrics? {
        val key = "$title\n$artist\n$durationMs"
        found[key]?.let { return it }
        val song = cleanSongTitle(title)
        val by = artist?.let(::cleanArtist).orEmpty()
        // A video's title often names the artist itself, its channel then being a label or a fan.
        val searches = if (" - " in song) listOf(song, "$song $by") else listOf("$song $by", song)
        var untimed: SongLyrics? = null
        var converted: SongLyrics? = null
        for (query in searches.map { it.trim() }.distinct()) {
            val lyrics = pickLyrics(search(query), title, artist, durationMs) ?: continue
            if (lyrics.timed && lyrics.script == LyricScript.AsSung) return lyrics.also { keep(key, it) }
            // The other search may have a person's spelling of what is in Hindi or Urdu script here.
            val best = converted
            if (lyrics.timed && (best == null || lyrics.script < best.script)) converted = lyrics
            if (untimed == null) untimed = lyrics
        }
        return (converted ?: untimed)?.also { keep(key, it) }
    }

    private fun keep(key: String, lyrics: SongLyrics) {
        found[key] = lyrics
        if (found.size > KEPT) found.remove(found.keys.first())
    }

    private suspend fun search(query: String): List<JsonObject> = withContext(Dispatchers.IO) {
        val url = "https://lrclib.net/api/search".toHttpUrl().newBuilder().addQueryParameter("q", query).build()
        client.execute(RequestBuilder().url(url).header("User-Agent", USER_AGENT).get().build()).use { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code)
            (Json.parseToJsonElement(response.body.utf8String()) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        }
    }

    private companion object {
        const val KEPT = 30
        const val USER_AGENT = "Mahlune (https://github.com/Zeeshan412/Mahlune)"
    }
}

private val Brackets = Regex("""[(\[【][^)\]】]*[)\]】]""")
private val VideoWords = Regex(
    """(?i)\b(official|music|lyrics?|lyrical|full|4k|hd|hq)?\s*\b(video|audio|visuali[sz]er|lyrics?|mv)\b""",
)
private val NotLetters = Regex("""[^\p{L}\p{N}]+""")

/** [title] without what a video adds to a song's name: "(Official Video)", "| Label | 2024". */
internal fun cleanSongTitle(title: String): String =
    title.replace(Brackets, " ").substringBefore('|').replace(VideoWords, " ").replace(Regex("\\s+"), " ").trim(' ', '-', '–', '—')
        .ifEmpty { title }

private fun cleanArtist(artist: String): String =
    artist.substringBefore(" · ").substringBefore(" • ").removeSuffix(" - Topic").removeSuffix("VEVO").trim()

private fun words(text: String): Set<String> = text.lowercase().split(NotLetters).filterTo(HashSet()) { it.isNotEmpty() }

/**
 * The best of LRCLIB's [results] for a song, or null when none is surely it. Times are used only from a recording of the
 * same length: a video with an intro would run ahead of them, so it gets the words alone.
 */
internal fun pickLyrics(results: List<JsonObject>, title: String, artist: String?, durationMs: Long?): SongLyrics? {
    val wanted = words("$title ${artist.orEmpty()}")
    class Match(val row: JsonObject, val offMs: Long, val words: Boolean, val script: LyricScript)

    val matches = results.mapNotNull { row ->
        val track = words(cleanSongTitle(row.text("trackName").orEmpty()))
        val by = words(row.text("artistName").orEmpty()).filter { it.length > 2 }
        if (track.isEmpty() || track.count { it in wanted } < track.size * 0.6f) return@mapNotNull null
        val seconds = row["duration"]?.jsonPrimitive?.doubleOrNull
        val off = if (seconds == null || durationMs == null) Long.MAX_VALUE else abs((seconds * 1000).toLong() - durationMs)
        if (by.none { it in wanted } && off > SAME_RECORDING_MS / 2) return@mapNotNull null
        Match(row, off, row["hasWordSync"]?.jsonPrimitive?.booleanOrNull == true, scriptOf(row.text("syncedLyrics") ?: row.text("plainLyrics").orEmpty()))
    }
    matches.filter { it.offMs <= SAME_RECORDING_MS }
        .sortedWith(compareBy<Match> { it.script }.thenByDescending { it.words }.thenBy { it.offMs })
        .forEach { match ->
            val lines = match.row.text("lyricsfile")?.let(::parseLyricsFile).orEmpty()
                .ifEmpty { match.row.text("syncedLyrics")?.let(::parseLrc).orEmpty() }
            if (lines.isNotEmpty()) return SongLyrics(withBreaks(lines.map { it.inRoman() }), timed = true, script = match.script)
        }
    val plain = matches.sortedWith(compareBy<Match> { it.script }.thenBy { it.offMs })
        .firstOrNull { !it.row.text("plainLyrics").isNullOrBlank() } ?: return null
    val text = plain.row.text("plainLyrics").orEmpty().trim()
    return SongLyrics(text.lines().map { LyricLine(it.trim(), 0, 0).inRoman() }, timed = false, script = plain.script)
}

private const val SAME_RECORDING_MS = 4_000L

/** A break shorter than this shows nothing. */
private const val BREAK_MS = 5_000L

private fun JsonObject.text(key: String): String? = this[key]?.let { it as? kotlinx.serialization.json.JsonPrimitive }?.contentOrNull

private val LrcTime = Regex("""\[(\d+):(\d{1,2})(?:[.:](\d{1,3}))?]""")

/** `[mm:ss.xx]line` lyrics; a line may carry several times. Each ends where the next begins. */
internal fun parseLrc(lrc: String): List<LyricLine> {
    val starts = lrc.lines().flatMap { raw ->
        val times = LrcTime.findAll(raw).toList()
        val text = raw.replace(LrcTime, "").trim()
        times.map { (it.groupValues[1].toLong() * 60 + it.groupValues[2].toLong()) * 1000 + it.groupValues[3].padEnd(3, '0').toLong() to text }
    }.sortedBy { it.first }
    return starts.mapIndexed { i, (at, text) -> LyricLine(text, at, starts.getOrNull(i + 1)?.first ?: (at + 10_000)) }
}

/** LRCLIB's own format: YAML with a time for every line and, for some songs, every word. Empty when not understood. */
internal fun parseLyricsFile(file: String): List<LyricLine> {
    class Row(var text: String = "", var start: Long = -1, var end: Long = -1, val words: MutableList<Pair<String, Long>> = mutableListOf())

    val rows = mutableListOf<Row>()
    var inLines = false
    var word: String? = null
    for (raw in file.lineSequence()) {
        if (!inLines) {
            inLines = raw.trimEnd() == "lines:"
            continue
        }
        if (raw.isNotEmpty() && raw[0] != ' ' && raw[0] != '-') break
        val row = rows.lastOrNull()
        when {
            raw.startsWith("- text:") -> {
                rows += Row(yamlText(raw.substringAfter(':')))
                word = null
            }
            row == null -> Unit
            raw.startsWith("  - text:") -> word = yamlText(raw.substringAfter(':'))
            raw.startsWith("    start_ms:") -> word?.let { row.words += it to (raw.millis() ?: return emptyList()) }
            raw.startsWith("  start_ms:") -> row.start = raw.millis() ?: return emptyList()
            raw.startsWith("  end_ms:") -> row.end = raw.millis() ?: return emptyList()
        }
    }
    if (rows.any { it.start < 0 }) return emptyList()
    return rows.mapIndexed { i, row ->
        val next = rows.getOrNull(i + 1)?.start
        val end = if (row.end > row.start) row.end else next ?: (row.start + 10_000)
        var at = 0
        val words = row.words.map { (text, time) -> LyricWord(at, time).also { at += text.length } }
        // Words that do not add up to the line cannot be placed in it.
        val whole = row.words.joinToString("") { it.first }.trimEnd() == row.text.trimEnd()
        LyricLine(row.text.trimEnd(), row.start, end, if (whole) words else emptyList())
    }.sortedBy { it.startMs }
}

private fun String.millis(): Long? = substringAfter(':').trim().toLongOrNull()

private fun yamlText(raw: String): String {
    val text = raw.trim()
    return when {
        text.length >= 2 && text.startsWith('\'') && text.endsWith('\'') -> text.substring(1, text.length - 1).replace("''", "'")
        text.length >= 2 && text.startsWith('"') && text.endsWith('"') ->
            runCatching { Json.parseToJsonElement(text).jsonPrimitive.content }.getOrDefault(text.trim('"'))
        else -> text
    }
}

/** Long stretches without singing become empty lines of their own; the source's other empty lines go. */
private fun withBreaks(lines: List<LyricLine>): List<LyricLine> = buildList {
    var quietFrom = 0L
    for (line in lines) {
        if (line.text.isBlank()) continue
        if (line.startMs - quietFrom >= BREAK_MS) add(LyricLine("", quietFrom, line.startMs))
        add(line)
        quietFrom = line.endMs
    }
}

/** The line being sung at [positionMs]: the last one begun; -1 before the first. */
internal fun List<LyricLine>.lineAt(positionMs: Long): Int = indexOfLast { it.startMs <= positionMs }

/** How far into the line's text the singing is at [positionMs], in characters. */
internal fun LyricLine.sungChars(positionMs: Long): Float {
    if (words.isEmpty()) return if (positionMs >= startMs) text.length.toFloat() else 0f
    val at = words.indexOfLast { it.atMs <= positionMs }
    if (at < 0) return 0f
    val word = words[at]
    val next = words.getOrNull(at + 1)
    val until = next?.atMs ?: endMs
    val chars = (next?.start ?: text.length) - word.start
    val part = if (until > word.atMs) ((positionMs - word.atMs).toFloat() / (until - word.atMs)).coerceIn(0f, 1f) else 1f
    return word.start + chars * part
}
