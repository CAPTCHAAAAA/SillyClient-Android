package com.sillyclient.runtime

import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** npm owns resolution, integrity and its reusable content cache; instances never borrow live trees. */
class DependencyInstaller(
    private val paths: RuntimePaths,
    private val operations: OperationCoordinator,
    private val supervisor: ProcessSupervisor,
    private val log: (String) -> Unit,
    private val diagnostic: (String) -> Unit = {},
    private val onProgress: (stage: String, detail: String) -> Unit = { _, detail -> log(detail) },
    private val nanoTime: () -> Long = System::nanoTime,
    private val startProcess: (ProcessBuilder) -> Process = { it.start() }
) {
    @Volatile
    var lastFailureReason: String? = null
        private set

    fun install(directory: File, operation: OperationCoordinator.Operation): Boolean {
        operations.ensureCurrent(operation)
        lastFailureReason = null
        val npm = File(paths.usrDir, "lib/node_modules/npm/bin/npm-cli.js")
        check(npm.isFile) { "Bundled npm is unavailable" }
        val cache = File(paths.tarvenHome, "npm-cache").apply { mkdirs() }
        val temp = File(paths.tarvenHome, "npm-tmp").apply { mkdirs() }
        val compileCache = File(paths.tarvenHome, "node-compile-cache").apply { mkdirs() }
        val bin = BundledNodeAlias.ensure(paths.tarvenHome, paths.nodeBin).parentFile!!
        paths.logsDir.mkdirs()
        val installLog = File(paths.logsDir, "npm-install.log")
        LogService.rotate(installLog)
        val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(INSTALL_TIMEOUT_MILLIS)
        val heartbeat = Executors.newSingleThreadScheduledExecutor {
            Thread(it, "SillyClient-npm-diagnostics").apply { isDaemon = true }
        }
        try {
            for ((index, registry) in REGISTRIES.withIndex()) {
                var subcommand = preferredSubcommand(directory)
                while (true) {
                    operations.ensureCurrent(operation)
                    val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - nanoTime())
                    if (remainingMillis <= 0) {
                        val reason = "依赖安装总超时（已超过 10 分钟），请保持应用在前台并检查网络后重试"
                        lastFailureReason = reason
                        log("[ERR] Dependency installation exhausted its total time budget; see npm-install.log")
                        return false
                    }
                    val diagnostics = NpmDiagnostics(index + 1, diagnostic, onHeartbeat = { progress ->
                        if (operations.isCurrent(operation)) onProgress(progress.stage, progress.detail)
                    }, nanoTime = nanoTime)
                    diagnostics.start()
                    log("[npm] Running $subcommand with $registry (verified cache preferred)")
                    val builder = ProcessBuilder(command(paths.nodeBin, npm, directory, cache, registry, subcommand))
                        .directory(directory).redirectErrorStream(true)
                    builder.environment().apply {
                        put("LD_LIBRARY_PATH", "${paths.usrLibDir.absolutePath}:${paths.nativeLibDir.absolutePath}")
                        put("PATH", "${bin.absolutePath}:/system/bin")
                        put("HOME", paths.tarvenHome.absolutePath)
                        put("TMPDIR", temp.absolutePath)
                        put("NODE_COMPILE_CACHE", compileCache.absolutePath)
                        put("npm_config_cache", cache.absolutePath)
                        put("npm_config_script_shell", "/system/bin/sh")
                    }
                    val process = operations.commit(operation) {
                        supervisor.track(startProcess(builder), operation.instanceId, operation)
                    }
                    val pulse = heartbeat.scheduleAtFixedRate({
                        if (operations.isCurrent(operation)) diagnostics.heartbeat()
                    }, NpmDiagnostics.PULSE_SECONDS, NpmDiagnostics.PULSE_SECONDS, TimeUnit.SECONDS)
                    var lastLog = 0L
                    val failure = NpmFailure()
                    val result = try {
                        supervisor.waitFor(process, remainingMillis) { line ->
                            if (operations.isCurrent(operation)) {
                                LogService.append(installLog, line)
                                diagnostics.accept(line)
                                failure.accept(line)
                                val now = nanoTime()
                                if (!isDiagnosticLine(line) &&
                                    (now - lastLog >= 250_000_000 || line.contains("npm error", ignoreCase = true))) {
                                    lastLog = now
                                    log("[npm] ${line.take(240)}")
                                }
                            }
                        }
                    } catch (error: Exception) {
                        diagnostics.finish(ProcessSupervisor.Result(null, false),
                            error is CancellationException || error is InterruptedException || !operations.isCurrent(operation))
                        try { supervisor.stopAndWait(process) } catch (stopError: Exception) { error.addSuppressed(stopError) }
                        throw error
                    } finally {
                        pulse.cancel(false)
                    }
                    try {
                        if (result.timedOut) supervisor.stopAndWait(process)
                    } finally {
                        diagnostics.finish(result, !operations.isCurrent(operation))
                    }
                    operations.ensureCurrent(operation)
                    if (result.timedOut) {
                        val reason = "依赖安装超时（源：$registry），请检查网络或切换网络后重试"
                        lastFailureReason = reason
                        log("[ERR] Dependency installation timed out; see npm-install.log")
                        return false
                    }
                    if (result.exitCode == 0 && hasRequiredPackages(directory)) {
                        log("[OK] Dependencies installed and checked")
                        return true
                    }
                    if (failure.shouldUseInstall(subcommand, result)) {
                        // A lock out of sync with package.json rejects ci locally; install can resolve it.
                        log("[npm] Package manifest and lock are out of sync; resolving with install")
                        subcommand = "install"
                        continue
                    }
                    if (failure.networkFailure && index + 1 < REGISTRIES.size) {
                        log("[npm] Registry $registry network failure (${failure.lastErrorCode ?: "NETWORK"}); falling back to ${REGISTRIES[index + 1]} (cache preserved)")
                        break
                    }
                    val detail = (failure.lastErrorCode ?: failure.lastErrorTag)?.let { " ($it)" } ?: ""
                    val reason = when {
                        failure.networkFailure ->
                            "依赖下载网络失败$detail，已尝试镜像源与官方 npm 源；请检查网络或代理后重试（已下载缓存已保留）"
                        result.exitCode == 0 ->
                            "npm 已完成但实例关键依赖仍缺失（${diagnoseRequiredPackages(directory)}）"
                        else ->
                            "npm 依赖安装失败（退出码 ${result.exitCode}$detail），请检查存储空间或查看 npm-install.log"
                    }
                    lastFailureReason = reason
                    log(if (failure.networkFailure) {
                        "[ERR] npm registry request failed across configured registries$detail; check network/proxy and retry. Verified cache is retained"
                    } else if (result.exitCode == 0) {
                        "[ERR] npm finished but required instance dependencies are missing; see npm-install.log"
                    } else {
                        "[ERR] Dependency installation failed (exit ${result.exitCode}$detail); see npm-install.log"
                    })
                    return false
                }
            }
            return false
        } finally {
            heartbeat.shutdownNow()
        }
    }

    companion object {
        internal const val INSTALL_TIMEOUT_MILLIS = 600_000L
        // 统一 Windows 与 Android 源策略：优先国内镜像，仅在明确网络失败时自动回退官方 npm 源；
        // 共享缓存与 package-lock.json 官方 SRI 校验保证断点续传与包完整性。
        internal val REGISTRIES = listOf("https://registry.npmmirror.com", "https://registry.npmjs.org")
        internal val SUBCOMMANDS = setOf("install", "ci")
        private val NETWORK_ERROR = Regex(
            "^npm (?:error|ERR!) code (?:ECONNRESET|ECONNREFUSED|ETIMEDOUT|EAI_AGAIN|EAI_NONAME|ENOTFOUND|" +
                "EHOSTUNREACH|ERR_SOCKET_TIMEOUT|ERR_STREAM_PREMATURE_CLOSE|ERR_TLS_CERT_ALTNAME_INVALID|" +
                "UNABLE_TO_VERIFY_LEAF_SIGNATURE|CERT_HAS_EXPIRED|DEPTH_ZERO_SELF_SIGNED_CERT|" +
                "FETCH_ERROR|E403|E404|E408|E429|E500|E502|E503|E504|ECONNABORTED|ENETUNREACH|EPIPE)$",
            RegexOption.IGNORE_CASE
        )

        internal fun command(
            node: File,
            npm: File,
            directory: File,
            cache: File,
            registry: String,
            subcommand: String = "install"
        ): List<String> {
            require(registry in REGISTRIES) { "Unknown dependency registry" }
            require(subcommand in SUBCOMMANDS) { "Unknown dependency subcommand" }
            return listOf(node.absolutePath, "--max-old-space-size=1024", npm.absolutePath,
                subcommand, "--omit=dev", "--no-audit", "--no-fund", "--prefer-offline", "--bin-links=false",
                "--timing", "--loglevel=http",
                "--fetch-retries=2", "--fetch-timeout=20000", "--fetch-retry-mintimeout=1000",
                "--fetch-retry-maxtimeout=3000", "--cache", cache.absolutePath,
                "--prefix", directory.absolutePath, "--registry", registry)
        }

        internal fun isNetworkFailure(line: String): Boolean = NETWORK_ERROR.matches(line.trim())

        /** Preserve partial trees: npm ci would recursively discard them before every retry. */
        internal fun preferredSubcommand(directory: File): String {
            val lock = File(directory, "npm-shrinkwrap.json").takeIf { it.isFile }
                ?: File(directory, "package-lock.json")
            if (!lock.isFile || File(directory, "node_modules").list()?.isNotEmpty() == true) return "install"
            return if (lockManifestMismatch(directory, lock)) "install" else "ci"
        }

        internal fun lockManifestMismatch(
            directory: File,
            lock: File = File(directory, "npm-shrinkwrap.json").takeIf { it.isFile }
                ?: File(directory, "package-lock.json")
        ): Boolean = runCatching {
            val manifest = File(directory, "package.json")
            require(manifest.length() <= 4 * 1024 * 1024 && lock.length() <= 16 * 1024 * 1024)
            val document = JSONObject(manifest.readText())
            val lockedRoot = JSONObject(lock.readText()).optJSONObject("packages")?.optJSONObject("")
                ?: return@runCatching false
            listOf("dependencies", "devDependencies", "optionalDependencies").any { field ->
                fun entries(json: JSONObject): Map<String, String> {
                    val values = if (json.has(field)) json.getJSONObject(field) else JSONObject()
                    return values.keys().asSequence().associateWith { values.getString(it) }
                }
                entries(document) != entries(lockedRoot)
            }
        }.getOrDefault(false)

        internal fun isDiagnosticLine(line: String): Boolean =
            line.startsWith("npm timing ") || line.startsWith("npm http ")

        internal fun hasRequiredPackages(directory: File): Boolean =
            hasRequiredPackages(directory, File(directory, "node_modules"))

        internal fun hasRequiredPackages(directory: File, modulesDirectory: File): Boolean = runCatching {
            val manifest = File(directory, "package.json")
            require(manifest.isFile && manifest.length() <= 4 * 1024 * 1024)
            val document = JSONObject(manifest.readText())
            val dependencies = if (document.has("dependencies")) document.getJSONObject("dependencies") else JSONObject()
            val modules = modulesDirectory
            modules.isDirectory && dependencies.keys().asSequence().all { name ->
                require(name.matches(Regex("(?:@[a-zA-Z0-9_.-]+/)?[a-zA-Z0-9_.-]+")) &&
                    name.split('/').none { it in setOf(".", "..") })
                val entry = File(modules, "$name/package.json")
                ManagedFiles.isWithin(entry, modules) && entry.isFile
            }
        }.getOrDefault(false)

        /** hasRequiredPackages 的诊断版：校验失败时说明具体缺口，不再让黑盒吞掉现场。 */
        internal fun diagnoseRequiredPackages(directory: File,
                                              modulesDirectory: File = File(directory, "node_modules")): String {
            val manifest = File(directory, "package.json")
            if (!manifest.isFile) return "package.json 不存在于 ${directory.name}/"
            if (manifest.length() > 4 * 1024 * 1024) return "package.json 超出大小限制"
            val document = try {
                JSONObject(manifest.readText())
            } catch (error: Exception) {
                return "package.json 解析失败（${error.javaClass.simpleName}）"
            }
            val dependencies = if (document.has("dependencies")) document.getJSONObject("dependencies") else JSONObject()
            if (!modulesDirectory.isDirectory) {
                return "node_modules 目录不存在（${dependencies.length()} 个依赖待安装）"
            }
            val missing = dependencies.keys().asSequence().filter { name ->
                runCatching {
                    require(name.matches(Regex("(?:@[a-zA-Z0-9_.-]+/)?[a-zA-Z0-9_.-]+")) &&
                        name.split('/').none { it in setOf(".", "..") })
                    val entry = File(modulesDirectory, "$name/package.json")
                    !(ManagedFiles.isWithin(entry, modulesDirectory) && entry.isFile)
                }.getOrDefault(true)
            }.toList()
            return if (missing.isEmpty()) "依赖完整（校验通过应为 true，疑似读取竞态）"
            else "缺失 ${missing.size}/${dependencies.length()} 个依赖：${missing.take(4).joinToString("、")}" +
                if (missing.size > 4) " 等" else ""
        }
    }
}

