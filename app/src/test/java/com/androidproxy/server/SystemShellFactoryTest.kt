package com.fentanyl.server

import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.StandardEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SystemShellFactoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun testShellExecutable(): String =
        if (File(SystemShellFactory.DEFAULT_SHELL_EXECUTABLE).exists()) {
            SystemShellFactory.DEFAULT_SHELL_EXECUTABLE
        } else {
            "/bin/sh"
        }

    private fun capturingExitCallback(
        exitCode: AtomicInteger,
        latch: CountDownLatch
    ): ExitCallback = object : ExitCallback {
        override fun onExit(exitValue: Int) {
            exitCode.set(exitValue)
            latch.countDown()
        }

        override fun onExit(exitValue: Int, exitMessage: String?) {
            onExit(exitValue)
        }

        override fun onExit(exitValue: Int, exitMessage: String?, closeImmediately: Boolean) {
            onExit(exitValue)
        }
    }

    @Test
    fun execCommandStreamsStdoutStderrAndExitCodeInWorkingDir() {
        val workingDir = tempFolder.newFolder("app_files")
        val tmpDir = File(workingDir, "tmp")
        val factory = SystemCommandFactory(workingDir, tmpDir, testShellExecutable())

        val command = factory.createCommand(
            null,
            "echo out_line; echo err_line 1>&2; echo HOME=\$HOME; echo TMPDIR=\$TMPDIR; pwd; exit 42"
        )
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val latch = CountDownLatch(1)
        val exitCode = AtomicInteger(-1)

        command.setInputStream(ByteArrayInputStream(ByteArray(0)))
        command.setOutputStream(stdout)
        command.setErrorStream(stderr)
        command.setExitCallback(capturingExitCallback(exitCode, latch))

        command.start(null, null)
        assertTrue("Command timed out", latch.await(5, TimeUnit.SECONDS))
        command.destroy(null)

        val outText = stdout.toString(Charsets.UTF_8)
        val errText = stderr.toString(Charsets.UTF_8)

        assertEquals(42, exitCode.get())
        assertTrue("Expected out_line in stdout: $outText", outText.contains("out_line"))
        assertTrue("Expected err_line in stderr: $errText", errText.contains("err_line"))
        assertTrue("Expected HOME to be workingDir: $outText", outText.contains("HOME=${workingDir.absolutePath}"))
        assertTrue("Expected TMPDIR to be tmpDir: $outText", outText.contains("TMPDIR=${tmpDir.absolutePath}"))
        assertTrue("Expected pwd to be workingDir: $outText", outText.contains(workingDir.canonicalPath))
    }

    @Test
    fun interactiveShellExecutesPipedCommandsAndExitsCleanly() {
        val workingDir = tempFolder.newFolder("shell_files")
        val factory = SystemShellFactory(workingDir, File(workingDir, "tmp"), testShellExecutable())

        val shell = factory.createShell(null)
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val latch = CountDownLatch(1)
        val exitCode = AtomicInteger(-1)

        val inputScript = "echo interactive_hello\nexit 0\n".toByteArray(Charsets.UTF_8)
        shell.setInputStream(ByteArrayInputStream(inputScript))
        shell.setOutputStream(stdout)
        shell.setErrorStream(stderr)
        shell.setExitCallback(capturingExitCallback(exitCode, latch))

        shell.start(null, null)
        assertTrue("Interactive shell timed out", latch.await(5, TimeUnit.SECONDS))
        shell.destroy(null)

        assertEquals(0, exitCode.get())
        assertTrue(stdout.toString(Charsets.UTF_8).contains("interactive_hello"))
    }

    @Test
    fun writeWithCrLfTranslatesLoneLfAndPreservesCrLfAcrossChunks() {
        val loneLfOut = ByteArrayOutputStream()
        val loneLfBytes = "a\nb\n".toByteArray(Charsets.UTF_8)
        assertFalse(writeWithCrLf(loneLfBytes, loneLfBytes.size, loneLfOut, prevWasCr = false))
        assertEquals("a\r\nb\r\n", loneLfOut.toString(Charsets.UTF_8))

        val existingCrLfOut = ByteArrayOutputStream()
        val existingCrLfBytes = "a\r\nb\n".toByteArray(Charsets.UTF_8)
        assertFalse(writeWithCrLf(existingCrLfBytes, existingCrLfBytes.size, existingCrLfOut, prevWasCr = false))
        assertEquals("a\r\nb\r\n", existingCrLfOut.toString(Charsets.UTF_8))

        val splitOut = ByteArrayOutputStream()
        val chunk1 = "hello\r".toByteArray(Charsets.UTF_8)
        val chunk2 = "\nworld\n".toByteArray(Charsets.UTF_8)
        val prevWasCr = writeWithCrLf(chunk1, chunk1.size, splitOut, prevWasCr = false)
        assertTrue(prevWasCr)
        assertFalse(writeWithCrLf(chunk2, chunk2.size, splitOut, prevWasCr = prevWasCr))
        assertEquals("hello\r\nworld\r\n", splitOut.toString(Charsets.UTF_8))
    }

    @Test
    fun interactiveShellWithPtyEnvironmentTranslatesCrAndCrLf() {
        val workingDir = tempFolder.newFolder("pty_shell_files")
        val factory = SystemShellFactory(workingDir, File(workingDir, "tmp"), testShellExecutable())

        val shell = factory.createShell(null)
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val latch = CountDownLatch(1)
        val exitCode = AtomicInteger(-1)

        val inputScript = "echo crlf_ok\rexit 0\r".toByteArray(Charsets.UTF_8)
        shell.setInputStream(ByteArrayInputStream(inputScript))
        shell.setOutputStream(stdout)
        shell.setErrorStream(stderr)
        shell.setExitCallback(capturingExitCallback(exitCode, latch))

        val ptyEnv = StandardEnvironment().apply {
            set("TERM", "xterm-256color")
        }
        shell.start(null, ptyEnv)
        assertTrue("Interactive PTY shell timed out", latch.await(5, TimeUnit.SECONDS))
        shell.destroy(null)

        val outText = stdout.toString(Charsets.UTF_8)
        assertEquals(0, exitCode.get())
        assertTrue("Expected crlf_ok\\r\\n in stdout: $outText", outText.contains("crlf_ok\r\n"))
        assertTrue(
            "Expected both echoed input and translated shell output: $outText",
            outText.indexOf("crlf_ok\r\n") != outText.lastIndexOf("crlf_ok\r\n")
        )
        assertFalse("Did not expect doubled CR in stdout: $outText", outText.contains("crlf_ok\r\r\n"))
    }

    @Test
    fun createShellDisablesJobControlWithPlusMFlag() {
        val workingDir = tempFolder.newFolder("args_shell_files")
        val shellExecutable = testShellExecutable()
        val factory = SystemShellFactory(workingDir, File(workingDir, "tmp"), shellExecutable)

        val command = factory.createShell(null) as ProcessShellCommand

        assertEquals(listOf(shellExecutable, "-i", "+m"), command.commandArgs)
    }

    @Test
    fun interactiveShellDoesNotEmitTtyOrJobControlWarningsOnStderr() {
        val workingDir = tempFolder.newFolder("no_job_control_warning_files")
        val factory = SystemShellFactory(workingDir, File(workingDir, "tmp"), testShellExecutable())

        val shell = factory.createShell(null)
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val latch = CountDownLatch(1)
        val exitCode = AtomicInteger(-1)

        val inputScript = "echo no_warning_ok\nexit 0\n".toByteArray(Charsets.UTF_8)
        shell.setInputStream(ByteArrayInputStream(inputScript))
        shell.setOutputStream(stdout)
        shell.setErrorStream(stderr)
        shell.setExitCallback(capturingExitCallback(exitCode, latch))

        shell.start(null, null)
        assertTrue("Interactive shell timed out", latch.await(5, TimeUnit.SECONDS))
        shell.destroy(null)

        val outText = stdout.toString(Charsets.UTF_8)
        val errText = stderr.toString(Charsets.UTF_8)

        assertEquals(0, exitCode.get())
        assertTrue("Expected no_warning_ok in stdout: $outText", outText.contains("no_warning_ok"))
        assertFalse(
            "Did not expect tty fd warning in stderr: $errText",
            errText.contains("can't find tty fd", ignoreCase = true)
        )
        assertFalse(
            "Did not expect job control warning in stderr: $errText",
            errText.contains("job control", ignoreCase = true)
        )
    }
}
