package com.osuserverlist.lazer;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.calculators.AchievementEvaluator;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.database.UserRepository;
import com.osuserverlist.lazer.models.ScoreRecord;
import com.osuserverlist.lazer.models.User;
import io.javalin.http.Context;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class Wave1FinishUpTest {

    @Test
    void achievementEvaluatorMatchesSeededConditions() {
        ScoreRecord sc = new ScoreRecord();
        sc.mods = 0;
        sc.acc = 0.98f;
        sc.maxCombo = 600;
        sc.perfect = true;
        sc.grade = "S";
        sc.nmiss = 0;

        // Star pass & boundaries
        String pass1 = "(score.mods & 1 == 0) and 1 <= score.sr < 2 and mode_vn == 0";
        assertTrue(AchievementEvaluator.matches(pass1, sc, 1.0, 0));
        assertTrue(AchievementEvaluator.matches(pass1, sc, 1.99, 0));
        assertFalse(AchievementEvaluator.matches(pass1, sc, 2.0, 0));
        assertFalse(AchievementEvaluator.matches(pass1, sc, 1.5, 1));
        sc.mods = 1; // NF
        assertFalse(AchievementEvaluator.matches(pass1, sc, 1.5, 0));
        sc.mods = 0;

        // FC across modes (osu, taiko, catch, mania)
        assertTrue(AchievementEvaluator.matches("score.perfect and 3 <= score.sr < 4 and mode_vn == 0", sc, 3.5, 0));
        assertTrue(AchievementEvaluator.matches("score.perfect and 4 <= score.sr < 5 and mode_vn == 1", sc, 4.2, 1));
        assertTrue(AchievementEvaluator.matches("score.perfect and 5 <= score.sr < 6 and mode_vn == 2", sc, 5.9, 2));
        assertTrue(AchievementEvaluator.matches("score.perfect and 6 <= score.sr < 7 and mode_vn == 3", sc, 6.0, 3));
        sc.perfect = false;
        assertFalse(AchievementEvaluator.matches("score.perfect and 3 <= score.sr < 4 and mode_vn == 0", sc, 3.5, 0));

        // Combo ranges
        assertTrue(AchievementEvaluator.matches("500 <= score.max_combo < 750 and mode_vn == 0", sc, 3.0, 0));
        assertFalse(AchievementEvaluator.matches("750 <= score.max_combo < 1000 and mode_vn == 0", sc, 3.0, 0));
        sc.maxCombo = 2000;
        assertTrue(AchievementEvaluator.matches("2000 <= score.max_combo and mode_vn == 0", sc, 3.0, 0));

        // Mod intros
        sc.mods = 32; // SD
        assertTrue(AchievementEvaluator.matches("score.mods == 32", sc, 2.0, 0));
        sc.mods = 8 | 64; // HD + DT
        assertFalse(AchievementEvaluator.matches("score.mods == 32", sc, 2.0, 0));
        assertTrue(AchievementEvaluator.matches("score.mods & 8", sc, 2.0, 0));
        assertTrue(AchievementEvaluator.matches("score.mods & 64", sc, 2.0, 0));
        assertFalse(AchievementEvaluator.matches("score.mods & 16384", sc, 2.0, 0));
        sc.mods = 16384; // PF
        assertTrue(AchievementEvaluator.matches("score.mods & 16384", sc, 2.0, 0));

        // Extra grammar: or, not, !=, string grade, acc, nmiss, invalid syntax
        assertTrue(AchievementEvaluator.matches("not (score.nmiss != 0) and (score.grade == 'S' or score.grade == \"X\") and score.acc >= 0.95", sc, 2.0, 0));
        assertFalse(AchievementEvaluator.matches("score.unknown_field == 1", sc, 2.0, 0));
        assertFalse(AchievementEvaluator.matches("(score.mods & 8", sc, 2.0, 0));
        assertFalse(AchievementEvaluator.matches("", sc, 2.0, 0));
    }

    @Test
    void authServiceCallerSupportsServiceKeyWithActingUser() {
        String serviceKey = "0123456789abcdef0123456789abcdef";
        User player = new User();
        player.id = 42;
        player.name = "Alice";
        player.privileges = 3;
        User other = new User();
        other.id = 7;
        other.name = "Bob";
        other.privileges = 3;

        UserRepository stubUsers = new UserRepository(null) {
            @Override
            public User findUserById(int id) {
                if (id == 42) return player;
                if (id == 7) return other;
                return null;
            }
        };
        DatabaseManager stubDb = new DatabaseManager(null) {
            @Override
            public UserRepository users() {
                return stubUsers;
            }
        };
        TokenStore tokens = new TokenStore();
        AuthService auth = new AuthService(stubDb, tokens, serviceKey);

        // Service key + valid X-Acting-User resolves to that player
        User acted = auth.caller(mockCtx(Map.of(
                "Authorization", "Bearer " + serviceKey,
                "X-Acting-User", "42"
        )));
        assertNotNull(acted);
        assertEquals(42, acted.id);

        // Service key + missing/invalid X-Acting-User returns null
        assertNull(auth.caller(mockCtx(Map.of("Authorization", "Bearer " + serviceKey))));
        assertNull(auth.caller(mockCtx(Map.of(
                "Authorization", "Bearer " + serviceKey,
                "X-Acting-User", "abc"
        ))));

        // Without service key, X-Acting-User is ignored
        assertNull(auth.caller(mockCtx(Map.of(
                "Authorization", "Bearer not-a-service-key",
                "X-Acting-User", "42"
        ))));

        // Regular Bearer token resolves token owner and ignores X-Acting-User
        TokenStore.TokenPair pair = tokens.issue(7, "Bob", 3, "*");
        User bearerCaller = auth.caller(mockCtx(Map.of(
                "Authorization", "Bearer " + pair.accessToken,
                "X-Acting-User", "42"
        )));
        assertNotNull(bearerCaller);
        assertEquals(7, bearerCaller.id);
    }

    private static Context mockCtx(Map<String, String> headers) {
        return (Context) Proxy.newProxyInstance(
                Context.class.getClassLoader(),
                new Class<?>[] { Context.class },
                (proxy, method, args) -> {
                    if ("header".equals(method.getName()) && args != null && args.length == 1 && args[0] instanceof String name) {
                        for (var e : headers.entrySet()) {
                            if (e.getKey().equalsIgnoreCase(name)) return e.getValue();
                        }
                        return null;
                    }
                    return null;
                }
        );
    }
}
