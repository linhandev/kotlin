/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.native.executors

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Path
import kotlin.time.Duration.Companion.ZERO

class OhosExecutorTest {
    companion object {
        private const val FAKE_HDC = "/tmp/fake-hdc"
        private const val DEVICE = "test-device"
        private const val DEVICE_ROOT = "/data/local/tmp/kn-test"
    }

    @Test
    fun `execute pushes binary and forwards process contract`(@TempDir tempDir: Path) {
        val exe = tempDir.resolve("contract.kexe").toFile().apply { writeText("bin") }
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val recording = RecordingExecutor(runStdout = "out\n", runStderr = "err\n", runExit = 7)
        val response = OhosExecutor(
            hostExecutor = recording,
            hdcPath = FAKE_HDC,
            deviceId = DEVICE,
            deviceRoot = DEVICE_ROOT,
        ).execute(
            ExecuteRequest(
                executableAbsolutePath = exe.absolutePath,
                args = mutableListOf("it's", "plain"),
                stdin = ByteArrayInputStream("input\n".toByteArray()),
                stdout = stdout,
                stderr = stderr,
                environment = mutableMapOf("TEST_VALUE" to "quoted ' value"),
            )
        )

        assertEquals(7, response.exitCode)
        assertEquals("out\n", stdout.toString("UTF-8"))
        assertEquals("err\n", stderr.toString("UTF-8"))
        recording.requests.forEach {
            assertEquals(FAKE_HDC, it.executableAbsolutePath)
            assertEquals(listOf("-t", DEVICE), it.args.take(2))
        }

        val commands = recording.requests.map { it.command() }
        val send = commands.single { it.take(2) == listOf("file", "send") && it[2] == exe.absolutePath }
        val runDir = send[3].substringBeforeLast('/')
        assertTrue(runDir.startsWith("$DEVICE_ROOT/"))
        assertEquals("$runDir/contract.kexe", send[3])
        assertTrue(commands.any { it.take(2) == listOf("file", "send") && it[3] == "$runDir/.stdin" })

        val script = commands.single { it.firstOrNull() == "shell" && it[1].contains("/bin/timeout") }[1]
        assertTrue(script.startsWith("cd '$runDir' && chmod u+x '$runDir/contract.kexe' ; "))
        assertTrue(script.contains("TEST_VALUE='quoted '\\'' value' "))
        assertTrue(script.contains("LD_LIBRARY_PATH='$runDir' "))
        assertTrue(script.contains("/bin/timeout -k 10s 40s '$runDir/contract.kexe' 'it'\\''s' 'plain'"))
        assertTrue(script.contains("< '$runDir/.stdin' > '$runDir/.stdout' 2> '$runDir/.stderr'"))
        assertTrue(commands.any { it.firstOrNull() == "shell" && it[1] == "rm -rf '$runDir'" })
    }

    @Test
    fun `execute maps sibling kexe argument and pushes sibling shared libraries`(@TempDir tempDir: Path) {
        val exe = tempDir.resolve("main.cexe").toFile().apply { writeText("bin") }
        val library = tempDir.resolve("libmain.so").toFile().apply { writeText("lib") }
        val child = tempDir.resolve("child.kexe").toFile().apply { writeText("child") }
        tempDir.resolve("unrelated.txt").toFile().apply { writeText("skip") }
        val recording = RecordingExecutor()

        OhosExecutor(
            hostExecutor = recording,
            hdcPath = FAKE_HDC,
            deviceId = DEVICE,
            deviceRoot = DEVICE_ROOT,
        ).execute(
            ExecuteRequest(
                executableAbsolutePath = exe.absolutePath,
                args = mutableListOf(child.absolutePath, "arg"),
            )
        )

        val commands = recording.requests.map { it.command() }
        val sent = commands.filter { it.take(2) == listOf("file", "send") }.map { it[2] }.toSet()
        assertEquals(setOf(exe.absolutePath, library.absolutePath, child.absolutePath), sent)
        val runDir = commands.single { it.take(2) == listOf("file", "send") && it[2] == exe.absolutePath }[3]
            .substringBeforeLast('/')
        val script = commands.single { it.firstOrNull() == "shell" && it[1].contains("/bin/timeout") }[1]
        assertTrue(script.contains("chmod u+x '$runDir/main.cexe' '$runDir/child.kexe'"))
        assertTrue(script.contains("'$runDir/main.cexe' '$runDir/child.kexe' 'arg'"))
        assertFalse(script.contains(child.absolutePath))
    }

