package com.fentanyl.server

import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import java.io.File

/**
 * Pure-JVM [CommandFactory] executing remote SSH exec commands via `/system/bin/sh -c <command>`
 * over [ProcessBuilder] pipes scoped to app-private storage.
 */
class SystemCommandFactory(
    private val workingDir: File,
    private val tmpDir: File = File(workingDir, "tmp"),
    private val shellExecutable: String = SystemShellFactory.DEFAULT_SHELL_EXECUTABLE
) : CommandFactory {

    override fun createCommand(channel: ChannelSession?, command: String): Command {
        return ProcessShellCommand(
            commandArgs = listOf(shellExecutable, "-c", command),
            workingDir = workingDir,
            tmpDir = tmpDir,
            isInteractiveShell = false
        )
    }
}
