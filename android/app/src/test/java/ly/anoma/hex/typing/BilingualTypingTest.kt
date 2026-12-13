package ly.anoma.hex.typing

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BilingualTypingTest {
    private val esModel by lazy { TypingModel.file(File("src/main/assets/typing/es.hextm"), "es") }
    private val enModel by lazy { TypingModel.file(File("src/main/assets/typing/en.hextm"), "en") }
    private val esDecoder by lazy { SpatialDecoder(esModel) }
    private val enDecoder by lazy { SpatialDecoder(enModel) }

    // Realistic Spanish QWERTY key grid (with ñ on row 2).
    private val spanishCenters: Map<Char, KeyPoint> by lazy {
        val rows = listOf(
            listOf('q', 'w', 'e', 'r', 't', 'y', 'u', 'i', 'o', 'p'),
            listOf('a', 's', 'd', 'f', 'g', 'h', 'j', 'k', 'l', 'ñ'),
            listOf('z', 'x', 'c', 'v', 'b', 'n', 'm'),
        )
        val map = LinkedHashMap<Char, KeyPoint>()
        val pitchX = 40.0
        val pitchY = 54.0
        for ((r, row) in rows.withIndex()) {
            val offset = if (r == 2) 1.5 * pitchX else 0.0
            for ((c, ch) in row.withIndex()) {
                map[ch] = KeyPoint(offset + (c + 0.5) * pitchX, (r + 0.5) * pitchY)
            }
        }
        map
    }
    private val spanishGrid: KeyGrid by lazy { KeyGrid(spanishCenters, 40.0, 54.0) }

    private fun tapPair(text: String, before: String = ""): Pair<TypingWord, TypingWord> {
        val es = TypingWord(esDecoder, spatial = true).apply { reset(before) }
        val en = TypingWord(enDecoder, spatial = true).apply { reset(before) }
        for (ch in text) {
            val center = spanishCenters[ch.lowercaseChar()]
            if (center != null) {
                es.letter(ch.toString(), center.x, center.y, spanishGrid)
                en.letter(ch.toString(), center.x, center.y, spanishGrid)
            } else {
                es.explicit(ch.toString())
                en.explicit(ch.toString())
            }
        }
        return es to en
    }

    @Test
    fun languageLeanDetectsEnglishAndSpanishClauses() {
        assertEquals(BilingualTyping.Lean.Partner, BilingualTyping.languageLean("I want to check the ", esModel, enModel))
        assertEquals(BilingualTyping.Lean.Primary, BilingualTyping.languageLean("Hola quiero probar el ", esModel, enModel))
        assertEquals(BilingualTyping.Lean.Neutral, BilingualTyping.languageLean("", esModel, enModel))
        // Sentence boundary resets lean from a previous Spanish sentence.
        assertEquals(BilingualTyping.Lean.Partner, BilingualTyping.languageLean("Hola buenas tardes. This keyboard is ", esModel, enModel))
    }

    @Test
    fun englishWordsAreNotCorruptedOnSpanishLayout() {
        for (word in listOf("the", "keyboard", "hello", "because", "prompting", "actually")) {
            val (es, en) = tapPair(word, before = "I think ")
            val fix = BilingualTyping.chooseReplacement(es, en, "I think ") { _, _, _ -> false }
            assertNull("Expected '$word' to stay intact, got $fix", fix)
        }
    }

    @Test
    fun spanishWordsStayIntactAndRestoreAccents() {
        for (word in listOf("hola", "gracias", "porque", "estoy")) {
            val (es, en) = tapPair(word, before = "Creo que ")
            val fix = BilingualTyping.chooseReplacement(es, en, "Creo que ") { _, _, _ -> false }
            assertNull("Expected '$word' to stay intact, got $fix", fix)
        }
        val (es, en) = tapPair("manana", before = "Nos vemos ")
        val fix = BilingualTyping.chooseReplacement(es, en, "Nos vemos ") { _, _, _ -> false }
        assertEquals("es" to "mañana", fix)
    }

    @Test
    fun englishTyposAndContractionsAutocorrectOnSpanishLayout() {
        val (es1, en1) = tapPair("dont", before = "I ")
        assertEquals("en" to "don't", BilingualTyping.chooseReplacement(es1, en1, "I ") { _, _, _ -> false })

        val (es2, en2) = tapPair("teh", before = "Check ")
        assertEquals("en" to "the", BilingualTyping.chooseReplacement(es2, en2, "Check ") { _, _, _ -> false })

        val (es3, en3) = tapPair("keyboadr", before = "This ")
        assertEquals("en" to "keyboard", BilingualTyping.chooseReplacement(es3, en3, "This ") { _, _, _ -> false })
    }

    @Test
    fun predictionsFollowClauseLanguage() {
        val es = TypingWord(esDecoder, spatial = true)
        val en = TypingWord(enDecoder, spatial = true)

        val enPreds = BilingualTyping.mergePredictions(es, en, "I want to ", capitalize = false)
        assertTrue("Expected English next words, got $enPreds", enPreds.any { enModel.index(it.lowercase()) >= 0 })

        val esPreds = BilingualTyping.mergePredictions(es, en, "Hola quiero ", capitalize = false)
        assertTrue("Expected Spanish next words, got $esPreds", esPreds.any { esModel.index(it.lowercase()) >= 0 })
    }

    @Test
    fun bilingualSwipeReadsBothEnglishAndSpanishWords() {
        val esReader = SwipeReader(esDecoder).also { it.prepare(false) }
        val enReader = SwipeReader(enDecoder).also { it.prepare(false) }

        fun swipe(word: String): Triple<DoubleArray, DoubleArray, Int> {
            val pts = word.map { ch -> spanishCenters.getValue(ch) }
            val xs = DoubleArray(pts.size * 3)
            val ys = DoubleArray(pts.size * 3)
            var k = 0
            for (i in pts.indices) {
                val p = pts[i]
                val next = pts.getOrNull(i + 1) ?: p
                for (step in 0..2) {
                    val t = step / 3.0
                    xs[k] = p.x + (next.x - p.x) * t
                    ys[k] = p.y + (next.y - p.y) * t
                    k++
                }
            }
            return Triple(xs, ys, k)
        }

        val (ex, ey, enCount) = swipe("keyboard")
        val enReadings = BilingualTyping.decodeSwipe(esReader, enReader, BilingualTyping.Lean.Partner, ex, ey, null, enCount, spanishGrid, "the", 4)
        assertEquals("keyboard", enReadings.firstOrNull())

        val (sx, sy, esCount) = swipe("gracias")
        val esReadings = BilingualTyping.decodeSwipe(esReader, enReader, BilingualTyping.Lean.Primary, sx, sy, null, esCount, spanishGrid, "muchas", 4)
        assertEquals("gracias", esReadings.firstOrNull())
    }
}
