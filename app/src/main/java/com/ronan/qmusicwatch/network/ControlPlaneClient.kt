package com.ronan.qmusicwatch.network

import com.ronan.qmusicwatch.BuildConfig
import com.ronan.qmusicwatch.data.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val MAX_JSON_RESPONSE_BYTES = 256 * 1024
internal const val MAX_DIAGNOSTIC_REQUEST_BYTES = 64 * 1024

internal class ControlPlaneHttpException(
    val statusCode: Int,
    val errorCode: String,
    val retryAfterMs: Long,
    message: String,
) : IllegalStateException(message)

internal fun qrPollRetryDelayMs(error: Throwable, failures: Int, expiresAt: Long, now: Long): Long? {
    if (expiresAt <= now) return null
    val retryable = error is IOException || error is ControlPlaneHttpException &&
        error.statusCode in setOf(429, 500, 502, 503, 504) && error.errorCode != "QR_LOGIN_DISABLED"
    if (!retryable) return null
    val backoff = 1_000L shl (failures.coerceIn(1, 3) - 1)
    val retryAfter = (error as? ControlPlaneHttpException)?.retryAfterMs?.coerceIn(0, 10_000) ?: 0L
    return maxOf(backoff, retryAfter).coerceAtMost(expiresAt - now)
}

internal fun requireControlPlaneBaseUrl(value: String, allowCleartext: Boolean = false): HttpUrl {
    val url = value.toHttpUrlOrNull() ?: throw IllegalArgumentException("控制面地址无效")
    require(url.scheme == "https" || allowCleartext && url.scheme == "http") { "控制面必须使用 HTTPS" }
    require(url.host == QMUSIC_SERVER_HOST && url.port == 443) { "控制面主机或端口不匹配" }
    require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) { "控制面地址包含不允许的字段" }
    require(url.encodedPath == "/") { "控制面地址不能包含路径" }
    return url
}
internal fun isTrustedControlDownloadUrl(value: String, baseUrl: HttpUrl): Boolean {
    val url = value.toHttpUrlOrNull() ?: return false
    return url.scheme == "https" && url.host == baseUrl.host && url.port == baseUrl.port &&
        url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null &&
        url.encodedPath.startsWith("/download/qmusic-watch/") &&
        !url.encodedPath.contains("..") && url.pathSegments.lastOrNull()?.endsWith(".apk", true) == true
}

