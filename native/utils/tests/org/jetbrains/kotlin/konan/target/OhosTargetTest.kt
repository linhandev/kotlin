package org.jetbrains.kotlin.konan.target

import org.jetbrains.kotlin.konan.TempFiles
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Properties

class OhosTargetTest {
    @Test
    fun `predefined ohos targets use elf so and kexe`() {
        assertEquals(Family.OHOS, KonanTarget.OHOS_ARM64.family)
        assertEquals(Family.OHOS, KonanTarget.OHOS_X64.family)
        assertEquals(BinaryFormat.ELF, KonanTarget.OHOS_ARM64.binaryFormat())
        assertEquals(BinaryFormat.ELF, KonanTarget.OHOS_X64.binaryFormat())
        assertEquals("kexe", Family.OHOS.exeSuffix)
        assertEquals("so", Family.OHOS.dynamicSuffix)
        assertEquals("lib", Family.OHOS.dynamicPrefix)
        assertTrue(KonanTarget.OHOS_ARM64.supportsGccUnwind())
        assertTrue(KonanTarget.OHOS_ARM64.supportsLibBacktrace())
        assertTrue(KonanTarget.OHOS_ARM64.supportedSanitizers().isEmpty())
        assertEquals("aarch64-unknown-linux-ohos", konanProperties().getProperty("targetTriple.ohos_arm64"))
        assertEquals("x86_64-unknown-linux-ohos", konanProperties().getProperty("targetTriple.ohos_x64"))
    }

    @Test
    fun `hostToolchainTool appends exe only for mingw and joins with File`() {
        val unix = hostToolchainTool("/opt/sdk/llvm", "clang", mingw = false)
        assertEquals(File(File("/opt/sdk/llvm", "bin"), "clang").path, unix)
        val windows = hostToolchainTool("C:\\sdk\\llvm", "lld", mingw = true)
        assertEquals(File(File("C:\\sdk\\llvm", "bin"), "lld.exe").path, windows)
    }

    @Test
    fun `both targets resolve the same downloadable sysroot before extraction`(@TempDir dir: File) {
        val properties = withHostTools(konanProperties(), dir)
        for (target in listOf(KonanTarget.OHOS_ARM64, KonanTarget.OHOS_X64)) {
            val config = loadConfigurables(target, properties, dir.absolutePath) as OhosConfigurablesImpl
            assertEquals(listOf(properties.getProperty("targetSysRoot.ohos_arm64")), config.dependencies)
            assertEquals(File(dir, config.dependencies.single()).path, config.absoluteTargetSysRoot)
            assertEquals(config.absoluteLlvmHome, config.absoluteTargetToolchain)
        }
    }

    @Test
    fun `ohos links with host LLVM and the downloaded sysroot`(@TempDir dir: File) {
        val properties = konanProperties()
        val arm = loadConfigurables(KonanTarget.OHOS_ARM64, withHostTools(properties, dir), dir.absolutePath)
        val shared = linkArgs(arm, LinkerOutputKind.DYNAMIC_LIBRARY, "libsample.so")
        assertEquals(hostToolchainTool(arm.absoluteTargetToolchain, "clang"), shared[0])

        assertEquals(listOf("-target", "aarch64-unknown-linux-ohos"), shared.subList(1, 3))
        assertTrue(shared.contains("--sysroot=${arm.absoluteTargetSysRoot}"))
        assertTrue(shared.contains("-resource-dir=${arm.absoluteTargetSysRoot}"))
        assertTrue(shared.contains("-B${File(arm.absoluteLlvmHome, "bin").path}"))
        assertTrue(shared.contains("-fuse-ld=lld"))
        assertTrue(shared.contains("-shared"))
        assertTrue(shared.contains("-Wl,--gc-sections"))
        assertFalse(shared.any { it.contains("crtbegin") || it.contains("-dynamic-linker") })

        val executable = linkArgs(arm, LinkerOutputKind.EXECUTABLE, "sample.kexe")
        assertTrue(executable.contains("-fPIE"))
        assertTrue(executable.contains("-pie"))
        assertFalse(executable.contains("-shared"))

        val x64 = loadConfigurables(KonanTarget.OHOS_X64, properties, dir.absolutePath)
        val x64Shared = linkArgs(x64, LinkerOutputKind.DYNAMIC_LIBRARY, "libsample.so")
        assertEquals(listOf("-target", "x86_64-unknown-linux-ohos"), x64Shared.subList(1, 3))

        val clangXX = ClangArgs.Native(arm).clangXXArgs.toList()
        assertTrue(clangXX.contains("${arm.absoluteTargetSysRoot}/usr/include/c++/v1"))
        assertTrue(clangXX.none { it.startsWith("-resource-dir") })
    }

    private fun linkArgs(configurables: Configurables, kind: LinkerOutputKind, output: String): List<String> {
        val flags = linker(configurables)
        val commands = with(flags) {
            LinkerArguments(
                tempFiles = TempFiles(),
                objectFiles = listOf("in.o"),
                executable = output,
                staticLibraries = emptyList(),
                dynamicLibraries = emptyList(),
                linkerArgs = emptyList(),
                optimize = false,
                debug = false,
                kind = kind,
                outputDsymBundle = "",
            ).finalLinkCommands()
        }
        return commands.single().argsWithExecutable
    }

    private fun withHostTools(properties: Properties, dir: File): Properties {
        val bundledLlvm = File(dir, "host-llvm").absolutePath
        val bundledLibffi = File(dir, "host-libffi").absolutePath
        for (host in listOf("linux_x64", "mingw_x64", "macos_arm64", "macos_x64")) {
            properties.setProperty("llvmHome.$host", bundledLlvm)
            properties.setProperty("libffiDir.$host", bundledLibffi)
        }
        return properties
    }

    private fun konanPropertiesFile(): File {
        var dir = File(System.getProperty("user.dir")).absoluteFile
        repeat(8) {
            val candidate = File(dir, "kotlin-native/konan/konan.properties")
            if (candidate.isFile) return candidate
            dir = dir.parentFile ?: return@repeat
        }
        error("konan.properties not found from ${System.getProperty("user.dir")}")
    }

    private fun konanProperties(): Properties =
        Properties().apply { konanPropertiesFile().inputStream().use { load(it) } }

}
