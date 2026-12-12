package com.ronan.qmusicwatch

import android.app.Application
import com.ronan.qmusicwatch.model.Track
import com.ronan.qmusicwatch.network.ApiClient
import com.ronan.qmusicwatch.network.QqBusinessException
import com.ronan.qmusicwatch.network.QqCredentialExpiredException
import com.ronan.qmusicwatch.network.QqCredentialRetryException
import com.ronan.qmusicwatch.network.QqHttpException
import com.ronan.qmusicwatch.network.QqResponseException
import com.ronan.qmusicwatch.network.requireSameQqAccount
import com.ronan.qmusicwatch.network.requiresNewQrLogin
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Synthetic transport only: no real QQ Music, control-plane or Keystore access. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ApiClientAuthRobolectricTest {
    private val staleCookie = "uin=o12345; qqmusic_uin=12345; qm_keyst=old-key; tmeLoginType=2; " +
        "wxopenid=open-id; access_token=access-token; refresh_token=refresh-token; refresh_key=refresh-key"
    private val otherCookie = "uin=o67890; qqmusic_uin=67890; qm_keyst=other-account-key"
    private val track = Track("00485V8K4InqbZ", "Synthetic song", numericId = 42, mediaMid = "media-mid")

    private data class Call(
        val request: Request, val key: String, val body: JsonObject, val comm: JsonObject,
        val readTimeoutMs: Int, val callTimeoutMs: Long,
    ) {
        val method get() = body["method"]!!.jsonPrimitive.content
        val param get() = body["param"]!!.jsonObject
    }

    private fun api(
        session: AtomicReference<String?>,
        persist: (String, String) -> Boolean = { stale, refreshed -> session.compareAndSet(stale, refreshed) },
        respond: (Call) -> Response,
    ): ApiClient {
        val client = ApiClient(RuntimeEnvironment.getApplication(), cookie = session::get, updateCookie = persist)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val payload = Json.parseToJsonElement(Buffer().apply { request.body!!.writeTo(this) }.readUtf8()).jsonObject
            val key = payload.keys.single { it != "comm" }
            respond(Call(request, key, payload.getValue(key).jsonObject, payload.getValue("comm").jsonObject,
                chain.readTimeoutMillis(), chain.call().timeout().timeoutNanos() / 1_000_000L))
        }.build()
        client.javaClass.getDeclaredField("http").apply { isAccessible = true }.set(client, http)
        return client
    }

    private fun reply(call: Call, code: Int = 0, data: JsonObject = JsonObject(emptyMap()), status: Int = 200): Response {
        val payload = buildJsonObject {
            put("code", 0)
            put(call.key, buildJsonObject { put("code", code); put("data", data) })
        }
        return Response.Builder().request(call.request).protocol(Protocol.HTTP_1_1)
            .code(status).message("Synthetic fixture")
            .body(payload.toString().toResponseBody("application/json".toMediaType())).build()
    }

    private fun refreshedData() = buildJsonObject {
        put("musicid", "12345")
        put("musickey", "new-key")
        put("refresh_token", "new-refresh-token")
    }

    private fun confirmedLike() = buildJsonObject {
        put("m_fan", buildJsonObject { put(track.id, true) })
    }

    @Test fun publicSearchUsesTheSameGuestProtocolEvenWhenSignedIn() = runBlocking {
        val query = "测试歌名 ".repeat(14).trim()
        for (cookie in listOf(staleCookie, null)) {
            val requests = mutableListOf<Pair<String, String>>()
            val client = api(AtomicReference(cookie), persist = { _, _ -> error("Search must not refresh credentials") }) { call ->
                assertEquals("u.y.qq.com", call.request.url.host)
                assertEquals("DoSearchForQQMusicLite", call.method)
                assertTrue(call.readTimeoutMs > 10_500)
                assertTrue(call.callTimeoutMs in 10_501L..18_000L)
                assertEquals("tmeLoginType=-1", call.request.header("Cookie"))
                assertEquals("qqmusiclight", call.comm.getValue("tmeAppID").jsonPrimitive.content)
                assertFalse("authst" in call.comm)
                assertEquals(query, call.param.getValue("query").jsonPrimitive.content)
                val type = call.param.getValue("search_type").jsonPrimitive.content
                val page = call.param.getValue("page_num").jsonPrimitive.content
                requests += type to page
                val bucket = when (type) {
                    "7" -> if (page == "1") """"item_song":[{"mid":"fixture-song1","title":"First"}]"""
                        else """"item_song":[{"mid":"fixture-song2","title":"Second"}]"""
                    "1" -> """"singer":[{"singerMID":"fixture-artist","singerName":"Artist"}]"""
                    "2" -> """"item_album":[{"albummid":"fixture-album","name":"Album","song_num":0}]"""
                    "3" -> """"item_songlist":[{"dissid":"7039749142","dissname":"Playlist","songnum":99}]"""
                    else -> error("Unexpected search type: $type")
                }
                val next = if (type == "7" && page == "1") 2 else -1
                reply(call, data = Json.parseToJsonElement("""{"body":{$bucket},"meta":{"nextpage":$next}}""").jsonObject)
            }
            val first = client.searchTracks(query)
            assertEquals("fixture-song1", first.items.single().id)
            assertEquals("2", first.nextCursor)
            val second = client.searchTracks(query, first.nextCursor)
            assertEquals("fixture-song2", second.items.single().id)
            assertNull(second.nextCursor)
            assertEquals("fixture-artist", client.searchCollections("artist", query).items.single().id)
            val album = client.searchCollections("album", query).items.single()
            assertEquals("fixture-album", album.id)
            assertEquals(-1, album.trackCount)
            assertEquals("7039749142", client.searchCollections("playlist", query).items.single().id)
            assertEquals(listOf("7" to "1", "7" to "2", "1" to "1", "2" to "1", "3" to "1"), requests)
        }
    }

    @Test fun incompleteGuestPageIsRetriedOnceWithoutCredentials() = runBlocking {
        var attempts = 0
        val client = api(AtomicReference(staleCookie)) { call ->
            assertEquals("tmeLoginType=-1", call.request.header("Cookie"))
            attempts++
            if (attempts == 1) reply(call) else reply(call, data = Json.parseToJsonElement(
                """{"body":{"item_song":[{"mid":"fixture-song1","title":"OK"}]}}"""
            ).jsonObject)
        }
        assertEquals("OK", client.searchTracks("fixture").items.single().title)
        assertEquals(2, attempts)
    }

    @Test fun aRejectedSearchDoesNotRenewLoginOrRetryOnTheBrokenLegacyRoute() {
        val methods = mutableListOf<String>()
        val client = api(AtomicReference(staleCookie)) { call ->
            methods += call.method
            reply(call, code = 2001)
        }
        val failure = assertThrows(QqBusinessException::class.java) { runBlocking { client.searchTracks("测试歌名") } }
        assertEquals(2001, failure.businessCode)
        assertEquals(listOf("DoSearchForQQMusicLite"), methods)
    }

    @Test fun normalizedWriteCookiesRefreshAndPersistAgainstTheRawSession() = runBlocking {
        val session = AtomicReference<String?>(staleCookie)
        val methods = mutableListOf<String>()
        val writeCookies = mutableListOf<String>()
        var persistedAgainst: String? = null
        val client = api(session, persist = { expected, refreshed ->
            persistedAgainst = expected
            session.compareAndSet(expected, refreshed)
        }) { call ->
            methods += call.method
            when (call.method) {
                "Login" -> reply(call, data = refreshedData())
                "IsSongFanByMid" -> reply(call, data = confirmedLike())
                else -> {
                    writeCookies += call.request.header("Cookie").orEmpty()
                    reply(call, code = if (writeCookies.size == 1) 104400 else 0)
                }
            }
        }

        assertTrue(client.like(track, true).accepted)
        assertEquals(listOf("AddSongFav", "Login", "AddSongFav", "IsSongFanByMid"), methods)
        assertEquals(staleCookie, persistedAgainst)
        assertTrue(writeCookies.first().contains("loginUin=12345"))
        assertTrue(writeCookies.first().contains("musickey=old-key"))
        assertTrue(writeCookies.last().contains("loginUin=12345"))
        assertTrue(writeCookies.last().contains("musickey=new-key"))
        assertTrue(session.get()!!.contains("refresh_token=new-refresh-token"))
    }

    @Test fun accountSwitchOrLogoutCannotReplayAnExpiredWriteWithAnotherSession() {
        for (replacement in listOf(otherCookie, null)) {
            val session = AtomicReference<String?>(staleCookie)
            val methods = mutableListOf<String>()
            val client = api(session) { call ->
                methods += call.method
                session.set(replacement)
                reply(call, code = 104400)
            }
            assertThrows(CancellationException::class.java) { runBlocking { client.like(track, true) } }
            assertEquals(listOf("AddSongFav"), methods)
            assertEquals(replacement, session.get())
        }
    }

    @Test fun sameAccountRotationMayReplayWithoutASecondRefresh() = runBlocking {
        val session = AtomicReference<String?>(staleCookie)
        val rotated = staleCookie.replace("old-key", "rotated-key")
        val writeCookies = mutableListOf<String>()
        val client = api(session) { call ->
            if (call.method == "IsSongFanByMid") return@api reply(call, data = confirmedLike())
            assertEquals("AddSongFav", call.method)
            writeCookies += call.request.header("Cookie").orEmpty()
            if (writeCookies.size == 1) session.set(rotated)
            reply(call, code = if (writeCookies.size == 1) 104400 else 0)
        }
        assertTrue(client.like(track, true).accepted)
        assertEquals(2, writeCookies.size)
        assertTrue(writeCookies.last().contains("musickey=rotated-key"))
    }

    @Test fun aSwitchDuringRefreshCannotPersistOrReplayTheOldAccount() {
        val session = AtomicReference<String?>(staleCookie)
        val methods = mutableListOf<String>()
        var persistenceCalls = 0
        val client = api(session, persist = { _, _ -> persistenceCalls++; true }) { call ->
            methods += call.method
            if (call.method == "Login") {
                session.set(otherCookie)
                reply(call, data = refreshedData())
            } else reply(call, code = 104400)
        }
        assertThrows(CancellationException::class.java) { runBlocking { client.like(track, true) } }
        assertEquals(listOf("AddSongFav", "Login"), methods)
        assertEquals(0, persistenceCalls)
        assertEquals(otherCookie, session.get())
    }

    @Test fun refreshIoFailuresKeepTheirNetworkClassification() {
        val session = AtomicReference<String?>(staleCookie)
        val client = api(session) { call ->
            if (call.method == "Login") throw IOException("Synthetic temporary outage")
            reply(call, code = 104400)
        }
        val failure = assertThrows(IOException::class.java) { runBlocking { client.like(track, true) } }
        assertFalse(requiresNewQrLogin(failure))
        assertEquals(staleCookie, session.get())
    }

    @Test fun refreshRateLimitAndServerFailuresAreNotCredentialExpiry() {
        for (status in listOf(429, 500, 502, 503, 504)) {
            val session = AtomicReference<String?>(staleCookie)
            var refreshCalls = 0
            val client = api(session) { call ->
                if (call.method == "Login") {
                    refreshCalls++
                    reply(call, status = status)
                } else reply(call, code = 104400)
            }
            val failure = assertThrows(QqHttpException::class.java) { runBlocking { client.like(track, true) } }
            assertEquals(status, failure.statusCode)
            assertFalse(requiresNewQrLogin(failure))
            assertEquals(1, refreshCalls)
            assertEquals(staleCookie, session.get())
        }
    }

    @Test fun anUnrelatedLoginBusinessFailureIsNotCredentialExpiry() {
        val session = AtomicReference<String?>(staleCookie)
        val client = api(session) { call -> reply(call, code = if (call.method == "Login") 80050 else 104400) }
        val failure = assertThrows(QqBusinessException::class.java) { runBlocking { client.like(track, true) } }
        assertEquals(80050, failure.businessCode)
        assertFalse(requiresNewQrLogin(failure))
    }

    @Test fun explicitLoginCredentialRejectionStillRequiresQrLogin() {
        val session = AtomicReference<String?>(staleCookie)
        val client = api(session) { call -> reply(call, code = if (call.method == "Login") 104401 else 104400) }
        assertThrows(QqCredentialExpiredException::class.java) { runBlocking { client.like(track, true) } }
    }

    @Test fun recentlyRotatedCookieCanRecoverWithoutAnotherRefreshOrNewLogin() {
        val session = AtomicReference<String?>(staleCookie)
        var loginCalls = 0
        var writeCalls = 0
        val client = api(session) { call ->
            when (call.method) {
                "Login" -> { loginCalls++; reply(call, data = refreshedData()) }
                "IsSongFanByMid" -> reply(call, data = confirmedLike())
                else -> reply(call, code = if (++writeCalls <= 3) 104400 else 0)
            }
        }
        // The first replay under the new key and a second request during the
        // rotation cooldown are both retryable, not evidence of expired login.
        repeat(2) {
            val failure = assertThrows(QqCredentialRetryException::class.java) { runBlocking { client.like(track, true) } }
            assertFalse(requiresNewQrLogin(failure))
            assertTrue(session.get()!!.contains("qm_keyst=new-key"))
        }
        assertTrue(runBlocking { client.like(track, true).accepted })
        assertEquals(1, loginCalls)
        assertEquals(4, writeCalls)
    }

    @Test fun refreshWithoutAKeyDoesNotPersistOrStartTheRotationCooldown() {
        val session = AtomicReference<String?>(staleCookie)
        var refreshCalls = 0
        val client = api(session) { call ->
            when (call.method) {
                "Login" -> {
                    refreshCalls++
                    reply(call, data = if (refreshCalls == 1) JsonObject(emptyMap()) else refreshedData())
                }
                "IsSongFanByMid" -> reply(call, data = confirmedLike())
                else -> reply(call, code = if (session.get() == staleCookie) 104400 else 0)
            }
        }
        val failure = assertThrows(QqResponseException::class.java) { runBlocking { client.like(track, true) } }
        assertFalse(requiresNewQrLogin(failure))
        assertEquals(staleCookie, session.get())
        assertTrue(runBlocking { client.like(track, true).accepted })
        assertEquals(2, refreshCalls)
    }

    @Test fun failedPersistenceDoesNotPretendTheAccountWasRejected() {
        val session = AtomicReference<String?>(staleCookie)
        val client = api(session, persist = { _, _ -> false }) { call ->
            if (call.method == "Login") reply(call, data = refreshedData()) else reply(call, code = 104400)
        }
        val failure = assertThrows(IllegalStateException::class.java) { runBlocking { client.like(track, true) } }
        assertFalse(requiresNewQrLogin(failure))
        assertEquals(staleCookie, session.get())
    }

    @Test fun aTransientCredentialProbeFailureDoesNotBlockStandardQuality() = runBlocking {
        val session = AtomicReference<String?>(staleCookie)
        var probeCalls = 0
        val client = api(session) { call ->
            when (call.method) {
                "GetLoginUserInfo" -> {
                    probeCalls++
                    reply(call, status = 503)
                }
                "CgiGetVkey", "UrlGetVkey" -> {
                    if (call.param["filename"].toString().contains("M500")) {
                        reply(call, data = Json.parseToJsonElement("""{"midurlinfo":[{"purl":"M500media-mid.mp3?vkey=synthetic"}],"sip":["https://dl.stream.qqmusic.qq.com/"]}""").jsonObject)
                    } else reply(call)
                }
                else -> error("Unexpected synthetic request ${call.method}")
            }
        }
        val stream = client.stream(track, "hq")
        assertEquals("standard", stream.quality)
        assertTrue(stream.url.startsWith("https://dl.stream.qqmusic.qq.com/M500"))
        assertEquals(2, probeCalls)
    }

    @Test fun aCancelledCredentialProbeCannotContinueQualityFallback() {
        val session = AtomicReference<String?>(staleCookie)
        var standardRequests = 0
        val client = api(session) { call ->
            if (call.method == "GetLoginUserInfo") throw CancellationException("Synthetic cancellation")
            if (call.param["filename"].toString().contains("M500")) standardRequests++
            reply(call)
        }
        assertThrows(CancellationException::class.java) { runBlocking { client.stream(track, "hq") } }
        assertEquals(0, standardRequests)
    }

    @Test fun explicitCredentialExpiryDuringAProbeCannotContinueQualityFallback() {
        val session = AtomicReference<String?>("qqmusic_uin=12345; qm_keyst=old-key")
        var standardRequests = 0
        val client = api(session) { call ->
            if (call.param["filename"].toString().contains("M500")) standardRequests++
            reply(call, code = if (call.method == "GetLoginUserInfo") 1000 else 0)
        }
        assertThrows(QqCredentialExpiredException::class.java) { runBlocking { client.stream(track, "hq") } }
        assertEquals(0, standardRequests)
    }

    @Test fun accountGuardAllowsRotationButRejectsAnotherAccountOrLogout() {
        requireSameQqAccount(staleCookie, staleCookie.replace("old-key", "rotated-key"))
        assertThrows(CancellationException::class.java) { requireSameQqAccount(staleCookie, otherCookie) }
        assertThrows(CancellationException::class.java) { requireSameQqAccount(staleCookie, null) }
    }

    @Test fun nearExpiryRenewalIsThrottledAfterATemporaryFailureAndDoesNotClearTheAccount() = runBlocking {
        val nearExpiry = staleCookie + "; musickeyCreateTime=${System.currentTimeMillis() / 1000}; keyExpiresIn=1200"
        val session = AtomicReference<String?>(nearExpiry)
        var calls = 0
        val client = api(session) { call ->
            assertEquals("Login", call.method)
            calls++
            reply(call, status = 503)
        }
        assertFalse(client.renewCredentialIfNeeded("wechat"))
        assertFalse(client.renewCredentialIfNeeded("wechat"))
        assertEquals(1, calls)
        assertEquals(nearExpiry, session.get())
    }

    @Test fun absentOrDistantExpiryDoesNotRunSpeculativeRenewal() = runBlocking {
        val session = AtomicReference<String?>(staleCookie)
        val client = api(session) { error("must not refresh without valid near-expiry metadata") }
        assertFalse(client.renewCredentialIfNeeded("wechat"))
        session.set(staleCookie + "; musickeyCreateTime=${System.currentTimeMillis() / 1000}; keyExpiresIn=86400")
        assertFalse(client.renewCredentialIfNeeded("wechat"))
    }

    @Test fun aWriteWithoutReadBackEvidenceDoesNotReportSuccessOrRepeatTheWrite() {
        val methods = mutableListOf<String>()
        val client = api(AtomicReference(staleCookie)) { call ->
            methods += call.method
            if (call.method == "AddSongFav") assertTrue(call.request.body!!.isOneShot())
            reply(call)
        }
        assertThrows(QqResponseException::class.java) { runBlocking { client.like(track, true) } }
        assertEquals(listOf("AddSongFav", "IsSongFanByMid"), methods)
    }

    @Test fun playlistMutationRequiresAnExplicitMatchingAcknowledgement() = runBlocking {
        for (data in listOf("{}", """{"retCode":7}""", """{"retCode":0,"result":{"dirId":999}}""")) {
            val client = api(AtomicReference(staleCookie)) { call ->
                assertEquals("DelSonglist", call.method)
                reply(call, data = Json.parseToJsonElement(data).jsonObject)
            }
            assertThrows(IllegalStateException::class.java) {
                runBlocking { client.changePlaylistTrack("101", track, false) }
            }
        }
    }

    @Test fun qualityFilesMustComeFromTheMatchingSongAndDoNotInferAbsenceFromMissingFields(): Unit = runBlocking {
        val response = AtomicReference("""{"track_info":{"mid":"${track.id}","title":"Song","file":{"size_128mp3":1,"size_flac":0}}}""")
        val client = api(AtomicReference(staleCookie)) { call ->
            assertEquals("get_song_detail_yqq", call.method)
            reply(call, data = Json.parseToJsonElement(response.get()).jsonObject)
        }
        assertEquals(mapOf("standard" to true, "sq" to false), client.trackQualityFiles(track.id))
        response.set(response.get().replace(track.id, "003OUlho2HcRHC"))
        assertThrows(QqResponseException::class.java) { runBlocking { client.trackQualityFiles(track.id) } }
    }
}
