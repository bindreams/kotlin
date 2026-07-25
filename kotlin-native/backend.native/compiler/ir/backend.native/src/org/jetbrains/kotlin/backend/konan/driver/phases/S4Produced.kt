/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.konan.driver.phases

/**
 * Produced-feature table for the S4 exploration prototype: the constructs each lowering introduces into a
 * file it runs on. [S4] ORs these into the file's index after every pass that ran, which is what keeps a
 * once-per-file index valid across the whole tail.
 *
 * Measured with `KONAN_S4=produce` on the Ktor/linuxX64 world: every pass was run with the index re-derived
 * before and after, and the newly-appearing bits recorded. The result explains every stale (pass, file) pair
 * the counting mode had reported — e.g. `Interop` and `Coroutines` introduce OBJECT before `ObjectClasses`
 * runs, `PropertyReference` introduces FUNCTION_REF before `FunctionReference` runs.
 *
 * Empirical ≠ exhaustive: a pass that introduces a construct only on an input shape Ktor does not contain
 * would be missing here, and its gate would be silently unsound. `KONAN_S4=count`'s `stale` column is the
 * check; a real implementation must *declare* these per pass instead of inferring them from one workload.
 *
 * `InlineAllFunctions` is listed for completeness only — it runs in a separate `runLowerings` call before
 * the tail, so the tail's index is already built after its effects.
 */
internal object S4Produced {
    val TABLE: Map<String, Int> = mapOf(
            "ArrayConstructor" to S4.LOOP,
            "Coroutines" to S4.OBJECT,
            "Enums" to S4.VARARG,
            "FlattenStringConcatenationLowering" to S4.STRING_CONCAT,
            "FunctionReference" to S4.EXPRESSION_BODY,
            "InlineAllFunctions" to (S4.ENUM_USE or S4.TRY_FINALLY or S4.STRING_CONCAT or S4.OBJECT or
                    S4.INLINED_BLOCK or S4.LOOP),
            "InlineOnlyPrivateFunctions" to S4.INLINED_BLOCK,
            "Interop" to (S4.LOCAL_DECL or S4.OBJECT),
            "ObjectClasses" to S4.EXPRESSION_BODY,
            "PropertyReference" to S4.FUNCTION_REF,
            "TestsInitializer" to S4.EXPRESSION_BODY,
    )
}
