package com.wdtt.client.vkauth

import android.content.Context
import android.webkit.WebSettings
import okhttp3.OkHttpClient
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request


/**
 * After WebView login (remixsid cookie): OAuth token → calls.start → join hash.
 * Connect Path B stays anonymous via go_client + stored hash.
 *
 * Expected OAuth/API/JSON failures are [CallHashOutcome.Failure]. Only
 * [CancellationException] is thrown to the caller.
 */
object VkCallHashGenerator {
    private const val VK_CLIENT_ID = "6287487"
    private const val API_VERSION = "5.199"
    private const val REDIRECT_URI = "https://oauth.vk.com/blank.html"

    suspend fun generateOne(context: Context): Result<String> =
        when (val outcome = generateOutcome(context)) {
            is CallHashOutcome.Success -> Result.success(outcome.hash)
            is CallHashOutcome.Failure ->
                Result.failure(IllegalStateException(outcome.error.userMessage))
        }

    suspend fun generateOutcome(context: Context): CallHashOutcome = generateCallHash(
        hasSession = VkSession.hasSessionCookie(),
        userAgent = runCatching { WebSettings.getDefaultUserAgent(context) }.getOrDefault("qWDTT-Client"),
        cookieHeader = VkSession.cookieHeader(),
        transport = DefaultVkApiTransport,
    )

    internal fun extractAccessToken(url: String): String? {
        if (!url.contains("access_token=")) return null
        val part = when {
            url.contains('#') -> url.substringAfter('#')
            url.contains('?') -> url.substringAfter('?')
            else -> url
        }
        return part.split('&')
            .firstOrNull { it.startsWith("access_token=") }
            ?.substringAfter("access_token=")
            ?.takeIf { it.isNotBlank() }
    }

    /** OAuth start; vk.ru first: the login runs on m.vk.ru, so the session lives on .vk.ru. */
    fun oauthTokenStartUrl(domain: String = "vk.ru"): String = buildAuthorizeUrl(domain)

    val OAUTH_DOMAINS = listOf("vk.ru", "vk.com")

    /**
     * Token the way the VK website gets it: POST login.vk.ru/?act=web_token with the
     * session cookies (app 6287487 is the VK web client). No OAuth pages, no WebView.
     * Returns the token or a short reason for the log.
     */
    suspend fun webToken(context: Context): Pair<String?, String> = withContext(Dispatchers.IO) {
        val cookies = VkSession.cookieHeader()
        if (cookies.isBlank()) return@withContext null to "no cookies"
        val ua = runCatching { WebSettings.getDefaultUserAgent(context) }.getOrDefault("Mozilla/5.0")
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
        val reasons = mutableListOf<String>()
        for (domain in listOf("vk.ru", "vk.com")) {
            try {
                val body = okhttp3.FormBody.Builder()
                    .add("version", "1")
                    .add("app_id", VK_CLIENT_ID)
                    .build()
                val req = Request.Builder()
                    .url("https://login.$domain/?act=web_token")
                    .post(body)
                    .header("Cookie", cookies)
                    .header("User-Agent", ua)
                    .header("Origin", "https://$domain")
                    .header("Referer", "https://$domain/")
                    .header("Accept", "*/*")
                    .build()
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    val json = runCatching { org.json.JSONObject(text) }.getOrNull()
                    val token = json?.optJSONObject("data")?.optString("access_token").orEmpty()
                    if (token.isNotBlank()) return@withContext token to "ok via $domain"
                    val type = json?.optString("type").orEmpty()
                    val err = json?.optString("error_info")?.ifBlank { null } ?: json?.optString("error").orEmpty()
                    reasons += "$domain: http=${resp.code} type=${type.ifBlank { "-" }} ${err.take(80)}".trim()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                reasons += "$domain: ${t.javaClass.simpleName} ${t.message.orEmpty().take(80)}"
            }
        }
        null to reasons.joinToString("; ")
    }

    /** calls.start with a token taken from the VK page (when the HTTP OAuth flow gets no token). */
    suspend fun generateWithToken(accessToken: String): CallHashOutcome =
        withContext(Dispatchers.IO) {
            try {
                startCall(accessToken, DefaultVkApiTransport)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                CallHashOutcome.Failure(classifyCallHashThrowable(t, CallHashPhase.CallsStart))
            }
        }

