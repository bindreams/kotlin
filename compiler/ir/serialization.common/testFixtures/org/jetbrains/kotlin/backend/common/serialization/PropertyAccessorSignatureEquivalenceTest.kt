/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.common.serialization

import org.jetbrains.kotlin.backend.common.serialization.signature.PublicIdSignatureComputer
import org.jetbrains.kotlin.builtins.DefaultBuiltIns
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.descriptors.DescriptorVisibility
import org.jetbrains.kotlin.descriptors.impl.EmptyPackageFragmentDescriptor
import org.jetbrains.kotlin.descriptors.impl.ModuleDescriptorImpl
import org.jetbrains.kotlin.ir.TestIrBuiltins
import org.jetbrains.kotlin.ir.builders.declarations.addTypeParameter
import org.jetbrains.kotlin.ir.builders.declarations.addValueParameter
import org.jetbrains.kotlin.ir.builders.declarations.buildClass
import org.jetbrains.kotlin.ir.builders.declarations.buildField
import org.jetbrains.kotlin.ir.builders.declarations.buildFun
import org.jetbrains.kotlin.ir.builders.declarations.buildProperty
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.declarations.IrDeclarationContainer
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrField
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.impl.IrFactoryImpl
import org.jetbrains.kotlin.ir.declarations.impl.IrFileImpl
import org.jetbrains.kotlin.ir.declarations.impl.IrModuleFragmentImpl
import org.jetbrains.kotlin.ir.symbols.impl.IrFileSymbolImpl
import org.jetbrains.kotlin.ir.util.IdSignature
import org.jetbrains.kotlin.ir.util.KotlinMangler
import org.jetbrains.kotlin.ir.util.NaiveSourceBasedFileEntryImpl
import org.jetbrains.kotlin.ir.util.createThisReceiverParameter
import org.jetbrains.kotlin.ir.util.defaultType as classDefaultType
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.SpecialNames
import org.jetbrains.kotlin.storage.LockBasedStorageManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Equivalence-pinning tests for accessor-signature seeding in
 * [org.jetbrains.kotlin.backend.common.serialization.signature.PublicIdSignatureComputer]: a
 * [PublicIdSignatureComputer] built with a `cachedSignatureLookup` that already knows a property's signature
 * must compute byte-identical getter/setter/backing-field signatures to a computer with no cache at all — for
 * every shape below, and also for the cases where seeding must be skipped (composite/private signatures,
 * description-stripped cached signatures) and the full visit falls back in.
 */
abstract class PropertyAccessorSignatureEquivalenceTest {
    abstract val irMangler: KotlinMangler.IrMangler

    // Named (not positional) so that this fork's name-based short-form destructuring resolves fields by name.
    protected data class PropertyFixture(
        val name: String,
        val file: IrFile,
        val property: IrProperty,
        val getter: IrSimpleFunction,
        val setter: IrSimpleFunction?,
        val field: IrField,
    )

    private fun createIrModule(testName: String): IrModuleFragment {
        val moduleDescriptor = ModuleDescriptorImpl(
            Name.special("<testModule>"),
            LockBasedStorageManager(testName),
            DefaultBuiltIns.Instance
        )
        return IrModuleFragmentImpl(moduleDescriptor)
    }

    // Idiom from IrManglerEquivalenceTest.kt / DeclarationTableMemoizationTest.kt: a real (non-null)
    // package-fragment descriptor is required, or IrFileSymbolImpl.descriptor's fallback cast (IrFile is not
    // an IrDeclaration) throws.
    private fun createIrFile(module: IrModuleFragment, packageFqName: FqName = FqName("org.sample")): IrFile {
        val fileEntry = NaiveSourceBasedFileEntryImpl("test.kt", lineStartOffsets = intArrayOf(0, 10, 25), maxOffset = 75)
        val packageFragmentDescriptor = EmptyPackageFragmentDescriptor(module.descriptor, packageFqName)
        return IrFileImpl(fileEntry, IrFileSymbolImpl(packageFragmentDescriptor), packageFqName, module).also { module.files += it }
    }

