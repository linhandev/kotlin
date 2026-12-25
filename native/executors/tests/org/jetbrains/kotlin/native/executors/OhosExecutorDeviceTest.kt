/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.native.executors

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

class OhosExecutorDeviceTest {
    @Test
    fun `preserves process contract on device`(@TempDir tempDir: Path) {
        val available = try {
            val hdc = OhosExecutor.findHdcPath()
            val targets = HostExecutor().runProcess(hdc, "list", "targets", "-v")
            OhosExecutor.findFirstConnectedDeviceId(targets.stdout) != null
        } catch (_: Throwable) {
            false
        }
        assumeTrue(available, "No connected OHOS device available")

        val executable = tempDir.resolve("contract.kexe").toFile().apply {
            writeText(
                """
                #!/bin/sh
                read line
                printf '%s|%s|%s' "${'$'}line" "${'$'}1" "${'$'}TEST_VALUE"
                printf 'error\n' >&2
                exit 7
                """.trimIndent()
            )
        }
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val result = OhosExecutor(deviceRoot = "/data/local/tmp/kotlin-native-tests-contract").execute(
            ExecuteRequest(
                executableAbsolutePath = executable.absolutePath,
                args = mutableListOf("it's a test"),
                stdin = ByteArrayInputStream("input\n".toByteArray()),
                stdout = stdout,
                stderr = stderr,
                environment = mutableMapOf("TEST_VALUE" to "quoted ' value"),
                timeout = 10.seconds,
            )
        )

        assertEquals(7, result.exitCode)
        assertEquals("input|it's a test|quoted ' value", stdout.toString("UTF-8"))
        assertEquals("error\n", stderr.toString("UTF-8"))
    }
}
