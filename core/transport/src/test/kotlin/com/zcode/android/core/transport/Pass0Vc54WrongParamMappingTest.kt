package com.zcode.android.core.transport

import com.zcode.android.core.common.error.ErrorCategory
import com.zcode.android.core.common.error.RecoveryAction
import com.zcode.android.core.common.error.UserMessageKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F-VC54-G (field 2026-11-29): relay WRONG_PARAM is a REJECTED PAIRING — the
 * official client classes it with AUTH_FAILED (`invalid-mobile-connection`,
 * remedy = a fresh QR). The old mapping (INTERNAL + UNEXPECTED_ERROR_CODE +
 * LOCAL_REPORT) rendered the literal "Unexpected error (code)" for an
 * authoritative pairing rejection and starved the F-VC54-A repair suggestion
 * of its input. Contract: AUTH category + RE_PAIR + the typed key.
 */
class Pass0Vc54WrongParamMappingTest {

    @Test
    fun `F-VC54-G - relay WRONG_PARAM maps as a rejected pairing (AUTH + RE_PAIR + typed key)`() {
        val e = ErrorMapping.relayError("WRONG_PARAM", null)
        assertEquals(ErrorCategory.AUTH, e.category)
        assertEquals(RecoveryAction.RE_PAIR, e.autoRecovery)
        assertEquals(UserMessageKey.DESKTOP_REJECTED_PAIRING, e.messageKey)
        assertTrue(
            "the English fallback names the remedy",
            e.userMessage.contains("fresh QR", ignoreCase = true),
        )
    }
}
