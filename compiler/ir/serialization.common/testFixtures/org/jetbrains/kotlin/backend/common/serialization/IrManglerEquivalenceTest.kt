/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.common.serialization

import org.jetbrains.kotlin.builtins.DefaultBuiltIns
import org.jetbrains.kotlin.descriptors.impl.EmptyPackageFragmentDescriptor
import org.jetbrains.kotlin.descriptors.impl.ModuleDescriptorImpl
import org.jetbrains.kotlin.ir.TestIrBuiltins
import org.jetbrains.kotlin.ir.builders.declarations.addTypeParameter
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.declarations.buildProperty
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.impl.IrFactoryImpl
import org.jetbrains.kotlin.ir.declarations.impl.IrFileImpl
import org.jetbrains.kotlin.ir.declarations.impl.IrModuleFragmentImpl
import org.jetbrains.kotlin.ir.symbols.impl.IrFileSymbolImpl
import org.jetbrains.kotlin.ir.types.defaultType as typeParameterDefaultType
import org.jetbrains.kotlin.ir.util.NaiveSourceBasedFileEntryImpl
import org.jetbrains.kotlin.ir.util.createThisReceiverParameter
import org.jetbrains.kotlin.ir.util.defaultType as classDefaultType
import org.jetbrains.kotlin.ir.util.KotlinMangler
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames
import org.jetbrains.kotlin.storage.LockBasedStorageManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Equivalence-pinning tests for the IR name-mangling computers (see [BaseKotlinMangleComputer][org.jetbrains.kotlin.backend.common.serialization.mangle.BaseKotlinMangleComputer]).
 *
 * Golden strings are captured once from a known-good mangler revision and must never be regenerated after
 * a task changes mangler code; each optimization task landing in `mangle/` re-runs this suite unchanged to
 * prove observation-equivalence (identical [signatureString][KotlinMangler.signatureString] /
 * [mangleString][KotlinMangler.IrMangler.mangleString] output) between the pre- and post-change mangler.
 *
 * Reused (unmodified fixture list and contract) by later optimization tasks touching the same mangle computers.
 */
abstract class IrManglerEquivalenceTest {
    abstract val irMangler: KotlinMangler.IrMangler

    /**
     * Six fixtures exercising the shapes of the mangler that the hoist-out-of-parameter-loop optimization
     * (and later mangle-computer optimizations) touch:
     *
     * 1. top-level fun with 3 String params
     * 2. member fun in a class
     * 3. generic fun `<T>` in a generic class
     * 4. property with getter+setter in a nested class
     * 5. local-class-typed parameter (class nested in a function)
     * 6. parameter typed as a local class declared inside a *generic* function — mangling that parameter's
     *    type re-enters `mangleFunction`/`mangleType` (via the FQNAME sub-visit that names the local class by
     *    walking its parent chain) while the outer function's own parameter loop is still on the stack.
     */
    protected fun fixtures(): List<Pair<String, IrDeclaration>> {
        val module = createIrModule()
        val file = createIrFile(module)

        return listOf(
            "topLevelFunctionWithThreeStringParams" to buildTopLevelFunctionWithThreeStringParams(file),
            "memberFunctionInClass" to buildMemberFunctionInClass(file),
            "genericFunctionInGenericClass" to buildGenericFunctionInGenericClass(file),
            "propertyWithGetterSetterInNestedClass" to buildPropertyWithGetterSetterInNestedClass(file),
            "functionWithLocalClassParameter" to buildFunctionWithLocalClassParameter(file),
            "functionWithLocalClassInGenericFunctionParameter" to buildFunctionWithLocalClassInGenericFunctionParameter(file),
        )
    }

    // Fixture (1): fun foo(a: String, b: String, c: String): Unit, top-level in package org.sample.
    private fun buildTopLevelFunctionWithThreeStringParams(file: IrFile): IrSimpleFunction =
        IrFactoryImpl.buildFun {
            name = Name.identifier("foo")
            returnType = TestIrBuiltins.unitType
            startOffset = 0
            endOffset = 10
        }.apply {
            parent = file
            addValueParameter { name = Name.identifier("a"); type = TestIrBuiltins.stringType }
            addValueParameter { name = Name.identifier("b"); type = TestIrBuiltins.stringType }
            addValueParameter { name = Name.identifier("c"); type = TestIrBuiltins.stringType }
            file.declarations += this
        }

    // Fixture (2): class Container { fun member(x: Int): Boolean }
    private fun buildMemberFunctionInClass(file: IrFile): IrSimpleFunction {
        val klass = IrFactoryImpl.buildClass {
            name = Name.identifier("Container")
        }.apply {
            parent = file
            createThisReceiverParameter()
        }
        val fn = IrFactoryImpl.buildFun {
            name = Name.identifier("member")
            returnType = TestIrBuiltins.booleanType
            startOffset = 0
            endOffset = 10
        }.apply {
            parent = klass
            addValueParameter {
                name = SpecialNames.THIS
                type = klass.classDefaultType
            }.apply { kind = IrParameterKind.DispatchReceiver }
            addValueParameter { name = Name.identifier("x"); type = TestIrBuiltins.intType }
        }
        file.declarations += klass
        klass.declarations += fn
        return fn
    }

