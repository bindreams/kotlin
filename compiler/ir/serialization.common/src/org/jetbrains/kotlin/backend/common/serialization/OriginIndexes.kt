/*
 * Copyright 2010-2025 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.backend.common.serialization

/**
 * Indexes the origin constants declared in a companion object by name, for resolving the origin names stored in a klib.
 *
 * Reads the companion's declared fields through `java.lang.reflect` rather than `kotlin.reflect`. Both see the same
 * constants — a delegated `val` stores its delegate in a `<name>$delegate` field, and for these companions the delegate
 * either is the constant ([org.jetbrains.kotlin.ir.expressions.IrStatementOriginImpl] delegates to itself) or is a
 * [Lazy] wrapping it, which is why [Lazy] values are unwrapped here. `kotlin.reflect` costs far more: reaching
 * `declaredMemberProperties` loads and initializes the whole descriptor machinery and parses the companion's
 * `@Metadata` protobuf, which on a cold Kotlin/Native compile is ~105 ms of the deserialization path.
 *
 * @param companion the companion object instance holding the constants
 * @param valueClass constants not of this type are skipped
 * @param nameOf the index key for a constant
 */
internal fun <T : Any> buildOriginIndex(
    companion: Any,
    valueClass: Class<T>,
    nameOf: (T) -> String,
): Map<String, T> {
    val index = HashMap<String, T>()
    for (field in companion.javaClass.declaredFields) {
        field.isAccessible = true
        val stored = field.get(companion)
        val constant = if (stored is Lazy<*>) stored.value else stored
        if (!valueClass.isInstance(constant)) continue
        val value = valueClass.cast(constant)
        index[nameOf(value)] = value
    }
    return index
}
