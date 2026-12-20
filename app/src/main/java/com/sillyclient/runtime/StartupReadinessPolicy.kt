package com.sillyclient.runtime

import java.util.concurrent.TimeUnit

/**
 * Android 首次/冷启动就绪轮询策略：
 * - 单次 HTTP 探活超时放宽至 2000ms（避免高负载首包 >300ms 误判）；
 * - 基础启动预算 120s，若 Node 进程仍在持续输出日志（如首次冷编译 Webpack / FUSE 加载），
 *   最长动态顺延至 180s（对齐桌面端上限）；
 * - 超时后产出不含任何用户路径或敏感信息的脱敏诊断摘要。
 */
object StartupReadinessPolicy {
    const val PROBE_TIMEOUT_MILLIS: Int = 2_000
    const val BASE_TIMEOUT_MILLIS: Long = 120_000L
    const val MAX_TIMEOUT_MILLIS: Long = 180_000L
    const val COMPILING_MAX_TIMEOUT_MILLIS: Long = 240_000L
    const val ACTIVITY_GRACE_MILLIS: Long = 30_000L

    private val COMPILING_HINT = Regex(
        "Compiling frontend libraries|Collecting and creating stats|webpack|Building frontend",
        RegexOption.IGNORE_CASE
    )

    fun isCompilingPhase(recentOutput: String?): Boolean =
        !recentOutput.isNullOrBlank() && COMPILING_HINT.containsMatchIn(recentOutput)

    fun isTimedOut(
        startedNanos: Long,
        nowNanos: Long,
        lastOutputNanos: Long
    ): Boolean = isTimedOut(startedNanos, nowNanos, lastOutputNanos, compiling = false)

    fun isTimedOut(
        startedNanos: Long,
        nowNanos: Long,
        lastOutputNanos: Long,
        compiling: Boolean
    ): Boolean {
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis((nowNanos - startedNanos).coerceAtLeast(0L))
        if (compiling) {
            return elapsedMillis >= COMPILING_MAX_TIMEOUT_MILLIS
        }
        if (elapsedMillis >= MAX_TIMEOUT_MILLIS) return true
        if (elapsedMillis < BASE_TIMEOUT_MILLIS) return false
        val silentMillis = TimeUnit.NANOSECONDS.toMillis((nowNanos - lastOutputNanos).coerceAtLeast(0L))
        return silentMillis >= ACTIVITY_GRACE_MILLIS
    }

    fun formatTimeoutDiagnostic(
        elapsedSeconds: Long,
        processAlive: Boolean,
        lastFailure: TavernReadiness.Failure?,
        lastStatus: Int?,
        silentSeconds: Long,
        lastLogTail: String? = null
    ): String {
        val state = if (processAlive) "进程存活" else "进程已退出"
        val probePart = when {
            lastFailure == null -> "未探活"
            lastStatus != null -> "${lastFailure.name}($lastStatus)"
            else -> lastFailure.name
        }
        val tailPart = sanitizeLogTail(lastLogTail)?.let { "；最近输出：$it" } ?: ""
        return "酒馆启动超时（已等待 ${elapsedSeconds.coerceAtLeast(0)}s，$state，探活：$probePart，静默 ${silentSeconds.coerceAtLeast(0)}s$tailPart），请检查实例日志"
    }

    internal fun sanitizeLogTail(raw: String?): String? {
        val cleaned = raw?.lineSequence()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toList()
            ?.takeLast(2)
            ?.joinToString(" | ")
            ?.replace(Regex("(?:/[A-Za-z0-9._-]+){3,}"), "<path>")
            ?.replace(Regex("[A-Za-z]:\\\\[^\\s\"']+"), "<path>")
            ?.take(160)
            ?.trim()
        return cleaned?.takeIf { it.isNotEmpty() }
    }
}
