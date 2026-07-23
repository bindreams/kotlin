/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.konan.serialization

import org.jetbrains.kotlin.backend.common.serialization.ByteArrayScratch
import org.jetbrains.kotlin.backend.common.serialization.cityHash64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CityHashEquivalenceTest {
    @Test
    fun scratchEncodingMatchesToByteArrayReference() {
        val samples = listOf(
            "", "a", "kotlin.String", "x".repeat(63), "x".repeat(64), "x".repeat(65),
            "x".repeat(1000),
            "päckage.nàme.functiøn",          // 2-byte UTF-8
            "包名.函数",                        // 3-byte UTF-8
            "emoji😀name",           // surrogate pair (4-byte UTF-8)
            "broken\uD800surrogate",           // unpaired surrogate: must match String.toByteArray (replacement char)
        )
        val scratch = ByteArrayScratch()
        for (s in samples) {
            assertEquals(s.cityHash64(), cityHash64(s, scratch), "mismatch for: $s")
        }
    }

    @Test
    fun randomizedEquivalence() {
        val rnd = java.util.Random(42)  // fixed seed: deterministic test
        val scratch = ByteArrayScratch()
        repeat(10_000) {
            val len = rnd.nextInt(200)
            val s = buildString { repeat(len) { append(rnd.nextInt(0xD7FF).toChar()) } }
            assertEquals(s.cityHash64(), cityHash64(s, scratch), "mismatch for: $s")
        }
    }
}
