/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.konan.driver.phases

/**
 * Produced-feature table for the S4 exploration prototype: the constructs each lowering can introduce into a
 * file it runs on. Kept separate from [S4] because in a real implementation these belong next to (or declared
 * by) the passes themselves.
 *
 * Seeded empirically from `KONAN_S4=produce` on the Ktor/linuxX64 world. Empirical ≠ exhaustive — see the
 * dossier; `KONAN_S4=count`'s `stale` column is the check that the table is complete for a given workload.
 */
internal object S4Produced {
    val TABLE: Map<String, Int> = emptyMap()
}
