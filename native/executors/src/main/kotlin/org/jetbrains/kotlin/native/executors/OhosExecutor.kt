/*
 * Copyright 2010-2026 JetBrains s.r.o. and Kotlin Programming Language contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the license/LICENSE.txt file.
 */

package org.jetbrains.kotlin.native.executors

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID
import java.util.logging.Logger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class OhosExecutor(
    private val hostExecutor: Executor = HostExecutor(),
    private val hdcPath: String = findHdcPath(),
    private val deviceId: String? = null,
    private val deviceRoot: String = "/data/local/tmp/kotlin-native-tests",
) : Executor {
    private val logger = Logger.getLogger(OhosExecutor::class.java.name)

    companion object {
        private const val DEVICE_ENV = "KOTLIN_NATIVE_HDC_DEVICE"
        private const val HDC_ENV = "KOTLIN_NATIVE_HDC"
        private val DEFAULT_TIMEOUT = 30.seconds
        private val TIMEOUT_GRACE = 10.seconds

        internal fun findHdcPath(): String {
            val env = System.getenv(HDC_ENV)
            val candidates = buildList {
                if (!env.isNullOrBlank()) add(env)
                System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
                    .filter { it.isNotEmpty() }
                    .forEach { add(File(it, "hdc").path) }
                val sdkHome = System.getenv("DEVECO_SDK_HOME")
                if (!sdkHome.isNullOrBlank()) {
                    add(File(sdkHome, "default/openharmony/toolchains/hdc").path)
                    add(File(sdkHome, "openharmony/toolchains/hdc").path)
                }
                add("/Applications/DevEco-Studio.app/Contents/sdk/default/openharmony/toolchains/hdc")
                add(File(System.getProperty("user.home"), "Library/Huawei/Sdk/openharmony/toolchains/hdc").path)
            }
            return candidates.asSequence()
                .map(::File)
                .firstOrNull { it.isFile && it.canExecute() }
                ?.absolutePath
                ?: error("hdc not found. Put hdc on PATH or set $HDC_ENV.")
        }

        internal fun findFirstConnectedDeviceId(output: String): String? =
            output.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { it.split(Regex("\\s+")) }
                .firstOrNull { it.size >= 3 && it[2] == "Connected" }
                ?.first()
    }

    override fun execute(request: ExecuteRequest): ExecuteResponse {
        val startNanos = System.nanoTime()
        val timeout = if (request.timeout.isInfinite()) DEFAULT_TIMEOUT else request.timeout
        val device = deviceId ?: System.getenv(DEVICE_ENV)?.takeIf { it.isNotBlank() } ?: findConnectedDevice(timeout)
        val localExe = File(request.executableAbsolutePath)
        val workingDirectory = request.workingDirectory ?: localExe.parentFile
        val runDir = "$deviceRoot/${UUID.randomUUID()}"
        val deviceExe = "$runDir/${localExe.name}"
        val localTempDir = Files.createTempDirectory("ohos-executor-").toFile()
        var deviceDirCreated = false

        try {
            val files = linkedMapOf(localExe.name to localExe)
            workingDirectory.listFiles { file -> file.isFile && file.name.endsWith(".so") }?.forEach {
                files[it.name] = it
            }
            val onDeviceArgs = request.args.map { argument ->
                val file = File(argument)
                if (file.isAbsolute &&
                    file.parentFile?.normalize() == localExe.parentFile?.normalize() &&
                    file.extension == "kexe" &&
                    file.isFile
                ) {
                    files[file.name] = file
                    "$runDir/${file.name}"
                } else {
                    argument
                }
            }

            hdc(device, timeout, "shell", "mkdir -p '$runDir'")
            deviceDirCreated = true
            files.values.forEach { file ->
                hdc(device, timeout, "file", "send", file.absolutePath, "$runDir/${file.name}")
            }

            val stdinBytes = request.stdin.use { it.readBytes() }
            val stdinPath = if (stdinBytes.isNotEmpty()) {
                val localStdin = File(localTempDir, "stdin")
                localStdin.writeBytes(stdinBytes)
                hdc(device, timeout, "file", "send", localStdin.absolutePath, "$runDir/.stdin")
                "'${shellEscape("$runDir/.stdin")}'"
            } else {
                "/dev/null"
            }

            val deviceOut = "$runDir/.stdout"
            val deviceErr = "$runDir/.stderr"
            val deviceExit = "$runDir/.exit"
            val deviceTimeout = (timeout + TIMEOUT_GRACE).inWholeSeconds.coerceAtLeast(1)
            val killAfter = TIMEOUT_GRACE.inWholeSeconds.coerceAtLeast(1)
            val script = buildString {
                append("cd '${shellEscape(runDir)}' && ")
                append("chmod u+x ")
                append((listOf(deviceExe) + onDeviceArgs.filter { it.startsWith("$runDir/") })
                    .joinToString(" ") { "'${shellEscape(it)}'" })
                append(" ; ")
                for (entry in request.environment.entries) {
                    val envName = entry.key
                    require(envName.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) { "Invalid environment variable: $envName" }
                    append("$envName='${shellEscape(entry.value)}' ")
                }
                append("LD_LIBRARY_PATH='${shellEscape(runDir)}' ")
                append("/bin/timeout -k ${killAfter}s ${deviceTimeout}s ")
                append((listOf(deviceExe) + onDeviceArgs).joinToString(" ") { "'${shellEscape(it)}'" })
                append(" < ")
                append(stdinPath)
                append(" > '${shellEscape(deviceOut)}' 2> '${shellEscape(deviceErr)}'")
                append(" ; printf '%d' \"\$?\" > '${shellEscape(deviceExit)}'")
            }

            val hdcOut = ByteArrayOutputStream()
            val hdcErr = ByteArrayOutputStream()
            val response = executeHdc(listOf("-t", device, "shell", script), timeout, hdcOut, hdcErr)
            if (response.exitCode == null) {
                return ExecuteResponse(null, elapsed(startNanos))
            }
            val hdcOutput = hdcOut.toString("UTF-8") + hdcErr.toString("UTF-8")
            check(response.exitCode == 0 && !hdcOutput.contains("[Fail]")) {
                "hdc shell failed (${response.exitCode}): $hdcOutput"
            }

            val localOut = File(localTempDir, "stdout")
            val localErr = File(localTempDir, "stderr")
            val localExit = File(localTempDir, "exit")
            hdc(device, timeout, "file", "recv", deviceOut, localOut.absolutePath)
            hdc(device, timeout, "file", "recv", deviceErr, localErr.absolutePath)
            hdc(device, timeout, "file", "recv", deviceExit, localExit.absolutePath)
            val exitCode = localExit.readText().trim().toIntOrNull()
                ?: error("Could not determine device exit code from '${localExit.readText()}'")
            request.stdout.write(localOut.readBytes())
            request.stdout.flush()
            request.stderr.write(localErr.readBytes())
            request.stderr.flush()
            return ExecuteResponse(exitCode, elapsed(startNanos))
        } finally {
            localTempDir.deleteRecursively()
            if (deviceDirCreated) {
                runCatching {
                    hdc(device, 10.seconds, "shell", "rm -rf '${shellEscape(runDir)}'")
                }.onFailure {
                    logger.warning("Failed to remove OHOS device directory $runDir: ${it.message}")
                }
            }
        }
    }

    private fun findConnectedDevice(timeout: Duration): String {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val response = executeHdc(listOf("list", "targets", "-v"), timeout, out, err)
        val output = out.toString("UTF-8") + err.toString("UTF-8")
        check(response.exitCode == 0 && !output.contains("[Fail]")) {
            "hdc list targets failed (${response.exitCode}): $output"
        }
        return findFirstConnectedDeviceId(output)
            ?: error("No connected OHOS device found. Set $DEVICE_ENV or connect a device.")
    }

    private fun hdc(device: String, timeout: Duration, vararg args: String): String {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val response = executeHdc(listOf("-t", device) + args, timeout, out, err)
        val output = out.toString("UTF-8") + err.toString("UTF-8")
        check(response.exitCode != null) {
            "hdc ${args.joinToString(" ")} timed out"
        }
        check(response.exitCode == 0 && !output.contains("[Fail]")) {
            "hdc ${args.joinToString(" ")} failed (${response.exitCode}): $output"
        }
        return output
    }

    private fun executeHdc(
        args: List<String>,
        timeout: Duration,
        stdout: OutputStream,
        stderr: OutputStream,
    ): ExecuteResponse = hostExecutor.execute(
        ExecuteRequest(
            executableAbsolutePath = hdcPath,
            args = args.toMutableList(),
            workingDirectory = File(".").absoluteFile,
            stdout = stdout,
            stderr = stderr,
            timeout = timeout,
        )
    )

    private fun elapsed(startNanos: Long): Duration =
        ((System.nanoTime() - startNanos) / 1_000_000).milliseconds

    private fun shellEscape(arg: String): String = arg.replace("'", "'\\''")
}
