package com.osuserverlist.lazer.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SecondFactorTest {

    /** The secret of the test vectors in RFC 6238, "12345678901234567890" in Base32. */
    private static final String SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    private final TokenStore tokens = new TokenStore();
    private final AuthService auth = new AuthService(null, tokens, "");

    @Test
    void aTokenWaitingForItsCodeOpensNothing() {
        TokenStore.TokenPair pair = tokens.issue(7, "alice", 3, "*", true);
        assertNull(auth.resolveToken(pair.accessToken));
        assertNotNull(auth.resolveUnverifiedToken(pair.accessToken));
        assertTrue(auth.resolveUnverifiedToken(pair.accessToken).awaitingCode);
    }

    @Test
    void refreshingDoesNotGetAroundTheCode() {
        TokenStore.TokenPair pair = tokens.issue(7, "alice", 3, "*", true);
        TokenStore.TokenPair refreshed = tokens.refresh(pair.refreshToken);
        assertNull(auth.resolveToken(refreshed.accessToken));
    }

    @Test
    void theRightCodeOpensTheTokenAndEverythingRefreshedFromIt() {
        TokenStore.TokenPair pair = tokens.issue(7, "alice", 3, "*", true);
        assertTrue(tokens.confirmCode(pair.accessToken));
        assertEquals(7, auth.resolveToken(pair.accessToken).userId);
        assertNotNull(auth.resolveToken(tokens.refresh(pair.refreshToken).accessToken));
    }

    @Test
    void accountsWithoutTwoFactorAreNotAffected() {
        TokenStore.TokenPair pair = tokens.issue(7, "alice", 3, "*");
        assertFalse(auth.resolveToken(pair.accessToken).awaitingCode);
    }

    @Test
    void codesFollowRfc6238() {
        assertTrue(Totp.verify(SECRET, "287082", 59));
        assertTrue(Totp.verify(SECRET, "287 082", 59));
        assertTrue(Totp.verify(SECRET, "081804", 1111111109L));
        // one step of clock drift is fine, two are not
        assertTrue(Totp.verify(SECRET, "287082", 59 + 30));
        assertFalse(Totp.verify(SECRET, "287082", 59 + 60));
        assertFalse(Totp.verify(SECRET, "287083", 59));
        assertFalse(Totp.verify(SECRET, "", 59));
        assertFalse(Totp.verify(null, "287082", 59));
        assertFalse(Totp.verify("", "287082", 59));
    }
}
