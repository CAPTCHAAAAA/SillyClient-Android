package com.sillyclient.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/** Source transactions never replace a nonempty existing instance. */
class InstanceInstaller(
    private val serversRoot: File,
    private val installLocations: InstallLocationRegistry? = null,
    private val dependenciesComplete: (File) -> Boolean = { File(it, "node_modules").isDirectory },
    private val dependenciesDiagnosis: (File) -> String = { "node_modules 缺失或依赖不完整" },
    private val dependencyFailureReason: () -> String? = { null },
    private val extractFailureReason: () -> String? = { null },
    private val removeStaging: (File, File, File, () -> Unit) -> Boolean = { directory, root, _, verify ->
        verify()
        ManagedFiles.deleteDirectory(directory, root)
    }
) {
    fun prepare(
        target: File,
        ensureActive: () -> Unit,
        extract: (File) -> Boolean,
        installDependencies: (File) -> Boolean,
        commit: (() -> Unit) -> Unit,
        instanceId: String? = null,
        allowFreshInstall: Boolean = true
    ) {
        ensureActive()
        val id = instanceId ?: target.name
        if (installLocations != null) {
            require(installLocations.resolve(id, target.absolutePath).canonicalFile == target.canonicalFile) {
                "Installation target does not match the instance location"
            }
        } else require(ManagedFiles.isWithin(target, serversRoot)) { "Instance is outside the managed scope" }
        require(!File(target, InstanceRemoval.REMOVAL_MARKER).isFile) {
            "该位置正在后台清理，请稍后重试或更换实例名"
        }
        require(ManagedFiles.isWithin(File(target, "server.js"), target)) { "Linked instance source was preserved" }
        if (File(target, "server.js").isFile) {
            prepareDependencies(target, ensureActive, installDependencies, commit)
            ensureActive()
            commit { installLocations?.registerCommitted(id, target) }
            return
        }
        // 启动既有实例绝不携带创建意图：目标缺失/损坏时拒绝静默全新安装顶替用户数据，
        // 只给出清晰中文引导（创建流程恒为 allowFreshInstall=true，不受此闸门影响）。
        if (!allowFreshInstall) {
            if (exists(target)) throw IllegalStateException(
                "实例安装目录已损坏（缺少 server.js）：${target.absolutePath}。" +
                    "为保护你的数据，本次启动未执行任何重装；请通过「导入数据（ZIP）」恢复，或卸载后重新创建实例"
            )
            throw IllegalStateException(
                "实例安装目录不存在：${target.absolutePath}。" +
                    "目录可能已被移动或删除，为防数据被静默顶替，本次启动已拒绝自动全新安装；" +
                    "若确认数据已丢失，请卸载此实例后重新创建"
            )
        }
        requireEmptyOrMissing(target)
        val originalTarget = if (exists(target)) attributes(target) else null
        val parent = requireNotNull(target.absoluteFile.parentFile) { "Instance has no parent directory" }
        check(parent.isDirectory || parent.mkdirs()) {
            "无法创建实例存放目录（存储权限可能已失效、目录只读或外部存储不可用），请前往设置重新选择实例存放文件夹后重试"
        }
        val root = installLocations?.allowedRootFor(target) ?: serversRoot
        require(ManagedFiles.isWithin(target, root)) { "Installation parent changed; existing files were preserved" }
        sweepStaleStaging(parent)
        // A sibling is on the destination filesystem; publication never copies node_modules.
        val staging = Files.createTempDirectory(parent.toPath(), STAGING_PREFIX).toFile()
        val identity = attributes(staging)
        val owner = UUID.randomUUID().toString()
        val markerName = ".sillyclient-install-$owner"
        try {
            Files.newOutputStream(File(staging, markerName).toPath(), StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use {
                it.write(owner.toByteArray(Charsets.US_ASCII))
            }
            // .nomedia 必须在批量写入前就位：实例整树退出 MediaStore 扫描。
            // 2 万级依赖文件写共享存储会触发 MediaProvider 逐文件重索引（实测 111% CPU ×
            // 120s、42°C），它是创建期发热与卡顿的主因；同时杜绝实例媒体混进系统相册。
            File(staging, ".nomedia").writeBytes(ByteArray(0))
        } catch (error: Exception) {
            try {
                if (sameDirectory(staging, identity)) Files.delete(staging.toPath())
            } catch (cleanupError: Exception) { error.addSuppressed(cleanupError) }
            throw error
        }
        fun requireOwned(directory: File) {
            require(ManagedFiles.isWithin(directory, root) &&
                (identity.fileKey() == null || sameDirectory(directory, identity))) {
                "Installation directory changed; its files were preserved"
            }
            val marker = File(directory, markerName)
            require(ManagedFiles.isWithin(marker, directory) && marker.isFile && marker.length() == owner.length.toLong() &&
                marker.readText() == owner) { "Installation ownership changed; its files were preserved" }
        }
        var committed = false
        var failure: Throwable? = null
        try {
            val extracted = extract(staging)
            val hasServerJs = File(staging, "server.js").isFile &&
                ManagedFiles.isWithin(File(staging, "server.js"), staging)
            if (!extracted || !hasServerJs) {
                val detail = extractFailureReason()?.takeIf { it.isNotBlank() }
                    ?: if (extracted && !hasServerJs) "压缩包内缺少 server.js" else null
                val msg = if (detail != null) "Source extraction failed ($detail)" else "Source extraction failed"
                throw IllegalStateException(msg)
            }
            requireOwned(staging)
            ensureActive()
            prepareDependencies(staging, ensureActive, installDependencies, commit)
            ensureActive()
            commit {
                val publish = {
                    requireOwned(staging)
                    requireEmptyOrMissing(target)
                    if (originalTarget != null) {
                        require(sameDirectory(target, originalTarget)) { "Installation target changed; existing files were preserved" }
                        Files.delete(target.toPath())
                    } else require(!exists(target)) { "Installation target appeared; existing files were preserved" }
                    try {
                        Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    } catch (error: Exception) {
                        if (originalTarget != null && !exists(target)) {
                            try { Files.createDirectory(target.toPath()) }
                            catch (restoreError: Exception) { error.addSuppressed(restoreError) }
                        }
                        throw error
                    }
                    Unit
                }
                if (installLocations != null) {
                    installLocations.commitNewInstallation(id, target, publish) {
                        requireOwned(target)
                        require(!exists(staging)) { "Installation rollback destination changed; files were preserved" }
                        Files.move(target.toPath(), staging.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        if (originalTarget != null) Files.createDirectory(target.toPath())
                    }
                } else publish()
                committed = true
            }
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                if (committed) {
                    requireOwned(target)
                    check(File(target, markerName).delete()) { "Installation completed but its temporary ownership marker could not be removed" }
                } else if (exists(staging)) {
                    requireOwned(staging)
                    check(removeStaging(staging, root, File(staging, markerName)) { requireOwned(staging) }) {
                        "Could not remove incomplete installation staging"
                    }
                }
            } catch (cleanupError: Exception) {
                if (failure != null) failure.addSuppressed(cleanupError) else throw cleanupError
            }
        }
    }

    private fun prepareDependencies(
        directory: File,
        ensureActive: () -> Unit,
        installDependencies: (File) -> Boolean,
        commit: (() -> Unit) -> Unit
    ) {
        val dependencies = File(directory, "node_modules")
        val marker = File(directory, DEPENDENCY_MARKER)
        require(ManagedFiles.isWithin(dependencies, directory) && ManagedFiles.isWithin(marker, directory)) {
            "Dependency paths escape the instance; existing files were preserved"
        }
        if (dependenciesComplete(directory) && !exists(marker)) return
        fun ownedMarker(): Boolean = marker.isFile && marker.length() == MARKER_CONTENT.length.toLong() &&
            marker.readText() == MARKER_CONTENT
        ensureActive()
        commit {
            if (exists(marker)) require(ownedMarker()) { "Dependency state marker is not owned by the runtime" }
            else Files.newOutputStream(marker.toPath(), StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use {
                it.write(MARKER_CONTENT.toByteArray(Charsets.US_ASCII))
            }
        }
        // Failed or cancelled npm may leave a partial node_modules directory; retry while marked.
        val installed = installDependencies(directory)
        check(installed) {
            val reason = dependencyFailureReason()?.trim()?.takeIf { it.isNotEmpty() }
            if (reason != null) "$reason；实例数据已保留" else "依赖安装失败，请检查网络或日志后重试；实例数据已保留"
        }
        check(ManagedFiles.isWithin(dependencies, directory)) { "依赖目录逃逸实例范围；实例数据已保留" }
        if (!dependenciesComplete(directory)) {
            throw IllegalStateException(
                "依赖完整性校验未通过（${dependenciesDiagnosis(directory)}）；实例数据已保留"
            )
        }
        ensureActive()
        commit {
            check(ownedMarker() && marker.delete()) { "Could not finish dependency installation state" }
        }
    }

    private fun requireEmptyOrMissing(directory: File) {
        require(!exists(directory) || (directory.isDirectory && directory.listFiles()?.isEmpty() == true)) {
            "Installation destination must be new or empty; existing files were preserved"
        }
    }

    private fun attributes(directory: File): BasicFileAttributes =
        Files.readAttributes(directory.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).also {
            require(it.isDirectory && !it.isSymbolicLink) { "Installation directory is not a safe directory" }
        }

    private fun sameDirectory(directory: File, expected: BasicFileAttributes): Boolean {
        if (!exists(directory) || !ManagedFiles.isUnlinked(directory)) return false
        val actual = attributes(directory)
        return expected.fileKey()?.let { it == actual.fileKey() }
            ?: (expected.creationTime() == actual.creationTime())
    }

    private fun exists(file: File): Boolean = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    /**
     * Installs are serialized, so any `.sillyclient-install-*` sibling from an
     * earlier run is a cancelled or crashed transaction: reclaim it in the
     * background so failed creations never litter the instance root.
     */
    private fun sweepStaleStaging(parent: File) {
        val stale = parent.listFiles { file -> file.isDirectory && file.name.startsWith(STAGING_PREFIX) }
            ?.takeIf { it.isNotEmpty() } ?: return
        Thread {
            for (directory in stale) {
                try { ManagedFiles.deleteDirectory(directory, parent) }
                catch (_: Exception) { /* best effort; retried on the next install */ }
            }
        }.apply {
            name = "SC-install-staging-sweep"
            isDaemon = true
        }.start()
    }

    companion object {
        internal const val STAGING_PREFIX = ".sillyclient-install-"
        internal const val DEPENDENCY_MARKER = ".sillyclient-dependencies-pending"
        private const val MARKER_CONTENT = "sillyclient-dependencies-v1\n"
    }
}
