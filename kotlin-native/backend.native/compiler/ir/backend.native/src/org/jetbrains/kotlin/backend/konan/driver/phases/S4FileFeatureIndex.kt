/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.konan.driver.phases

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.util.isKSuspendFunction
import org.jetbrains.kotlin.ir.util.isSuspendFunction
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * S4 exploration prototype (assignment finding #16/#49): a per-file construct index that lets tail lowerings
 * skip whole files that provably contain none of their target constructs.
 *
 * Entirely inert unless the `KONAN_S4` environment variable is set:
 *  - `count` — build the index, count would-be skips, and *still run every pass* (observation-equivalent;
 *    this is the sparsity measurement). Also re-derives the index at each gated pass and reports how often
 *    the cached index is stale — the empirical soundness check for "no earlier pass creates this construct".
 *  - `skip`  — build the index and actually skip the gated (pass, file) pairs.
 * Statistics are appended to the file named by `KONAN_S4_STATS` (default `konan-s4-stats.txt`) on JVM exit.
 */
internal object S4 {
    enum class Mode { OFF, COUNT, PRODUCE, SKIP }

    val mode: Mode = when (System.getenv("KONAN_S4")?.lowercase()) {
        "count" -> Mode.COUNT
        "produce" -> Mode.PRODUCE
        "skip" -> Mode.SKIP
        else -> Mode.OFF
    }

    /** PRODUCE mode: which feature bits each pass was observed to introduce into a file it ran on. */
    private val produced = ConcurrentHashMap<String, AtomicLong>()

    fun recordProduced(name: String, bits: Int) {
        if (bits == 0) return
        produced.computeIfAbsent(name) { AtomicLong() }.accumulateAndGet(bits.toLong()) { a, b -> a or b }
    }

    fun featureNames(bits: Int): String {
        val names = listOf("TAILREC", "ENUM_DECL", "ENUM_USE", "DATA_CLASS", "INNER_CLASS", "DELEGATED_PROPERTY",
                "TRY_FINALLY", "SUSPEND", "VARARG", "STRING_CONCAT", "LOCAL_DECL", "TYPEALIAS", "EXPRESSION_BODY",
                "OBJECT", "INLINED_BLOCK", "LOOP", "FUNCTION_REF", "PROPERTY_REF", "FUN_OR_SUSPEND_CLASS")
        return names.filterIndexed { i, _ -> (bits shr i) and 1 == 1 }.joinToString(",")
    }

    // Feature bits. Each is a purely syntactic property of a file's IR, derivable in one traversal.
    const val TAILREC = 1 shl 0
    const val ENUM_DECL = 1 shl 1
    const val ENUM_USE = 1 shl 2
    const val DATA_CLASS = 1 shl 3
    const val INNER_CLASS = 1 shl 4
    const val DELEGATED_PROPERTY = 1 shl 5
    const val TRY_FINALLY = 1 shl 6
    const val SUSPEND = 1 shl 7
    const val VARARG = 1 shl 8
    const val STRING_CONCAT = 1 shl 9
    const val LOCAL_DECL = 1 shl 10
    const val TYPEALIAS = 1 shl 11
    const val EXPRESSION_BODY = 1 shl 12
    const val OBJECT = 1 shl 13
    const val INLINED_BLOCK = 1 shl 14
    const val LOOP = 1 shl 15
    const val FUNCTION_REF = 1 shl 16
    const val PROPERTY_REF = 1 shl 17

    /**
     * A `fun` interface or a `SuspendFunction`/`KSuspendFunction` subclass. `FunctionReference` snapshots
     * `declarationsAtFunctionReferenceLowering` on exactly these classes
     * (`AbstractFunctionReferenceLowering.visitClass`) and `AddFunctionSupertypeToSuspendFunctionLowering`
     * reads it later — a *side effect* the pass's name does not advertise, and one that has nothing to do
     * with function-reference nodes. Skipping the pass on a file with such a class crashes the backend.
     */
    const val FUN_OR_SUSPEND_CLASS = 1 shl 18

    /**
     * The gates that need no index maintenance: on the Ktor world every one of them showed **zero** stale
     * (pass, file) pairs, i.e. no earlier pass ever introduced their construct. `KONAN_S4_GATES=safe`
     * (the default) uses only these, so the prototype is sound without a produced-feature table.
     */
    private val GATES_SAFE = setOf(
            "Tailrec", "EnumConstructors", "Enums", "InnerClasses", "DelegatedPropertyOptimization",
            "FinallyBlocks", "Coroutines", "CoroutinesLivenessAnalysis", "CoroutinesLivenessAnalysisFallback",
            "StripTypeAliasDeclarations", "SpecialObjCValidation", "ForLoops", "PropertyReference",
    )

    /** phase name -> the feature a file must have for the phase to have anything to do. */
    private val ALL_GATES: Map<String, Int> = mapOf(
            "Tailrec" to TAILREC,
            "EnumConstructors" to ENUM_DECL,
            "Enums" to ENUM_DECL,
            "InnerClasses" to INNER_CLASS,
            "DelegatedPropertyOptimization" to DELEGATED_PROPERTY,
            "FinallyBlocks" to TRY_FINALLY,
            "Coroutines" to SUSPEND,
            "CoroutinesLivenessAnalysis" to SUSPEND,
            "CoroutinesLivenessAnalysisFallback" to SUSPEND,
            "StringConcatenation" to STRING_CONCAT,
            // Deliberately NOT gated — reading each pass showed it also acts on declarations owned by *other*
            // files, which a file-local construct bitset cannot see:
            //   Vararg      VarargInjectionLowering.visitFunctionAccess fills in omitted vararg arguments from
            //               the *callee's* signature, so a file with no IrVararg still needs it.
            //   EnumUsage   EnumUsageLowering.visitCall rewrites enumValues/valueOf/entries intrinsic calls,
            //               which need neither an IrGetEnumValue nor a local enum class.
            //   FlattenStringConcatenation  also folds String.plus and toString() call chains, not just
            //               IrStringConcatenation nodes.
            //   DataClasses DataClassOperatorsLowering keys off two irBuiltIns intrinsic symbols, not IrClass.isData;
            //               `isData` is only a plausible superset, and plausible is not proven.
            "LocalFunctions" to LOCAL_DECL,
            // Second batch, same discipline: each pass's `lower` entry point acts only on the node kinds below.
            "StripTypeAliasDeclarations" to TYPEALIAS,
            "ExpressionBodyTransformer" to EXPRESSION_BODY,
            "ObjectClasses" to OBJECT,
            "SpecialObjCValidation" to INLINED_BLOCK,
            "ForLoops" to LOOP,
            "FunctionReference" to (FUNCTION_REF or FUN_OR_SUSPEND_CLASS),
            "PropertyReference" to PROPERTY_REF,
            // Names are invented for local classes, local objects and callable references.
            "InventNamesForLocalClasses" to (LOCAL_DECL or OBJECT or FUNCTION_REF or PROPERTY_REF),
            "InventNamesForLocalFunctions" to LOCAL_DECL,
    )

    /**
     * `KONAN_S4_GATES` selects the gate set: `all` (every gate; needs the produced-feature table),
     * unset/`safe` (the maintenance-free subset), or an explicit comma-separated list of phase names —
     * used to bisect which gate is responsible when a workload miscompiles.
     */
    val gated: Map<String, Int> = System.getenv("KONAN_S4_GATES").let { spec ->
        when (spec?.lowercase()) {
            "all" -> ALL_GATES
            null, "", "safe" -> ALL_GATES.filterKeys { it in GATES_SAFE }
            else -> spec.split(',').map { it.trim() }.toSet().let { names ->
                ALL_GATES.filterKeys { it in names }
            }
        }
    }

    /**
     * Which feature bits a pass can introduce into a file it runs on. The index is OR-ed with this after
     * every pass that actually ran, which is what makes a once-per-file index sound across the whole tail.
     * Seeded from the PRODUCE-mode probe on the Ktor world (`.tmp/claude/gang/member-1/probe/s4-produce.txt`);
     * a production implementation must have these *declared* per pass and reviewed, not inferred from one
     * workload — see the dossier's caveats.
     */
    val producedBy: Map<String, Int> = S4Produced.TABLE

    private class Counters {
        val ran = AtomicLong()
        val skippable = AtomicLong()
        val stale = AtomicLong()
        /** COUNT mode only: wall time the pass actually spent on files it *could* have skipped. This is the
         *  work a skip removes, measured rather than extrapolated from a uniform-cost assumption. */
        val nsSkippable = AtomicLong()
        val nsRan = AtomicLong()
    }

    private val counters = ConcurrentHashMap<String, Counters>()
    private val filesIndexed = AtomicLong()
    private val indexNanos = AtomicLong()

    private fun counters(name: String) = counters.computeIfAbsent(name) { Counters() }

    fun record(name: String, skippable: Boolean, stale: Boolean) {
        val c = counters(name)
        if (skippable) c.skippable.incrementAndGet() else c.ran.incrementAndGet()
        if (stale) c.stale.incrementAndGet()
    }

    fun recordNanos(name: String, skippable: Boolean, nanos: Long) {
        val c = counters(name)
        if (skippable) c.nsSkippable.addAndGet(nanos) else c.nsRan.addAndGet(nanos)
    }

    /** One traversal of [file]; returns the OR of every feature bit present. */
    fun index(file: IrFile): Int {
        val start = System.nanoTime()
        val features = indexUnaccounted(file)
        indexNanos.addAndGet(System.nanoTime() - start)
        filesIndexed.incrementAndGet()
        return features
    }

    /** Same traversal, excluded from the cost accounting — used by the count-mode staleness check. */
    fun indexUnaccounted(file: IrFile): Int = FeatureVisitor().also { file.acceptChildrenVoid(it) }.features

    private class FeatureVisitor : IrVisitorVoid() {
        var features = 0
        private var inBody = false

        override fun visitElement(element: IrElement) {
            when (element) {
                is IrClass -> {
                    if (element.kind == ClassKind.ENUM_CLASS) features = features or ENUM_DECL
                    if (element.kind == ClassKind.OBJECT) features = features or OBJECT
                    if (element.isData) features = features or DATA_CLASS
                    if (element.isInner) features = features or INNER_CLASS
                    if (inBody) features = features or LOCAL_DECL
                    if (element.isFun || element.symbol.isSuspendFunction() || element.symbol.isKSuspendFunction())
                        features = features or FUN_OR_SUSPEND_CLASS
                }
                is IrTypeAlias -> features = features or TYPEALIAS
                is IrExpressionBody -> features = features or EXPRESSION_BODY
                is IrGetObjectValue -> features = features or OBJECT
                is IrInlinedFunctionBlock -> features = features or INLINED_BLOCK
                is IrLoop -> features = features or LOOP
                is IrRichFunctionReference -> features = features or FUNCTION_REF
                is IrFunctionReference -> features = features or FUNCTION_REF
                is IrRichPropertyReference -> features = features or PROPERTY_REF
                is IrPropertyReference -> features = features or PROPERTY_REF
                is IrLocalDelegatedPropertyReference -> features = features or PROPERTY_REF
                is IrSimpleFunction -> {
                    if (element.isTailrec) features = features or TAILREC
                    if (element.isSuspend) features = features or SUSPEND
                    if (inBody) features = features or LOCAL_DECL
                }
                is IrProperty -> if (element.isDelegated) features = features or DELEGATED_PROPERTY
                is IrLocalDelegatedProperty -> {
                    features = features or DELEGATED_PROPERTY or LOCAL_DECL
                }
                is IrEnumEntry -> features = features or ENUM_DECL
                is IrValueParameter -> if (element.varargElementType != null) features = features or VARARG
                is IrGetEnumValue -> features = features or ENUM_USE
                is IrTry -> if (element.finallyExpression != null) features = features or TRY_FINALLY
                is IrVararg -> features = features or VARARG
                is IrStringConcatenation -> features = features or STRING_CONCAT
                is IrFunctionExpression -> features = features or LOCAL_DECL
                is IrSuspensionPoint -> features = features or SUSPEND
                else -> {}
            }
            if (element is IrBody && !inBody) {
                inBody = true
                element.acceptChildrenVoid(this)
                inBody = false
            } else {
                element.acceptChildrenVoid(this)
            }
        }
    }

    private val installed = java.util.concurrent.atomic.AtomicBoolean(false)

    fun installReporter() {
        if (mode == Mode.OFF || !installed.compareAndSet(false, true)) return
        Runtime.getRuntime().addShutdownHook(Thread {
            val out = File(System.getenv("KONAN_S4_STATS") ?: "konan-s4-stats.txt")
            val sb = StringBuilder()
            sb.append("# S4 mode=$mode filesIndexed=${filesIndexed.get()} indexMs=${indexNanos.get() / 1_000_000}\n")
            if (mode == Mode.PRODUCE) {
                sb.append("# producer table: pass -> feature bits it was observed to introduce\n")
                for (e in produced.entries.sortedBy { it.key }) {
                    sb.append("PRODUCES\t").append(e.key).append('\t')
                            .append(featureNames(e.value.get().toInt())).append('\n')
                }
            }
            sb.append("# pass\tran\tskippable\tstale\tskippable%\tmsOnSkippableFiles\tmsOnRunFiles\n")
            for (entry in counters.entries.sortedBy { it.key }) {
                val c: Counters = entry.value
                val ran: Long = c.ran.get()
                val skip: Long = c.skippable.get()
                val total: Long = ran + skip
                val pct: Double = if (total == 0L) 0.0 else 100.0 * skip.toDouble() / total.toDouble()
                sb.append(entry.key).append('\t').append(ran).append('\t').append(skip).append('\t')
                        .append(c.stale.get()).append('\t')
                        .append(String.format(java.util.Locale.ROOT, "%.2f", pct)).append('\t')
                        .append(String.format(java.util.Locale.ROOT, "%.1f", c.nsSkippable.get() / 1e6)).append('\t')
                        .append(String.format(java.util.Locale.ROOT, "%.1f", c.nsRan.get() / 1e6)).append('\n')
            }
            out.appendText(sb.toString())
        })
    }
}
