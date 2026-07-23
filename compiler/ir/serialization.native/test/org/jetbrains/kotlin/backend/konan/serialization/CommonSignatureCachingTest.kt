/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.konan.serialization

import org.jetbrains.kotlin.ir.util.IdSignature
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CommonSignatureCachingTest {
    private fun sig(pkg: String, fqn: String, id: Long? = null, mask: Long = 0L) =
        IdSignature.CommonSignature(pkg, fqn, id, mask, null)

    @Test
    fun derivedFieldsMatchSpec() {
        val s = sig("io.ktor.client", "HttpClient.execute", id = 42L)
        assertEquals("execute", s.shortName)
        assertEquals("HttpClient", s.firstNameSegment)
        assertEquals(listOf("HttpClient", "execute"), s.nameSegments)
        assertEquals("io.ktor.client", s.packageFqName().asString())
        val topLevelOnly = sig("a.b", "C")
        assertEquals("C", topLevelOnly.shortName)
        assertEquals("C", topLevelOnly.firstNameSegment)
        assertEquals(listOf("C"), topLevelOnly.nameSegments)
    }

    @Test
    fun topLevelSignatureEquivalence() {
        // nested: new CommonSignature(pkg, firstSegment, null, adaptedMask, null)
        val nested = sig("a.b", "C.d.e", id = 7L)
        val top = nested.topLevelSignature()
        val expected = sig("a.b", "C")
        assertEquals(expected, top)
        // package signature: returns this
        val pkg = sig("a.b", "")
        assertSame(pkg, pkg.topLevelSignature())
        // single-segment with unchanged mask: returns this (existing fast path preserved)
        val single = sig("a.b", "C", id = 1L)
        assertSame(single, single.topLevelSignature())
    }

    @Test
    fun topLevelSignatureIsCachedInstance() {
        val nested = sig("a.b", "C.d", id = 7L)
        assertSame(nested.topLevelSignature(), nested.topLevelSignature()) // RED before change
    }

    @Test
    fun topLevelSignatureAdaptsNonRecursiveMaskFlags() {
        // Read IdSignature.Flags and pick a flag with recursive == false; set its bit.
        val nonRecursiveBit = 1L shl IdSignature.Flags.entries.first { !it.recursive }.ordinal
        val s = sig("a.b", "C", id = 1L, mask = nonRecursiveBit)
        val top = s.topLevelSignature() as IdSignature.CommonSignature
        // flags() is `protected` on IdSignature/CommonSignature and unreachable from this
        // package; CommonSignature.flags() is defined as `= mask`, so assert on the public
        // `mask` property instead — identical value, no access-modifier change needed.
        // PINNED_ADAPTED_MASK captured by running this expression against the unmodified
        // (pre-change) IdSignature.kt: a probe asserting -1L failed with "expected: <-1>
        // but was: <0>", so the actual pre-change value is 0L.
        val PINNED_ADAPTED_MASK = 0L
        assertEquals(PINNED_ADAPTED_MASK, top.mask)
        assertEquals("C", top.declarationFqName)
        assertEquals(null, top.id)
    }

    @Test
    fun equalsAndHashCodeUnchanged() {
        val a = sig("p", "A.b", id = 1L, mask = 2L)
        val b = sig("p", "A.b", id = 1L, mask = 2L)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, sig("p", "A.b", id = 2L, mask = 2L))
    }
}
