package dev.rtlume.lsp

import dev.rtlume.RtlumePlatformTestCase
import dev.rtlume.settings.RtlumeSettings
import java.io.File
import java.nio.file.Files

/**
 * PLAN.md §4 M2 spec 1-2: the configured path wins when set, and "not
 * found"/"not executable" must be distinguishable from "not configured at
 * all" (the notification message differs - see [RtlumeLspNotifications]).
 *
 * Uses a real filesystem temp directory (not [myFixture]'s in-memory one:
 * `RtlumeServerPathResolver` calls `java.io.File`, which can't see the light
 * fixture's virtual filesystem).
 */
class RtlumeServerPathResolverTest : RtlumePlatformTestCase() {

    private lateinit var realTempDir: File

    override fun setUp() {
        super.setUp()
        realTempDir = Files.createTempDirectory("rtlume-server-path-test").toFile()
    }

    override fun tearDown() {
        try {
            RtlumeSettings.getInstance().slangServerPath = ""
            realTempDir.deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    fun testConfiguredPathThatDoesNotExistIsNotFound() {
        val missingPath = File(realTempDir, "does-not-exist").absolutePath
        RtlumeSettings.getInstance().slangServerPath = missingPath

        val resolution = RtlumeServerPathResolver.resolve()
        assertTrue(resolution is RtlumeServerPathResolver.Resolution.NotFound)
        assertEquals(missingPath, (resolution as RtlumeServerPathResolver.Resolution.NotFound).configuredPath)
    }

    fun testConfiguredPathThatExistsButIsNotExecutableIsNotFound() {
        val notExecutable = File(realTempDir, "not-executable")
        notExecutable.writeText("not a real binary")
        notExecutable.setExecutable(false)
        RtlumeSettings.getInstance().slangServerPath = notExecutable.absolutePath

        val resolution = RtlumeServerPathResolver.resolve()
        assertTrue(resolution is RtlumeServerPathResolver.Resolution.NotFound)
    }

    fun testConfiguredPathThatExistsAndIsExecutableIsFound() {
        val executable = File(realTempDir, "fake-slang-server")
        executable.writeText("#!/bin/sh\nexit 0\n")
        executable.setExecutable(true)
        RtlumeSettings.getInstance().slangServerPath = executable.absolutePath

        val resolution = RtlumeServerPathResolver.resolve()
        assertEquals(RtlumeServerPathResolver.Resolution.Found(executable.absolutePath), resolution)
    }
}
