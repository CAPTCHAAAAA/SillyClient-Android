package com.sillyclient.runtime

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class V1155HardeningTest {

    private fun withTempRoot(test: (File) -> Unit) {
        val parent = System.getenv("SILLYCLIENT_TEST_TEMP_DIR")?.let(::File)
        parent?.mkdirs()
        val root = if (parent != null) Files.createTempDirectory(parent.toPath(), "v1155-").toFile()
        else Files.createTempDirectory("v1155-").toFile()
        try {
            test(root)
        } finally {
            if (parent != null) require(ManagedFiles.isWithin(root, parent))
            root.deleteRecursively()
        }
    }

    @Test
    fun resolveForRemovalAllowsUnregisteredPartialInstanceAndProtectsUnrelatedUserDir() = withTempRoot { root ->
        val appFiles = File(root, "app").apply { mkdirs() }
        val servers = File(root, "servers").apply { mkdirs() }
        val customRoot = File(root, "shared").apply { mkdirs() }
        val registry = InstallLocationRegistry(
            appFilesDir = appFiles,
            serversRoot = servers,
            installationsRoot = File(appFiles, "installations"),
            registryFile = File(appFiles, "install-locations.json"),
            customRootsProvider = { listOf(customRoot) }
        )

        // Case 1 (#23): unregistered partial custom directory with server.js / pending marker
        val partialDir = File(customRoot, "BrokenTavern").apply { mkdirs() }
        File(partialDir, InstanceInstaller.DEPENDENCY_MARKER).writeText("pending")
        val partialTarget = registry.resolveForRemoval("BrokenTavern", partialDir.absolutePath)
        assertEquals(partialDir.canonicalFile, partialTarget.directory.canonicalFile)
        assertTrue(partialTarget.canDeleteFiles)

        // Case 2 (#23): unregistered non-empty user folder with NO instance markers -> never throws, preserves files
        val userDir = File(customRoot, "UserPhotos").apply { mkdirs() }
        File(userDir, "vacation.jpg").writeText("keep me")
        val userTarget = registry.resolveForRemoval("ZombieCard", userDir.absolutePath)
        assertEquals(userDir.canonicalFile, userTarget.directory.canonicalFile)
        assertFalse(userTarget.canDeleteFiles)

        // Case 3: deleting approved root itself is never permitted
        val rootTarget = registry.resolveForRemoval("RootCard", customRoot.absolutePath)
        assertFalse(rootTarget.canDeleteFiles)
    }

    @Test
    fun instanceInstallerPropagatesActualDependencyFailureReasonInsteadOfGenericRejection() = withTempRoot { root ->
        val servers = File(root, "servers").apply { mkdirs() }
        val target = File(servers, "demo")
        val installer = InstanceInstaller(
            serversRoot = servers,
            dependenciesComplete = { false },
            dependencyFailureReason = { "依赖下载网络失败 (ETIMEDOUT)" }
        )
        val error = assertThrows(IllegalStateException::class.java) {
            installer.prepare(
                target = target,
                ensureActive = {},
                extract = { dir ->
                    File(dir, "server.js").writeText("// ok")
                    true
                },
                installDependencies = { false },
                commit = { it() },
                instanceId = "demo",
                allowFreshInstall = true
            )
        }
        assertTrue(error.message.orEmpty().contains("ETIMEDOUT"))
        assertFalse(error.message.orEmpty().contains("依赖安装被拒绝"))
    }

    @Test
    fun bundledRuntimeReportsActionableMessageOnCorruptZipArchive() = withTempRoot { root ->
        val home = File(root, "tarven")
        val usr = File(home, "usr")
        val native = File(root, "native").apply { mkdirs() }
        val node = File(native, "node").apply { writeText("node") }
        val paths = RuntimePaths(
            root, home, File(home, "bootstrap"), File(home, "servers"), usr, File(usr, "lib"),
            File(home, "tmp"), File(home, "logs"), native, node
        )
        BundledRuntime(paths, "rev-corrupt") {
            ByteArrayInputStream("not-a-valid-zip-stream".toByteArray(Charsets.UTF_8))
        }.use { runtime ->
            val execErr = assertThrows(ExecutionException::class.java) {
                runtime.prepareAsync().get(5, TimeUnit.SECONDS)
            }
            val msg = execErr.cause?.message.orEmpty()
            assertTrue("Expected actionable corrupt-archive guidance, got: $msg", msg.contains("重新下载官方安装包"))
        }
    }

    @Test
    fun runtimeFileUtilsUnzipFileExtractsCentralDirectoryCleanlyAndBlocksTraversal() = withTempRoot { root ->
        val zipFile = File(root, "valid.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("lib/a.txt"))
            zos.write("hello".toByteArray())
            zos.closeEntry()
        }
        val out = File(root, "out")
        RuntimeFileUtils.unzipFile(zipFile, out)
        assertEquals("hello", File(out, "lib/a.txt").readText())

        val evilZip = File(root, "evil.zip")
        ZipOutputStream(evilZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("../escape.txt"))
            zos.write("bad".toByteArray())
            zos.closeEntry()
        }
        assertThrows(IllegalStateException::class.java) {
            RuntimeFileUtils.unzipFile(evilZip, File(root, "out2"))
        }
    }

    @Test
    fun startupReadinessPolicySanitizesAndIncludesLogTailOnTimeout() {
        val msg = StartupReadinessPolicy.formatTimeoutDiagnostic(
            elapsedSeconds = 120,
            processAlive = true,
            lastFailure = TavernReadiness.Failure.CONNECTION,
            lastStatus = null,
            silentSeconds = 95,
            lastLogTail = "Loading /storage/emulated/0/SillyClient/my-card/server.js\nStill compiling bundle"
        )
        assertTrue(msg.contains("最近输出："))
        assertTrue(msg.contains("Still compiling bundle"))
        assertFalse(msg.contains("/storage/emulated/0/SillyClient"))
    }

    @Test
    fun startupReadinessPolicyExtendsBudgetDuringSilentFrontendCompilation() {
        val sec = 1_000_000_000L
        val t0 = 1_000_000L
        assertTrue(StartupReadinessPolicy.isCompilingPhase("Collecting and creating stats for user: default-user\nCompiling frontend libraries..."))
        assertFalse(StartupReadinessPolicy.isCompilingPhase("Starting server"))
        // Silent for 90s at elapsed=130s: normal phase times out, compiling phase stays alive up to 240s
        assertTrue(StartupReadinessPolicy.isTimedOut(t0, t0 + 130 * sec, t0 + 40 * sec, compiling = false))
        assertFalse(StartupReadinessPolicy.isTimedOut(t0, t0 + 130 * sec, t0 + 40 * sec, compiling = true))
        assertFalse(StartupReadinessPolicy.isTimedOut(t0, t0 + 239 * sec, t0 + 40 * sec, compiling = true))
        assertTrue(StartupReadinessPolicy.isTimedOut(t0, t0 + 240 * sec, t0 + 40 * sec, compiling = true))
    }

    @Test
    fun npmFailureCapturesTlsNetworkErrorsAndDiagnosticTags() {
        val tlsFailure = NpmFailure()
        tlsFailure.accept("npm error code UNABLE_TO_VERIFY_LEAF_SIGNATURE")
        assertTrue(tlsFailure.networkFailure)
        assertEquals("UNABLE_TO_VERIFY_LEAF_SIGNATURE", tlsFailure.lastErrorCode)

        val spaceFailure = NpmFailure()
        spaceFailure.accept("npm error errno -28")
        spaceFailure.accept("npm error nospc ENOSPC: no space left on device")
        assertFalse(spaceFailure.networkFailure)
        assertEquals("ENOSPC", spaceFailure.lastErrorCode)

        val tagFailure = NpmFailure()
        tagFailure.accept("npm error syscall spawn")
        assertEquals("syscall spawn", tagFailure.lastErrorTag)
    }
}