class ControlPlaneClient(
    baseUrlValue: String = BuildConfig.QMUSIC_SERVER_BASE_URL,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build(),
) {
    private val baseUrl = requireControlPlaneBaseUrl(baseUrlValue, BuildConfig.DEBUG)
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    fun trustedDownloadUrl(value: String): Boolean = isTrustedControlDownloadUrl(value, baseUrl)

    suspend fun latestRelease(): ControlUpdate {
        val url = endpoint("api/qmusic-watch/update").newBuilder()
            .addQueryParameter("versionCode", BuildConfig.VERSION_CODE.toString())
            .addQueryParameter("versionName", BuildConfig.VERSION_NAME)
            .addQueryParameter("channel", "stable")
            .build()
        val release = get<ControlUpdate>(url)
        return validateUpdateContract(
            release,
            BuildConfig.VERSION_CODE,
            BuildConfig.APPLICATION_ID,
            BuildConfig.QMUSIC_RELEASE_CERT_SHA256,
            ::trustedDownloadUrl,
        )
    }

    suspend fun announcements(): List<ControlAnnouncement> {
        val url = endpoint("api/qmusic-watch/announcements").newBuilder()
            .addQueryParameter("versionCode", BuildConfig.VERSION_CODE.toString())
            .build()
        return visibleAnnouncements(get<ControlAnnouncements>(url).items, BuildConfig.VERSION_CODE, System.currentTimeMillis())
    }

    suspend fun config(): RemoteFeatureConfig {
        val url = endpoint("api/qmusic-watch/config").newBuilder()
            .addQueryParameter("versionCode", BuildConfig.VERSION_CODE.toString())
            .build()
        return get<RemoteFeatureConfig>(url).let { value ->
            value.copy(
                features = value.features.filterKeys { it in SUPPORTED_FEATURES },
                messages = value.messages.filterKeys { it in SUPPORTED_FEATURES }.mapValues { it.value.take(160) },
                ttlSeconds = value.ttlSeconds.coerceIn(300, 86_400),
            )
        }
    }

    suspend fun uploadDiagnostics(payload: DiagnosticUpload): DiagnosticReceipt {
        val bytes = json.encodeToString(payload).encodeToByteArray()
        require(bytes.size <= MAX_DIAGNOSTIC_REQUEST_BYTES) { "诊断信息超过 64 KB" }
        return post(endpoint("api/qmusic-watch/diagnostics"), bytes)
    }

    suspend fun createQrLogin(provider: String): ControlQrSession {
        require(provider in setOf("qq", "wechat", "qqmusic")) { "不支持的二维码登录方式" }
        return validateQrSession(
            post(endpoint("api/qmusic-watch/auth/$provider/qr"), "{}".encodeToByteArray()),
            provider,
        )
    }

    suspend fun pollQrLogin(id: String, provider: String): ControlQrStatus {
        require(id.matches(Regex("[A-Za-z0-9_-]{24,96}"))) { "二维码会话标识无效" }
        val bytes = json.encodeToString(ControlQrPollRequest(id)).encodeToByteArray()
        return validateQrStatus(post(endpoint("api/qmusic-watch/auth/qr/poll"), bytes), provider)
    }

    suspend fun cancelQrLogin(id: String) {
        require(id.matches(Regex("[A-Za-z0-9_-]{24,96}"))) { "二维码会话标识无效" }
        val bytes = json.encodeToString(ControlQrPollRequest(id)).encodeToByteArray()
        request<ControlQrCancellation>(
            Request.Builder().url(endpoint("api/qmusic-watch/auth/qr/cancel"))
                .post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType())).build(),
            timeoutMs = 3_000,
        )
    }

    internal suspend fun sendPresence(message: PresenceMessage) {
        val payload = json.encodeToString(PresenceMessage.serializer(), message).encodeToByteArray()
        val response = request<com.ronan.qmusicwatch.model.Ack>(
            Request.Builder().url(endpoint("api/qmusic-watch/presence"))
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType())).build(),
            timeoutMs = 8_000,
        )
        check(response.accepted)
    }

    fun download(request: Request): Response = http.newCall(request).apply {
        // LTE watches can make steady progress for well over the 40 s API budget.
        // Retain the short connection and stalled-read timeouts.
        timeout().timeout(4, TimeUnit.MINUTES)
    }.execute()

    fun downloadRequest(url: String, rangeStart: Long = 0): Request {
        require(trustedDownloadUrl(url)) { "安装包下载地址不受信任" }
        return Request.Builder().url(url)
            .header("Accept", "application/vnd.android.package-archive, application/octet-stream")
            .header("Accept-Encoding", "identity")
            .header("User-Agent", userAgent())
            .apply { if (rangeStart > 0) header("Range", "bytes=$rangeStart-") }
            .build()
    }

    private suspend inline fun <reified T> get(url: HttpUrl): T = request(Request.Builder().url(url).get().build())

    private suspend inline fun <reified T> post(url: HttpUrl, bytes: ByteArray): T = request(
        Request.Builder().url(url).post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType())).build(),
    )

    private suspend inline fun <reified T> request(request: Request, timeoutMs: Long? = null): T = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val path = request.url.encodedPath
        val call = http.newCall(request.newBuilder().header("Accept", "application/json").header("User-Agent", userAgent()).build())
        if (timeoutMs != null) call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        call.execute().use { response ->
            val bytes = response.body?.byteStream()?.use(::readBounded) ?: ByteArray(0)
            AppLog.write("CONTROL", "$path http=${response.code} ms=${System.currentTimeMillis() - started}")
            if (!response.isSuccessful) {
                val failure = runCatching { json.decodeFromString<ControlApiResult<JsonElement>>(bytes.decodeToString()) }.getOrNull()?.error
                throw ControlPlaneHttpException(
                    response.code,
                    failure?.code.orEmpty(),
                    response.header("Retry-After")?.toLongOrNull()?.coerceIn(0, 60)?.times(1_000) ?: 0L,
                    failure?.message?.take(160)?.takeIf(String::isNotBlank) ?: "控制面响应 ${response.code}",
                )
            }
            val envelope = runCatching { json.decodeFromString<ControlApiResult<T>>(bytes.decodeToString()) }
                .getOrElse { throw IllegalStateException("控制面响应格式无效") }
            if (!envelope.ok) throw IllegalStateException(envelope.error?.message?.take(160).orEmpty().ifBlank { "控制面拒绝请求" })
            envelope.data ?: throw IllegalStateException("控制面响应缺少数据")
        }
    }

    private fun endpoint(path: String): HttpUrl = baseUrl.newBuilder().addPathSegments(path).build()
    private fun userAgent() = "QMusicWatch/${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}; Android ${android.os.Build.VERSION.SDK_INT})"

    private fun readBounded(input: java.io.InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            require(total <= MAX_JSON_RESPONSE_BYTES) { "控制面响应过大" }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    companion object {
        val SUPPORTED_FEATURES = setOf("qrLogin", "profile", "lyrics", "stream", "playlistWrites", "diagnostics")
    }
}
