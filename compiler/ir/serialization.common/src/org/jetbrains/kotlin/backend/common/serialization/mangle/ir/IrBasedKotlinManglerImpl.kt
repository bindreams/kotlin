/*
 * Copyright 2010-2019 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.common.serialization.mangle.ir

import org.jetbrains.kotlin.backend.common.serialization.mangle.AbstractKotlinMangler
import org.jetbrains.kotlin.backend.common.serialization.mangle.MangleMode
import org.jetbrains.kotlin.backend.common.serialization.mangle.SpecialDeclarationType
import org.jetbrains.kotlin.ir.declarations.IrDeclaration
import org.jetbrains.kotlin.ir.util.KotlinMangler

abstract class IrBasedKotlinManglerImpl : AbstractKotlinMangler<IrDeclaration>(), KotlinMangler.IrMangler {

    // Valid: manglers are singleton `object`s and `getExportChecker` is stateless (delegates to
    // declaration state only, see IrExportCheckerVisitor); `by lazy` defers the virtual call past
    // object construction, so there is no subclass-init-order hazard.
    private val compatibleModeExportChecker by lazy { getExportChecker(compatibleMode = true) }
    private val nonCompatibleModeExportChecker by lazy { getExportChecker(compatibleMode = false) }

    override fun IrDeclaration.mangleString(compatibleMode: Boolean): String = getMangleComputer(MangleMode.FULL, compatibleMode).computeMangle(this)

    override fun IrDeclaration.signatureString(compatibleMode: Boolean): String = getMangleComputer(MangleMode.SIGNATURE, compatibleMode).computeMangle(this)

    override fun IrDeclaration.isExported(compatibleMode: Boolean): Boolean =
        (if (compatibleMode) compatibleModeExportChecker else nonCompatibleModeExportChecker)
            .check(this, SpecialDeclarationType.REGULAR)
}