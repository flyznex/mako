package com.rama.mako.managers

import com.google.common.truth.Truth.assertThat
import com.rama.mako.managers.AppSearch.Strength
import org.junit.Test

class AppSearchTest {

    private fun match(name: String, query: String) =
        AppSearch.scoreName(AppSearch.prepare(name), AppSearch.prepare(query))

    @Test
    fun tiersAreOrdered() {
        assertThat(match("Map", "map")!!.score).isEqualTo(0)
        assertThat(match("Maps", "map")!!.score).isEqualTo(101)
        assertThat(match("Google Maps", "map")!!.score).isEqualTo(207)
        assertThat(match("Gmaps", "map")!!.score).isEqualTo(304)
    }

    @Test
    fun wordPrefixBeatsMidWordContains() {
        assertThat(match("Play Store", "store")!!.score).isEqualTo(205)
        assertThat(match("Restore", "store")!!.score).isEqualTo(306)
    }

    @Test
    fun spacesAreIgnoredForExactAndPrefix() {
        assertThat(match("Play Store", "playstore")!!.score).isEqualTo(0)
    }

    @Test
    fun diacriticsAreFolded() {
        assertThat(match("Café", "cafe")!!.score).isEqualTo(0)
    }

    @Test
    fun subsequenceMatchesAbbreviationAtWordStart() {
        val m = match("YouTube Music", "ytm")!!
        assertThat(m.score).isEqualTo(606)
        assertThat(m.strength).isEqualTo(Strength.STRONG)
        assertThat(match("Firefox", "ff")!!.strength).isEqualTo(Strength.STRONG)
    }

    @Test
    fun subsequenceMustStartAtWordStart() {
        assertThat(match("YouTube Music", "tbm")).isNull()
    }

    @Test
    fun fuzzyCountsTranspositionAsOneEdit() {
        val m = match("Gmail", "gmial")!!
        assertThat(m.score).isEqualTo(1100)
        assertThat(m.strength).isEqualTo(Strength.WEAK)
    }

    @Test
    fun nonAsciiNamesAreSearchable() {
        assertThat(match("メール", "メール")!!.score).isEqualTo(0)
        assertThat(match("メール", "メ")!!.score).isEqualTo(102)
        assertThat(match("微信", "信")!!.score).isEqualTo(303)
        assertThat(match("Почта", "почта")!!.score).isEqualTo(0)
    }

    @Test
    fun blankQueryNeverMatches() {
        assertThat(match("Maps", "!!")).isNull()
    }

    @Test
    fun strengthIsStrongForNameTiers() {
        assertThat(match("Maps", "map")!!.strength).isEqualTo(Strength.STRONG)
        assertThat(match("Gmaps", "map")!!.strength).isEqualTo(Strength.STRONG)
    }

    @Test
    fun groupLabelOnlyMatchesAtExactPrefixOrWordPrefix() {
        fun group(label: String, query: String) =
            AppSearch.scoreGroupLabel(AppSearch.prepare(label), AppSearch.prepare(query))

        assertThat(group("Social", "soc")).isEqualTo(103)
        assertThat(group("Work Tools", "tools")).isEqualTo(205)
        assertThat(group("Social", "cia")).isNull()
        assertThat(group("Social", "socail")).isNull()
    }

    @Test
    fun packageMatchesOnCompactFormWithoutSubsequence() {
        val pkg = AppSearch.preparePackage("com.google.android.gm")
        assertThat(AppSearch.scorePackage(pkg, AppSearch.prepare("gm"))).isEqualTo(348)
    }

    @Test
    fun autoLaunchRule() {
        val s = Strength.STRONG
        assertThat(AppSearch.shouldAutoLaunch(1, s, 3, isDeleting = false)).isTrue()
        assertThat(AppSearch.shouldAutoLaunch(2, s, 3, isDeleting = false)).isFalse()
        assertThat(AppSearch.shouldAutoLaunch(1, Strength.WEAK, 3, isDeleting = false)).isFalse()
        assertThat(AppSearch.shouldAutoLaunch(1, null, 3, isDeleting = false)).isFalse()
        assertThat(AppSearch.shouldAutoLaunch(1, s, 1, isDeleting = false)).isFalse()
        assertThat(AppSearch.shouldAutoLaunch(1, s, 3, isDeleting = true)).isFalse()
    }
}