    // Property + getter (+ setter, if `isVar`) + backing field, all wired via `correspondingPropertySymbol`.
    // `parent` is either the enclosing `IrFile` (top-level) or an `IrClass` (member); a dispatch receiver is
    // added to the accessors only for the class case. Idiom from IrSignatureClashTest.kt:159-232.
    private fun buildPropertyFixture(
        file: IrFile,
        parent: IrDeclarationParent,
        name: String,
        isVar: Boolean,
        visibility: DescriptorVisibility = DescriptorVisibilities.PUBLIC,
        isExpect: Boolean = false,
    ): PropertyFixture {
        val property = IrFactoryImpl.buildProperty {
            this.name = Name.identifier(name)
            this.isVar = isVar
            this.visibility = visibility
            this.isExpect = isExpect
        }.apply { this.parent = parent }

        fun IrSimpleFunction.addDispatchReceiverIfMember() {
            if (parent is IrClass) {
                addValueParameter {
                    this.name = SpecialNames.THIS
                    type = parent.classDefaultType
                }.apply { kind = IrParameterKind.DispatchReceiver }
            }
        }

        val getter = IrFactoryImpl.buildFun {
            this.name = Name.special("<get-$name>")
            returnType = TestIrBuiltins.intType
            startOffset = 0
            endOffset = 10
        }.apply {
            correspondingPropertySymbol = property.symbol
            this.parent = parent
            addDispatchReceiverIfMember()
        }
        property.getter = getter

        val setter = if (isVar) {
            IrFactoryImpl.buildFun {
                this.name = Name.special("<set-$name>")
                returnType = TestIrBuiltins.unitType
                startOffset = 0
                endOffset = 10
            }.apply {
                correspondingPropertySymbol = property.symbol
                this.parent = parent
                addDispatchReceiverIfMember()
                addValueParameter { this.name = Name.identifier("value"); type = TestIrBuiltins.intType }
            }.also { property.setter = it }
        } else null

        val field = IrFactoryImpl.buildField {
            this.name = Name.identifier(name)
            type = TestIrBuiltins.intType
        }.apply {
            correspondingPropertySymbol = property.symbol
            this.parent = parent
        }
        property.backingField = field

        (parent as IrDeclarationContainer).declarations += property

        return PropertyFixture(name, file, property, getter, setter, field)
    }

    private fun topLevelValFixture(): PropertyFixture {
        val file = createIrFile(createIrModule("topLevelVal"))
        return buildPropertyFixture(file, file, "topLevelVal", isVar = false)
    }

    private fun topLevelVarFixture(): PropertyFixture {
        val file = createIrFile(createIrModule("topLevelVar"))
        return buildPropertyFixture(file, file, "topLevelVar", isVar = true)
    }

    private fun memberValFixture(): PropertyFixture {
        val file = createIrFile(createIrModule("memberVal"))
        val klass = IrFactoryImpl.buildClass { name = Name.identifier("Container") }.apply {
            parent = file
            createThisReceiverParameter()
        }
        file.declarations += klass
        return buildPropertyFixture(file, klass, "memberVal", isVar = false)
    }

    // Also used standalone by descriptionlessCachedSignatureFallsBackToFullVisit — a fresh, self-contained
    // module/file/class per call, independent of propertyFixtures()'s own instances.
    protected fun memberVarFixture(): PropertyFixture {
        val file = createIrFile(createIrModule("memberVar"))
        val klass = IrFactoryImpl.buildClass { name = Name.identifier("Container") }.apply {
            parent = file
            createThisReceiverParameter()
        }
        file.declarations += klass
        return buildPropertyFixture(file, klass, "memberVar", isVar = true)
    }

    private fun nestedClassVarFixture(): PropertyFixture {
        val file = createIrFile(createIrModule("nestedClassVar"))
        val outer = IrFactoryImpl.buildClass { name = Name.identifier("Outer") }.apply {
            parent = file
            createThisReceiverParameter()
        }
        val inner = IrFactoryImpl.buildClass { name = Name.identifier("Inner") }.apply {
            parent = outer
            createThisReceiverParameter()
        }
        file.declarations += outer
        outer.declarations += inner
        return buildPropertyFixture(file, inner, "nestedVar", isVar = true)
    }

    private fun genericClassVarFixture(): PropertyFixture {
        val file = createIrFile(createIrModule("genericClassVar"))
        val klass = IrFactoryImpl.buildClass { name = Name.identifier("Box") }.apply { parent = file }
        klass.addTypeParameter("E", TestIrBuiltins.anyNType)
        klass.createThisReceiverParameter()
        file.declarations += klass
        return buildPropertyFixture(file, klass, "genericVar", isVar = true)
    }

    // Top-level + private: visitProperty's build() takes the isTopLevelPrivate branch, producing a
    // CompositeSignature (file signature + local signature), never a plain CommonSignature. Seeding's guard
    // (`cached as? IdSignature.CommonSignature`) must therefore reject it and fall back to the full visit.
    private fun privateTopLevelPropertyFixture(): PropertyFixture {
        val file = createIrFile(createIrModule("privateTopLevelProperty"))
        return buildPropertyFixture(file, file, "privateTopLevelVal", isVar = false, visibility = DescriptorVisibilities.PRIVATE)
    }

    // isExpect: the property's IS_EXPECT mask bit must survive through `cached.mask` and still be present
    // (OR'd, not overwritten) after the accessor's own trailing setExpected/setCInterop calls.
    private fun isExpectPropertyFixture(): PropertyFixture {
        val file = createIrFile(createIrModule("isExpectProperty"))
        return buildPropertyFixture(file, file, "expectVar", isVar = true, isExpect = true)
    }

