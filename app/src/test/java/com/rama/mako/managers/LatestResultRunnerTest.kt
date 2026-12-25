package com.rama.mako.managers

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LatestResultRunnerTest {
    private val pool = Executors.newFixedThreadPool(2)
    private val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
    private val runner = LatestResultRunner<String>(scope, pool.asCoroutineDispatcher())
    private val applied = CopyOnWriteArrayList<String>()

    @After
    fun tearDown() {
        scope.cancel()
        pool.shutdownNow()
    }

    @Test
    fun staleResultIsDroppedWhenNewerWorkFinishesFirst() {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondApplied = CountDownLatch(1)

        runner.run({ firstStarted.countDown(); releaseFirst.await(); "a" }, { applied.add(it) })
        assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue()
        runner.run({ "ab" }, { applied.add(it); secondApplied.countDown() })
        assertThat(secondApplied.await(5, TimeUnit.SECONDS)).isTrue()

        releaseFirst.countDown()
        Thread.sleep(200) // negative assertion: give the stale result time to (wrongly) arrive
        assertThat(applied).containsExactly("ab")
    }

    @Test
    fun cancelPendingDropsInFlightResult() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        runner.run({ started.countDown(); release.await(); "a" }, { applied.add(it) })
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()
        runner.cancelPending()

        release.countDown()
        Thread.sleep(200) // negative assertion, as above
        assertThat(applied).isEmpty()
    }
}
