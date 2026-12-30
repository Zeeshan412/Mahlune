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

/** How the source wrote the lyrics, best first: all are read in Roman letters, and only [Hindi] (or Punjabi) script converts to them. */
enum class LyricScript { AsSung, Hindi, Urdu }

private fun scriptOf(text: String): LyricScript {
    val letters = text.count { it.isLetter() }
    return when {
        text.count(::isHindiOrPunjabi) * 4 > letters -> LyricScript.Hindi
        text.any { it in URDU_LETTERS } && text.count { it in '\u0600'..'\u06FF' } * 2 > letters -> LyricScript.Urdu
        else -> LyricScript.AsSung
    }
}

/** Letters Arabic and Persian do not have: their lyrics are left alone. */
private const val URDU_LETTERS = "ٹڈڑںےہھ"

/** The line in Roman letters; its word times stay only when the words still add up to it. */
private fun LyricLine.inRoman(): LyricLine {
    if (text.none(::isHindiOrPunjabi)) return this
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

/** The words of [text], in order. */
private fun words(text: String): Set<String> = text.lowercase().split(NotLetters).filterTo(LinkedHashSet()) { it.isNotEmpty() }

/** Between the names in "Shae Gill, Ali Sethi" and "A & B feat. C". */
private val BetweenNames = Regex("""(?i)[,&•·/;+]|\s(?:x|feat\.?|ft\.?|featuring|and|with|vs\.?)\s""")

/** What a channel that uploads other people's songs is called: its name says nothing about who sings. */
private val LabelWords = setOf(
    "records", "recordz", "music", "series", "studio", "studios", "label", "films", "movies", "entertainment", "company", "productions",
    "production", "media", "official", "channel", "tv", "lyrics", "lyrical", "songs", "audio", "tips", "saregama", "yrf", "shemaroo",
)
private val NotInName = setOf("feat", "ft", "featuring", "from", "with")

/** Words as people spell them differently: "kahaan" and "kahan" are one. */
private fun spelled(text: String): Set<String> =
    words(text).mapTo(LinkedHashSet()) { it.replace("aa", "a").replace("ee", "i").replace("oo", "u").replace('ā', 'a') }

private fun Set<String>.partIn(other: Set<String>): Float = if (isEmpty()) 0f else count { it in other } / size.toFloat()

private fun partsOf(title: String): List<Set<String>> =
    cleanSongTitle(title).split(Regex("\\s[-–—:]\\s")).map(::spelled).filter { it.isNotEmpty() }

/** A LRCLIB row's singers, and whether it is the song a video's title names. */
private class SongMatch(title: String, artist: String?) {
    private val known = spelled("$title ${artist.orEmpty()}")
    private val joined = "$title ${artist.orEmpty()}".lowercase().replace(NotLetters, "")
    private val parts = partsOf(title)

    /** The channel is a label or unknown, so a singer the title does not name is no contradiction. */
    val singerUnknown = artist.isNullOrBlank() || words(artist).any { it in LabelWords }

    fun singers(row: JsonObject): Set<Set<String>> =
        row.text("artistName").orEmpty().split(BetweenNames).map(::spelled).filterTo(HashSet()) { it.isNotEmpty() }

    fun sungBy(row: JsonObject): Boolean {
        val track = spelled(row.text("trackName").orEmpty())
        return row.text("artistName").orEmpty().split(BetweenNames).any { name ->
            val its = spelled(name)
            val squeezed = name.lowercase().replace(NotLetters, "")
            // Some rows repeat the song's name as its artist.
            its.isNotEmpty() && its != track && (known.containsAll(its) || squeezed.length >= 6 && squeezed in joined)
        }
    }

    /** All the words of the row's name are the video's, and it names the song in full, not a shorter one ("Tum Ho", "Tum Hi Ho"). */
    fun sameName(row: JsonObject): Boolean {
        val by = singers(row).flatten().toSet()
        val rowParts = partsOf(row.text("trackName").orEmpty())
        // "Abdul Hannan & Rovalio - Iraaday" names its singers first.
        val full = rowParts.filter { part -> part.none { it in by } }.ifEmpty { rowParts }.flatten().toSet() - NotInName
        val track = (full - by).ifEmpty { full }
        if (track.partIn(known) < 0.75f) return false
        val names = parts.map { it - by }.filter { it.isNotEmpty() }.ifEmpty { parts }
        return names.any { it.partIn(track) >= 0.75f } ||
            // Labels put the film right after the song: "Tum Hi Ho Aashiqui 2".
            track.size >= 2 && known.containsAll(track) && (sungBy(row) || parts.any { it.take(track.size).toSet() == track })
    }

    fun nameLength(row: JsonObject): Int = spelled(cleanSongTitle(row.text("trackName").orEmpty())).size
}

/**
 * The best of LRCLIB's [results] for a song, or null when none is surely it: another song often has the same name, so the
 * singer must be the one the video or its channel names. Times are used only from a recording of the same length: a video
 * with an intro would run ahead of them, so it gets the words alone.
 */
internal fun pickLyrics(results: List<JsonObject>, title: String, artist: String?, durationMs: Long?): SongLyrics? {
    class Match(val row: JsonObject, val offMs: Long, val words: Boolean, val script: LyricScript)

    val song = SongMatch(title, artist)
    val named = results.filter(song::sameName).map { row ->
        val seconds = row["duration"]?.jsonPrimitive?.doubleOrNull
        val off = if (seconds == null || durationMs == null) Long.MAX_VALUE else abs((seconds * 1000).toLong() - durationMs)
        Match(row, off, row["hasWordSync"]?.jsonPrimitive?.booleanOrNull == true, scriptOf(row.text("syncedLyrics") ?: row.text("plainLyrics").orEmpty()))
    }
    val matches = named.filter { song.sungBy(it.row) }.ifEmpty {
        // Nobody is named: only a recording of the same length counts, and only when most of those agree on the singer.
        val close = named.filter { it.offMs <= SAME_RECORDING_MS / 2 && (song.singerUnknown || song.nameLength(it.row) >= 3) }
        val singers = close.map { song.singers(it.row) }
        val agreeing = singers.map { one -> close.filterIndexed { i, _ -> singers[i].any { it in one } } }.maxByOrNull { it.size }.orEmpty()
        if (agreeing.size * 2 > close.size) agreeing else emptyList()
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
