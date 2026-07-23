/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.konan.serialization

import org.jetbrains.kotlin.ir.symbols.FqNameEqualityChecker
import org.jetbrains.kotlin.ir.symbols.impl.IrClassSymbolImpl
import org.jetbrains.kotlin.ir.types.SimpleTypeNullability
import org.jetbrains.kotlin.ir.types.impl.IrSimpleTypeImpl
import org.jetbrains.kotlin.ir.types.impl.makeTypeProjection
import org.jetbrains.kotlin.ir.util.IdSignature
import org.jetbrains.kotlin.types.Variance
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class IrSimpleTypeHashCodeTest {
    private fun classSymbol(fqName: String): IrClassSymbolImpl {
        val dot = fqName.lastIndexOf('.')
        val sig = IdSignature.CommonSignature(
            packageFqName = if (dot < 0) "" else fqName.substring(0, dot),
            declarationFqName = fqName.substring(dot + 1),
            id = null, mask = 0L, description = null,
        )
        return IrClassSymbolImpl(descriptor = null, signature = sig)
    }

    private fun referenceHash(type: org.jetbrains.kotlin.ir.types.IrSimpleType): Int =
        (FqNameEqualityChecker.getHashCode(type.classifier) * 31 +
                type.nullability.hashCode()) * 31 + type.arguments.hashCode()

    // NOTE on oracles: a literal golden hash is impossible — SimpleTypeNullability is an
    // enum whose hashCode is identity-based and differs per JVM run. referenceHash is a
    // transcription of the PRE-CHANGE implementation, so this suite is refactor
    // characterization ONLY; baseline correctness is carried by the existing signature
    // suites and Task 9's klib dump-signatures/dump-ir equivalence — those are the
    // actual oracles. The caching itself is observed via reflection below.
    @Test
    fun hashMatchesLegacyFormulaAndIsStable() {
        val string = IrSimpleTypeImpl(classSymbol("kotlin.String"), false, emptyList(), emptyList())
        val listOfString = IrSimpleTypeImpl(
            classSymbol("kotlin.collections.List"), true,
            listOf(makeTypeProjection(string, Variance.INVARIANT)), emptyList(),
        )
        for (type in listOf(string, listOfString)) {
            val expected = referenceHash(type)
            assertEquals(expected, type.hashCode())
            assertEquals(expected, type.hashCode())
        }
    }

    @Test
    fun equalTypesHaveEqualHashes() {
        val a = IrSimpleTypeImpl(classSymbol("kotlin.Int"), false, emptyList(), emptyList())
        val b = IrSimpleTypeImpl(classSymbol("kotlin.Int"), false, emptyList(), emptyList())
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    private fun cachedHashField() =
        Class.forName("org.jetbrains.kotlin.ir.types.impl.IrAbstractSimpleType")
            .getDeclaredField("cachedHashCode").apply { isAccessible = true }

    @Test
    fun hashIsActuallyCached() {
        val type = IrSimpleTypeImpl(classSymbol("kotlin.Long"), false, emptyList(), emptyList())
        val field = cachedHashField()
        assertEquals(0, field.getInt(type))      // untouched before first call
        val h = type.hashCode()
        assertEquals(h, field.getInt(type))      // cache populated with the returned value
        assertEquals(h, type.hashCode())
    }

    @Test
    fun zeroHashRecomputesEveryCallAndStaysCorrect() {
        // Exercise the computed==0 branch (cache sentinel collision). All hash terms are
        // deterministic except the nullability enum's identity hash, so SOLVE for a
        // CommonSignature id at runtime that makes the total exactly 0:
        //   total = (classifierHash * 31 + nullabilityHash) * 31 + emptyArgsHash  (want 0)
        //   classifierHash = signature.hashCode()
        //     = ((pkgH * 31 + fqnH) * 31 + idHash) * 31 + maskHash
        //   Long.hashCode(id) == idHash exactly when id's high word is 0 (id = idHash zero-extended).
        // 31 is odd => invertible mod 2^32; Int arithmetic wraps, so solve directly.
        val inv31 = run { var x = 1; repeat(5) { x *= 2 - 31 * x }; x }   // Newton iteration mod 2^32
        val nullability = SimpleTypeNullability.DEFINITELY_NOT_NULL       // what the factory normalizes to for class symbols
        val emptyArgsHash = emptyList<Any>().hashCode()                   // == 1
        val wantedClassifierHash = ((0 - emptyArgsHash) * inv31 - nullability.hashCode()) * inv31
        val pkgH = "p".hashCode(); val fqnH = "C".hashCode()
        // classifierHash = ((pkgH*31 + fqnH)*31 + idHash)*31 + maskHash, so solving for idHash
        // needs an extra *31 on the (pkgH*31 + fqnH) term (three nested *31 multiplications).
        val idHash = (wantedClassifierHash - 0 /* maskHash of 0L */) * inv31 - (pkgH * 31 + fqnH) * 31
        val id = idHash.toLong() and 0xFFFFFFFFL
        val sig = IdSignature.CommonSignature("p", "C", id, 0L, null)
        assertEquals(wantedClassifierHash, sig.hashCode())                // midpoint check localizes arithmetic errors
        val type = IrSimpleTypeImpl(IrClassSymbolImpl(descriptor = null, signature = sig), false, emptyList(), emptyList())
        assertEquals(0, type.hashCode())
        assertEquals(0, type.hashCode())                                  // recompute branch: correct every call
        assertEquals(0, cachedHashField().getInt(type))                   // never cached: 0 stays the sentinel
    }
}
