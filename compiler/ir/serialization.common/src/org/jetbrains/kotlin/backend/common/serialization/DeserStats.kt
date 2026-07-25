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

    val modInitNanos = AtomicLong()
    val fileEntryNanos = AtomicLong()
    val sigIndexNanos = AtomicLong()
    val callableIdNanos = AtomicLong()

    private val filesDeserializedFrom = Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
    private val filesQueried = Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
    private val topLevelSigsQueried = HashSet<Any>()

    fun noteFileDeserializedFrom(file: Any) = synchronized(this) { filesDeserializedFrom.add(file) }
    fun noteFileQueried(state: Any) = synchronized(this) { filesQueried.add(state) }
    fun noteSigQueried(sig: Any) = synchronized(this) { topLevelSigsQueried.add(sig) }

    inline fun <T> timed(counter: AtomicLong, body: () -> T): T {
        val start = System.nanoTime()
        try {
            return body()
        } finally {
            counter.addAndGet(System.nanoTime() - start)
        }
    }

    init {
        Runtime.getRuntime().addShutdownHook(Thread {
            synchronized(this) {
                fun ms(a: AtomicLong) = "%.1f".format(a.get() / 1e6)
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
                            "modInitMs=${ms(modInitNanos)} " +
                            "fileEntryMs=${ms(fileEntryNanos)} " +
                            "sigIndexMs=${ms(sigIndexNanos)} " +
                            "callableIdMs=${ms(callableIdNanos)}"
                )
            }
        })
    }
}