    @Test
    fun `execute uses a unique device directory and removes it`(@TempDir tempDir: Path) {
        val exe = tempDir.resolve("unique.kexe").toFile().apply { writeText("bin") }
        val recording = RecordingExecutor()
        val executor = OhosExecutor(
            hostExecutor = recording,
            hdcPath = FAKE_HDC,
            deviceId = DEVICE,
            deviceRoot = DEVICE_ROOT,
        )

        executor.execute(ExecuteRequest(executableAbsolutePath = exe.absolutePath))
        executor.execute(ExecuteRequest(executableAbsolutePath = exe.absolutePath))

        val commands = recording.requests.map { it.command() }
        val destinations = commands.filter { it.take(2) == listOf("file", "send") && it[2] == exe.absolutePath }
            .map { it[3] }
        assertEquals(2, destinations.size)
        assertNotEquals(destinations[0], destinations[1])
        val runDirs = destinations.map { it.substringBeforeLast('/') }
        val removals = commands.filter { it.firstOrNull() == "shell" && it[1].startsWith("rm -rf ") }.map { it[1] }
        assertEquals(runDirs.map { "rm -rf '$it'" }, removals)
    }

    @Test
    fun `execute does not read result files after host timeout`(@TempDir tempDir: Path) {
        val exe = tempDir.resolve("timeout.kexe").toFile().apply { writeText("bin") }
        val recording = RecordingExecutor(timeoutRun = true)

        val response = OhosExecutor(
            hostExecutor = recording,
            hdcPath = FAKE_HDC,
            deviceId = DEVICE,
            deviceRoot = DEVICE_ROOT,
        ).execute(ExecuteRequest(executableAbsolutePath = exe.absolutePath))

        assertNull(response.exitCode)
        val commands = recording.requests.map { it.command() }
        assertTrue(commands.none { it.take(2) == listOf("file", "recv") })
        assertTrue(commands.any { it.firstOrNull() == "shell" && it[1].startsWith("rm -rf ") })
    }

    @Test
    fun `execute fails when device exit code is not a number`(@TempDir tempDir: Path) {
        val exe = tempDir.resolve("bad_exit.kexe").toFile().apply { writeText("bin") }
        val recording = RecordingExecutor(runExitText = "bad")

        val error = assertThrows<IllegalStateException> {
            OhosExecutor(
                hostExecutor = recording,
                hdcPath = FAKE_HDC,
                deviceId = DEVICE,
                deviceRoot = DEVICE_ROOT,
            ).execute(ExecuteRequest(executableAbsolutePath = exe.absolutePath))
        }

        assertTrue(error.message!!.contains("Could not determine device exit code"))
        val commands = recording.requests.map { it.command() }
        assertTrue(commands.any { it.firstOrNull() == "shell" && it[1].startsWith("rm -rf ") })
    }

    @Test
    fun `findFirstConnectedDeviceId selects first connected target`() {
        val output = listOf(
            "127.0.0.1:5555\tTCP\tOffline\tlocalhost\thdc",
            "026PMV25C9256886\tUSB\tConnected\tlocalhost\thdc",
            "3DK0124702000024\tUSB\tConnected\tlocalhost\thdc",
        ).joinToString("\n")

        assertEquals("026PMV25C9256886", OhosExecutor.findFirstConnectedDeviceId(output))
        assertNull(OhosExecutor.findFirstConnectedDeviceId("[Empty]"))
    }

    private fun ExecuteRequest.command(): List<String> =
        if (args.getOrNull(0) == "-t") args.drop(2) else args

    private class RecordingExecutor(
        private val runStdout: String = "",
        private val runStderr: String = "",
        private val runExit: Int = 0,
        private val runExitText: String = runExit.toString(),
        private val timeoutRun: Boolean = false,
    ) : Executor {
        val requests = mutableListOf<ExecuteRequest>()

        override fun execute(request: ExecuteRequest): ExecuteResponse {
            requests.add(request)
            val command = if (request.args.getOrNull(0) == "-t") request.args.drop(2) else request.args
            if (command.take(2) == listOf("file", "recv")) {
                val content = when {
                    command[2].endsWith("/.stdout") -> runStdout
                    command[2].endsWith("/.stderr") -> runStderr
                    command[2].endsWith("/.exit") -> runExitText
                    else -> error("Unexpected file recv: $command")
                }
                File(command[3]).writeText(content)
                return ExecuteResponse(0, ZERO)
            }
            if (command.take(2) == listOf("file", "send")) {
                request.stdout.write("FileTransfer finish\n".toByteArray())
                return ExecuteResponse(0, ZERO)
            }
            if (command.firstOrNull() == "shell" && command[1].contains("/bin/timeout")) {
                return if (timeoutRun) ExecuteResponse(null, ZERO) else ExecuteResponse(0, ZERO)
            }
            return ExecuteResponse(0, ZERO)
        }
    }
}
