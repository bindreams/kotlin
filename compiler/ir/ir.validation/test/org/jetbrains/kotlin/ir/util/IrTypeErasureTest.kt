/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.ir.util

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.builders.declarations.addTypeParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrTypeParameter
import org.jetbrains.kotlin.ir.declarations.impl.IrFactoryImpl
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrStarProjection
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.IrTypeArgument
import org.jetbrains.kotlin.ir.types.IrTypeProjection
import org.jetbrains.kotlin.ir.types.SimpleTypeNullability
import org.jetbrains.kotlin.ir.types.impl.IrSimpleTypeImpl
import org.jetbrains.kotlin.ir.types.impl.IrStarProjectionImpl
import org.jetbrains.kotlin.ir.types.impl.makeTypeProjection
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.types.Variance
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

/**
 * [eraseTypeParameters] reuses its receiver when no type argument actually erases. These tests pin that against
 * [eagerlyErased], a copy of the unconditional-rebuild implementation it replaced.
 */
class IrTypeErasureTest {

    private fun irClass(name: String, kind: ClassKind = ClassKind.CLASS): IrClass =
        IrFactoryImpl.buildClass {
            this.name = Name.identifier(name)
            this.kind = kind
        }

    private fun IrClass.type(
        vararg arguments: IrTypeArgument,
        nullability: SimpleTypeNullability = SimpleTypeNullability.DEFINITELY_NOT_NULL,
    ): IrSimpleType = IrSimpleTypeImpl(symbol, nullability, arguments.toList(), emptyList())

    private fun IrTypeParameter.type(): IrSimpleType =
        IrSimpleTypeImpl(symbol, SimpleTypeNullability.NOT_SPECIFIED, emptyList(), emptyList())

    private val numberClass = irClass("Number")
    private val stringClass = irClass("String")
    private val listClass = irClass("List").apply { addTypeParameter { name = Name.identifier("E") } }
    private val boxClass = irClass("Box").apply { addTypeParameter { name = Name.identifier("T") } }

    /** A type parameter `T : Number`, declared on a class so [erasedUpperBound] resolves. */
    private val typeParameter: IrTypeParameter =
        irClass("Owner").addTypeParameter {
            name = Name.identifier("T")
        }.apply { superTypes = listOf(numberClass.type()) }

    // The implementation as it was before the reuse-the-receiver fast path, kept as the differential oracle.
    private fun IrType.eagerlyErased(): IrType = when (this) {
        is IrSimpleType -> when (val owner = classifier.owner) {
            is IrClass -> IrSimpleTypeImpl(classifier, nullability, arguments.map { it.eagerlyErased() }, annotations)
            is IrTypeParameter -> IrSimpleTypeImpl(
                owner.erasedUpperBound.symbol,
                isNullable(),
                List(owner.erasedUpperBound.typeParameters.size) { IrStarProjectionImpl },
                owner.annotations,
            )
            else -> error("Unexpected classifier: $owner")
        }
        else -> error("Unexpected type: $this")
    }

    private fun IrTypeArgument.eagerlyErased(): IrTypeArgument = when (this) {
        is IrStarProjection -> this
        is IrTypeProjection -> makeTypeProjection(type.eagerlyErased(), variance)
    }

    private val nothingToErase: List<IrSimpleType>
        get() = listOf(
            numberClass.type(),
            numberClass.type(nullability = SimpleTypeNullability.MARKED_NULLABLE),
            listClass.type(stringClass.type()),
            listClass.type(IrStarProjectionImpl),
            boxClass.type(listClass.type(stringClass.type())),
        )

    private val somethingToErase: List<IrSimpleType>
        get() = listOf(
            typeParameter.type(),
            listClass.type(typeParameter.type()),
            boxClass.type(listClass.type(typeParameter.type())),
        )

    @Test
    fun `types with nothing to erase are returned unchanged`() {
        val samples = nothingToErase
        for (index in samples.indices) {
            val type = samples[index]
            assertSame(type, type.eraseTypeParameters(), "expected the receiver back for sample $index")
        }
    }

    @Test
    fun `erasure agrees with the eager rebuild it replaced`() {
        val samples = nothingToErase + somethingToErase
        for (index in samples.indices) {
            val type = samples[index]
            assertEquals(type.eagerlyErased(), type.eraseTypeParameters(), "erasure differs for sample $index")
        }
    }

    @Test
    fun `a type parameter argument is erased to its upper bound`() {
        val type = listClass.type(typeParameter.type())
        val erased = type.eraseTypeParameters()
        assertNotSame(type, erased)
        assertEquals(listOf<IrTypeArgument>(numberClass.type()), (erased as IrSimpleType).arguments)
    }

    @Test
    fun `a variant projection is rebuilt, matching the previous behaviour`() {
        // makeTypeProjection canonicalizes IN/OUT projections into fresh objects, so the argument is never
        // identical to the original and the enclosing type is rebuilt exactly as before.
        val type = listClass.type(makeTypeProjection(stringClass.type(), Variance.OUT_VARIANCE))
        val erased = type.eraseTypeParameters()
        assertNotSame(type, erased)
        assertEquals(type.eagerlyErased(), erased)
    }

    @Test
    fun `NOT_SPECIFIED nullability on a class classifier is normalized, not preserved by the fast path`() {
        // The only construction path normalizes NOT_SPECIFIED to DEFINITELY_NOT_NULL for class classifiers
        // (IrSimpleTypeImpl.kt), which is why the fast path may return the receiver at all. If that ever changes,
        // this fails and the `nullability != NOT_SPECIFIED` guard in eraseTypeParameters becomes load-bearing.
        val type = numberClass.type(nullability = SimpleTypeNullability.NOT_SPECIFIED)
        assertEquals(SimpleTypeNullability.DEFINITELY_NOT_NULL, type.nullability)
        assertSame(type, type.eraseTypeParameters())
    }
}
