package com.fqyw.screen_memo.backup

import android.content.Context
import com.fqyw.screen_memo.logging.FileLogger
import com.fqyw.screen_memo.network.OkHttpClientFactory
import com.fqyw.screen_memo.settings.UserSettingsKeysNative
import com.fqyw.screen_memo.settings.UserSettingsStorage
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.InputStream
import java.net.URLEncoder
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * WebDAV 备份目标配置。
 * remoteDir 为 baseUrl 下的相对目录（默认 ScreenMemo），设备备份落在 remoteDir/<deviceId>/ 下。
 */
data class WebDavConfig(
    val baseUrl: String,
    val username: String,
    val password: String,
    val remoteDir: String,
) {
    val isConfigured: Boolean get() = baseUrl.isNotBlank()
}

/**
 * WebDAV 备份客户端：与 BaiduNetdiskClient.uploadBackup 保持同一调用契约，
 * 以便 CloudBackupWorker 按 provider 直接替换。
 *
 * 支持的服务器：Nextcloud / ownCloud / 群晖 WebDAV Server / Alist / 坚果云 等
 * 遵循 RFC 4918 的 MKCOL / PUT / PROPFIND / DELETE。
 */
class WebDavClient(
    private val context: Context,
    private val httpClient: OkHttpClient = OkHttpClientFactory.newBuilder(context)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build(),
) {
    companion object {
        private const val TAG = "WebDavClient"
        private const val DEFAULT_REMOTE_DIR = "ScreenMemo"
        private const val PROPFIND_BODY =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<d:propfind xmlns:d=\"DAV:\"><d:prop>" +
                "<d:getlastmodified/><d:resourcetype/>" +
                "</d:prop></d:propfind>"
    }

    fun loadConfig(): WebDavConfig {
        return WebDavConfig(
            baseUrl = read(USER_SETTINGS_URL_KEY).trim(),
            username = read(USER_SETTINGS_USERNAME_KEY).trim(),
            password = read(USER_SETTINGS_PASSWORD_KEY),
            remoteDir = read(USER_SETTINGS_REMOTE_DIR_KEY).trim()
                .ifBlank { DEFAULT_REMOTE_DIR },
        )
    }

    /**
     * 上传一个备份文件到 remoteDir/<deviceId>/，并按 keepLatestCount 清理旧备份。
     * 返回结构与 BaiduNetdiskClient 一致：ok / remotePath / size。
     */
    fun uploadBackup(
        file: File,
        deviceId: String,
        keepLatestCount: Int,
        onProgress: ((BaiduUploadProgress) -> Unit)? = null,
    ): Map<String, Any?> {
        val config = loadConfig()
        require(config.isConfigured) { "WebDAV URL is not configured." }

        val dirUrl = buildDirUrl(config, deviceId)
        onProgress?.invoke(BaiduUploadProgress(stage = "remote_folder", detail = dirUrl))
        ensureCollection(config, dirUrl)

        val remoteUrl = "$dirUrl/${urlEncode(file.name)}"
        uploadFile(config, file, remoteUrl, onProgress)

        onProgress?.invoke(BaiduUploadProgress(stage = "cleanup", detail = dirUrl))
        cleanupRemoteBackups(config, dirUrl, keepLatestCount)

        return mapOf("ok" to true, "remotePath" to remoteUrl, "size" to file.length())
    }

    /** 连通性测试：PROPFIND 根目录，返回可读状态。 */
    fun testConnection(): Map<String, Any?> {
        val config = loadConfig()
        if (!config.isConfigured) {
            return mapOf("ok" to false, "error" to "WebDAV URL is not configured.")
        }
        val dirUrl = buildDirUrl(config, "")
        val request = Request.Builder()
            .url(dirUrl.trimEnd('/') + "/")
            .method("PROPFIND", PROPFIND_BODY.toRequestBody("application/xml".toMediaType()))
            .header("Depth", "0")
            .apply { authHeader(config)?.let { header("Authorization", it) } }
            .build()
        return try {
            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful || response.code == 207) {
                    mapOf("ok" to true, "status" to response.code, "url" to dirUrl)
                } else {
                    mapOf("ok" to false, "status" to response.code, "error" to httpHint(response.code))
                }
            }
        } catch (error: Exception) {
            FileLogger.w(TAG, "WebDAV 连接测试失败：${error.message}")
            mapOf("ok" to false, "error" to (error.message ?: "connection failed"))
        }
    }

    fun ensureCollection(config: WebDavConfig, dirUrl: String) {
        val base = config.baseUrl.trimEnd('/')
        val relativePath = dirUrl.removePrefix(base).trim('/')
        if (relativePath.isBlank()) return

        var current = base
        for (segment in relativePath.split('/')) {
            current = "$current/${urlEncode(segment)}"
            val request = Request.Builder()
                .url("$current/")
                .method("MKCOL", EMPTY_BODY)
                .apply { authHeader(config)?.let { header("Authorization", it) } }
                .build()
            httpClient.newCall(request).execute().use { response ->
                // 201 新建成功；405 = 已存在（RFC 4918 允许）；其它 4xx 视为失败
                if (response.code == 201 || response.code == 405 || response.code == 200) {
                    return@use
                }
                throw IllegalStateException(
                    "MKCOL $current failed: ${response.code} ${httpHint(response.code)}",
                )
            }
        }
    }

    private fun uploadFile(
        config: WebDavConfig,
        file: File,
        remoteUrl: String,
        onProgress: ((BaiduUploadProgress) -> Unit)?,
    ) {
        val total = file.length()
        var uploaded = 0L
        var lastReportedAt = 0L

        val body = object : RequestBody() {
            override fun contentType() = "application/zip".toMediaType()

            override fun contentLength(): Long = total

            override fun writeTo(sink: BufferedSink) {
                file.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        sink.write(buffer, 0, read)
                        uploaded += read
                        val now = System.currentTimeMillis()
                        if (onProgress != null && (now - lastReportedAt >= 250 || uploaded >= total)) {
                            lastReportedAt = now
                            onProgress(
                                BaiduUploadProgress(
                                    stage = "uploading",
                                    bytesDone = uploaded,
                                    bytesTotal = total,
                                    detail = file.name,
                                ),
                            )
                        }
                    }
                }
            }
        }

        val request = Request.Builder()
            .url(remoteUrl)
            .put(body)
            .apply { authHeader(config)?.let { header("Authorization", it) } }
            .build()

        val response = httpClient.newCall(request).execute()
        response.use {
            if (!it.isSuccessful && it.code != 201 && it.code != 204) {
                throw IllegalStateException(
                    "PUT $remoteUrl failed: ${it.code} ${httpHint(it.code)}",
                )
            }
            FileLogger.i(TAG, "WebDAV 备份上传完成：$remoteUrl (${total} bytes)")
        }
    }

    fun cleanupRemoteBackups(config: WebDavConfig, dirUrl: String, keepLatestCount: Int) {
        val files = try {
            listRemoteBackups(config, dirUrl)
        } catch (error: Exception) {
            FileLogger.w(TAG, "WebDAV 列目录失败，跳过清理：${error.message}")
            return
        }
        val toDelete = CloudBackupPolicy.selectBackupsToDelete(files, keepLatestCount)
        if (toDelete.isEmpty()) return
        for (item in toDelete) {
            val request = Request.Builder()
                .url(item.path)
                .delete()
                .apply { authHeader(config)?.let { header("Authorization", it) } }
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful && response.code != 404) {
                    FileLogger.w(TAG, "WebDAV 删除失败 ${item.path}: ${response.code}")
                }
            }
        }
        FileLogger.i(TAG, "WebDAV 备份清理完成：deleted=${toDelete.size}")
    }

    fun listRemoteBackups(config: WebDavConfig, dirUrl: String): List<RemoteBackupFile> {
        val request = Request.Builder()
            .url(dirUrl.trimEnd('/') + "/")
            .method("PROPFIND", PROPFIND_BODY.toRequestBody("application/xml".toMediaType()))
            .header("Depth", "1")
            .apply { authHeader(config)?.let { header("Authorization", it) } }
            .build()

        return httpClient.newCall(request).execute().use { response ->
            if (response.code == 404) return emptyList()
            if (!response.isSuccessful && response.code != 207) {
                throw IllegalStateException("PROPFIND $dirUrl failed: ${response.code}")
            }
            val stream = response.body?.byteStream() ?: return emptyList()
            parsePropfind(stream, dirUrl, config)
        }
    }

    private fun parsePropfind(
        stream: InputStream,
        dirUrl: String,
        config: WebDavConfig,
    ): List<RemoteBackupFile> {
        val result = ArrayList<RemoteBackupFile>()
        stream.use { input ->
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(input, null)

            var href: String? = null
            var lastModified: String? = null
            var isDir = false
            var inResponse = false

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        when (localName(parser)) {
                            "response" -> {
                                inResponse = true
                                href = null
                                lastModified = null
                                isDir = false
                            }
                            "href" -> if (inResponse) href = parser.nextText().trim()
                            "getlastmodified" -> if (inResponse) lastModified = parser.nextText().trim()
                            "collection" -> if (inResponse) isDir = true
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (localName(parser) == "response" && inResponse) {
                            inResponse = false
                            val rawHref = href
                            if (!rawHref.isNullOrBlank() && !isDir) {
                                val name = rawHref.trimEnd('/').substringAfterLast('/')
                                if (name.isNotBlank()) {
                                    val decoded = runCatching { java.net.URLDecoder.decode(name, "UTF-8") }
                                        .getOrDefault(name)
                                    result.add(
                                        RemoteBackupFile(
                                            path = absoluteUrl(config, rawHref),
                                            name = decoded,
                                            mtime = parseHttpDate(lastModified),
                                            isDir = false,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
                event = parser.next()
            }
        }
        return result
    }

    private fun absoluteUrl(config: WebDavConfig?, href: String): String {
        if (href.startsWith("http://", ignoreCase = true) ||
            href.startsWith("https://", ignoreCase = true)
        ) {
            return href
        }
        val base = config?.baseUrl ?: loadConfig().baseUrl
        val origin = runCatching { java.net.URI(base) }.getOrNull()
        if (origin?.scheme != null && origin.host != null) {
            val port = if (origin.port > 0) ":${origin.port}" else ""
            return "${origin.scheme}://${origin.host}$port${href}"
        }
        return base.trimEnd('/') + "/" + href.trimStart('/')
    }

    private fun parseHttpDate(value: String?): Long {
        if (value.isNullOrBlank()) return 0L
        return runCatching {
            ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }.getOrElse {
            // 部分服务器返回 ISO-8601（如 Alist / rclone），再兜一次
            runCatching {
                java.time.Instant.parse(value).toEpochMilli()
            }.getOrDefault(0L)
        }
    }

    private fun localName(parser: XmlPullParser): String {
        return parser.name.substringAfter(':')
    }

    private fun buildDirUrl(config: WebDavConfig, deviceId: String): String {
        val base = config.baseUrl.trimEnd('/')
        val dir = config.remoteDir.trim('/')
        val segments = ArrayList<String>(3)
        if (dir.isNotEmpty()) segments.addAll(dir.split('/').filter { it.isNotBlank() })
        if (deviceId.isNotBlank()) segments.add(deviceId)
        return segments.fold(base) { acc, segment -> "$acc/${urlEncode(segment)}" }
    }

    private fun authHeader(config: WebDavConfig): String? {
        if (config.username.isBlank()) return null
        return Credentials.basic(config.username, config.password, Charsets.UTF_8)
    }

    private fun urlEncode(value: String): String {
        return URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }

    private fun httpHint(code: Int): String {
        return when (code) {
            401 -> "认证失败，请检查用户名/密码"
            403 -> "无权限访问该目录"
            404 -> "目录不存在"
            409 -> "上级目录不存在"
            423 -> "目标文件被锁定"
            507 -> "服务器存储空间不足"
            else -> ""
        }
    }

    private fun read(key: String): String {
        return UserSettingsStorage.getString(context, key, "").orEmpty()
    }
}

private val EMPTY_BODY: RequestBody = ByteArray(0).toRequestBody(null)

private const val USER_SETTINGS_URL_KEY = UserSettingsKeysNative.CLOUD_BACKUP_WEBDAV_URL
private const val USER_SETTINGS_USERNAME_KEY = UserSettingsKeysNative.CLOUD_BACKUP_WEBDAV_USERNAME
private const val USER_SETTINGS_PASSWORD_KEY = UserSettingsKeysNative.CLOUD_BACKUP_WEBDAV_PASSWORD
private const val USER_SETTINGS_REMOTE_DIR_KEY = UserSettingsKeysNative.CLOUD_BACKUP_WEBDAV_REMOTE_DIR
