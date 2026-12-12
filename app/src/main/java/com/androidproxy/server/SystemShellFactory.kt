package com.fentanyl.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.shell.ShellFactory
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-JVM [ShellFactory] launching `/system/bin/sh -i +m` (interactive, job control disabled)
 * over [ProcessBuilder] pipes scoped to app-private storage (no bundled bash, no JNI/NDK PTY,
 * no /sdcard).
 */
class SystemShellFactory(
    private val workingDir: File,
    private val tmpDir: File = File(workingDir, "tmp"),
    private val shellExecutable: String = DEFAULT_SHELL_EXECUTABLE
) : ShellFactory {

    override fun createShell(channel: ChannelSession?): Command {
        return ProcessShellCommand(
            commandArgs = listOf(shellExecutable, "-i", "+m"),
            workingDir = workingDir,
            tmpDir = tmpDir,
            isInteractiveShell = true
        )
    }

    companion object {
        const val DEFAULT_SHELL_EXECUTABLE = "/system/bin/sh"
    }
}

internal class ProcessShellCommand(
    internal val commandArgs: List<String>,
    private val workingDir: File,
    private val tmpDir: File,
    private val isInteractiveShell: Boolean = true
) : Command {

    private var inputStream: InputStream? = null
    private var outputStream: OutputStream? = null
    private var errorStream: OutputStream? = null
    private var exitCallback: ExitCallback? = null
    private val clientOutLock = Any()

    @Volatile
    private var process: Process? = null
    @Volatile
    private var scope: CoroutineScope? = null
    private val exitNotified = AtomicBoolean(false)

    override fun setInputStream(inStream: InputStream?) {
        this.inputStream = inStream
    }

    override fun setOutputStream(outStream: OutputStream?) {
        this.outputStream = outStream
    }

    override fun setErrorStream(errStream: OutputStream?) {
        this.errorStream = errStream
    }

    override fun setExitCallback(callback: ExitCallback?) {
        this.exitCallback = callback
    }

    override fun start(channel: ChannelSession?, env: Environment?) {
        if (!workingDir.exists()) workingDir.mkdirs()
        if (!tmpDir.exists()) tmpDir.mkdirs()

        val processBuilder = ProcessBuilder(commandArgs).apply {
            directory(workingDir)
            val environment = environment()
            val inheritedPath = environment["PATH"]?.takeIf { it.isNotBlank() } ?: DEFAULT_PATH
            environment.clear()
            environment["PATH"] = inheritedPath
            environment["HOME"] = workingDir.absolutePath
            environment["TMPDIR"] = tmpDir.absolutePath
            val requestedTerm = env?.env?.get("TERM")
            environment["TERM"] = if (requestedTerm != null && TERM_REGEX.matches(requestedTerm)) {
                requestedTerm
            } else {
                DEFAULT_TERM
            }
        }

        val startedProcess = processBuilder.start()
        this.process = startedProcess

        val commandScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        this.scope = commandScope

        val ptyLineMode = isInteractiveShell && env != null &&
            (env.ptyModes.orEmpty().isNotEmpty() || env.env.orEmpty().containsKey("TERM"))

        val stdoutJob = commandScope.launch {
            if (ptyLineMode) {
                pumpOutputStreamWithCrLf(startedProcess.inputStream, outputStream)
            } else {
                pumpStream(startedProcess.inputStream, outputStream)
            }
        }
        val stderrJob = commandScope.launch {
            if (ptyLineMode) {
                pumpOutputStreamWithCrLf(startedProcess.errorStream, errorStream)
            } else {
                pumpStream(startedProcess.errorStream, errorStream)
            }
        }
        val stdinJob: Job? = inputStream?.let { sshIn ->
            commandScope.launch {
                try {
                    if (ptyLineMode) {
                        pumpPtyStdin(sshIn, startedProcess.outputStream, outputStream)
                    } else {
                        pumpStream(sshIn, startedProcess.outputStream)
                    }
                } finally {
                    try {
                        startedProcess.outputStream.close()
                    } catch (_: IOException) {
                        // Process already closed stdin
                    }
                }
            }
        }

        commandScope.launch {
            val exitCode = try {
                startedProcess.waitFor()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                -1
            }

            try {
                stdoutJob.join()
            } catch (_: Exception) {
            }
            try {
                stderrJob.join()
            } catch (_: Exception) {
            }

            stdinJob?.cancel()
            notifyExitOnce(exitCode)
            commandScope.cancel()
        }
    }

    override fun destroy(channel: ChannelSession?) {
        val currentProcess = process
        process = null
        if (currentProcess != null) {
            if (currentProcess.isAlive) {
                currentProcess.destroy()
                if (currentProcess.isAlive) {
                    currentProcess.destroyForcibly()
                }
            }
            closeQuietly(currentProcess.inputStream)
            closeQuietly(currentProcess.errorStream)
            closeQuietly(currentProcess.outputStream)
        }

        val currentScope = scope
        scope = null
        currentScope?.cancel()

        notifyExitOnce(-1)
    }

    private fun closeQuietly(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (_: IOException) {
            // Ignore stream close errors during teardown
        }
    }

    private fun CoroutineScope.pumpStream(source: InputStream, target: OutputStream?) {
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        try {
            while (isActive) {
                val bytesRead = source.read(buffer)
                if (bytesRead == -1) break
                if (bytesRead > 0 && target != null) {
                    target.write(buffer, 0, bytesRead)
                    target.flush()
                }
            }
        } catch (_: IOException) {
            // Stream closed on process exit or channel teardown
        }
    }

    private fun CoroutineScope.pumpOutputStreamWithCrLf(
        source: InputStream,
        target: OutputStream?
    ) {
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        var prevWasCr = false
        try {
            while (isActive) {
                val bytesRead = source.read(buffer)
                if (bytesRead == -1) break
                if (bytesRead > 0 && target != null) {
                    synchronized(clientOutLock) {
                        prevWasCr = writeWithCrLf(buffer, bytesRead, target, prevWasCr)
                        target.flush()
                    }
                }
            }
        } catch (_: IOException) {
            // Stream closed on process exit or channel teardown
        }
    }

    private fun CoroutineScope.pumpPtyStdin(
        source: InputStream,
        processStdin: OutputStream,
        clientOut: OutputStream?
    ) {
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        val stdinOut = ByteArrayOutputStream(STREAM_BUFFER_SIZE)
        val echoOut = ByteArrayOutputStream(STREAM_BUFFER_SIZE)
        var prevWasCr = false
        try {
            while (isActive) {
                val bytesRead = source.read(buffer)
                if (bytesRead == -1) break
                if (bytesRead <= 0) continue

                stdinOut.reset()
                echoOut.reset()
                for (i in 0 until bytesRead) {
                    val b = buffer[i].toInt() and 0xFF
                    when {
                        b == 0x0D -> {
                            stdinOut.write(0x0A)
                            echoOut.write(0x0D)
                            echoOut.write(0x0A)
                            prevWasCr = true
                        }
                        b == 0x0A -> {
                            if (prevWasCr) {
                                prevWasCr = false
                            } else {
                                stdinOut.write(0x0A)
                                echoOut.write(0x0D)
                                echoOut.write(0x0A)
                            }
                        }
                        else -> {
                            prevWasCr = false
                            stdinOut.write(b)
                            when {
                                b == 0x7F || b == 0x08 -> {
                                    echoOut.write(0x08)
                                    echoOut.write(0x20)
                                    echoOut.write(0x08)
                                }
                                b == 0x09 || b in 0x20..0x7E || b >= 0x80 -> {
                                    echoOut.write(b)
                                }
                            }
                        }
                    }
                }

                if (echoOut.size() > 0 && clientOut != null) {
                    synchronized(clientOutLock) {
                        echoOut.writeTo(clientOut)
                        clientOut.flush()
                    }
                }
                if (stdinOut.size() > 0) {
                    stdinOut.writeTo(processStdin)
                    processStdin.flush()
                }
            }
        } catch (_: IOException) {
            // Stream closed on process exit or channel teardown
        }
    }

    private fun notifyExitOnce(exitCode: Int) {
        if (exitNotified.compareAndSet(false, true)) {
            exitCallback?.onExit(exitCode)
        }
    }

    companion object {
        private const val STREAM_BUFFER_SIZE = 4096
        private const val DEFAULT_PATH = "/system/bin:/system/xbin:/usr/bin:/bin"
        private const val DEFAULT_TERM = "xterm-256color"
        private val TERM_REGEX = Regex("^[A-Za-z0-9._+-]{1,64}$")
    }
}

/**
 * Translates every lone LF (`\n`, 0x0A) not preceded by CR (`\r`, 0x0D) into CRLF (`\r\n`),
 * preserving existing `\r\n` sequences (including across chunk boundaries).
 *
 * @return `true` if the last byte written in this chunk was `\r` (0x0D).
 */
internal fun writeWithCrLf(
    buffer: ByteArray,
    length: Int,
    output: OutputStream,
    prevWasCr: Boolean = false
): Boolean {
    var lastWasCr = prevWasCr
    var chunkStart = 0
    for (i in 0 until length) {
        val b = buffer[i].toInt() and 0xFF
        if (b == 0x0A && !lastWasCr) {
            if (i > chunkStart) {
                output.write(buffer, chunkStart, i - chunkStart)
            }
            output.write(0x0D)
            output.write(0x0A)
            chunkStart = i + 1
            lastWasCr = false
        } else {
            lastWasCr = (b == 0x0D)
        }
    }
    if (chunkStart < length) {
        output.write(buffer, chunkStart, length - chunkStart)
    }
    return lastWasCr
}
