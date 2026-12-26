package com.osuserverlist.lazer.handlers.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.TokenStore;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

public class OAuthHandler implements Handler {
    private static final Logger logger = LoggerFactory.getLogger(OAuthHandler.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 10 failed logins per 15 minutes, counted per IP and per account name. */
    private static final com.osuserverlist.lazer.auth.RateLimiter LOGIN_LIMIT =
            new com.osuserverlist.lazer.auth.RateLimiter(10, 15 * 60_000L);

    private final AuthService authService;
    private final com.osuserverlist.lazer.telemetry.TelemetryManager telemetryManager;
    private final com.osuserverlist.lazer.anticheat.LoginTicketVerifier ticketVerifier;

    public OAuthHandler(AuthService authService, com.osuserverlist.lazer.telemetry.TelemetryManager telemetryManager,
                        com.osuserverlist.lazer.anticheat.LoginTicketVerifier ticketVerifier) {
        this.authService = authService;
        this.telemetryManager = telemetryManager;
        this.ticketVerifier = ticketVerifier;
    }

    @Override
    public void handle(@NotNull Context ctx) throws Exception {
        String grantType = ctx.formParam("grant_type");
        String username = ctx.formParam("username");
        String password = ctx.formParam("password");
        String refreshToken = ctx.formParam("refresh_token");
        String scope = ctx.formParam("scope");
        String fingerprint = ctx.formParam("fingerprint");
        String acTicket = ctx.formParam("ac_ticket");
        if (acTicket == null || acTicket.isBlank()) {
            acTicket = ctx.header("X-AC-Ticket");
        }
        if (fingerprint == null || fingerprint.isBlank()) {
            fingerprint = ctx.formParam("telemetry");
        }
        if (fingerprint == null || fingerprint.isBlank()) {
            fingerprint = ctx.header("X-Client-Fingerprint");
        }

        // Fallback to JSON body if not in form params
        if (grantType == null && ctx.body().startsWith("{")) {
            try {
                JsonNode json = MAPPER.readTree(ctx.body());
                if (json.has("grant_type")) grantType = json.get("grant_type").asText();
                if (json.has("username")) username = json.get("username").asText();
                if (json.has("password")) password = json.get("password").asText();
                if (json.has("refresh_token")) refreshToken = json.get("refresh_token").asText();
                if (json.has("scope")) scope = json.get("scope").asText();
                if (json.has("ac_ticket") && (acTicket == null || acTicket.isBlank())) acTicket = json.get("ac_ticket").asText();
                if (json.has("fingerprint") && (fingerprint == null || fingerprint.isBlank())) {
                    fingerprint = json.get("fingerprint").asText();
                }
                if (json.has("telemetry") && (fingerprint == null || fingerprint.isBlank())) {
                    fingerprint = json.get("telemetry").asText();
                }
            } catch (Exception ignored) {}
        }

        if (grantType == null || grantType.isBlank()) {
            grantType = "password";
        }

        // X-Real-IP is set by our nginx from the socket address; X-Forwarded-For can be forged by the client.
        String clientIp = ctx.header("X-Real-IP");
        if (clientIp == null || clientIp.isBlank()) {
            clientIp = ctx.ip();
        }
        clientIp = clientIp.trim();

        String limitUser = username == null ? "" : username.trim().toLowerCase();
        if (LOGIN_LIMIT.isBlocked("ip:" + clientIp)
                || (!limitUser.isEmpty() && LOGIN_LIMIT.isBlocked("user:" + limitUser))
                || (refreshToken != null && LOGIN_LIMIT.isBlocked("ip:" + clientIp))) {
            logger.warn("Login rate limit hit: ip={} user={}", clientIp, limitUser);
            ctx.header("Retry-After", "900");
            sendError(ctx, 429, "too_many_requests", "Too many failed attempts. Try again in 15 minutes.");
            return;
        }

        if (ticketVerifier.isRequired()
                && ("password".equalsIgnoreCase(grantType) || "refresh_token".equalsIgnoreCase(grantType))) {
            String problem = ticketVerifier.check(acTicket, "password".equalsIgnoreCase(grantType) ? username : null);
            if (problem != null) {
                logger.warn("Login rejected (anti-cheat ticket: {}) grant={} user={} ip={}", problem, grantType, username, clientIp);
                sendError(ctx, 403, "anticheat_required",
                        "The anti-cheat is required to log in. Use the official client with anticheat.dll.",
                        "Anti-cheat required: use the official client with anticheat.dll.");
                return;
            }
        }

        if ("password".equalsIgnoreCase(grantType)) {
            if (username == null || username.isBlank() || password == null || password.isBlank()) {
                sendError(ctx, 400, "invalid_request", "Missing username or password.");
                return;
            }

            TokenStore.TokenPair pair;
            try {
                pair = authService.authenticatePassword(username, password, scope);
            } catch (AuthService.AccountInUseException e) {
                sendError(ctx, 403, "account_in_use", e.getMessage());
                return;
            }
            if (pair == null) {
                LOGIN_LIMIT.recordFailure("ip:" + clientIp);
                LOGIN_LIMIT.recordFailure("user:" + limitUser);
                sendError(ctx, 401, "invalid_grant", "Invalid username or password.");
                return;
            }
            LOGIN_LIMIT.reset("user:" + limitUser);

            if (telemetryManager != null) {
                TokenStore.TokenData tokenData = authService.resolveToken(pair.accessToken);
                if (tokenData != null) {
                    telemetryManager.processTelemetryAsync(tokenData.userId, tokenData.username, clientIp, fingerprint);
                }
            }

            sendSuccess(ctx, pair);
            return;
        }

        if ("refresh_token".equalsIgnoreCase(grantType)) {
            if (refreshToken == null || refreshToken.isBlank()) {
                sendError(ctx, 400, "invalid_request", "Missing refresh_token.");
                return;
            }

            TokenStore.TokenPair pair;
            try {
                pair = authService.authenticateRefresh(refreshToken);
            } catch (AuthService.AccountInUseException e) {
                sendError(ctx, 403, "account_in_use", e.getMessage());
                return;
            }
            if (pair == null) {
                LOGIN_LIMIT.recordFailure("ip:" + clientIp);
                sendError(ctx, 401, "invalid_grant", "Invalid or expired refresh token.");
                return;
            }

            if (telemetryManager != null) {
                TokenStore.TokenData tokenData = authService.resolveToken(pair.accessToken);
                if (tokenData != null) {
                    telemetryManager.processTelemetryAsync(tokenData.userId, tokenData.username, clientIp, fingerprint);
                }
            }

            sendSuccess(ctx, pair);
            return;
        }

        sendError(ctx, 400, "unsupported_grant_type", "Grant type '" + grantType + "' is not supported.");
    }

    private void sendSuccess(Context ctx, TokenStore.TokenPair pair) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("token_type", "Bearer");
        resp.put("expires_in", pair.expiresIn);
        resp.put("access_token", pair.accessToken);
        resp.put("refresh_token", pair.refreshToken);

        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(resp);
    }

    private void sendError(Context ctx, int status, String error, String message) {
        sendError(ctx, status, error, message, null);
    }

    private void sendError(Context ctx, int status, String error, String message, String hint) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("error", error);
        resp.put("message", message);
        resp.put("error_description", message);
        if (hint != null) resp.put("hint", hint);

        ctx.status(status);
        ctx.contentType("application/json");
        ctx.json(resp);
    }
}
