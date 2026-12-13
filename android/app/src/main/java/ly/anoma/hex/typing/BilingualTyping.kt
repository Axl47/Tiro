package ly.anoma.hex.typing

import java.text.Normalizer
import java.util.Locale

/** Simultaneous two-language typing on one layout (e.g. Spanish keys with `ñ` + English typing model),
 * modeled on iPhone Hex's bilingual `AutocorrectEngine` (`#2164`, `#2186`). Both models stay in sync on
 * every tap; [languageLean] reads the preceding words in the current clause so neither language's
 * dictionary blocks or corrupts the other's autocorrections, predictions, or swipes. */
internal object BilingualTyping {
    enum class Lean { Primary, Partner, Neutral }

    /** Cost bonus (in nats) applied to the leaning language when both models propose competing fixes or swipes. */
    const val LEAN_BONUS = 1.5
    /** Mild tie-break bonus toward the primary layout language when the clause is neutral. */
    const val PRIMARY_TIE_BONUS = 0.35
    /** Unigram cost threshold (-ln P <= 10) for a shared word to count toward language lean (iOS #2186). */
    private const val COMMON_WORD_COST = 10.5
    private const val RARE_LOANWORD_COST = 12.5
    private const val SHARED_COST_GAP = 1.5
    private const val LEAN_THRESHOLD = 1.5
    private const val MAX_CONTEXT_WORDS = 6

    /** Which language the recent words before the cursor lean toward. Scans up to [MAX_CONTEXT_WORDS]
     * words back to the start of the current sentence/clause. */
    fun languageLean(before: String, primary: TypingModel, partner: TypingModel): Lean {
        val recent = recentClauseWords(before)
        if (recent.isEmpty()) return Lean.Neutral
        var score = 0.0
        var prevP = -1
        var prevS = -1
        for (raw in recent) {
            val w = raw.replace('\u2019', '\'').lowercase(Locale.ROOT)
            val pi = primary.index(w)
            val si = partner.index(w)
            val pKnows = pi >= 0 || primary.known(w)
            val sKnows = si >= 0 || partner.known(w)
            when {
                pKnows && !sKnows -> score += 2.0
                sKnows && !pKnows -> score -= 2.0
                pi >= 0 && si >= 0 -> {
                    val pc = primary.unigramCost(pi)
                    val sc = partner.unigramCost(si)
                    if (pc <= COMMON_WORD_COST && pc + SHARED_COST_GAP <= sc) score += 1.5
                    else if (sc <= COMMON_WORD_COST && sc + SHARED_COST_GAP <= pc) score -= 1.5
                }
            }
            if (prevP >= 0 && pi >= 0 && primary.pairCost(prevP, pi) >= 0.0) score += 0.75
            if (prevS >= 0 && si >= 0 && partner.pairCost(prevS, si) >= 0.0) score -= 0.75
            prevP = pi
            prevS = si
        }
        return when {
            score >= LEAN_THRESHOLD -> Lean.Primary
            score <= -LEAN_THRESHOLD -> Lean.Partner
            else -> Lean.Neutral
        }
    }

    /** Extract up to [MAX_CONTEXT_WORDS] words from the current sentence/clause in [before]. */
    internal fun recentClauseWords(before: String): List<String> {
        var cut = before.length
        while (cut > 0 && before[cut - 1].isWhitespace()) cut--
        val words = ArrayList<String>(MAX_CONTEXT_WORDS)
        var i = cut
        while (i > 0 && words.size < MAX_CONTEXT_WORDS) {
            val end = i
            while (i > 0 && (before[i - 1].isLetter() || before[i - 1] == '\'' || before[i - 1] == '\u2019')) i--
            if (i < end) {
                val token = before.substring(i, end).trim('\'', '\u2019')
                if (token.isNotEmpty()) words.add(token)
            }
            // Stop at sentence-ending punctuation so a previous sentence in another language doesn't stick.
            while (i > 0 && !before[i - 1].isLetter()) {
                val c = before[i - 1]
                if (c == '.' || c == '?' || c == '!' || c == '\n') { i = 0; break }
                i--
            }
        }
        words.reverse()
        return words
    }

    /** Whether [candidate] has the exact same base ASCII letters as [token] (differs only by accents,
     * ñ, apostrophes, or capitalization — e.g. "manana" -> "mañana", "dont" -> "don't", "im" -> "I'm"). */
    internal fun sameBaseLetters(token: String, candidate: String): Boolean {
        val a = foldBase(token)
        val b = foldBase(candidate)
        return a.isNotEmpty() && a == b
    }

