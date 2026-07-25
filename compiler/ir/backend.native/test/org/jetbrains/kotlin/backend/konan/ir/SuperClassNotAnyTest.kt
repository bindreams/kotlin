/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.konan.ir

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.impl.IrFactoryImpl
import org.jetbrains.kotlin.ir.symbols.impl.IrClassSymbolImpl
import org.jetbrains.kotlin.ir.symbols.impl.IrTypeParameterSymbolImpl
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.SimpleTypeNullability
import org.jetbrains.kotlin.ir.types.impl.IrSimpleTypeImpl
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.utils.atMostOne
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * [getSuperClassNotAny] hand-rolls what `superClasses.map { it.owner }.atMostOne { … }` did, to avoid that chain's
 * intermediate lists on a hot path. These tests pin the parts of the contract a rewrite can silently drop: which
 * supertype is picked, and how a malformed supertype list fails.
 */
class SuperClassNotAnyTest {

    private fun irClass(name: String, kind: ClassKind = ClassKind.CLASS): IrClass =
        IrFactoryImpl.buildClass {
            this.name = Name.identifier(name)
            this.kind = kind
        }

    private fun IrClass.type(): IrSimpleType =
        IrSimpleTypeImpl(symbol, SimpleTypeNullability.DEFINITELY_NOT_NULL, emptyList(), emptyList())

    private val unboundClassType: IrSimpleType
        get() = IrSimpleTypeImpl(IrClassSymbolImpl(), SimpleTypeNullability.DEFINITELY_NOT_NULL, emptyList(), emptyList())

    private val typeParameterType: IrSimpleType
        get() = IrSimpleTypeImpl(IrTypeParameterSymbolImpl(), SimpleTypeNullability.NOT_SPECIFIED, emptyList(), emptyList())

    @Test
    fun `the single class supertype is returned, interfaces ignored`() {
        val superClass = irClass("Base")
        val subject = irClass("Sub").apply {
            superTypes = listOf(irClass("I1", ClassKind.INTERFACE).type(), superClass.type(), irClass("I2", ClassKind.INTERFACE).type())
        }
        assertSame(superClass, subject.getSuperClassNotAny())
    }

    @Test
    fun `null when there is no class supertype`() {
        val subject = irClass("Sub").apply {
            superTypes = listOf(irClass("I1", ClassKind.INTERFACE).type(), irClass("I2", ClassKind.INTERFACE).type())
        }
        assertNull(subject.getSuperClassNotAny())
    }

    @Test
    fun `null when there are no supertypes at all`() {
        assertNull(irClass("Sub").getSuperClassNotAny())
    }

    @Test
    fun `two class supertypes throw atMostOne's exception verbatim`() {
        val subject = irClass("Sub").apply { superTypes = listOf(irClass("A").type(), irClass("B").type()) }
        val expected = assertFailsWith<IllegalArgumentException> {
            listOf(1, 2).atMostOneForComparison()
        }
        val actual = assertFailsWith<IllegalArgumentException> {
            subject.getSuperClassNotAny()
        }
        assertEquals(expected.message, actual.message)
    }

    @Test
    fun `ambiguity is only reported after every supertype has been resolved`() {
        // Two class supertypes make the result ambiguous, but a third, malformed supertype must still be reached:
        // the original chain resolved all classifiers before `atMostOne` could complain.
        val subject = irClass("Sub").apply {
            superTypes = listOf(irClass("A").type(), irClass("B").type(), typeParameterType)
        }
        assertFailsWith<ClassCastException> {
            subject.getSuperClassNotAny()
        }
    }

    @Test
    fun `classifiers of all supertypes are resolved before any owner is`() {
        // The first supertype's symbol is unbound (its `owner` throws), the second one's classifier is not a class
        // (the cast throws). The staged original resolved every classifier first, so the cast failure comes first.
        val subject = irClass("Sub").apply { superTypes = listOf(unboundClassType, typeParameterType) }
        assertFailsWith<ClassCastException> {
            subject.getSuperClassNotAny()
        }
    }

    /** `atMostOne`'s own failure, so the expected message is never spelled out here. */
    private fun List<Int>.atMostOneForComparison(): Int? =
        org.jetbrains.kotlin.utils.atMostOne { it > 0 }
}
