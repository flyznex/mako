package com.rama.mako.managers

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

object AppSearch {
    enum class Strength { STRONG, WEAK }

    /** [spaced]: words joined by one space. [compact]: the same without spaces. */
    data class Text(val spaced: String, val compact: String)

    data class Match(val score: Int, val strength: Strength)

    private const val PREFIX = 100
    private const val WORD_PREFIX = 200
    private const val CONTAINS = 300
    private const val SUBSEQUENCE = 600
    private const val FUZZY = 1000

    private val combiningMarkRegex = Regex("\\p{M}+")
    private val nonAlphanumericRegex = Regex("[^\\p{L}\\p{N}]+")

    // Explicit folds for characters that NFD does not decompose.
    fun normalize(value: String): String {
        val folded = value
            .lowercase(Locale.ROOT)
            .replace('ı', 'i')
            .replace('ş', 's')
            .replace('ç', 'c')
            .replace('ğ', 'g')
            .replace('ö', 'o')
            .replace('ü', 'u')
            .replace('ñ', 'n')
            .replace('¡', ' ')
            .replace('¿', ' ')

        return Normalizer.normalize(folded, Normalizer.Form.NFD)
            .replace(combiningMarkRegex, "")
            .trim()
    }

    fun prepare(value: String): Text {
        val spaced = normalize(value).replace(nonAlphanumericRegex, " ").trim()
        return Text(spaced, spaced.replace(" ", ""))
    }

    fun preparePackage(packageName: String): Text {
        val compact = prepare(packageName).compact
        return Text(compact, compact)
    }

    fun scoreName(name: Text, query: Text, allowSubsequence: Boolean = true): Match? {
        if (query.compact.isEmpty() || name.compact.isEmpty()) return null
        val score = scoreTiers(name, query, CONTAINS)
            ?: (if (allowSubsequence) scoreSubsequence(name, query) else null)
            ?: scoreFuzzy(name, query)
            ?: return null
        return Match(score, if (score < SUBSEQUENCE) Strength.STRONG else Strength.WEAK)
    }

    fun scorePackage(pkg: Text, query: Text): Int? =
        scoreName(pkg, query, allowSubsequence = false)?.score

    fun scoreGroupLabel(label: Text, query: Text): Int? {
        if (query.compact.isEmpty()) return null
        return scoreTiers(label, query, WORD_PREFIX)
    }

    fun shouldAutoLaunch(
        matchCount: Int,
        strength: Strength?,
        queryLength: Int,
        previousQueryLength: Int
    ): Boolean = matchCount == 1 &&
            strength == Strength.STRONG &&
            queryLength >= 2 &&
            queryLength > previousQueryLength

    private fun scoreTiers(name: Text, query: Text, deepestTier: Int): Int? {
        val n = name.compact
        val q = query.compact
        if (n == q) return 0
        if (n.startsWith(q)) return PREFIX + (n.length - q.length)

        val wordIndex = findWordStart(name.spaced, query.spaced)
        if (wordIndex >= 0) return WORD_PREFIX + wordIndex

        if (deepestTier < CONTAINS) return null
        val index = n.indexOf(q)
        if (index >= 0) return CONTAINS + index * 2 + (n.length - q.length)
        return null
    }

    private fun findWordStart(text: String, query: String): Int {
        if (query.isEmpty() || query.length > text.length) return -1
        for (i in 0..text.length - query.length) {
            val isWordStart = i == 0 || text[i - 1] == ' '
            if (isWordStart && text.regionMatches(i, query, 0, query.length)) return i
        }
        return -1
    }

    // Every query char appears in order and the first one starts a word ("ytm" -> "YouTube Music").
    private fun scoreSubsequence(name: Text, query: Text): Int? {
        val q = query.compact
        if (q.length < 2) return null
        val text = name.spaced
        for (start in text.indices) {
            if (text[start] != q[0] || (start > 0 && text[start - 1] != ' ')) continue
            var matched = 1
            var last = start
            var i = start + 1
            while (i < text.length && matched < q.length) {
                if (text[i] == q[matched]) {
                    matched++
                    last = i
                }
                i++
            }
            if (matched == q.length) return SUBSEQUENCE + (last - start + 1 - q.length)
        }
        return null
    }

    private fun scoreFuzzy(name: Text, query: Text): Int? {
        val q = query.compact
        val maxDistance = maxFuzzyDistance(q.length)
        if (maxDistance == 0) return null

        val best = (name.spaced.split(' ') + name.compact)
            .filter { it.isNotEmpty() }
            .mapNotNull { osaDistance(it, q, maxDistance) }
            .minOrNull() ?: return null
        return FUZZY + best * 100 + abs(name.compact.length - q.length)
    }

    private fun maxFuzzyDistance(queryLength: Int): Int = when {
        queryLength <= 3 -> 0
        queryLength <= 5 -> 1
        queryLength <= 8 -> 2
        else -> 3
    }

    // Optimal string alignment: insert, delete, substitute, adjacent transposition.
    private fun osaDistance(a: String, b: String, maxDistance: Int): Int? {
        if (abs(a.length - b.length) > maxDistance) return null
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var value = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                    value = minOf(value, d[i - 2][j - 2] + 1)
                }
                d[i][j] = value
            }
        }
        return d[a.length][b.length].takeIf { it <= maxDistance }
    }
}
