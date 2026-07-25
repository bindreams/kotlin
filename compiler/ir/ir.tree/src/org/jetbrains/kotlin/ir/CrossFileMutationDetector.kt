/*
 * Copyright 2010-2025 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.ir

import org.jetbrains.kotlin.ir.declarations.IrDeclarationBase
import org.jetbrains.kotlin.ir.declarations.IrDeclarationParent
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import java.io.File

/**
 * Instrumentation-only census of writes that escape the file currently being lowered.
 *
 * Off unless `-Dkotlin.ir.crossFileDetector=<output directory>` is passed; when off, every hook is a
 * single static boolean read and nothing else. It exists to answer one question empirically: does the
 * post-inlining lowering chunk actually obey the "modify only the lowered file" invariant that
 * file-parallel lowering would need?
 *
 * Covered write choke points: IR attribute writes ([IrElementBase.setAttributeInternal],
 * [IrElementBase.copyAttributesFrom]) and declaration re-parenting ([IrDeclarationBase.parent]).
 * Not covered: in-place edits of a foreign declaration's body/signature, and direct
 * `IrDeclarationContainer.declarations` list surgery that does not re-set `parent`. Reads are not
 * tracked at all.
 */
object CrossFileMutationDetector {
    private val outputDir: String? = System.getProperty("kotlin.ir.crossFileDetector")

    @JvmField
    val enabled: Boolean = outputDir != null

    /** Lowering chunk currently running, e.g. `afterInlining`. Set by the Native driver. */
    @JvmStatic
    var currentChunk: String? = null

    private var currentPass: String? = null
    private var currentFile: IrFile? = null
    private var currentFileKey: String? = null
    private var fileStartNanos: Long = 0
    private var passStartNanos: Long = 0

    private class Bucket {
        var writes: Long = 0
        val targets = HashSet<String>()
        val samples = LinkedHashSet<String>()
    }

    /** key = chunk | pass | kind | relation */
    private val escapes = HashMap<String, Bucket>()

    /** key = chunk | file -> wall nanos spent lowering that file in that chunk */
    private val fileNanos = HashMap<String, Long>()

    /** key = chunk | pass -> wall nanos */
    private val passNanos = HashMap<String, Long>()

    private var registeredHook = false

    // -- driver hooks -----

    @JvmStatic
    fun enterFile(file: IrFile) {
        if (!enabled) return
        ensureHook()
        currentFile = file
        currentFileKey = fileKey(file)
        fileStartNanos = System.nanoTime()
    }

    @JvmStatic
    fun exitFile() {
        if (!enabled) return
        val key = "${currentChunk}|${currentFileKey}"
        fileNanos[key] = (fileNanos[key] ?: 0) + (System.nanoTime() - fileStartNanos)
        currentFile = null
        currentFileKey = null
    }

    @JvmStatic
    fun beginPass(name: String) {
        if (!enabled) return
        currentPass = name
        passStartNanos = System.nanoTime()
    }

    @JvmStatic
    fun endPass() {
        if (!enabled) return
        val key = "${currentChunk}|${currentPass}"
        passNanos[key] = (passNanos[key] ?: 0) + (System.nanoTime() - passStartNanos)
        currentPass = null
    }

    // -- write hooks -----

    @JvmStatic
    fun reportAttributeWrite(owner: IrElementBase, key: IrAttribute<*, *>) {
        if (!enabled) return
        record("attr", key.toString(), owner)
    }

    @JvmStatic
    fun reportAttributeCopy(owner: IrElementBase) {
        if (!enabled) return
        record("attrCopy", "*", owner)
    }

    @JvmStatic
    fun reportParentWrite(declaration: IrDeclarationBase, newParent: IrDeclarationParent) {
        if (!enabled) return
        record("parent", declaration.javaClass.simpleName, newParent)
    }

    // -- internals -----

    private fun record(kind: String, detail: String, target: Any?) {
        val here = currentFile ?: return
        val targetFile = fileOf(target)
        val relation = when {
            targetFile === here -> return
            targetFile == null -> "unresolved"
            targetFile.module === here.module -> "otherFileSameModule"
            else -> "otherModule"
        }
        val key = "$currentChunk|$currentPass|$kind|$relation"
        // Lowering is single-threaded today, but `setAttributeInternal` is a global choke point: guard the
        // maps so a stray writer from another thread cannot corrupt a census run.
        synchronized(escapes) {
            val bucket = escapes.getOrPut(key) { Bucket() }
            bucket.writes++
            if (targetFile != null) bucket.targets.add(fileKey(targetFile))
            if (bucket.samples.size < SAMPLES_PER_BUCKET) {
                bucket.samples.add("$detail -> ${targetFile?.let(::fileKey) ?: describeUnresolved(target)}")
            }
        }
    }

    /** Null-safe walk to the owning file; never throws on a not-yet-initialized parent. */
    private fun fileOf(element: Any?): IrFile? {
        var current: Any? = element
        while (true) {
            when (current) {
                is IrFile -> return current
                is IrPackageFragment -> return null
                is IrDeclarationBase -> current = current._parent
                else -> return null
            }
        }
    }

    private fun describeUnresolved(target: Any?): String = when (target) {
        null -> "null"
        is IrPackageFragment -> "externalPackage:${target.packageFqName.asString()}"
        is IrDeclarationBase -> "unparented:${target.javaClass.simpleName}"
        else -> "nonDeclaration:${target.javaClass.simpleName}"
    }

    private fun fileKey(file: IrFile): String = "${file.module.name.asString()}:${file.fileEntry.name}"

    private fun ensureHook() {
        if (registeredHook) return
        registeredHook = true
        Runtime.getRuntime().addShutdownHook(Thread { dump() })
    }

    private fun dump() {
        val dir = File(outputDir ?: return).apply { mkdirs() }
        val jvmId = java.lang.management.ManagementFactory.getRuntimeMXBean().name.replace(Regex("[^A-Za-z0-9]"), "_")
        val out = File(dir, "census-$jvmId.tsv")
        out.printWriter().use { w ->
            w.println("#kind\tchunk\tpass\twriteKind\trelation\twrites\tdistinctTargetFiles\tsamples")
            for ([key, bucket] in escapes.entries.sortedByDescending { it.value.writes }) {
                val parts = key.split("|")
                w.println(
                    "ESCAPE\t${parts[0]}\t${parts[1]}\t${parts[2]}\t${parts[3]}\t" +
                            "${bucket.writes}\t${bucket.targets.size}\t${bucket.samples.joinToString(" ;; ")}"
                )
            }
            w.println("#kind\tchunk\tfile\tnanos")
            for ([key, nanos] in fileNanos.entries.sortedByDescending { it.value }) {
                val parts = key.split("|", limit = 2)
                w.println("FILE\t${parts[0]}\t${parts[1]}\t$nanos")
            }
            w.println("#kind\tchunk\tpass\tnanos")
            for ([key, nanos] in passNanos.entries.sortedByDescending { it.value }) {
                val parts = key.split("|", limit = 2)
                w.println("PASS\t${parts[0]}\t${parts[1]}\t$nanos")
            }
        }
    }

    private const val SAMPLES_PER_BUCKET = 6
}
