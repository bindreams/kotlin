/*
 * Copyright 2010-2023 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.konan.serialization

import org.jetbrains.kotlin.backend.common.serialization.DeclarationTable
import org.jetbrains.kotlin.backend.common.serialization.GlobalDeclarationTable
import org.jetbrains.kotlin.backend.common.serialization.signature.DescToIrIdSignatureComputer
import org.jetbrains.kotlin.ir.IrBuiltIns
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.util.IdSignature
import org.jetbrains.kotlin.ir.util.render

class KonanGlobalDeclarationTable(
    builtIns: IrBuiltIns?
) : GlobalDeclarationTable(KonanManglerIr) {
    init {
        if (builtIns != null) {
            loadKnownBuiltins(builtIns)
        }
    }
}

class KonanDeclarationTable(globalTable: KonanGlobalDeclarationTable) : DeclarationTable<KonanGlobalDeclarationTable>(globalTable) {
    private val signatureIdComposer = DescToIrIdSignatureComputer(KonanIdSignaturer(KonanManglerDesc))

    // With -ea, verifyMemoizedDecisions recomputes on every cache hit (below), restoring
    // pre-memoization cost; with assertions off, hits are a single HashMap lookup.
    private val verifyMemoizedDecisions = javaClass.desiredAssertionStatus()

    // Table lifetime ⊆ serialization/FO-linking window (TopLevelPhases.kt); verified under -ea below.
    private val isFromCInteropLibraryCache = HashMap<IrDeclaration, Boolean>()

    // TODO: We should get rid of this extension point in favor of proper support in IR-based mangler.
    override fun tryComputeBackendSpecificSignature(declaration: IrDeclaration): IdSignature? {
        val cached = isFromCInteropLibraryCache[declaration]
        val isFromCInterop = if (cached != null) {
            if (verifyMemoizedDecisions) {
                val fresh = declaration.isFromCInteropLibrary()
                check(fresh == cached) {
                    "isFromCInteropLibrary changed for ${declaration.render()} during table lifetime"
                }
            }
            cached
        } else {
            declaration.isFromCInteropLibrary().also { isFromCInteropLibraryCache[declaration] = it }
        }
        return if (isFromCInterop) signatureIdComposer.computeSignature(declaration) else null
    }

    override fun clear() {
        super.clear()
        isFromCInteropLibraryCache.clear()
    }
}
