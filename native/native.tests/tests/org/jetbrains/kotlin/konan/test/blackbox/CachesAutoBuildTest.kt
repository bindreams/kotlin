/*
 * Copyright 2010-2023 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.konan.test.blackbox

import com.intellij.testFramework.TestDataPath
import org.jetbrains.kotlin.codegen.forTestCompile.ForTestCompileRuntime
import org.jetbrains.kotlin.konan.target.KonanTarget
import org.jetbrains.kotlin.konan.test.blackbox.CachesAutoBuildTest.Companion.TEST_SUITE_PATH
import org.jetbrains.kotlin.konan.test.blackbox.support.EnforcedHostTarget
import org.jetbrains.kotlin.konan.test.blackbox.support.TestCompilerArgs
import org.jetbrains.kotlin.konan.test.blackbox.support.compilation.TestCompilationArtifact.KLIB
import org.jetbrains.kotlin.konan.test.blackbox.support.settings.CacheMode
import org.jetbrains.kotlin.konan.test.blackbox.support.settings.KotlinNativeTargets
import org.jetbrains.kotlin.konan.test.blackbox.support.settings.OptimizationMode
import org.jetbrains.kotlin.konan.test.blackbox.support.settings.ThreadStateChecker
import org.jetbrains.kotlin.test.TestMetadata
import org.jetbrains.kotlin.test.services.JUnit5Assertions.assertFalse
import org.jetbrains.kotlin.test.services.JUnit5Assertions.assertTrue
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File

@Tag("caches")
@EnforcedHostTarget
@TestMetadata(TEST_SUITE_PATH)
@TestDataPath("\$PROJECT_ROOT")
class CachesAutoBuildTest : AbstractNativeSimpleTest() {

    @BeforeEach
    fun assumeCachesAreEnabled() {
        Assumptions.assumeFalse(testRunSettings.get<CacheMode>() == CacheMode.WithoutCache)
        // MinGW support for caches is limited to stdlib, so these tests won't work as expected.
        Assumptions.assumeFalse(targets.testTarget == KonanTarget.MINGW_X64)
    }

    @Test
    @TestMetadata("simple")
    fun testSimple() {
        val rootDir = ForTestCompileRuntime.transformTestDataPath("$TEST_SUITE_PATH/simple")
        val lib = compileToLibrary(rootDir.resolve("lib"), buildDir)
        val main = compileToExecutable(rootDir.resolve("main"), autoCacheFrom = buildDir, emptyList(), emptyList(), lib)

        assertTrue(main.exists())
        assertTrue(autoCacheDir.resolve(cacheFlavor).resolve("lib").exists())
    }

    @Test
    @TestMetadata("dontCacheUserLib")
    fun testDontCacheUserLib() {
        val rootDir = ForTestCompileRuntime.transformTestDataPath("$TEST_SUITE_PATH/dontCacheUserLib")
        val externalLib = compileToLibrary(rootDir.resolve("externalLib"), buildDir.resolve("external"))
        val userLib = compileToLibrary(rootDir.resolve("userLib"), buildDir.resolve("user"), externalLib)
        val main = compileToExecutable(
            rootDir.resolve("main"),
            autoCacheFrom = buildDir.resolve("external"), emptyList(), emptyList(),
            externalLib, userLib
        )

        assertTrue(main.exists())
        assertTrue(autoCacheDir.resolve(cacheFlavor).resolve("externalLib").exists())
        assertFalse(autoCacheDir.resolve(cacheFlavor).resolve("userLib").exists())
    }

    @Test
    @TestMetadata("cacheDirPrioritizesOverAutoCacheDir")
    fun testCacheDirPrioritizesOverAutoCacheDir() {
        val rootDir = ForTestCompileRuntime.transformTestDataPath("$TEST_SUITE_PATH/simple")
        val lib = compileToLibrary(rootDir.resolve("lib"), buildDir)
        val cacheDir = buildDir.resolve("lib_cache")
        cacheDir.mkdirs()
        compileToStaticCache(lib, cacheDir)
        val makePerFileCache = testRunSettings.get<CacheMode>().makePerFileCaches
        assertTrue(cacheDir.resolve("lib-${if (makePerFileCache) "per-file-cache" else "cache"}").exists())
        val main = compileToExecutable(rootDir.resolve("main"), autoCacheFrom = buildDir, listOf(cacheDir), emptyList(), lib)

        assertTrue(main.exists())
        assertFalse(autoCacheDir.resolve(cacheFlavor).resolve("lib").exists())
    }

    @Test
    @TestMetadata("testCustomBinaryOptions")
    fun testCustomBinaryOptions() {
        val rootDir = ForTestCompileRuntime.transformTestDataPath("$TEST_SUITE_PATH/simple")
        val lib = compileToLibrary(rootDir.resolve("lib"), buildDir)
        val main = compileToExecutable(rootDir.resolve("main"), autoCacheFrom = buildDir, emptyList(), emptyList(), lib)

        assertTrue(main.exists())
        assertTrue(autoCacheDir.resolve(cacheFlavor).resolve("lib").exists())

        val customRuntimeAsserts = "-Xbinary=runtimeAssertionsMode=log"
        val main2 = compileToExecutable(rootDir.resolve("main"), autoCacheFrom = buildDir, emptyList(), listOf(customRuntimeAsserts), lib)

        assertTrue(main2.exists())
    }

    @Test
    @TestMetadata("simple")
    fun testStaleAutoCacheFromAnotherCompilerIsRebuilt() {
        val rootDir = ForTestCompileRuntime.transformTestDataPath("$TEST_SUITE_PATH/simple")
        val lib = compileToLibrary(rootDir.resolve("lib"), buildDir)
        compileToExecutable(rootDir.resolve("main"), autoCacheFrom = buildDir, emptyList(), emptyList(), lib)

        // `-Xauto-cache-dir` puts the cache outside the distribution, so nothing about its location ties it to the
        // compiler that produced it: only the recorded fingerprint can. Fake a cache left by a previous compiler.
        val cacheDir = autoCacheDir.resolve(cacheFlavor).resolve("lib")
        val metadataFiles = cacheDir.walkTopDown().filter { it.name == "metadata.properties" }.toList()
        assertTrue(metadataFiles.isNotEmpty()) { "no cache metadata under $cacheDir" }
        val staleMarkers = metadataFiles.map { metadata ->
            metadata.writeText(metadata.readText().replace(Regex("(?m)^compilerFingerprint=.*$"), "compilerFingerprint=stale"))
            metadata.parentFile.resolve("built-by-the-previous-compiler.txt").apply { writeText("") }
        }

        val main = compileToExecutable(rootDir.resolve("main"), autoCacheFrom = buildDir, emptyList(), emptyList(), lib)

        assertTrue(main.exists())
        staleMarkers.forEach { assertFalse(it.exists()) { "stale cache directory ${it.parentFile} was reused" } }
        metadataFiles.forEach {
            assertFalse(it.readText().contains("compilerFingerprint=stale")) { "$it was not rewritten by a rebuild" }
        }
    }

    private fun compileToExecutable(
        sourcesDir: File,
        autoCacheFrom: File,
        cacheDirectories: List<File>,
        additionalArgs: List<String>,
        vararg dependencies: KLIB
    ): File {
        autoCacheDir.mkdirs()
        return compileToExecutableInOneStage(
            sourcesDir,
            tryPassSystemCacheDirectory = false, // With auto-cache mode, the compiler chooses the system cache directory itself.
            freeCompilerArgs = TestCompilerArgs(
                listOf(
                    "-Xauto-cache-from=${autoCacheFrom.absolutePath}",
                    "-Xauto-cache-dir=${autoCacheDir.absolutePath}",
                    "-Xbinary=enableReleaseBinaryCache=true"
                ) + cacheDirectories.map { "-Xcache-directory=${it.absolutePath}" } + additionalArgs
            ),
            *dependencies
        ).executableFile
    }

    private val autoCacheDir: File get() = buildDir.resolve("__auto_cache__")
    private val cacheFlavor: String
        get() = CacheMode.computeCacheDirName(
            testRunSettings.get<KotlinNativeTargets>().testTarget,
            "STATIC",
            testRunSettings.get<OptimizationMode>() == OptimizationMode.DEBUG,
            testRunSettings.get<OptimizationMode>() == OptimizationMode.OPT,
            checkStateAtExternalCalls = testRunSettings.get<ThreadStateChecker>() == ThreadStateChecker.ENABLED
        )

    companion object {
        const val TEST_SUITE_PATH = "native/native.tests/testData/caches/testAutoBuild"
    }
}
