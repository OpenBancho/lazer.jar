package com.osuserverlist.lazer.handlers.auth;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.auth.Totp;
import com.osuserverlist.lazer.database.DatabaseManager;
import io.javalin.http.Context;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/** The code prompt of the game after a password login on an account with an authenticator. */
public class SessionVerificationHandler {
    private static final Logger logger = LoggerFactory.getLogger(SessionVerificationHandler.class);

    private final AuthService authService;
    private final TokenStore tokenStore;
    private final DatabaseManager databaseManager;

    public SessionVerificationHandler(AuthService authService, TokenStore tokenStore, DatabaseManager databaseManager) {
        this.authService = authService;
        this.tokenStore = tokenStore;
        this.databaseManager = databaseManager;
    }

    /** POST /api/v2/session/verify. A wrong code is never a 401: the game takes that as a logout. */
    public void handleVerify(@NotNull Context ctx) {
        String token = AuthService.bearerToken(ctx);
        TokenStore.TokenData data = token == null ? null : authService.resolveUnverifiedToken(token);
        if (data == null) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }
        if (!data.awaitingCode) {
            ctx.status(204);
            return;
        }

        if (!tokenStore.countCodeAttempt(data.userId)) {
            logger.warn("Too many wrong 2FA codes for user {}", data.userId);
            ctx.status(422).json(Map.of("error", "Too many wrong codes. Wait an hour before trying again."));
            return;
        }

        String secret = databaseManager.users().findTotpSecret(data.userId);
        // Without a secret, 2FA was turned off since the login.
        if (secret != null && !Totp.verify(secret, ctx.formParam("verification_key"), System.currentTimeMillis() / 1000)) {
            logger.warn("Wrong 2FA code for user {}", data.userId);
            ctx.status(422).json(Map.of("error", "That code does not match. Wait for the next one and try again."));
            return;
        }

        tokenStore.clearCodeAttempts(data.userId);
        if (!tokenStore.confirmCode(token)) {
            ctx.status(503).json(Map.of("error", "The login could not be completed. Try again."));
            return;
        }
        ctx.status(204);
    }

    /** POST /api/v2/session/verify/mail-fallback and /reissue: codes only come from the authenticator. */
    public void handleNoMail(@NotNull Context ctx) {
        ctx.status(422).json(Map.of("error",
                "This server sends no codes by email. Log in on the website with a backup code to turn 2FA off."));
    }
}
