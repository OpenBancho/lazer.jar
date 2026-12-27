package com.osuserverlist.lazer.handlers.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.plugin.PluginHost;
import com.osuserverlist.lazer.plugin.api.LoginEvent;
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

    /**
     * 10 failed logins per 15 minutes, counted per IP and per account name. The one of the account does not hold for addresses
     * the player has logged in from before, which have their own. Otherwise anybody could lock a player out.
     */
    private static final com.osuserverlist.lazer.auth.RateLimiter LOGIN_LIMIT =
            new com.osuserverlist.lazer.auth.RateLimiter(10, 15 * 60_000L);

    private final AuthService authService;
    private final PluginHost plugins;

    public OAuthHandler(AuthService authService, PluginHost plugins) {
        this.authService = authService;
        this.plugins = plugins;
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
                || LOGIN_LIMIT.isBlocked("user:" + limitUser + "|" + clientIp)
                || (LOGIN_LIMIT.isBlocked("user:" + limitUser) && !authService.isKnownAddress(limitUser, clientIp))
                || (refreshToken != null && LOGIN_LIMIT.isBlocked("ip:" + clientIp))) {
            logger.warn("Login rate limit hit: ip={} user={}", clientIp, limitUser);
            ctx.header("Retry-After", "900");
            sendError(ctx, 429, "too_many_requests", "Too many failed attempts. Try again in 15 minutes.");
            return;
        }

        String refusal = plugins.addressProblem(clientIp);
        if (refusal != null) {
            logger.warn("Login refused because of the address: user={} ip={}", username, clientIp);
            sendError(ctx, 403, "access_denied", refusal);
            return;
        }

        if ("password".equalsIgnoreCase(grantType) || "refresh_token".equalsIgnoreCase(grantType)) {
            String problem = plugins.clientProblem("password".equalsIgnoreCase(grantType) ? username : null, acTicket);
            if (problem != null) {
                logger.warn("Login rejected (client check: {}) grant={} user={} ip={}", problem, grantType, username, clientIp);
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
            } catch (AuthService.LoginRefusedException e) {
                sendError(ctx, 403, "account_in_use", e.getMessage());
                return;
            }
            if (pair == null) {
                LOGIN_LIMIT.recordFailure("ip:" + clientIp);
                LOGIN_LIMIT.recordFailure("user:" + limitUser);
                LOGIN_LIMIT.recordFailure("user:" + limitUser + "|" + clientIp);
                sendError(ctx, 401, "invalid_grant", "Invalid username or password.");
                return;
            }
            LOGIN_LIMIT.reset("user:" + limitUser);
            LOGIN_LIMIT.reset("user:" + limitUser + "|" + clientIp);
            authService.rememberAddress(limitUser, clientIp);

            TokenStore.TokenData tokenData = authService.resolveUnverifiedToken(pair.accessToken);
            if (tokenData != null) {
                plugins.loggedIn(new LoginEvent(tokenData.userId, tokenData.username, clientIp, fingerprint));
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
            } catch (AuthService.LoginRefusedException e) {
                sendError(ctx, 403, "account_in_use", e.getMessage());
                return;
            }
            if (pair == null) {
                LOGIN_LIMIT.recordFailure("ip:" + clientIp);
                sendError(ctx, 401, "invalid_grant", "Invalid or expired refresh token.");
                return;
            }

            TokenStore.TokenData tokenData = authService.resolveUnverifiedToken(pair.accessToken);
            if (tokenData != null) {
                plugins.loggedIn(new LoginEvent(tokenData.userId, tokenData.username, clientIp, fingerprint));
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

    /** DELETE /api/v2/oauth/tokens/current */
    public void handleRevokeCurrent(@NotNull Context ctx) {
        String header = ctx.header("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            ctx.status(401).json(Map.of("error", "unauthorized"));
            return;
        }
        String token = header.substring(7).trim();
        authService.revokeAccessToken(token);
        ctx.status(204);
    }

    /** POST /oauth/revoke */
    public void handleRevoke(@NotNull Context ctx) {
        String token = ctx.formParam("token");
        if (token == null || token.isBlank()) {
            String body = ctx.body();
            if (body != null && body.trim().startsWith("{")) {
                try {
                    JsonNode json = MAPPER.readTree(body);
                    if (json.has("token")) token = json.get("token").asText();
                } catch (Exception ignored) {}
            }
        }
        if (token == null || token.isBlank()) {
            String header = ctx.header("Authorization");
            if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                token = header.substring(7).trim();
            }
        }
        if (token != null && !token.isBlank()) {
            authService.revokeToken(token);
        }
        ctx.status(200).json(Map.of());
    }
}