/** Retain only npm's fixed failure facts; package paths and credentials never enter diagnostics. */
internal class NpmFailure {
    var networkFailure = false
        private set
    var lastErrorCode: String? = null
        private set
    var lastErrorTag: String? = null
        private set
    private var usageError = false
    private var lockMismatch = false

    @Synchronized
    fun accept(line: String) {
        val trimmed = line.trim()
        if (DependencyInstaller.isNetworkFailure(trimmed)) networkFailure = true
        val message = ERROR_LINE.matchEntire(trimmed)?.groupValues?.get(1) ?: return
        if (message.startsWith("code ", ignoreCase = true)) {
            val code = message.substring(5).trim()
            if (code.matches(Regex("[A-Za-z0-9_.-]{1,40}"))) {
                lastErrorCode = code
            }
        }
        if (message.startsWith("errno ", ignoreCase = true)) {
            val errno = message.substring(6).trim()
            if (errno.matches(Regex("[A-Za-z0-9_.-]{1,40}"))) {
                if (lastErrorTag == null) lastErrorTag = "errno $errno"
                if (errno in NETWORK_ERRNOS) networkFailure = true
            }
        }
        if (message.startsWith("syscall ", ignoreCase = true) && lastErrorTag == null) {
            val syscall = message.substring(8).trim()
            if (syscall.matches(Regex("[A-Za-z0-9_.-]{1,32}"))) {
                lastErrorTag = "syscall $syscall"
            }
        }
        if (message.contains("ENOSPC", ignoreCase = true) || message.contains("no space left", ignoreCase = true)) {
            lastErrorCode = "ENOSPC"
        } else if (message.contains("EACCES", ignoreCase = true) || message.contains("EPERM", ignoreCase = true)) {
            if (lastErrorCode == null) lastErrorCode = if (message.contains("EPERM", ignoreCase = true)) "EPERM" else "EACCES"
        } else if (message.contains("TAR_BAD_ARCHIVE", ignoreCase = true) || message.contains("Z_DATA_ERROR", ignoreCase = true)) {
            if (lastErrorCode == null) lastErrorCode = "TAR_CORRUPT"
        } else if (message.contains("node-gyp", ignoreCase = true) || message.contains("gyp ERR!", ignoreCase = true)) {
            if (lastErrorTag == null) lastErrorTag = "native-build"
        } else if (message.contains("socket hang up", ignoreCase = true) || message.contains("network timeout", ignoreCase = true)) {
            networkFailure = true
            if (lastErrorTag == null) lastErrorTag = "network-timeout"
        }
        if (message.equals("code EUSAGE", ignoreCase = true)) usageError = true
        if (message.startsWith("`npm ci` can only install packages when your package.json") &&
            message.contains("are in sync")) lockMismatch = true
    }

