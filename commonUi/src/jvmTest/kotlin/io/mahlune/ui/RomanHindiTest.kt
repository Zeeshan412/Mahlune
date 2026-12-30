package io.mahlune.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class RomanHindiTest {
    @Test
    fun spellsHindiTheWayPeopleTypeIt() {
        val lines = mapOf(
            "तुम क्या कर रहे हो" to "tum kya kar rahe ho",
            "मुझको इतना बताए कोई" to "mujhko itna bataye koi",
            "केसरिया तेरा इश्क़ है, पिया" to "kesariya tera ishq hai, piya",
            "अच्छा चलता हूँ" to "achha chalta hoon",
            "दुआओं में याद रखना" to "duaon mein yaad rakhna",
            "तुझे कितना चाहने लगे हम" to "tujhe kitna chahne lage hum",
            "समझ के भी ना समझ मैं सकूँ" to "samajh ke bhi na samajh main sakun",
            "अपना बना ले, पिया" to "apna bana le, piya",
            "ज़िंदगी मोहब्बत धड़कन" to "zindagi mohabbat dhadkan",
            "पहले कहना रह शहर" to "pehle kehna reh shahar",
            "वक़्त वादा दर्द ख़्वाब" to "waqt wada dard khwaab",
            "मैंने कुछ सौंप दिया" to "maine kuch saunp diya",
            "फ़िक्र ग़म सत्य मंत्र" to "fikr gham satya mantra",
            "नींद दूर बात आँखों" to "neend door baat aankhon",
        )
        assertEquals(lines.values.joinToString("\n"), lines.keys.joinToString("\n", transform = ::romanHindi))
    }

    @Test
    fun spellsPunjabiToo() {
        assertEquals("Mere dil naal lare ni", romanHindiLine("ਮੇਰੇ ਦਿਲ ਨਾਲ ਲਾਰੇ ਨੀ"))
        assertEquals("Lambo truck vich gedi Hollywood", romanHindiLine("Lambo truck ਵਿੱਚ ਗੇੜੀ Hollywood"))
    }

    @Test
    fun leavesOtherWordsAlone() {
        assertEquals("Baby, I love you", romanHindiLine("Baby, I love you"))
        assertEquals("OK dil 21.", romanHindi("OK दिल २१।"))
        assertEquals("(Tum) hi ho", romanHindiLine("(तुम) ही हो"))
    }
}