    // Fixture (3): class Box<E> { fun <T> transform(t: T): T }
    private fun buildGenericFunctionInGenericClass(file: IrFile): IrSimpleFunction {
        val klass = IrFactoryImpl.buildClass {
            name = Name.identifier("Box")
        }.apply {
            parent = file
        }
        klass.addTypeParameter("E", TestIrBuiltins.anyNType)
        klass.createThisReceiverParameter()

        val fn = IrFactoryImpl.buildFun {
            name = Name.identifier("transform")
            returnType = TestIrBuiltins.unitType // replaced below once T exists
            startOffset = 0
            endOffset = 10
        }.apply {
            parent = klass
            addValueParameter {
                name = SpecialNames.THIS
                type = klass.classDefaultType
            }.apply { kind = IrParameterKind.DispatchReceiver }
        }
        val typeParamT = fn.addTypeParameter("T", TestIrBuiltins.anyNType)
        fn.returnType = typeParamT.typeParameterDefaultType
        fn.addValueParameter { name = Name.identifier("t"); type = typeParamT.typeParameterDefaultType }

        klass.declarations += fn
        file.declarations += klass
        return fn
    }

    // Fixture (4): class Outer { class Inner { var prop: Int get() ...; set(value) ... } }
    private fun buildPropertyWithGetterSetterInNestedClass(file: IrFile): IrProperty {
        val outer = IrFactoryImpl.buildClass {
            name = Name.identifier("Outer")
        }.apply {
            parent = file
            createThisReceiverParameter()
        }
        val inner = IrFactoryImpl.buildClass {
            name = Name.identifier("Inner")
        }.apply {
            parent = outer
            createThisReceiverParameter()
        }
        val property = IrFactoryImpl.buildProperty {
            name = Name.identifier("prop")
            isVar = true
        }.apply {
            parent = inner
        }
        property.getter = IrFactoryImpl.buildFun {
            name = Name.special("<get-prop>")
            returnType = TestIrBuiltins.intType
            startOffset = 0
            endOffset = 10
        }.also { getter ->
            getter.correspondingPropertySymbol = property.symbol
            getter.parent = inner
            getter.addValueParameter {
                name = SpecialNames.THIS
                type = inner.classDefaultType
            }.apply { kind = IrParameterKind.DispatchReceiver }
        }
        property.setter = IrFactoryImpl.buildFun {
            name = Name.special("<set-prop>")
            returnType = TestIrBuiltins.unitType
            startOffset = 0
            endOffset = 10
        }.also { setter ->
            setter.correspondingPropertySymbol = property.symbol
            setter.parent = inner
            setter.addValueParameter {
                name = SpecialNames.THIS
                type = inner.classDefaultType
            }.apply { kind = IrParameterKind.DispatchReceiver }
            setter.addValueParameter { name = Name.identifier("value"); type = TestIrBuiltins.intType }
        }

        inner.declarations += property
        outer.declarations += inner
        file.declarations += outer
        return property
    }

    // Fixture (5): fun hostFunction() { class Local }; fun useLocal(p: Local)
    // `Local`'s parent is `hostFunction` itself (simulating a class local to a function), so mangling
    // `useLocal`'s parameter type re-enters the mangler's FQNAME sub-visit to name `Local` by walking up
    // through its function parent.
    private fun buildFunctionWithLocalClassParameter(file: IrFile): IrSimpleFunction {
        val hostFunction = IrFactoryImpl.buildFun {
            name = Name.identifier("hostFunction")
            returnType = TestIrBuiltins.unitType
            startOffset = 0
            endOffset = 10
        }.apply { parent = file }
        val localClass = IrFactoryImpl.buildClass {
            name = Name.identifier("Local")
        }.apply {
            parent = hostFunction
            createThisReceiverParameter()
        }
        val fn = IrFactoryImpl.buildFun {
            name = Name.identifier("useLocal")
            returnType = TestIrBuiltins.unitType
            startOffset = 0
            endOffset = 10
        }.apply {
            parent = file
            addValueParameter { name = Name.identifier("p"); type = localClass.classDefaultType }
        }
        file.declarations += hostFunction
        file.declarations += fn
        return fn
    }

