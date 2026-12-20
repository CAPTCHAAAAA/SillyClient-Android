package com.sillyclient.runtime

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/** 每个服务会话只解析一次启动目录；文件内容及路径归属仍逐次检查，不可变静态资源走内存 LRU 加速。 */
class TavernStaticGateway(serverDir: File) {
    private val roots = runCatching {
        val server = serverDir.canonicalFile
        listOf(server.resolve("public"), server.resolve("data/default-user"), server.resolve("data"))
    }.getOrDefault(emptyList())

    internal data class Resource(val input: InputStream, val extension: String, val userData: Boolean)

    private data class CacheEntry(val bytes: ByteArray, val lastModified: Long, val length: Long)

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {}
    private var cacheBytes: Long = 0L

    companion object {
        private const val MAX_CACHE_BYTES = 16L * 1024L * 1024L
        private const val MAX_ENTRY_BYTES = 512L * 1024L
        private val MIME_MAP = mapOf(
            "js" to "application/javascript",
            "mjs" to "application/javascript",
            "css" to "text/css",
            "html" to "text/html",
            "htm" to "text/html",
            "json" to "application/json",
            "png" to "image/png",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "webp" to "image/webp",
            "gif" to "image/gif",
            "svg" to "image/svg+xml",
            "ico" to "image/x-icon",
            "mp3" to "audio/mpeg",
            "wav" to "audio/wav",
            "ogg" to "audio/ogg",
            "woff2" to "font/woff2",
            "woff" to "font/woff",
            "ttf" to "font/ttf"
        )
    }

    /**
     * 在 WebViewClient.shouldInterceptRequest 中调用。
     * 若匹配到静态文件并可读，返回 WebResourceResponse；否则返回 null 由底层网络栈兜底。
     */
    fun shouldInterceptRequest(request: WebResourceRequest?, isCurrent: () -> Boolean): WebResourceResponse? {
        return try {
            if (request == null) return null

            // 仅拦截幂等的 GET 请求
            if (!"GET".equals(request.method, ignoreCase = true)) {
                return null
            }

            val url = request.url ?: return null
            val host = url.host ?: return null

            // 仅拦截本机回路请求 (127.0.0.1 / localhost)
            if (host != "127.0.0.1" && host != "localhost") {
                return null
            }

            // Uri.path 已解码，二次 URLDecoder 会把文件名中的 '+' 错当成空格。
            val (input, extension, isUserDataFile) = openResource(url.path ?: return null, isCurrent) ?: return null

            val mimeType = MIME_MAP[extension] ?: "application/octet-stream"
            val encoding = if (mimeType.startsWith("text/") || mimeType == "application/javascript" || mimeType == "application/json") "UTF-8" else null

            val headers = mutableMapOf(
                "Access-Control-Allow-Origin" to "*",
                "Cache-Control" to if (extension == "html" || extension == "json" || isUserDataFile) {
                    "no-cache, no-store, must-revalidate"
                } else {
                    "public, max-age=86400"
                }
            )

            try {
                WebResourceResponse(mimeType, encoding, 200, "OK", headers, input)
            } catch (error: Exception) {
                input.close()
                throw error
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun openResource(path: String, isCurrent: () -> Boolean): Resource? {
        if (!path.startsWith('/') || path.contains("..") || path.contains("//") || '\\' in path ||
            path.startsWith("/api/") || path.startsWith("/socket.io/") ||
            path.startsWith("/csrf-token") || path.startsWith("/proxy/") ||
            path.startsWith("/thumbnail") || path == "/version" || path == "/login" ||
            path.startsWith("/callback") || path.startsWith("/scripts/extensions/third-party/") ||
            path == "/css/user.css"
        ) {
            return null
        }

        val cleanPath = path.substring(1)
        if (cleanPath.isEmpty() ||
            cleanPath.equals("index.html", ignoreCase = true) ||
            cleanPath.equals("lib.js", ignoreCase = true) ||
            cleanPath.endsWith("/lib.js", ignoreCase = true)
        ) {
            return null
        }

        for ((index, root) in roots.withIndex()) {
            val candidate = File(root, cleanPath)
            if (!candidate.isFile) continue
            try {
                val file = candidate.canonicalFile
                if (!file.toPath().startsWith(root.toPath())) return null
                val userData = index != 0
                val extension = file.extension.lowercase()
                if (userData && extension == "json") return null
                val canCache = !userData && extension != "html" && extension != "htm" && extension != "json"
                if (canCache) {
                    val mtime = file.lastModified()
                    val len = file.length()
                    if (len in 1..MAX_ENTRY_BYTES) {
                        val cacheKey = file.path
                        val cached = synchronized(cacheLock) {
                            val entry = cache[cacheKey]
                            if (entry != null && entry.lastModified == mtime && entry.length == len) entry else null
                        }
                        if (cached != null) {
                            if (!isCurrent()) return null
                            return Resource(ByteArrayInputStream(cached.bytes), extension, false)
                        }
                        val bytes = file.readBytes()
                        if (!isCurrent()) return null
                        if (bytes.size.toLong() == len) {
                            synchronized(cacheLock) {
                                val prev = cache.put(cacheKey, CacheEntry(bytes, mtime, len))
                                if (prev != null) cacheBytes -= prev.bytes.size
                                cacheBytes += bytes.size
                                val it = cache.entries.iterator()
                                while (cacheBytes > MAX_CACHE_BYTES && it.hasNext()) {
                                    val eldest = it.next()
                                    cacheBytes -= eldest.value.bytes.size
                                    it.remove()
                                }
                            }
                        }
                        return Resource(ByteArrayInputStream(bytes), extension, false)
                    }
                }
                val input = FileInputStream(file)
                // 文件打开期间可能已经停止、重启或切换实例。
                if (!isCurrent()) {
                    input.close()
                    return null
                }
                return Resource(input, extension, userData)
            } catch (_: IOException) {
                return null
            }
        }

        return null
    }
}
