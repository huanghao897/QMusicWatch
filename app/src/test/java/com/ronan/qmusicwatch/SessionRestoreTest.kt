package com.ronan.qmusicwatch

import com.ronan.qmusicwatch.data.SessionReadException
import com.ronan.qmusicwatch.data.restoreSavedSession
import com.ronan.qmusicwatch.model.SessionTokens
import java.security.KeyStoreException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SessionRestoreTest {
    @Test fun aTemporaryKeystoreReadFailureDoesNotLookLikeLogout() = runBlocking {
        val expected = SessionTokens(accountId = "fixture")
        var reads = 0
        val restored = restoreSavedSession {
            if (++reads == 1) throw SessionReadException(KeyStoreException("temporary fixture"))
            expected
        }
        assertEquals(expected, restored)
        assertEquals(2, reads)
    }

    @Test fun absenceDoesNotDelayStartupAndPersistentFailureIsBounded() {
        var reads = 0
        assertNull(runBlocking { restoreSavedSession { reads++; null } })
        assertEquals(1, reads)
        reads = 0
        assertThrows(SessionReadException::class.java) {
            runBlocking { restoreSavedSession { reads++; throw SessionReadException(KeyStoreException("fixture")) } }
        }
        assertEquals(3, reads)
    }
}
