/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.ir.backend.js.lower.serialization.ir

import org.jetbrains.kotlin.backend.common.serialization.IrManglerEquivalenceTest
import org.jetbrains.kotlin.ir.util.KotlinMangler

@Suppress("JUnitTestCaseWithNoTests")
class JsIrManglerEquivalenceTest : IrManglerEquivalenceTest() {
    override val irMangler: KotlinMangler.IrMangler = JsManglerIr

    // Goldens print-pinned from the unmodified mangler (branch azhukova/perf-signature-mangling @
    // b519e07dc76, before the platform-name-computer hoist). See IrManglerEquivalenceTest.loadGoldens KDoc
    // for the pinning discipline: never regenerate after a mangler change.
    override fun loadGoldens(): Map<String, String> = mapOf(
        // Hand-derivation from the MangleConstant grammar (independent oracle, not print-pinned) — identical
        // to NativeIrManglerEquivalenceTest's derivation: JS uses PlatformSpecificFunctionNameMangleComputer.Default
        // (no ObjC computer), which agrees with Konan's IrObjCFunctionNameMangleComputer for a plain,
        // non-ObjC-annotated function (both compute a null platform name and an empty parameter prefix), so
        // the two platforms' mangled strings for this fixture coincide.
        // `foo(a: String, b: String, c: String): Unit`, top-level, mode SIGNATURE (fqn=false, signature=true):
        //  - mangleFunction: parent-qualification (appendName) is suppressed in SIGNATURE mode -> nothing;
        //    FUNCTION_NAME_PREFIX ('#', an appendName) is also suppressed; the own name is appended
        //    unconditionally -> "foo".
        //  - mangleSignature: not static, no companion-extension name, no platform marks, no context params,
        //    no extension receiver.
        //  - regular params, MangleConstant.VALUE_PARAMETERS = ('(', ';', ')'): each `String` param mangles
        //    its type via a *fresh* FQNAME-mode sub-computer (mangleType's `with(copy(MangleMode.FQNAME))`),
        //    whose appendName calls run unconditionally regardless of the outer SIGNATURE mode; String's
        //    owner is `kotlin.String` (package "kotlin" + FQN_SEPARATOR '.' + "String") -> "kotlin.String"
        //    per param, joined by ';' -> "(kotlin.String;kotlin.String;kotlin.String)".
        //  - type params, MangleConstant.TYPE_PARAMETERS = ('{', ';', '}'): collectForMangler always emits
        //    prefix+suffix even for an empty list -> "{}".
        //  - return type Unit: isUnit(...) is true -> suppressed regardless of addReturnType().
        //  - platformSpecificSuffix(): null for a plain (non-suspend) function on both Konan and JS.
        // Concatenated: "foo" + "(kotlin.String;kotlin.String;kotlin.String)" + "{}"
        "topLevelFunctionWithThreeStringParams" to "foo(kotlin.String;kotlin.String;kotlin.String){}",
        "memberFunctionInClass" to "member(kotlin.Int){}",
        "genericFunctionInGenericClass" to "transform(0:0){0§<kotlin.Any?>}",
        "propertyWithGetterSetterInNestedClass" to "{}prop",
        "functionWithLocalClassParameter" to "useLocal(org.sample#hostFunction.Local){}",
        "functionWithLocalClassInGenericFunctionParameter" to "useLocalInGeneric(org.sample#genericHostFunction.LocalInGeneric){}",
    )

    override fun loadFullMangleGoldens(): Map<String, String> = mapOf(
        // Hand-derivation continued (mode FULL = SIGNATURE + fqn): same as above, but mangleFunction's
        // parent-qualification and FUNCTION_NAME_PREFIX appendName calls are now active: package
        // "org.sample" + '#' + "foo" + the same signature tail as above.
        "topLevelFunctionWithThreeStringParams" to "org.sample#foo(kotlin.String;kotlin.String;kotlin.String){}",
        "memberFunctionInClass" to "org.sample.Container#member(kotlin.Int){}",
        "genericFunctionInGenericClass" to "org.sample.Box#transform(0:0){0§<kotlin.Any?>}",
        "propertyWithGetterSetterInNestedClass" to "org.sample.Outer.Inner{}prop",
        "functionWithLocalClassParameter" to "org.sample#useLocal(org.sample#hostFunction.Local){}",
        "functionWithLocalClassInGenericFunctionParameter" to "org.sample#useLocalInGeneric(org.sample#genericHostFunction.LocalInGeneric){}",
    )
}
