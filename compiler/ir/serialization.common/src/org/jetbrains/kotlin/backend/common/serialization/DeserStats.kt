/*
 * Copyright 2010-2025 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.common.serialization

import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * TEMPORARY measurement scaffolding (not for merge). Answers two questions about finding #5:
 *  - how much of the eager per-file setup in [BasicIrModuleDeserializer]'s init is ever queried afterwards, and
 *  - what that setup costs in *steady state* (a replay pass runs all invocations in one JVM, so the totals here
 *    cover the whole pass rather than a single cold first-in-JVM compile, which is what a profile record sees).
 * Prints one line to stderr at JVM shutdown.
 */
internal object DeserStats {
    val modulesConstructed = AtomicLong()
    val filesConstructed = AtomicLong()
    val filesWholeWorld = AtomicLong()
    val sigsIndexed = AtomicLong()
    val callableIdEntries = AtomicLong()
    val getAllMatchingSignaturesCalls = AtomicLong()
    val symbolQueries = AtomicLong()

    private val filesDeserializedFrom = Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
    private val filesQueried = Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
    private val topLevelSigsQueried = HashSet<Any>()

    fun noteFileDeserializedFrom(file: Any) = synchronized(this) { filesDeserializedFrom.add(file) }
    fun noteFileQueried(state: Any) = synchronized(this) { filesQueried.add(state) }
    fun noteSigQueried(sig: Any) = synchronized(this) { topLevelSigsQueried.add(sig) }

    /**
     * Accumulates *inclusive* time, counting only the outermost entry. Module-deserializer init is recursive
     * (deserializing a signature can create the deserializer for another module, whose init runs inside this
     * one), so a naive accumulator sums each nesting level and overshoots wall time by the nesting depth.
     */
    class Timer {
        // public (within this internal object) so the inline `time` below may touch them
        val nanos = AtomicLong()
        val calls = AtomicLong()
        val depth: ThreadLocal<IntArray> = ThreadLocal.withInitial { IntArray(1) }

        inline fun <T> time(body: () -> T): T {
            calls.incrementAndGet()
            val d = depth.get()
            val outermost = d[0] == 0
            d[0]++
            val start = if (outermost) System.nanoTime() else 0L
            try {
                return body()
            } finally {
                d[0]--
                if (outermost) nanos.addAndGet(System.nanoTime() - start)
            }
        }

        override fun toString(): String = "%.1fms/%dcalls".format(nanos.get() / 1e6, calls.get())
    }

    val modInit = Timer()
    val fileEntry = Timer()
    val sigIndex = Timer()
    val callableId = Timer()
    val fileState = Timer()

    init {
        Runtime.getRuntime().addShutdownHook(Thread {
            synchronized(this) {
                System.err.println(
                    "DESER_STATS " +
                            "modules=${modulesConstructed.get()} " +
                            "filesConstructed=${filesConstructed.get()} " +
                            "filesWholeWorld=${filesWholeWorld.get()} " +
                            "filesQueried=${filesQueried.size} " +
                            "filesDeserializedFrom=${filesDeserializedFrom.size} " +
                            "sigsIndexed=${sigsIndexed.get()} " +
                            "sigsQueriedDistinct=${topLevelSigsQueried.size} " +
                            "symbolQueries=${symbolQueries.get()} " +
                            "callableIdEntries=${callableIdEntries.get()} " +
                            "getAllMatchingSignaturesCalls=${getAllMatchingSignaturesCalls.get()} " +
                            "modInit=$modInit " +
                            "fileState=$fileState " +
                            "sigIndex=$sigIndex " +
                            "callableId=$callableId " +
                            "fileEntry=$fileEntry"
                )
            }
        })
    }
}
