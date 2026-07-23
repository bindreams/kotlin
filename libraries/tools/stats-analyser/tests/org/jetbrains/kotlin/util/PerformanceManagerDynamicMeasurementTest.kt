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

    @Test
    fun dynamicMeasurementUsesOnlyWallClock() {
        val clock = FakePerfClock()
        val pm = manager(clock).apply { detailedPerf = true }
        val userBefore = clock.userCalls
        val cpuBefore = clock.cpuCalls
        val wallBefore = clock.wallCalls
        pm.tryMeasureDynamicPhaseTime("L", PhaseType.IrLowering) { }
        assertEquals(userBefore, clock.userCalls, "dynamic path must not read thread user time")
        assertEquals(cpuBefore, clock.cpuCalls, "dynamic path must not read thread cpu time")
        assertEquals(wallBefore + 2, clock.wallCalls, "dynamic path reads the wall clock twice (start + finish)")
    }

    @Test
    fun dynamicMeasurementRecordsWallDeltaAndZeroCpu() {
        val clock = FakePerfClock()
        val pm = manager(clock).apply { detailedPerf = true }
        clock.wall = 100
        pm.tryMeasureDynamicPhaseTime("L", PhaseType.IrLowering) { clock.wall = 250 }
        val stats = pm.unitStats.dynamicStats.orEmpty().single { it.name == "L" }
        assertEquals(150L, stats.time.nanos)
        assertEquals(0L, stats.time.userNanos)
        assertEquals(0L, stats.time.cpuNanos)
    }

    @Test
    fun dynamicMeasurementsWithSameNameAccumulate() {
        val clock = FakePerfClock()
        val pm = manager(clock).apply { detailedPerf = true }
        clock.wall = 100
        pm.tryMeasureDynamicPhaseTime("L", PhaseType.IrLowering) { clock.wall = 250 }
        clock.wall = 300
        pm.tryMeasureDynamicPhaseTime("L", PhaseType.IrLowering) { clock.wall = 700 }
        val stats = pm.unitStats.dynamicStats.orEmpty().single { it.name == "L" }
        assertEquals(550L, stats.time.nanos)
    }

    @Test
    fun sameNameDifferentParentPhaseStaysDistinct() {
        val clock = FakePerfClock()
        val pm = manager(clock).apply { detailedPerf = true }
        clock.wall = 0
        pm.tryMeasureDynamicPhaseTime("L", PhaseType.IrPreLowering) { clock.wall = 10 }
        clock.wall = 100
        pm.tryMeasureDynamicPhaseTime("L", PhaseType.IrLowering) { clock.wall = 130 }
        val all = pm.unitStats.dynamicStats.orEmpty().filter { it.name == "L" }
        assertEquals(2, all.size, "same name under different parent phase must not merge")
        assertEquals(10L, all.single { it.parentPhaseType == PhaseType.IrPreLowering }.time.nanos)
        assertEquals(30L, all.single { it.parentPhaseType == PhaseType.IrLowering }.time.nanos)
    }

    @Test
    fun dynamicMeasurementRecordsAndResetsWhenBlockThrows() {
        val clock = FakePerfClock()
        val pm = manager(clock).apply { detailedPerf = true }
        clock.wall = 100
        var threw = false
        try {
            pm.tryMeasureDynamicPhaseTime("L", PhaseType.IrLowering) {
                clock.wall = 400
                throw RuntimeException("boom")
            }
        } catch (e: RuntimeException) {
            threw = true
        }
        assertTrue(threw, "the exception must propagate")
        // A later measurement must start cleanly (start state was reset in finally).
        clock.wall = 1000
        pm.tryMeasureDynamicPhaseTime("M", PhaseType.IrLowering) { clock.wall = 1005 }
        // Single unitStats read (it is `by lazy` — one snapshot) after both measurements complete.
        val stats = pm.unitStats.dynamicStats.orEmpty()
        assertEquals(300L, stats.single { it.name == "L" }.time.nanos, "wall delta recorded via finally even when block throws")
        assertEquals(5L, stats.single { it.name == "M" }.time.nanos, "start state reset after a throwing measurement")
    }

    @Test
    fun childManagerInheritsDetailedPerf() {
        val parent = manager(FakePerfClock()).apply { detailedPerf = true }
        val childNotStarted = PerformanceManagerImpl.createChildIfNeeded(parent, start = false)!!
        val childStarted = PerformanceManagerImpl.createChildIfNeeded(parent, start = true)!!
        assertTrue(childNotStarted.detailedPerf, "child (start=false) must inherit detailedPerf")
        assertTrue(childStarted.detailedPerf, "child (start=true, the Native codegen path) must inherit detailedPerf")
    }

    @Test
    fun childDynamicStatsSurviveMergeIntoParent() {
        val clock = FakePerfClock()
        val parent = manager(clock).apply { detailedPerf = true }
        val child = PerformanceManagerImpl.createChildIfNeeded(parent, start = false)!!
        clock.wall = 100
        child.tryMeasureDynamicPhaseTime("BackendPhase", PhaseType.Backend) { clock.wall = 350 }
        parent.addOtherUnitStats(child.unitStats)
        val stats = parent.unitStats.dynamicStats.orEmpty().single { it.name == "BackendPhase" }
        assertEquals(250L, stats.time.nanos, "child dynamic row survives the merge into the parent")
    }

    @Test
    fun dynamicMeasurementSkippedWhenDetailedPerfOff() {
        val clock = FakePerfClock()
        val pm = manager(clock) // detailedPerf defaults to false
        val wallBefore = clock.wallCalls
        var ran = false
        pm.tryMeasureDynamicPhaseTime("L", PhaseType.IrLowering) { ran = true }
        assertTrue(ran, "the measured block must still run when detailedPerf is off")
        assertEquals(wallBefore, clock.wallCalls, "no clock reads when detailedPerf is off")
        assertTrue(pm.unitStats.dynamicStats.orEmpty().isEmpty(), "no dynamic stats recorded when detailedPerf is off")
    }

    @Test
    fun dynamicMeasurementRecordedWhenDetailedPerfOn() {
        val clock = FakePerfClock()
        val pm = manager(clock).apply { detailedPerf = true }
        pm.tryMeasureDynamicPhaseTime("L", PhaseType.IrLowering) { }
        assertTrue(
            pm.unitStats.dynamicStats.orEmpty().any { it.name == "L" },
            "dynamic stats recorded when detailedPerf is on",
        )
    }
}
