package com.rama.mako.managers

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class AppSearchBenchmark {
    private val prefixes = listOf("Google", "Super", "My", "Open", "Fast")
    private val words = listOf(
        "Maps", "Mail", "Camera", "Clock", "Photos", "Music", "Notes", "Files", "Chat", "Calendar",
        "Browser", "Weather", "Contacts", "Phone", "Settings", "Store", "Drive", "Wallet", "Health", "Radio"
    )
    private val suffixes = listOf("", " Pro", " Lite", " Plus", " Beta", " Go", " HD", " 2")

    // 500 distinct deterministic names
    private val texts = (0 until 500).map { i ->
        AppSearch.prepare("${prefixes[i % 5]} ${words[(i / 5) % 20]}${suffixes[(i / 100) % 8]}")
    }
    private val queries = listOf("a", "ca", "cam", "gmail", "xq", "mesages")
    private var sink = 0

    private fun pass(query: AppSearch.Text): Int {
        var hits = 0
        for (t in texts) if (AppSearch.scoreName(t, query) != null) hits++
        return hits
    }

    @Test
    fun scoreAllNames() {
        assumeTrue(System.getenv("MAKO_BENCH") == "1")
        val out = StringBuilder()
        for (q in queries) {
            val query = AppSearch.prepare(q)
            repeat(50) { sink += pass(query) }
            val times = LongArray(200) {
                val t0 = System.nanoTime()
                sink += pass(query)
                System.nanoTime() - t0
            }.sorted()
            val line = "query=%-8s median=%.3f ms p95=%.3f ms".format(q, times[100] / 1e6, times[189] / 1e6)
            println(line)
            out.appendLine(line)
        }
        File("build/perf").apply { mkdirs() }.resolve("search-bench.txt").writeText(out.toString())
    }
}
