/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.konan.serialization

import org.jetbrains.kotlin.backend.common.serialization.DeclarationTable
import org.jetbrains.kotlin.backend.common.serialization.GlobalDeclarationTable
import org.jetbrains.kotlin.builtins.DefaultBuiltIns
import org.jetbrains.kotlin.descriptors.impl.EmptyPackageFragmentDescriptor
import org.jetbrains.kotlin.descriptors.impl.ModuleDescriptorImpl
import org.jetbrains.kotlin.ir.TestIrBuiltins
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.impl.IrFactoryImpl
import org.jetbrains.kotlin.ir.declarations.impl.IrFileImpl
import org.jetbrains.kotlin.ir.declarations.impl.IrModuleFragmentImpl
import org.jetbrains.kotlin.ir.symbols.impl.IrFileSymbolImpl
import org.jetbrains.kotlin.ir.util.KotlinMangler
import org.jetbrains.kotlin.ir.util.NaiveSourceBasedFileEntryImpl
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.storage.LockBasedStorageManager
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DeclarationTableMemoizationTest {
    // Fixture idiom from IrSignatureClashTest.kt:51-72 — module + file + buildFun.
    // (Copied minimally here rather than reusing the shared testFixtures class, per the task's
    // instruction not to refactor shared testFixtures.)

    private class CountingMangler(private val delegate: KotlinMangler.IrMangler) :
        KotlinMangler.IrMangler by delegate {
        var exportedCalls = 0
        override fun IrDeclaration.isExported(compatibleMode: Boolean): Boolean {
            exportedCalls++
            return with(delegate) { this@isExported.isExported(compatibleMode) }
        }
    }

    private fun createIrModule(): IrModuleFragment {
        val moduleDescriptor = ModuleDescriptorImpl(
            Name.special("<testModule>"),
            LockBasedStorageManager("DeclarationTableMemoizationTest"),
            DefaultBuiltIns.Instance
        )
        return IrModuleFragmentImpl(moduleDescriptor)
    }

    private fun createIrFile(module: IrModuleFragment): IrFile {
        val fileEntry = NaiveSourceBasedFileEntryImpl("test.kt", lineStartOffsets = intArrayOf(0, 10, 25), maxOffset = 75)
        val packageFqName = FqName("org.sample")
        // A real (non-null) package-fragment descriptor is required: IrFileSymbolImpl.descriptor falls back to
        // casting `owner as IrDeclaration` when constructed with a null descriptor, and IrFile is not an
        // IrDeclaration — isFromCInteropLibrary() (which walks up to the package fragment) would otherwise
        // throw ClassCastException, independent of this task's changes.
        val packageFragmentDescriptor = EmptyPackageFragmentDescriptor(module.descriptor, packageFqName)
        return IrFileImpl(fileEntry, IrFileSymbolImpl(packageFragmentDescriptor), packageFqName, module).also { module.files += it }
    }

    // Named (not positional) so that this fork's name-based short-form destructuring
    // (`val (file, fn) = ...`, KT-19627) resolves `file`/`fn`/`table` by property name.
    private data class FunctionFixture(val file: IrFile, val fn: IrSimpleFunction)
    private data class KonanFixture(val file: IrFile, val table: KonanDeclarationTable, val fn: IrSimpleFunction)

    private fun createFunctionFixture(): FunctionFixture {
        val module = createIrModule()
        val file = createIrFile(module)
        val fn = IrFactoryImpl.buildFun {
            name = Name.identifier("foo")
            returnType = TestIrBuiltins.unitType
            startOffset = 0
            endOffset = 10
        }.apply { parent = file }
        file.declarations += fn
        return FunctionFixture(file, fn)
    }

    private fun createKonanFixture(): KonanFixture {
        val (file, fn) = createFunctionFixture()
        val global = KonanGlobalDeclarationTable(null)
        val table = KonanDeclarationTable(global)
        return KonanFixture(file, table, fn)
    }

    @Test
    fun exportWalkRunsOncePerDeclarationAndMode() {
        val mangler = CountingMangler(KonanManglerIr)
        val global = object : GlobalDeclarationTable(mangler) {}
        val table = DeclarationTable.Default(global)
        val (file, fn) = createFunctionFixture()
        // Under -ea, DeclarationTable.verifyMemoizedDecisions recomputes (and re-walks the mangler)
        // on every cache hit to verify it against the stored decision; with assertions off, a hit
        // is a plain lookup. Read the flag so this test holds under both.
        val verifyMemoizedDecisions = DeclarationTable::class.java
            .getDeclaredField("verifyMemoizedDecisions").apply { isAccessible = true }.getBoolean(table)
        val hitCost = if (verifyMemoizedDecisions) 1 else 0

        table.inFile(file) {
            table.signatureByDeclaration(fn, compatibleMode = false, recordInSignatureClashDetector = false)
            val after1 = mangler.exportedCalls
            table.signatureByDeclaration(fn, compatibleMode = false, recordInSignatureClashDetector = false)
            assertEquals(after1 + hitCost, mangler.exportedCalls)   // memo hit: no *new* decision, only the -ea recheck
            val afterHit = mangler.exportedCalls
            table.signatureByDeclaration(fn, compatibleMode = true, recordInSignatureClashDetector = false)
            val after2 = mangler.exportedCalls
            assertTrue(after2 > afterHit)                          // other mode: its own walk
            table.signatureByDeclaration(fn, compatibleMode = true, recordInSignatureClashDetector = false)
            assertEquals(after2 + hitCost, mangler.exportedCalls)   // and its own memo, same -ea rule
        }
    }

    @Test
    fun cinteropDecisionIsMemoized() {
        // No production seam for this one (a protected override point would exist only for the
        // test): observe the confined cache directly via reflection. Population is a direct
        // get-then-put on miss; the call-counting proof of the shared memo idiom is carried by
        // the export spy above.
        val global = KonanGlobalDeclarationTable(null)
        val table = KonanDeclarationTable(global)
        val (file, fn) = createFunctionFixture()
        val cacheField = KonanDeclarationTable::class.java
            .getDeclaredField("isFromCInteropLibraryCache").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val cache = cacheField.get(table) as Map<IrDeclaration, Boolean>
        table.inFile(file) {
            table.signatureByDeclaration(fn, compatibleMode = false, recordInSignatureClashDetector = false)
            assertEquals(mapOf<IrDeclaration, Boolean>(fn to false), HashMap(cache))  // decision stored on first call
            table.signatureByDeclaration(fn, compatibleMode = false, recordInSignatureClashDetector = false)
            assertEquals(mapOf<IrDeclaration, Boolean>(fn to false), HashMap(cache))  // unchanged on repeat
        }
    }

    @Test
    fun repeatedSignatureByDeclarationIsStableAcrossModes() {
        // equality pin across modes (the equivalence angle, green before AND after)
        val (file, table, fn) = createKonanFixture()
        table.inFile(file) {
            assertEquals(
                table.signatureByDeclaration(fn, compatibleMode = false, recordInSignatureClashDetector = false),
                table.signatureByDeclaration(fn, compatibleMode = false, recordInSignatureClashDetector = false))
            assertEquals(
                table.signatureByDeclaration(fn, compatibleMode = true, recordInSignatureClashDetector = false),
                table.signatureByDeclaration(fn, compatibleMode = true, recordInSignatureClashDetector = false))
        }
    }
}