    @Synchronized
    fun shouldUseInstall(subcommand: String, result: ProcessSupervisor.Result): Boolean =
        subcommand == "ci" && result.exitCode != null && result.exitCode != 0 && !result.timedOut &&
            usageError && lockMismatch && !networkFailure

    companion object {
        private val ERROR_LINE = Regex("^npm (?:error|ERR!) (.*)$", RegexOption.IGNORE_CASE)
        private val NETWORK_ERRNOS = setOf("ECONNRESET", "ECONNREFUSED", "ETIMEDOUT", "EAI_AGAIN", "ENOTFOUND", "EHOSTUNREACH", "ENETUNREACH", "EPIPE")
    }
}

internal data class NpmProgress(
    val elapsedMillis: Long,
    val idleMillis: Long,
    val httpEvents: Long,
    val cacheEvents: Long
) {
    val stage: String get() = "安装依赖 · 本轮 ${elapsedMillis / 1000} 秒"
    val detail: String get() {
        val activity = if (idleMillis >= NpmDiagnostics.PULSE_SECONDS * 1000) {
            "最近 ${idleMillis / 1000} 秒暂无新输出"
        } else {
            "最近 ${NpmDiagnostics.PULSE_SECONDS} 秒内有新输出"
        }
        return "[npm] $stage，$activity（请求记录 $httpEvents，缓存记录 $cacheEvents）"
    }
}