    private fun propertyFixtures(): List<PropertyFixture> = listOf(
        topLevelValFixture(),
        topLevelVarFixture(),
        memberValFixture(),
        memberVarFixture(),
        nestedClassVarFixture(),
        genericClassVarFixture(),
        privateTopLevelPropertyFixture(),
        isExpectPropertyFixture(),
    )

    @Test
    fun accessorSignaturesIdenticalWithAndWithoutSeeding() {
        for (fixture in propertyFixtures()) {
            // inFile wrapping is a no-op for every fixture except the top-level-private one, where it is
            // required (IdSignatureBuilder.build()'s isTopLevelPrivate branch reads currentFileSignature) —
            // applied uniformly here rather than special-cased per fixture.
            val fresh = PublicIdSignatureComputer(irMangler)
            val expectedProperty = fresh.inFile(fixture.file.symbol) { fresh.computeSignature(fixture.property) }
            val expectedGetter = fresh.inFile(fixture.file.symbol) { fresh.computeSignature(fixture.getter) }
            val expectedSetter = fixture.setter?.let { setter ->
                fresh.inFile(fixture.file.symbol) { fresh.computeSignature(setter) }
            }
            val expectedField = fresh.inFile(fixture.file.symbol) { fresh.computeSignature(fixture.field) }

            val table = HashMap<IrDeclaration, IdSignature>()
            val seeded = PublicIdSignatureComputer(irMangler, cachedSignatureLookup = table::get)
            table[fixture.property] = seeded.inFile(fixture.file.symbol) { seeded.computeSignature(fixture.property) }
            val actualProperty = table[fixture.property]!!
            val actualGetter = seeded.inFile(fixture.file.symbol) { seeded.computeSignature(fixture.getter) }
            assertEquals(expectedProperty, actualProperty, fixture.name)
            assertDescriptionsEqual(expectedProperty, actualProperty, fixture.name)
            assertEquals(expectedGetter, actualGetter, fixture.name)
            assertDescriptionsEqual(expectedGetter, actualGetter, fixture.name)
            fixture.setter?.let { setter ->
                val actualSetter = seeded.inFile(fixture.file.symbol) { seeded.computeSignature(setter) }
                assertEquals(expectedSetter, actualSetter, fixture.name)
                assertDescriptionsEqual(expectedSetter!!, actualSetter, fixture.name)
            }
            val actualField = seeded.inFile(fixture.file.symbol) { seeded.computeSignature(fixture.field) }
            assertEquals(expectedField, actualField, fixture.name)
            assertDescriptionsEqual(expectedField, actualField, fixture.name)
        }
    }

    @Test
    fun descriptionlessCachedSignatureFallsBackToFullVisit() {
        // The deserialized-signature case: description is optional on the wire, so a
        // cached CommonSignature can arrive with description = null. Seeding from it
        // would degrade the embedded property description — the guard must fall back.
        val fixture = memberVarFixture()
        val fresh = PublicIdSignatureComputer(irMangler)
        val expectedGetter = fresh.computeSignature(fixture.getter)
        val full = fresh.computeSignature(fixture.property) as IdSignature.CommonSignature
        val stripped = IdSignature.CommonSignature(
            full.packageFqName, full.declarationFqName, full.id, full.mask, description = null)
        val table = mapOf<IrDeclaration, IdSignature>(fixture.property to stripped)
        val seeded = PublicIdSignatureComputer(irMangler, cachedSignatureLookup = table::get)
        val actualGetter = seeded.computeSignature(fixture.getter)
        assertEquals(expectedGetter, actualGetter) // byte-identical via fallback
        assertDescriptionsEqual(expectedGetter, actualGetter, fixture.name)
    }

    // Recursively collects every description embedded in `this` — a CommonSignature's own
    // description, and (via CompositeSignature/AccessorSignature) every description nested inside
    // it, e.g. the propertySignature embedded in an AccessorSignature, or the property's
    // CommonSignature embedded in a backing field's CompositeSignature, or both layers for the
    // CompositeSignature(FileSignature, AccessorSignature(...)) shape a top-level-private accessor
    // produces. Needed because CommonSignature.equals ignores description entirely, and
    // AccessorSignature.equals compares only its own accessorSignature — never propertySignature —
    // so plain assertEquals on the signatures is blind to a description regression at any depth.
    private fun IdSignature.collectDescriptions(): List<String?> = when (this) {
        is IdSignature.CommonSignature -> listOf(description)
        is IdSignature.CompositeSignature -> container.collectDescriptions() + inner.collectDescriptions()
        is IdSignature.AccessorSignature -> propertySignature.collectDescriptions() + accessorSignature.collectDescriptions()
        else -> emptyList()
    }

    private fun assertDescriptionsEqual(expected: IdSignature, actual: IdSignature, message: String) {
        assertEquals(expected.collectDescriptions(), actual.collectDescriptions(), message)
    }
}