    private fun buildAuthorizeUrl(domain: String): String {
        val redirect = URLEncoder.encode("https://oauth.$domain/blank.html", Charsets.UTF_8.name())
        return "https://oauth.$domain/authorize" +
            "?client_id=$VK_CLIENT_ID" +
            "&display=mobile" +
            "&redirect_uri=$redirect" +
            "&response_type=token" +
            "&scope=messages" +
            "&state=qwdttclient" +
            "&v=$API_VERSION"
    }
}

internal fun interface VkApiTransport {
    fun get(url: String, cookieHeader: String, userAgent: String): VkHttpResponse
}

internal data class VkHttpResponse(
    val code: Int,
    val body: String,
    val location: String? = null,
    val retryAfterMs: Long? = null,
)

internal suspend fun generateCallHash(
    hasSession: Boolean,
    userAgent: String,
    cookieHeader: String,
    transport: VkApiTransport,
): CallHashOutcome = withContext(Dispatchers.IO) {
    if (!hasSession) {
        return@withContext CallHashOutcome.Failure(
            CallHashFailure(
                kind = CallHashErrorKind.AuthRequired,
                phase = CallHashPhase.Session,
                message = AUTH_REQUIRED_MESSAGE,
            ),
        )
    }
    try {
        when (val token = obtainAccessTokenViaHttp(cookieHeader, userAgent, transport)) {
            is AccessTokenResult.Fail -> return@withContext CallHashOutcome.Failure(token.error)
            is AccessTokenResult.Ok -> startCall(token.token, transport)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        CallHashOutcome.Failure(classifyCallHashThrowable(t, CallHashPhase.OAuth))
    }
}

private sealed class AccessTokenResult {
    data class Ok(val token: String) : AccessTokenResult()
    data class Fail(val error: CallHashFailure) : AccessTokenResult()
}

private sealed class OAuthHop {
    data class Token(val token: String) : OAuthHop()
    data class Continue(val nextUrl: String) : OAuthHop()
    data class Fail(val error: CallHashFailure) : OAuthHop()
}

private fun obtainAccessTokenViaHttp(
    cookieHeader: String,
    userAgent: String,
    transport: VkApiTransport,
): AccessTokenResult {
    if (cookieHeader.isBlank()) {
        return AccessTokenResult.Fail(
            CallHashFailure(
                kind = CallHashErrorKind.AuthRequired,
                phase = CallHashPhase.OAuth,
                message = AUTH_REQUIRED_MESSAGE,
            ),
        )
    }
    var lastFail: CallHashFailure? = null
    for (domain in VkCallHashGenerator.OAUTH_DOMAINS) {
        var url = VkCallHashGenerator.oauthTokenStartUrl(domain)
        var done = false
        for (step in 0 until 12) {
            val response = transport.get(url, cookieHeader, userAgent)
            when (val hop = parseAuthorizeResponse(response)) {
                is OAuthHop.Token -> return AccessTokenResult.Ok(hop.token)
                is OAuthHop.Fail -> { lastFail = hop.error; done = true }
                is OAuthHop.Continue -> url = hop.nextUrl
            }
            if (done) break
        }
    }
    lastFail?.let { return AccessTokenResult.Fail(it) }
    return AccessTokenResult.Fail(
        CallHashFailure(
            kind = CallHashErrorKind.AuthRequired,
            phase = CallHashPhase.OAuth,
            message = AUTH_REQUIRED_MESSAGE,
        ),
    )
}

internal fun parseRetryAfterMs(raw: String?): Long? {
    if (raw.isNullOrBlank()) return null
    val seconds = raw.trim().toLongOrNull() ?: return null
    if (seconds < 0L) return 0L
    return (seconds * 1000L).coerceAtMost(60_000L)
}

internal fun httpStatusFailure(
    code: Int,
    phase: CallHashPhase,
    retryAfterMs: Long?,
    body: String = "",
): CallHashFailure? {
    if (code in 200..399) return null
    if (code == 429 || code in 500..599) {
        return CallHashFailure(
            kind = CallHashErrorKind.TransientNetwork,
            phase = phase,
            message = TRANSIENT_NETWORK_MESSAGE,
            httpCode = code,
            retryAfterMs = retryAfterMs,
        )
    }
    if (code == 401) {
        return CallHashFailure(
            kind = CallHashErrorKind.AuthRequired,
            phase = phase,
            message = AUTH_REQUIRED_MESSAGE,
            httpCode = code,
        )
    }
    if (code == 403) {
        return forbiddenFailure(phase, body, retryAfterMs)
    }
    return CallHashFailure(
        kind = CallHashErrorKind.InvalidResponse,
        phase = phase,
        message = INVALID_RESPONSE_MESSAGE,
        httpCode = code,
        retryAfterMs = retryAfterMs,
    )
}

private fun forbiddenFailure(
    phase: CallHashPhase,
    body: String,
    retryAfterMs: Long?,
): CallHashFailure {
    if (body.isNotBlank()) {
        val parsed = parseCallsStartBody(body)
        if (parsed is CallHashOutcome.Failure) {
            when (parsed.error.kind) {
                CallHashErrorKind.Captcha,
                CallHashErrorKind.AuthRequired,
                -> return parsed.error.copy(httpCode = 403, phase = phase)
                else -> Unit
            }
        }
        val lower = body.lowercase()
        if (lower.contains("captcha")) {
            return CallHashFailure(
                kind = CallHashErrorKind.Captcha,
                phase = phase,
                message = body.take(180),
                httpCode = 403,
            )
        }
    }
    return CallHashFailure(
        kind = CallHashErrorKind.TransientNetwork,
        phase = phase,
        message = TRANSIENT_NETWORK_MESSAGE,
        httpCode = 403,
        retryAfterMs = retryAfterMs,
    )
}

private fun parseAuthorizeResponse(response: VkHttpResponse): OAuthHop {
    val location = response.location.orEmpty()
    VkCallHashGenerator.extractAccessToken(location)?.let { return OAuthHop.Token(it) }
    if (location.isNotBlank()) return OAuthHop.Continue(location)
    httpStatusFailure(
        code = response.code,
        phase = CallHashPhase.OAuth,
        retryAfterMs = response.retryAfterMs,
        body = response.body,
    )?.let { return OAuthHop.Fail(it) }
    val body = response.body
    val href = Regex("""location\.href\s*=\s*["']([^"']+)["']""")
        .find(body)?.groupValues?.getOrNull(1).orEmpty()
    VkCallHashGenerator.extractAccessToken(href)?.let { return OAuthHop.Token(it) }
    val grantUrl = Regex("""(https://login\.vk\.(?:com|ru)/\?act=grant_access[^"'\\s<]+)""")
        .find(body)?.groupValues?.getOrNull(1)
        ?.replace("&amp;", "&")
    if (!grantUrl.isNullOrBlank()) return OAuthHop.Continue(grantUrl)
    return OAuthHop.Fail(
        CallHashFailure(
            kind = CallHashErrorKind.AuthRequired,
            phase = CallHashPhase.OAuth,
            message = AUTH_REQUIRED_MESSAGE,
            httpCode = response.code,
        ),
    )
}

private fun startCall(accessToken: String, transport: VkApiTransport): CallHashOutcome {
    val url = "https://api.vk.ru/method/calls.start".toHttpUrl().newBuilder()
        .addQueryParameter("access_token", accessToken)
        .addQueryParameter("v", "5.199")
        .build()
        .toString()
    val response = try {
        transport.get(url, cookieHeader = "", userAgent = "")
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        return CallHashOutcome.Failure(classifyCallHashThrowable(t, CallHashPhase.CallsStart))
    }
    httpStatusFailure(
        code = response.code,
        phase = CallHashPhase.CallsStart,
        retryAfterMs = response.retryAfterMs,
        body = response.body,
    )?.let { return CallHashOutcome.Failure(it) }
    return parseCallsStartBody(response.body).let { outcome ->
        if (outcome is CallHashOutcome.Failure && outcome.error.httpCode == null) {
            CallHashOutcome.Failure(
                outcome.error.copy(
                    httpCode = response.code,
                    retryAfterMs = outcome.error.retryAfterMs ?: response.retryAfterMs,
                ),
            )
        } else {
            outcome
        }
    }
}

private object DefaultVkApiTransport : VkApiTransport {
    override fun get(url: String, cookieHeader: String, userAgent: String): VkHttpResponse {
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder().url(url).get()
        if (cookieHeader.isNotBlank()) request.header("Cookie", cookieHeader)
        if (userAgent.isNotBlank()) {
            request.header("User-Agent", userAgent)
            request.header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        }
        return client.newCall(request.build()).execute().use { response ->
            VkHttpResponse(
                code = response.code,
                body = response.body?.string().orEmpty(),
                location = response.header("Location"),
                retryAfterMs = parseRetryAfterMs(response.header("Retry-After")),
            )
        }
    }
}
