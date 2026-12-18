package com.xalitoria.k2wasm.core

import java.io.IOException
import java.util.concurrent.TimeUnit

/** Result of executing an external toolchain command (such as `wasm-opt` or `wasm-tools`). */
public data class CommandResult(
    val exitCode: Int,
    val output: String,
)

/** Abstraction for running external commands with a bounded timeout (injectable for testing/embedding). */
public fun interface CommandExecutor {
    public fun execute(command: List<String>, timeoutSeconds: Long): CommandResult
}

/** Default [CommandExecutor] backed by [ProcessBuilder] with merged output draining and timeout enforcement. */
public object ProcessCommandExecutor : CommandExecutor {
    public const val DEFAULT_TIMEOUT_SECONDS: Long = 300L
    public const val VERSION_PROBE_TIMEOUT_SECONDS: Long = 10L
    private const val MAX_CAPTURED_OUTPUT_CHARS: Int = 2 * 1024 * 1024

    override fun execute(command: List<String>, timeoutSeconds: Long): CommandResult {
        require(command.isNotEmpty()) { "Command must not be empty." }
        require(timeoutSeconds > 0) { "timeoutSeconds must be > 0 (got $timeoutSeconds)." }
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = StringBuilder()
        var readerError: IOException? = null
        val readerThread = Thread(
            {
                try {
                    process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val chunk = CharArray(4096)
                        while (true) {
                            val read = reader.read(chunk)
                            if (read < 0) break
                            val remaining = MAX_CAPTURED_OUTPUT_CHARS - output.length
                            if (remaining > 0) {
                                output.appendRange(chunk, 0, minOf(read, remaining))
                            }
                        }
                    }
                } catch (e: IOException) {
                    readerError = e
                }
            },
            "k2wasm-proc-reader",
        ).apply {
            isDaemon = true
            start()
        }

        val finished = try {
            process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            process.destroyForcibly()
            readerThread.interrupt()
            Thread.currentThread().interrupt()
            throw e
        }

        if (!finished) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
            readerThread.join(1_000)
            throw IllegalStateException(
                "Command timed out after ${timeoutSeconds}s: ${command.joinToString(" ")}",
            )
        }
        readerThread.join(5_000)
        val exitCode = process.exitValue()
        readerError?.let { err ->
            if (exitCode == 0 && output.isEmpty()) {
                throw IllegalStateException("Failed to read output of '${command.first()}': ${err.message}", err)
            }
        }
        return CommandResult(exitCode = exitCode, output = output.toString())
    }
}