/** Only fixed phase labels and numeric counters may leave the private npm log. */
internal class NpmDiagnostics(
    private val registryIndex: Int,
    private val emit: (String) -> Unit,
    private val onHeartbeat: (NpmProgress) -> Unit = {},
    private val nanoTime: () -> Long = System::nanoTime
) {
    private val started = nanoTime()
    private var lastEmission = started
    private var lastPulse = 0L
    private var lastOutput = started
    private var httpEvents = 0L
    private var cacheEvents = 0L
    private var phase = "initializing"
    private var phaseMillis = 0L
    private var finished = false

    fun start() = publish("start")

    @Synchronized
    fun accept(line: String) {
        if (finished) return
        lastOutput = nanoTime()
        var changed = false
        if (line.startsWith("npm http fetch ")) {
            httpEvents++
            changed = true
        }
        if (line.startsWith("npm http cache ") ||
            (line.startsWith("npm http fetch ") && line.contains("(cache hit)"))) {
            cacheEvents++
            changed = true
        }
        TIMING.matchEntire(line)?.let { match ->
            val raw = match.groupValues[1]
            val candidate = if (raw in PHASES) raw else raw.substringBefore(':')
            val duration = match.groupValues[2].toLongOrNull()
            if (candidate in PHASES && duration != null) {
                phase = candidate
                phaseMillis = duration
                changed = true
            }
        }
        if (changed && nanoTime() - lastEmission >= 1_000_000_000L) publish("progress")
    }

    @Synchronized
    fun heartbeat() {
        if (finished) return
        val now = nanoTime()
        // HTTP and timing records are private. Their diagnostic throttle must not suppress UI updates.
        val pulse = (now - started) / PULSE_NANOS
        if (pulse <= lastPulse) return
        lastPulse = pulse
        val progress = NpmProgress(TimeUnit.NANOSECONDS.toMillis(now - started),
            TimeUnit.NANOSECONDS.toMillis(now - lastOutput), httpEvents, cacheEvents)
        runCatching { onHeartbeat(progress) }
        if (now - lastEmission >= PULSE_NANOS) publish("waiting")
    }

    @Synchronized
    fun finish(result: ProcessSupervisor.Result, cancelled: Boolean = false) {
        if (finished) return
        finished = true
        publish("finish", " exit=${result.exitCode ?: "none"} timeout=${result.timedOut} cancelled=$cancelled")
    }

    private fun publish(event: String, result: String = "") {
        val now = nanoTime()
        lastEmission = now
        val elapsed = ((now - started) / 1_000_000L).coerceAtLeast(0)
        val idle = ((now - lastOutput) / 1_000_000L).coerceAtLeast(0)
        runCatching {
            emit("npm registry=$registryIndex event=$event elapsed_ms=$elapsed phase=$phase phase_ms=$phaseMillis" +
                " http_events=$httpEvents cache_events=$cacheEvents idle_ms=$idle$result")
        }
    }

    companion object {
        const val PULSE_SECONDS = 15L
        private val PULSE_NANOS = TimeUnit.SECONDS.toNanos(PULSE_SECONDS)
        private val TIMING = Regex("^npm timing (\\S+) Completed in ([0-9]{1,12})ms$")
        private val PHASES = setOf("npm", "command", "idealTree", "reify", "reifyNode", "build", "load", "arborist",
            "reify:loadTrees", "reify:diffTrees", "reify:retireShallow", "reify:createSparse", "reify:unpack",
            "reify:unretire", "reify:build", "reify:trash", "reify:save", "build:run:preinstall",
            "build:run:install", "build:run:postinstall")
    }
}