    // Fixture (6): fun <T> genericHostFunction() { class LocalInGeneric }; fun useLocalInGeneric(p: LocalInGeneric)
    // Same shape as fixture (5), but the class-local-to-a-function is nested inside a *generic* function: naming
    // `LocalInGeneric` re-enters `mangleFunction` for `genericHostFunction`, which itself creates its own
    // (nested) platform-name computer and its own `typeParameterContainers` list, on a computer instance that is
    // a `copy()` of (but distinct from, sharing only `builder`) the one processing `useLocalInGeneric`'s
    // parameter loop.
    private fun buildFunctionWithLocalClassInGenericFunctionParameter(file: IrFile): IrSimpleFunction {
        val genericHostFunction = IrFactoryImpl.buildFun {
            name = Name.identifier("genericHostFunction")
            returnType = TestIrBuiltins.unitType
            startOffset = 0
            endOffset = 10
        }.apply { parent = file }
        genericHostFunction.addTypeParameter("T", TestIrBuiltins.anyNType)
        val localClass = IrFactoryImpl.buildClass {
            name = Name.identifier("LocalInGeneric")
        }.apply {
            parent = genericHostFunction
            createThisReceiverParameter()
        }
        val fn = IrFactoryImpl.buildFun {
            name = Name.identifier("useLocalInGeneric")
            returnType = TestIrBuiltins.unitType
            startOffset = 0
            endOffset = 10
        }.apply {
            parent = file
            addValueParameter { name = Name.identifier("p"); type = localClass.classDefaultType }
        }
        file.declarations += genericHostFunction
        file.declarations += fn
        return fn
    }

    private fun createIrModule(): IrModuleFragment {
        val moduleDescriptor = ModuleDescriptorImpl(
            Name.special("<testModule>"),
            LockBasedStorageManager("IrManglerEquivalenceTest"),
            DefaultBuiltIns.Instance
        )
        return IrModuleFragmentImpl(moduleDescriptor)
    }

    private fun createIrFile(module: IrModuleFragment): IrFile {
        val fileEntry = NaiveSourceBasedFileEntryImpl("test.kt", lineStartOffsets = intArrayOf(0, 10, 25), maxOffset = 75)
        val packageFqName = FqName("org.sample")
        // A real (non-null) package-fragment descriptor is required: IrFileSymbolImpl.descriptor falls back to
        // casting `owner as IrDeclaration` when constructed with a null descriptor, and IrFile is not an
        // IrDeclaration (see DeclarationTableMemoizationTest.kt for the same idiom and rationale).
        val packageFragmentDescriptor = EmptyPackageFragmentDescriptor(module.descriptor, packageFqName)
        return IrFileImpl(fileEntry, IrFileSymbolImpl(packageFragmentDescriptor), packageFqName, module).also { module.files += it }
    }

    @Test
    fun signatureStringsMatchGoldens() {
        val goldens = loadGoldens()
        // Named access (not short-form destructuring) — see IrManglerEquivalenceTest.fixtures() KDoc / task notes:
        // this fork resolves `val (a, b) = pair` by property name, and `Pair` exposes `first`/`second`, not
        // `name`/`declaration`.
        for (fixture in fixtures()) {
            val name = fixture.first
            val declaration = fixture.second
            assertEquals(goldens.getValue(name), with(irMangler) { declaration.signatureString(compatibleMode = false) }, name)
        }
    }

    @Test
    fun fullMangleStringsMatchGoldens() {
        val goldens = loadFullMangleGoldens()
        for (fixture in fixtures()) {
            val name = fixture.first
            val declaration = fixture.second
            assertEquals(goldens.getValue(name), with(irMangler) { declaration.mangleString(compatibleMode = false) }, name)
        }
    }

    /**
     * Expected [KotlinMangler.signatureString] per fixture name.
     *
     * Fixture (1)'s golden is independently hand-derived from the `MangleConstant` grammar (see the
     * derivation comment next to it in each concrete subclass) and therefore also verifies baseline
     * correctness, not just equivalence. Fixtures (2)-(6) are print-pinned from the unmodified mangler and
     * are equivalence-only characterization: this suite proves post-change output is byte-identical to
     * pre-change output for those shapes, not that the pre-change baseline itself is correct. Baseline
     * correctness for those shapes is carried by fixture (1)'s grammar derivation, the existing signature-clash
     * and unbound-IR signature suites, and Task 9's klib dump equivalence. Goldens must never be regenerated
     * after a task changes mangler code — regenerating them would defeat the pin.
     */
    protected abstract fun loadGoldens(): Map<String, String>

    /**
     * Expected [KotlinMangler.IrMangler.mangleString] per fixture name. Same pinning discipline and
     * equivalence-only scope as [loadGoldens] (see its doc); this is a second golden set because
     * `mangleString` (mode `FULL`) and `signatureString` (mode `SIGNATURE`) intentionally produce different
     * strings for the same declaration (the former includes the fully-qualified parent chain).
     */
    protected abstract fun loadFullMangleGoldens(): Map<String, String>
}
