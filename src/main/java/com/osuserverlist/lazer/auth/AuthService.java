package com.osuserverlist.lazer.auth;

import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.models.User;
import io.javalin.http.Context;
import org.bouncycastle.crypto.generators.OpenBSDBCrypt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public class AuthService {
    private static final Logger logger = LoggerFactory.getLogger(AuthService.class);

    /** Bits of Privileges, as bancho.jar defines them. */
    private static final int UNRESTRICTED = 1;
    private static final int VERIFIED = 1 << 1;
    /** Moderator, administrator or developer. */
    public static final int STAFF_MASK = (1 << 12) | (1 << 13) | (1 << 14);

    private final DatabaseManager databaseManager;
    private final TokenStore tokenStore;
    private final List<String> serviceKeys;

    /** @param serviceKeys the setting STAFF_API_KEYS, see {@link #isServiceKey} */
    public AuthService(DatabaseManager databaseManager, TokenStore tokenStore, String serviceKeys) {
        this.databaseManager = databaseManager;
        this.tokenStore = tokenStore;
        this.serviceKeys = Arrays.stream(serviceKeys.split(",")).map(String::trim).filter(k -> k.length() >= 24).toList();
    }

    /** True when the bearer token is one of the configured service keys (the website acting for a staff member). */
    public boolean isServiceKey(String token) {
        byte[] given = token.getBytes(StandardCharsets.UTF_8);
        boolean match = false;

        for (String key : serviceKeys) {
            // every key is compared, in constant time, so the answer does not depend on which one matched
            match |= MessageDigest.isEqual(given, key.getBytes(StandardCharsets.UTF_8));
        }

        return match;
    }

    /** Whether the player has logged in to lazer from this address in the last 90 days. */
    public boolean isKnownAddress(String username, String ip) {
        return tokenStore.has(addressKey(username, ip));
    }

    public void rememberAddress(String username, String ip) {
        tokenStore.keep(addressKey(username, ip), 90 * 86_400);
    }

    private static String addressKey(String username, String ip) {
        return "lazer:login-address:" + username.replace(' ', '_') + "|" + ip;
    }

    public static String bearerToken(Context ctx) {
        String header = ctx.header("Authorization");
        return header != null && header.regionMatches(true, 0, "Bearer ", 0, 7) ? header.substring(7).trim() : null;
    }

    /**
     * The player behind a request, or null. With a service key that is the player named in {@code X-Acting-User};
     * without one the header means nothing.
     */
    public User caller(Context ctx) {
        String token = bearerToken(ctx);
        if (token == null) return null;
        if (isServiceKey(token)) {
            String id = ctx.header("X-Acting-User");
            return id != null && id.matches("\\d{1,9}") ? databaseManager.users().findUserById(Integer.parseInt(id)) : null;
        }
        TokenStore.TokenData data = resolveToken(token);
        return data == null ? null : databaseManager.users().findUserById(data.userId);
    }

    /**
     * The account an address names by id or by name (with or without an @), or null. A restricted account is not public:
     * only its owner and staff find it, everybody else gets the answer for an account that does not exist.
     */
    public User publicUser(Context ctx, String key) {
        User user;
        if (key.matches("\\d+")) {
            user = key.length() > 9 ? null : databaseManager.users().findUserById(Integer.parseInt(key));
        } else {
            user = databaseManager.users().findUserByName(key.replaceFirst("^@", ""));
        }
        return user == null || !isRestricted(user) || maySeeRestricted(user, caller(ctx)) ? user : null;
    }

    public static boolean isRestricted(User user) {
        return (user.privileges & UNRESTRICTED) == 0;
    }

    static boolean maySeeRestricted(User user, User viewer) {
        return viewer != null && (viewer.id == user.id || (viewer.privileges & STAFF_MASK) != 0);
    }

    /** @return the player if they may write something in public; null (answer already sent) when not. */
    public User requireSpeaker(Context ctx) {
        User user = caller(ctx);
        if (user == null) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return null;
        }
        String problem = speakerProblem(user);
        if (problem != null) {
            ctx.status(403).json(Map.of("error", problem));
            return null;
        }
        return user;
    }

    /** Why this player may not write in public, or null when they may. */
    static String speakerProblem(User user) {
        if (isRestricted(user)) return "Your account is restricted";
        if ((user.privileges & VERIFIED) == 0) return "Log in to the game once to verify your account";
        if (user.silenceEnd > System.currentTimeMillis() / 1000) return "You are silenced";
        return null;
    }

    /** @return the staff user, or a stand-in for a service key; null (answer already sent) when not allowed. */
    public User requireStaff(Context ctx) {
        String token = bearerToken(ctx);
        if (token != null && isServiceKey(token)) {
            User service = new User();
            service.name = "service";
            service.privileges = STAFF_MASK;
            return service;
        }
        User user = caller(ctx);
        if (user == null) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return null;
        }
        if ((user.privileges & STAFF_MASK) == 0) {
            ctx.status(403).json(Map.of("error", "Staff only"));
            return null;
        }
        return user;
    }

    /** The password is right, but the player may not come in now. The message says why. */
    public static class LoginRefusedException extends RuntimeException {
        public LoginRefusedException(String message) {
            super(message);
        }
    }

    /** Same rule as on bancho.jar, see EmailVerification there. */
    static boolean awaitsEmail(User user) {
        return !user.emailVerified && (user.privileges & VERIFIED) == 0;
    }

    private void requireNotInStable(int userId, String username) {
        if (tokenStore.isBanchoOnline(userId)) {
            logger.info("Login of '{}' refused: the account is online in the stable client", username);
            throw new LoginRefusedException("This account is already online in the osu! stable client. Close it and try again.");
        }
    }

    public TokenStore.TokenPair authenticatePassword(String username, String password, String scope) {
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            return null;
        }

        User user = databaseManager.users().findUserByName(username.trim());
        if (user == null || user.passwordHash == null) {
            logger.warn("Authentication failed: user '{}' not found", username);
            return null;
        }

        String passwordMd5 = md5Hex(password);
        boolean passwordValid = checkPassword(user.passwordHash, passwordMd5);

        // Also check if password was already supplied as MD5 (osu! client legacy cases)
        if (!passwordValid && password.length() == 32 && password.matches("^[a-fA-F0-9]+$")) {
            passwordValid = checkPassword(user.passwordHash, password.toLowerCase());
        }

        if (!passwordValid) {
            logger.warn("Authentication failed: invalid password for user '{}'", username);
            return null;
        }

        if (awaitsEmail(user)) {
            throw new LoginRefusedException("Confirm your email address first: open the link we sent you. Log in on the website to get a new one.");
        }
        requireNotInStable(user.id, user.name);

        logger.info("User '{}' (id: {}) successfully authenticated", user.name, user.id);

        // Same rule as the stable client: the first successful in-game login is what verifies an account that was
        // registered on the website, so a player who only ever uses lazer is not left unverified.
        int privileges = user.privileges;
        if ((privileges & VERIFIED) == 0) {
            if (databaseManager.users().grantPrivileges(user.id, VERIFIED)) {
                logger.info("User '{}' (id: {}) verified by logging in from lazer", user.name, user.id);
            }
            privileges |= VERIFIED;
        }

        boolean awaitingCode = databaseManager.users().findTotpSecret(user.id) != null;
        return tokenStore.issue(user.id, user.name, privileges, scope, awaitingCode);
    }

    public TokenStore.TokenPair authenticateRefresh(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            return null;
        }
        String trimmed = refreshToken.trim();
        int userId = tokenStore.peekRefreshUserId(trimmed);
        if (userId <= 0) {
            return null;
        }

        User user = databaseManager.users().findUserById(userId);
        if (user == null || isRestricted(user)) {
            tokenStore.revokeRefreshToken(trimmed);
            return null;
        }

        requireNotInStable(user.id, user.name);
        return tokenStore.refresh(trimmed, user.name, user.privileges);
    }

    public boolean revokeAccessToken(String token) {
        return tokenStore.revokeAccessToken(token);
    }

    public boolean revokeToken(String token) {
        if (token == null || token.isBlank()) return false;
        boolean a = tokenStore.revokeAccessToken(token);
        boolean r = tokenStore.revokeRefreshToken(token);
        return a || r;
    }

    /** Whose token this is, or null. A login that still waits for its 2FA code does not count. */
    public TokenStore.TokenData resolveToken(String bearerToken) {
        TokenStore.TokenData data = tokenStore.resolve(bearerToken);
        return data == null || data.awaitingCode ? null : data;
    }

    /** The same, including logins without their 2FA code. Only for telling the player that one is needed, and for checking it. */
    public TokenStore.TokenData resolveUnverifiedToken(String bearerToken) {
        return tokenStore.resolve(bearerToken);
    }

    private boolean checkPassword(String storedHash, String passwordMd5) {
        try {
            return OpenBSDBCrypt.checkPassword(storedHash, passwordMd5.toCharArray());
        } catch (Exception e) {
            logger.error("Error verifying password hash: {}", e.getMessage());
            return false;
        }
    }

    private String md5Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            byte[] hashed = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hashed.length * 2);
            for (byte b : hashed) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException("MD5 not available", e);
        }
    }
}
