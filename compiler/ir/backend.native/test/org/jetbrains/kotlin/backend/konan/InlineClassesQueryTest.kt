/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.konan

import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.impl.IrExternalPackageFragmentImpl
import org.jetbrains.kotlin.ir.declarations.impl.IrFactoryImpl
import org.jetbrains.kotlin.ir.symbols.impl.IrExternalPackageFragmentSymbolImpl
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.SimpleTypeNullability
import org.jetbrains.kotlin.ir.types.impl.IrSimpleTypeImpl
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * The `NativePointed` superclass walk behind [getInlinedClassNative] compares short names before building an FqName.
 * These tests pin what that shortcut must not change: which classes match, and that a class whose `parent` was never
 * initialized still fails instead of being walked past.
 */
class InlineClassesQueryTest {

    private val cinterop = IrExternalPackageFragmentImpl(IrExternalPackageFragmentSymbolImpl(), FqName("kotlinx.cinterop"))
    private val elsewhere = IrExternalPackageFragmentImpl(IrExternalPackageFragmentSymbolImpl(), FqName("com.example"))

    private fun irClass(name: String, packageFragment: IrExternalPackageFragmentImpl?, superClass: IrClass? = null): IrClass =
        IrFactoryImpl.buildClass {
            this.name = Name.identifier(name)
            this.kind = ClassKind.CLASS
        }.apply {
            if (packageFragment != null) parent = packageFragment
            if (superClass != null) superTypes = listOf(superClass.type())
        }

    private fun IrClass.type(): IrSimpleType =
        IrSimpleTypeImpl(symbol, SimpleTypeNullability.DEFINITELY_NOT_NULL, emptyList(), emptyList())

    @Test
    fun `a NativePointed subclass resolves to NativePointed`() {
        val nativePointed = irClass("NativePointed", cinterop)
        val subject = irClass("Pointed", cinterop, superClass = nativePointed)
        assertSame(nativePointed, subject.type().getInlinedClassNative())
    }

    @Test
    fun `a same-named class in another package does not match`() {
        val impostor = irClass("NativePointed", elsewhere)
        val subject = irClass("Pointed", elsewhere, superClass = impostor)
        assertNull(subject.type().getInlinedClassNative())
    }

    @Test
    fun `an ordinary hierarchy resolves to nothing`() {
        val base = irClass("Base", cinterop)
        val subject = irClass("Sub", cinterop, superClass = base)
        assertNull(subject.type().getInlinedClassNative())
    }

    @Test
    fun `a superclass whose parent was never initialized still fails`() {
        // The short-name comparison must not become an early exit that skips the parent walk: the FqName-based
        // original raised here, so this must too.
        val detached = irClass("Detached", packageFragment = null)
        val subject = irClass("Sub", cinterop, superClass = detached)
        assertFailsWith<IllegalStateException> {
            subject.type().getInlinedClassNative()
        }
    }
}
