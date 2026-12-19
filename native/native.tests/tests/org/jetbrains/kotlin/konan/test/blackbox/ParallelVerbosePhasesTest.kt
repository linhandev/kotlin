package org.jetbrains.kotlin.konan.test.blackbox

import org.jetbrains.kotlin.konan.test.blackbox.support.EnforcedHostTarget
import org.jetbrains.kotlin.konan.test.blackbox.support.settings.KotlinNativeClassLoader
import org.jetbrains.kotlin.konan.test.blackbox.support.settings.KotlinNativeHome
import org.jetbrains.kotlin.konan.test.blackbox.support.settings.KotlinNativeTargets
import org.jetbrains.kotlin.konan.test.blackbox.support.settings.provisionedXcodeCompilerArgs
import org.jetbrains.kotlin.konan.target.Family
import org.jetbrains.kotlin.konan.target.HostManager
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.TimeUnit

@Tag("caches")
@EnforcedHostTarget
class ParallelVerbosePhasesTest : AbstractNativeSimpleTest() {
    @Test
    fun verboseCodegenReportsEveryFunction() {
        assumeTrue(HostManager.host.family == Family.OSX || HostManager.host.family == Family.LINUX)
        val sources = buildDir.resolve("sources").apply { mkdirs() }
        val names = buildSet {
            repeat(6) { file ->
                val functions = List(if (file == 0) 240 else 2) { index ->
                    val name = "logged${file}Function$index"
                    add(name)
                    "fun $name() = $index"
                }
                sources.resolve("file$file.kt").writeText(functions.joinToString("\n"))
            }
        }
        sources.resolve("main.kt").writeText("fun main() = println(logged0Function0())")
        val library = compileToLibrary(sources, buildDir.resolve("library").apply { mkdirs() })
        val compilerClasspath = (testRunSettings.get<KotlinNativeClassLoader>().classLoader as URLClassLoader)
            .urLs.joinToString(File.pathSeparator) { File(it.toURI()).path }
        val java = File(System.getProperty("java.home"), "bin/java").path
        val home = testRunSettings.get<KotlinNativeHome>().dir
        for (threads in listOf(1, 4)) {
            val cache = buildDir.resolve("cache-$threads").apply { mkdirs() }
            val log = buildDir.resolve("compiler-$threads.log")
            val command = listOf(
                java, "-Xmx2g", "-Dkonan.home=$home", "-cp", compilerClasspath, "org.jetbrains.kotlin.cli.bc.K2Native",
                "-kotlin-home", home.path, "-target", testRunSettings.get<KotlinNativeTargets>().testTarget.name,
                "-g", "-verbose", "-Xverbose-phases=Codegen", "-Xbackend-threads=$threads",
                "-Xenable-incremental-compilation", "-Xic-cache-dir=$cache", "-Xinclude=${library.klibFile.path}",
                "-o", buildDir.resolve("main-$threads").path,
            )
            val process = ProcessBuilder(command + provisionedXcodeCompilerArgs).redirectErrorStream(true).redirectOutput(log).start()
            try {
                assertTrue(process.waitFor(120, TimeUnit.SECONDS)) { log.readText() }
                assertEquals(0, process.exitValue()) { log.readText() }
                val pattern = Regex("visitFunction.*FUN name:(logged[0-9]+Function[0-9]+) ")
                val logged = log.useLines { lines -> lines.mapNotNull { pattern.find(it)?.groupValues?.get(1) }.toSet() }
                assertEquals(names, logged)
            } finally {
                if (process.isAlive) process.destroyForcibly().waitFor()
            }
        }
    }
}