    private fun foldBase(s: String): String {
        val nfd = Normalizer.normalize(s.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        val out = StringBuilder(nfd.length)
        for (c in nfd) {
            if (c in 'a'..'z') out.append(c)
        }
        return out.toString()
    }

    /** Pick the winning single-word autocorrection across [primary] and [partner], or null to keep
     * the word as typed. Returns `(languageCode, replacement)`. */
    fun chooseReplacement(
        primary: TypingWord,
        partner: TypingWord,
        before: String,
        blocked: (String, String, String) -> Boolean,
    ): Pair<String, String>? {
        val token = primary.token
        if (token.isEmpty()) return null
        val pLang = primary.decoder.model.language
        val sLang = partner.decoder.model.language
        val pFix = primary.replacement()?.takeUnless { blocked(pLang, token, it) }
        val sFix = partner.replacement()?.takeUnless { blocked(sLang, token, it) }
        if (pFix == null && sFix == null) return null

        val pModel = primary.decoder.model
        val sModel = partner.decoder.model
        val lower = token.replace('\u2019', '\'').lowercase(Locale.ROOT)
        val pIdx = pModel.index(lower)
        val sIdx = sModel.index(lower)
        // Google Books models contain rare foreign loanwords and typos (e.g. "dont" in Spanish):
        // treat a word as genuinely known for vetoing the other language only if it isn't rare noise
        // (or is in personal dictionary / shorthand).
        val pOwn = primary.decoder.personal?.owns(token) == true
        val sOwn = partner.decoder.personal?.owns(token) == true
        val pKnows = primary.knows(token) && (pOwn || pIdx < 0 || pModel.unigramCost(pIdx) <= RARE_LOANWORD_COST)
        val sKnows = partner.knows(token) && (sOwn || sIdx < 0 || sModel.unigramCost(sIdx) <= RARE_LOANWORD_COST)
        val lean = languageLean(before, pModel, sModel)

        // Personal dictionary words in either model are never overridden by the other language.
        if (pOwn && sFix != null && pFix == null) return null
        if (sOwn && pFix != null && sFix == null) return null

        val pKnownFix = pLang == "en" && lower in englishFixes
        val sKnownFix = sLang == "en" && lower in englishFixes

        // If the partner language cleanly knows what was typed (e.g. English "the" on a Spanish layout),
        // don't let the primary language destructively turn it into a different word ("te").
        if (sKnows && !pKnows) {
            if (sFix != null) {
                // Partner itself wants a clean fix (e.g. "i" -> "I", "im" -> "I'm", "github" -> "GitHub").
                return sLang to sFix
            }
            // Partner says token is already valid as typed. Only allow a primary fix if the clause
            // strongly leans primary AND primary's fix only adds an accent/apostrophe/case (e.g. "si" -> "sí")
            // or is an unambiguous English typo fix.
            if (lean == Lean.Primary && pFix != null && (sameBaseLetters(token, pFix) || pKnownFix)) {
                return pLang to pFix
            }
            return null
        }

        // Symmetrically, if primary cleanly knows what was typed and partner does not.
        if (pKnows && !sKnows) {
            if (pFix != null) {
                return pLang to pFix
            }
            if (sFix != null && (lean == Lean.Partner && (sameBaseLetters(token, sFix) || sKnownFix) ||
                    (lean != Lean.Primary && sKnownFix))) {
                return sLang to sFix
            }
            return null
        }

        // Both languages know the token as typed (e.g. "no", "me", "son", "a", "mas").
        if (pKnows && sKnows) {
            return when (lean) {
                Lean.Primary -> pFix?.takeIf { sameBaseLetters(token, it) }?.let { pLang to it }
                Lean.Partner -> sFix?.takeIf { sameBaseLetters(token, it) }?.let { sLang to it }
                Lean.Neutral -> pFix?.takeIf { sameBaseLetters(token, it) }?.let { pLang to it }
                    ?: sFix?.takeIf { sameBaseLetters(token, it) }?.let { sLang to it }
            }
        }

        // Neither language knows the token as typed — it's a real typo (e.g. "keyboadr", "teh", "manana").
        if (pFix != null && sFix == null) return pLang to pFix
        if (sFix != null && pFix == null) return sLang to sFix
        if (pFix == null || sFix == null) return null

        // Both models proposed a fix! Prefer an exact base-letter match (accent/contraction) if only one is.
        val pSame = sameBaseLetters(token, pFix)
        val sSame = sameBaseLetters(token, sFix)
        if (pSame && !sSame && lean != Lean.Partner) return pLang to pFix
        if (sSame && !pSame && lean != Lean.Primary) return sLang to sFix

        val pBias = when (lean) {
            Lean.Primary -> -LEAN_BONUS
            Lean.Partner -> LEAN_BONUS
            Lean.Neutral -> -PRIMARY_TIE_BONUS
        }
        val pScore = primary.candidateCost(pFix) + pBias
        val sScore = partner.candidateCost(sFix)
        return if (sScore < pScore) sLang to sFix else pLang to pFix
    }

    /** Finish a word on space or punctuation across both models, keeping single-word fixes,
     * context revisions, and missed-space joins from the winning language. */
    fun finish(
        primary: TypingWord,
        partner: TypingWord,
        before: String,
        ending: Char = ' ',
        space: KeyPoint? = null,
        grid: KeyGrid? = null,
        commit: (String) -> String = { it },
        blocked: (String, String, String) -> Boolean,
    ): Pair<String, Correction>? {
        val token = primary.token
        val pLang = primary.decoder.model.language
        val sLang = partner.decoder.model.language
        val chosen = chooseReplacement(primary, partner, before, blocked)
        val lean = languageLean(before, primary.decoder.model, partner.decoder.model)

        // Advance both models' finished-word memory cleanly, while applying the chosen fix.
        val pResult = primary.finish(ending, space, grid, commit) { orig, repl -> blocked(pLang, orig, repl) }
        val sResult = partner.finish(ending, space, grid, commit) { orig, repl -> blocked(sLang, orig, repl) }

        if (chosen != null) {
            val (lang, fix) = chosen
            // If the winning language also produced a multi-word revision/join containing this fix, keep it.
            val full = if (lang == pLang) pResult else sResult
            if (full != null && (full.replacement.equals(commit(fix), ignoreCase = true) || ' ' in full.original)) {
                return lang to full
            }
            val committed = commit(fix)
            if (!blocked(lang, token, committed)) return lang to Correction(token, committed)
        }

        // Neither language wanted a single-word replacement, OR it was vetoed because the other language
        // knew the token. Still allow a previous-word revision or missed-space join from the leaning language.
        val pMulti = pResult?.takeIf { ' ' in it.original }
        val sMulti = sResult?.takeIf { ' ' in it.original }
        return when (lean) {
            Lean.Partner -> sMulti?.let { sLang to it } ?: pMulti?.let { pLang to it }
            Lean.Primary, Lean.Neutral -> pMulti?.let { pLang to it } ?: sMulti?.let { sLang to it }
        }
    }

    /** Merge suggestion strips from [primary] and [partner] into up to [Suggestion.SLOTS] slots. */
    fun mergeStrip(
        primary: TypingWord,
        partner: TypingWord,
        before: String,
        autocorrect: Boolean,
        nearWords: Boolean,
        blocked: (String, String, String) -> Boolean,
    ): List<Suggestion> {
        val token = primary.token
        if (token.length !in 1..TypingWord.MAX_LENGTH) return emptyList()
        val lean = languageLean(before, primary.decoder.model, partner.decoder.model)

        // Shortcuts in either personal dictionary win immediately.
        primary.decoder.personal?.shortcut(token)?.let {
            return listOf(Suggestion(token, Suggestion.Kind.Typed), Suggestion(it, Suggestion.Kind.Fix))
        }
        partner.decoder.personal?.shortcut(token)?.let {
            return listOf(Suggestion(token, Suggestion.Kind.Typed), Suggestion(it, Suggestion.Kind.Fix))
        }

        val pStrip = primary.strip(autocorrect = false, nearWords = nearWords)
        val sStrip = partner.strip(autocorrect = false, nearWords = nearWords)
        val chosenFix = if (autocorrect) chooseReplacement(primary, partner, before, blocked)?.second else null

        val pKnows = primary.knows(token)
        val sKnows = partner.knows(token)
        val showTyped = chosenFix != null || pKnows || sKnows ||
            pStrip.any { it.kind == Suggestion.Kind.Typed } && sStrip.any { it.kind == Suggestion.Kind.Typed }
        val maxWords = if (showTyped) 2 else 3

        val firstList = if (lean == Lean.Partner) sStrip else pStrip
        val secondList = if (lean == Lean.Partner) pStrip else sStrip
        val firstWords = firstList.filter { it.kind != Suggestion.Kind.Typed }.map { it.text }
        val secondWords = secondList.filter { it.kind != Suggestion.Kind.Typed }.map { it.text }

        val pool = ArrayList<String>(3)
        fun add(word: String) {
            if (pool.size < maxWords && !word.equals(token, ignoreCase = true) &&
                pool.none { it.equals(word, ignoreCase = true) }) {
                pool.add(word)
            }
        }

        chosenFix?.let(::add)
        // Interleave top candidate from leaning language, then top from other language, then remaining.
        firstWords.firstOrNull()?.let(::add)
        secondWords.firstOrNull()?.let(::add)
        firstWords.drop(1).forEach(::add)
        secondWords.drop(1).forEach(::add)

        val typed = Suggestion(token, Suggestion.Kind.Typed)
        if (pool.isEmpty()) return listOf(typed)
        val first = if (chosenFix != null) Suggestion(chosenFix, Suggestion.Kind.Fix)
        else Suggestion(pool[0], Suggestion.Kind.Word)
        val rest = pool.drop(1).map { Suggestion(it, Suggestion.Kind.Word) }
        return if (showTyped) listOf(typed, first) + rest else listOf(first) + rest
    }

    /** Merge next-word / sentence-starter predictions across [primary] and [partner]. */
    fun mergePredictions(
        primary: TypingWord,
        partner: TypingWord,
        before: String,
        capitalize: Boolean?,
    ): List<String> {
        val lean = languageLean(before, primary.decoder.model, partner.decoder.model)
        val pList = primary.predictions(before, capitalize)
        val sList = partner.predictions(before, capitalize)
        val out = ArrayList<String>(3)
        fun add(w: String) {
            if (out.size < 3 && out.none { it.equals(w, ignoreCase = true) }) out.add(w)
        }
        when (lean) {
            Lean.Partner -> {
                sList.take(2).forEach(::add)
                pList.firstOrNull()?.let(::add)
                sList.drop(2).forEach(::add)
                pList.drop(1).forEach(::add)
            }
            Lean.Primary -> {
                pList.take(2).forEach(::add)
                sList.firstOrNull()?.let(::add)
                pList.drop(2).forEach(::add)
                sList.drop(1).forEach(::add)
            }
            Lean.Neutral -> {
                pList.take(2).forEach(::add)
                sList.firstOrNull()?.let(::add)
                pList.drop(2).forEach(::add)
                sList.drop(1).forEach(::add)
            }
        }
        return out
    }

    /** Decode a swipe path across [primary] and optional [partner] reader, returning combined ranked readings. */
    fun decodeSwipe(
        primary: SwipeReader,
        partner: SwipeReader?,
        lean: Lean,
        xs: DoubleArray,
        ys: DoubleArray,
        times: DoubleArray?,
        count: Int,
        grid: KeyGrid,
        previous: String?,
        limit: Int,
    ): List<String> {
        val pReading = primary.decode(xs, ys, times, count, grid, previous, limit)
        if (partner == null) return primary.ranked(pReading.candidates)
        val sReading = partner.decode(xs, ys, times, count, grid, previous, limit)
        val pBias = when (lean) {
            Lean.Primary -> -LEAN_BONUS
            Lean.Partner -> LEAN_BONUS
            Lean.Neutral -> -PRIMARY_TIE_BONUS
        }
        val combined = LinkedHashMap<String, Pair<String, Double>>()
        fun ingest(reader: SwipeReader, candidates: List<SwipeDecoder.Candidate>, bias: Double) {
            for (c in candidates) {
                val adjusted = reader.scoredCost(c) + bias
                val key = c.text.lowercase(Locale.ROOT)
                val existing = combined[key]
                if (existing == null || adjusted < existing.second) {
                    combined[key] = c.text to adjusted
                }
            }
        }
        ingest(primary, pReading.candidates, pBias)
        ingest(partner, sReading.candidates, 0.0)
        return combined.values.sortedBy { it.second }.take(limit).map { it.first }
    }
}
