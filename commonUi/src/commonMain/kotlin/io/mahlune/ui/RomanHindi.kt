package io.mahlune.ui

/** [text] with every word in Hindi or Punjabi script spelled the way people type it: "तुम क्या कर रहे हो" is "tum kya kar rahe ho". */
internal fun romanHindi(text: String): String {
    if (text.none(::isHindiOrPunjabi)) return text
    return romanDevanagari(if (text.any(::isGurmukhi)) devanagari(text) else text)
}

private fun romanDevanagari(text: String): String {
    val out = StringBuilder()
    var i = 0
    while (i < text.length) {
        if (!isDevanagari(text[i])) {
            out.append(text[i++])
            continue
        }
        val from = i
        while (i < text.length && (isDevanagari(text[i]) || text[i] == ZWJ || text[i] == ZWNJ)) i++
        out.append(romanWord(text.substring(from, i)))
    }
    return out.toString()
}

/** [romanHindi] for a line on its own, which starts with a capital. */
internal fun romanHindiLine(text: String): String {
    if (text.none(::isHindiOrPunjabi)) return text
    val roman = romanHindi(text)
    val first = roman.indexOfFirst { it.isLetter() }
    return if (first < 0) roman else roman.replaceRange(first, first + 1, roman[first].uppercase())
}

private fun isDevanagari(c: Char): Boolean = c in '\u0900'..'\u097F'

/** Punjabi's script. */
private fun isGurmukhi(c: Char): Boolean = c in '\u0A00'..'\u0A7F'

internal fun isHindiOrPunjabi(c: Char): Boolean = isDevanagari(c) || isGurmukhi(c)

/** Punjabi letters as their Hindi ones, which Unicode keeps in the same order; only the signs for a nasal and a doubled sound differ. */
private fun devanagari(text: String): String = buildString {
    var doubled = false
    for (c in text) {
        val hindi = when {
            c == TIPPI -> ANUSVARA
            isGurmukhi(c) -> c - ('\u0A00' - '\u0900')
            else -> c
        }
        if (c == ADDAK) {
            doubled = true
            continue
        }
        if (doubled && Consonants[hindi] != null) append(hindi).append(VIRAMA)
        doubled = false
        append(hindi)
    }
}

private const val TIPPI = '\u0A70'
private const val ADDAK = '\u0A71'

private const val ZWNJ = '\u200C'
private const val ZWJ = '\u200D'
private const val NUKTA = '\u093C'
private const val VIRAMA = '\u094D'
private const val ANUSVARA = '\u0902'
private const val CHANDRABINDU = '\u0901'

/** Consonants and the vowel after them; [vowel] is "" where none is said. */
private class Syllable(val onset: List<String>, var vowel: String, val inherent: Boolean, var nasal: Boolean = false)

private val Consonants = mapOf(
    'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "n", 'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "n",
    'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n", 'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
    'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m", 'य' to "y", 'र' to "r", 'ल' to "l", 'ळ' to "l", 'व' to "v",
    'श' to "sh", 'ष' to "sh", 'स' to "s", 'ह' to "h",
    // The dotted letters, each as one character.
    '\u0958' to "q", '\u0959' to "kh", '\u095A' to "gh", '\u095B' to "z", '\u095C' to "d", '\u095D' to "dh", '\u095E' to "f", '\u095F' to "y",
)
private val WithNukta = mapOf('क' to "q", 'ग' to "gh", 'ज' to "z", 'झ' to "z", 'फ' to "f")

/** Long a, i and u are told apart ("aa", "ii", "uu") until the word's shape says how each is typed. */
private val VowelSigns = mapOf(
    'ा' to "aa", 'ि' to "i", 'ी' to "ii", 'ु' to "u", 'ू' to "uu", 'ृ' to "ri", 'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au",
    'ॉ' to "o", 'ॅ' to "e", 'ॆ' to "e", 'ॊ' to "o",
)
private val Vowels = mapOf(
    'अ' to "a", 'आ' to "aa", 'इ' to "i", 'ई' to "ii", 'उ' to "u", 'ऊ' to "uu", 'ऋ' to "ri", 'ए' to "e", 'ऐ' to "ai", 'ओ' to "o",
    'औ' to "au", 'ऑ' to "o", 'ऍ' to "e",
)

/** Words typed differently from how they are spelled in Hindi. */
private val Usual = mapOf(
    "में" to "mein", "मैं" to "main", "नहीं" to "nahin", "यह" to "yeh", "वह" to "woh", "वो" to "woh", "ये" to "yeh", "न" to "na", "ना" to "na",
    "माँ" to "maa", "मां" to "maa", "क्यों" to "kyun", "क्यूँ" to "kyun", "क्यूं" to "kyun", "हूँ" to "hoon", "हूं" to "hoon", "ॐ" to "om",
    "विच्च" to "vich", "मैंने" to "maine", "कुछ" to "kuch", "यूँ" to "yun", "यूं" to "yun", "केसरिया" to "kesariya", "हम" to "hum", "तुम्हें" to "tumhein", "हमें" to "humein", "उन्हें" to "unhein", "इन्हें" to "inhein", "जिन्हें" to "jinhein",
)

