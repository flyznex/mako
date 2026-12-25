package com.rama.mako.managers

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class LatestResultRunner<R>(
    private val scope: CoroutineScope,
    private val compute: CoroutineDispatcher
) {
    @Volatile
    private var seq = 0

    fun run(work: () -> R, apply: (R) -> Unit) {
        val id = ++seq
        // ponytail: stale work runs to completion and only its result is dropped; switch to
        // cancelling the Job if scoring ever gets slow enough for the wasted CPU to matter.
        scope.launch {
            val result = withContext(compute) { work() }
            if (id == seq) apply(result)
        }
    }

    fun cancelPending() {
        seq++
    }
}
