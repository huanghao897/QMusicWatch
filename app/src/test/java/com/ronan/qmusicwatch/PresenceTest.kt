package com.ronan.qmusicwatch

import com.ronan.qmusicwatch.data.*
import com.ronan.qmusicwatch.network.*
import com.ronan.qmusicwatch.model.SessionTokens
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class PresenceTest {
    private val session = SessionTokens(accountId = "private-account", upstreamCookie = "private-cookie")
    private val none = PresenceConsent()
    private val anonymous = none.choose(PresenceMode.ANONYMOUS, null)
    private val shared = anonymous.choose(PresenceMode.PROFILE, session)

    @Test fun onlyActiveAndConsentingInstallationsAreCounted() {
        assertFalse(none.shouldSend(true, true))
        assertFalse(none.choose(PresenceMode.OFF, null).shouldSend(true, true))
        assertFalse(anonymous.shouldSend(false, false))
        assertTrue(anonymous.shouldSend(false, true))
        assertTrue(anonymous.shouldSend(true, false))
        assertTrue(anonymous.shouldSend(true, true))
        assertEquals(120_000L, HEARTBEAT_INTERVAL)
    }

    @Test fun independentInstallationsHaveStableUnrelatedKeys() {
        assertEquals(64, anonymous.key.length)
        assertNotEquals(anonymous.key, none.choose(PresenceMode.ANONYMOUS, null).key)
        assertEquals(anonymous.key, shared.key)
        assertEquals(shared, shared.choose(PresenceMode.PROFILE, session))
        assertNotEquals(session.accountId, shared.owner)
    }

    @Test fun switchingAccountsOrSigningOutRevokesProfileConsent() {
        assertEquals(shared, shared.checkOwner(session))
        for (other in listOf(null, session.copy(provider = "wechat"), session.copy(accountId = "other"))) {
            val revoked = shared.checkOwner(other)
            assertEquals(PresenceMode.ANONYMOUS, revoked.mode)
            assertTrue(revoked.pendingClear)
            assertTrue(revoked.revision > shared.revision)
            assertTrue(revoked.owner.isBlank())
            assertEquals(revoked, revoked.checkOwner(session))
        }
        assertEquals(none, none.choose(PresenceMode.PROFILE, null))
    }

    @Test fun anonymousAndWithdrawalNeverContainProfileOrCredentials() {
        val profile = SharedProfile("nickname", "thumbnail")
        val off = shared.choose(PresenceMode.OFF, null)
        assertTrue(off.pendingClear)
        val revoke = off.request(profile)
        assertEquals("forget", revoke.op)
        assertFalse(off.shouldSend(true, true))
        assertEquals("clear", shared.checkOwner(null).request(profile).op)
        assertEquals("beat", anonymous.request(profile).op)
        assertEquals(profile, shared.request(profile).profile)
        for (msg in listOf(anonymous.request(profile), revoke, shared.checkOwner(null).request(profile))) {
            val body = Json.encodeToString(msg)
            assertFalse(body.contains("private-"))
            assertFalse(body.contains("nickname"))
            assertFalse(body.contains("thumbnail"))
            assertFalse(body.contains("owner"))
        }
    }
}
