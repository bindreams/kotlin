/*
 * Copyright 2010-2025 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.util

import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class FakePerfClock(
    var wall: Long = 0L,
    var user: Long = 0L,
    var cpu: Long = 0L,
) : PerfClock {
    var wallCalls = 0
    var userCalls = 0
    var cpuCalls = 0
    override fun wallNanos(): Long { wallCalls++; return wall }
    override fun threadUserNanos(): Long { userCalls++; return user }
    override fun threadCpuNanos(): Long { cpuCalls++; return cpu }
}

class PerformanceManagerDynamicMeasurementTest {
    private fun manager(clock: PerfClock) =
        PerformanceManagerImpl(JvmPlatforms.defaultJvmPlatform, "test", clock)

    @Test
    fun coarsePhaseMeasurementReadsAndStoresThreadTime() {
        val clock = FakePerfClock(wall = 10, user = 3, cpu = 7)
        val pm = manager(clock)
        val userBefore = clock.userCalls
        val cpuBefore = clock.cpuCalls
        clock.wall = 100; clock.user = 30; clock.cpu = 70
        pm.notifyPhaseStarted(PhaseType.Analysis)
        clock.wall = 160; clock.user = 45; clock.cpu = 110
        pm.notifyPhaseFinished(PhaseType.Analysis)
        assertTrue(clock.userCalls > userBefore, "coarse phase must read thread user time")
        assertTrue(clock.cpuCalls > cpuBefore, "coarse phase must read thread cpu time")
        val analysis = pm.unitStats.analysisStats!!
        assertEquals(60L, analysis.nanos, "coarse wall delta")
        assertEquals(15L, analysis.userNanos, "coarse user delta preserved (fidelity)")
        assertEquals(40L, analysis.cpuNanos, "coarse cpu delta preserved (fidelity)")
    }

    @Test
    fun systemPerfClockReturnsZeroWhenThreadCpuTimeUnsupported() {
        val clock = SystemPerfClock(
            cpuTimeSupported = false,
            userTimeReader = { error("must not read when unsupported") },
            cpuTimeReader = { error("must not read when unsupported") },
        )
        assertEquals(0L, clock.threadUserNanos())
        assertEquals(0L, clock.threadCpuNanos())
    }

    @Test
    fun systemPerfClockReadsThreadTimeWhenSupported() {
        val clock = SystemPerfClock(
            cpuTimeSupported = true,
            userTimeReader = { 42L },
            cpuTimeReader = { 99L },
        )
        assertEquals(42L, clock.threadUserNanos())
        assertEquals(99L, clock.threadCpuNanos())
    }
}
