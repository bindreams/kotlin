/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.konan.serialization

import org.jetbrains.kotlin.builtins.DefaultBuiltIns
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.impl.EmptyPackageFragmentDescriptor
import org.jetbrains.kotlin.descriptors.impl.ModuleDescriptorImpl
import org.jetbrains.kotlin.ir.TestIrBuiltins
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.declarations.IrDeclarationOrigin
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.createEmptyExternalPackageFragment
import org.jetbrains.kotlin.ir.declarations.impl.IrFactoryImpl
import org.jetbrains.kotlin.ir.declarations.impl.IrFileImpl
import org.jetbrains.kotlin.ir.declarations.impl.IrModuleFragmentImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrAnnotationImpl
import org.jetbrains.kotlin.ir.symbols.impl.IrConstructorSymbolImpl
import org.jetbrains.kotlin.ir.symbols.impl.IrFileSymbolImpl
import org.jetbrains.kotlin.ir.util.NaiveSourceBasedFileEntryImpl
import org.jetbrains.kotlin.ir.util.addChild
import org.jetbrains.kotlin.ir.util.createThisReceiverParameter
import org.jetbrains.kotlin.ir.util.defaultType
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.NativeStandardInteropNames
import org.jetbrains.kotlin.name.SpecialNames
import org.jetbrains.kotlin.storage.LockBasedStorageManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Covers the untested TRUE branch of [ObjCFunctionNameMangleComputer.valueParameterPrefixEnabled]:
 * `computePlatformSpecificValueParameterPrefix`'s `enabled` path (`"${parameter.name}:"` per regular
 * parameter), memoized across the N parameters of one function.
 *
 * Uses `@ObjCFactory`, not `@ObjCMethod`: `hasObjCFactoryAnnotation()` also enables the parameter prefix,
 * but — unlike `hasObjCMethodAnnotation()` — is never consulted by `getObjCMethodInfo()`. That keeps
 * `computePlatformSpecificFunctionName()` returning null (no interop metadata needed) so `mangleFunction`
 * falls through to `mangleSignature`, where the prefix is actually appended; an `@ObjCMethod`-only fixture
 * would instead short-circuit into the platform-function-name path and never reach it.
 */
class ObjCParameterPrefixMangleTest {
    private fun createIrModule(): IrModuleFragment {
        val moduleDescriptor = ModuleDescriptorImpl(
            Name.special("<testModule>"),
            LockBasedStorageManager("ObjCParameterPrefixMangleTest"),
            DefaultBuiltIns.Instance
        )
        return IrModuleFragmentImpl(moduleDescriptor)
    }

    @Test
    fun valueParameterPrefixEnabledTrueBranchIsAppliedAndStable() {
        val module = createIrModule()
        val fileEntry = NaiveSourceBasedFileEntryImpl("test.kt", lineStartOffsets = intArrayOf(0), maxOffset = 50)
        val packageFqName = FqName("org.sample")
        val packageFragmentDescriptor = EmptyPackageFragmentDescriptor(module.descriptor, packageFqName)
        val file = IrFileImpl(fileEntry, IrFileSymbolImpl(packageFragmentDescriptor), packageFqName, module)
            .also { module.files += it }

        // @ObjCFactory annotation class, parented in an external package fragment at its real
        // package (kotlinx.cinterop) so IrClass.classId resolves to NativeStandardInteropNames.objCFactoryClassId.
        val cinteropFragment = createEmptyExternalPackageFragment(module, NativeStandardInteropNames.cInteropPackage)
        val annotationClass = IrFactoryImpl.buildClass {
            name = NativeStandardInteropNames.objCFactoryClassId.shortClassName
        }.apply {
            parent = cinteropFragment
            createThisReceiverParameter()
        }
        val annotationConstructor = IrFactoryImpl.createConstructor(
            startOffset = 0,
            endOffset = 0,
            origin = IrDeclarationOrigin.DEFINED,
            name = SpecialNames.INIT,
            visibility = DescriptorVisibilities.PUBLIC,
            isInline = false,
            isExpect = false,
            returnType = null,
            symbol = IrConstructorSymbolImpl(),
            isPrimary = true,
        )
        annotationClass.addChild(annotationConstructor)

        val fn = IrFactoryImpl.buildFun {
            name = Name.identifier("foo")
            returnType = TestIrBuiltins.unitType
        }.apply {
            parent = file
            addValueParameter { name = Name.identifier("a"); type = TestIrBuiltins.stringType }
            addValueParameter { name = Name.identifier("b"); type = TestIrBuiltins.stringType }
            annotations = listOf(
                IrAnnotationImpl(
                    startOffset = 0,
                    endOffset = 0,
                    type = annotationClass.defaultType,
                    symbol = annotationConstructor.symbol,
                    typeArgumentsCount = 0,
                    constructorTypeArgumentsCount = 0,
                )
            )
        }
        file.declarations += fn

        // Confirm the fixture actually triggers the true branch via the same lookup the production
        // code uses, and that the plain function-name path is not taken (see class KDoc).
        val computer = IrObjCFunctionNameMangleComputer(fn)
        assertTrue(computer.hasObjCFactoryAnnotation())
        assertEquals(null, computer.getObjCMethodInfo())

        // Oracle, hand-derived from the MangleConstant grammar (ObjCFunctionNameMangleComputer.kt:62-67:
        // enabled -> "${parameter.name}:" per regular parameter), the same grammar as
        // NativeIrManglerEquivalenceTest's fixture (1) derivation, with the parameter prefix inserted:
        //  - mangleFunction: SIGNATURE mode suppresses appendName/FUNCTION_NAME_PREFIX; platform function
        //    name is null (asserted above) -> own name "foo".
        //  - regular params: prefix "a:"/"b:" (computePlatformSpecificValueParameterPrefix, enabled=true)
        //    then the type mangle "kotlin.String", joined by ';' -> "(a:kotlin.String;b:kotlin.String)".
        //  - type params: "{}"; return type Unit suppressed; no platform suffix.
        val expected = "foo(a:kotlin.String;b:kotlin.String){}"
        val first = with(KonanManglerIr) { fn.signatureString(compatibleMode = false) }
        assertEquals(expected, first)
        assertTrue(first.contains("(a:kotlin.String"))
        assertTrue(first.contains(";b:kotlin.String"))

        // Stability across two computations: same memoized decision, same output.
        val second = with(KonanManglerIr) { fn.signatureString(compatibleMode = false) }
        assertEquals(first, second)
    }
}
