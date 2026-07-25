/*
 * Copyright 2010-2025 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.konan.driver.phases

/**
 * Experimental file-parallel execution of a lowering chunk, off unless
 * `-Dkotlin.native.parallelLowering=<threads>` is set.
 *
 * `-Dkotlin.native.parallelLowering.passes` selects which passes may run in parallel: `all` (default) or a
 * comma-separated list of lowering names. `runLowerings` splits its pass list into maximal contiguous runs of
 * eligible/ineligible passes and inserts a barrier between runs, so an ineligible pass still sees every file
 * at the same stage — the same "lowering synchronization point" the driver already uses between chunks.
 */
internal object ParallelLowering {
    private val setting: String? = System.getProperty("kotlin.native.parallelLowering")

    /** Worker count; `threads=1` still takes the segmented path, which isolates the cost/effect of the
     *  barriers from the effect of concurrency. */
    val threads: Int = setting?.toIntOrNull()?.coerceAtLeast(1) ?: 0

    val enabled: Boolean = setting != null

    private val allowedPasses: Set<String>? =
            System.getProperty("kotlin.native.parallelLowering.passes")
                    ?.takeIf { it != "all" }
                    ?.split(",")
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.toSet()

    fun isEligible(passName: String): Boolean = allowedPasses == null || passName in allowedPasses
}