private fun romanWord(word: String): String {
    Usual[word]?.let { return it }
    val out = StringBuilder()
    val syllables = mutableListOf<Syllable>()
    fun flush() {
        out.append(spell(syllables))
        syllables.clear()
    }

    var i = 0
    while (i < word.length) {
        val c = word[i]
        val nasal = c == ANUSVARA || c == CHANDRABINDU
        when {
            Vowels[c] != null -> syllables += Syllable(emptyList(), Vowels.getValue(c), inherent = false).also { i++ }
            Consonants[c] != null -> {
                val onset = mutableListOf<String>()
                var vowel: String? = null
                while (i < word.length && Consonants[word[i]] != null) {
                    var sound = Consonants.getValue(word[i])
                    val letter = word[i++]
                    if (i < word.length && word[i] == NUKTA) {
                        sound = WithNukta[letter] ?: sound
                        i++
                    }
                    onset += sound
                    if (i < word.length && word[i] == VIRAMA) {
                        i++
                        while (i < word.length && (word[i] == ZWJ || word[i] == ZWNJ)) i++
                        if (i == word.length || Consonants[word[i]] == null) vowel = ""
                    } else {
                        break
                    }
                }
                val sign = if (vowel == null && i < word.length) VowelSigns[word[i]]?.also { i++ } else null
                syllables += Syllable(onset, vowel ?: sign ?: "a", inherent = vowel == null && sign == null)
            }
            nasal -> {
                syllables.lastOrNull()?.nasal = true
                i++
            }
            else -> {
                flush()
                when (c) {
                    '।', '॥' -> out.append('.')
                    in '०'..'९' -> out.append('0' + (c - '०'))
                    'ऽ' -> out.append('\'')
                }
                i++
            }
        }
    }
    flush()
    return out.toString()
}

private fun spell(word: List<Syllable>): String {
    if (word.isEmpty()) return ""
    dropSilentVowels(word)
    val spoken = word.count { it.vowel.isNotEmpty() }
    return buildString {
        word.forEachIndexed { i, it ->
            val next = word.getOrNull(i + 1)
            val before = word.getOrNull(i - 1)
            append(onset(it, first = i == 0))
            // "gae" is typed "gaye".
            if (it.onset.isEmpty() && it.vowel == "e" && before != null && (before.vowel == "a" || before.vowel == "aa")) append('y')
            val closed = spoken == 1 && (it.nasal || next != null)
            append(
                when (it.vowel) {
                    "aa" -> if (closed || (i == 0 && it.onset.isEmpty())) "aa" else "a"
                    "ii" -> if (closed) "ee" else "i"
                    "uu" -> if (closed) "oo" else "u"
                    // "pahle" is typed "pehle", and "kah" "keh".
                    "a" -> if (next != null && next.onset == listOf("h") && next.vowel.isEmpty() && it.inherent && (i == 0 && it.onset.isNotEmpty())) "e" else "a"
                    else -> it.vowel
                },
            )
            if (it.nasal) append(if (it.vowel != "au" && next?.onset?.firstOrNull()?.first() in LABIALS) 'm' else 'n')
        }
    }
}

private val LABIALS = setOf('p', 'b', 'm')

private fun onset(syllable: Syllable, first: Boolean): String {
    val sounds = syllable.onset
    if (sounds.isEmpty()) return ""
    if (sounds == listOf("j", "n")) return "gy"
    return buildString {
        sounds.forEachIndexed { i, sound ->
            val doubled = sounds.getOrNull(i + 1)
            append(
                when {
                    // "chchh" is typed "chh", "ththa" "ttha".
                    doubled != null && sound == "ch" && (doubled == "ch" || doubled == "chh") -> if (doubled == "ch") "c" else ""
                    doubled != null && sound == doubled && sound.length == 2 -> sound.take(1)
                    sound == "v" && ((first && i == 0 && sounds.size == 1 && syllable.vowel in setOf("a", "aa", "o")) || i > 0) -> "w"
                    else -> sound
                },
            )
        }
    }
}

/** Hindi writes no sign for a vowel that is not said: the last one of a word, and one between two others. */
private fun dropSilentVowels(word: List<Syllable>) {
    val last = word.last()
    if (word.size > 1 && last.inherent && !last.nasal) {
        // "satya" and "mantra" cannot be said without it, nor "priya".
        val end = last.onset.takeLast(2)
        val hard = end.size == 2 && (end[1] == "y" || end[1] == "v" || end[1] == "r" && end[0] in setOf("t", "d"))
        val glide = last.onset == listOf("y") && word[word.size - 2].vowel in setOf("i", "ii")
        if (!hard && !glide) last.vowel = ""
    }
    for (i in word.size - 2 downTo 1) {
        val it = word[i]
        val before = word[i - 1]
        val next = word[i + 1]
        if (it.inherent && !it.nasal && it.onset.size == 1 && !before.nasal && before.vowel.isNotEmpty() &&
            next.onset.size == 1 && next.vowel.isNotEmpty()
        ) {
            it.vowel = ""
        }
    }
}
