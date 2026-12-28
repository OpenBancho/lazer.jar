package com.osuserverlist.lazer;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.database.BeatmapRepository;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.database.ScoreRepository;
import com.osuserverlist.lazer.database.UserRepository;
import com.osuserverlist.lazer.handlers.users.UserResponseBuilder;
import com.osuserverlist.lazer.models.BeatmapRecord;
import com.osuserverlist.lazer.models.ScoreRecord;
import com.osuserverlist.lazer.models.User;
import com.osuserverlist.lazer.online.CrossServerBridge;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class Wave1FixesTest {

    @Test
    void bonusPpAndWeightedAccuracyWork() {
        assertEquals(0.0, ScoreRepository.withBonusPp(0.0, 0), 1e-6);
        assertEquals((417.0 - 1.0 / 3.0) * (1.0 - Math.pow(0.995, 10)), ScoreRepository.withBonusPp(0.0, 10), 1e-4);
        assertEquals(ScoreRepository.withBonusPp(100.0, 1000), ScoreRepository.withBonusPp(100.0, 99999), 1e-6);

        assertEquals(0f, ScoreRepository.calculateWeightedAccuracy(Collections.emptyList()), 1e-6);
        // Mixed fraction and percentage inputs normalize properly
        float wAcc = ScoreRepository.calculateWeightedAccuracy(List.of(1.0, 90.0));
        double expected = (1.0 * 1.0 + 0.90 * 0.95) / (1.0 + 0.95);
        assertEquals(expected, wAcc, 1e-5);
    }

    @Test
    void userResponseBuilderLazerModsParseModsAndRankedCheck() {
        ScoreRecord sc = new ScoreRecord();
        sc.lazerScore = 500_000;
        sc.mods = 64;
        sc.lazerModsJson = "[{\"acronym\":\"DC\",\"settings\":{\"speed_change\":0.75}},{\"acronym\":\"DA\",\"settings\":{\"circle_size\":6.5}}]";
        List<Map<String, Object>> resolved = UserResponseBuilder.resolveScoreMods(sc);
        assertEquals(2, resolved.size());
        assertEquals("DC", resolved.get(0).get("acronym"));
        assertEquals("DA", resolved.get(1).get("acronym"));
        assertEquals(6.5, ((Map<?, ?>) resolved.get(1).get("settings")).get("circle_size"));

        // Fallback to bitmask when lazerModsJson is null
        sc.lazerModsJson = null;
        sc.lazerScore = 0;
        sc.mods = 32768 | 65536 | 131072 | 262144 | 524288 | 1048576 | 2097152 | 16777216 | 33554432 | 67108864 | 134217728 | 268435456 | 536870912 | 1073741824;
        List<String> acronyms = UserResponseBuilder.parseMods(sc.mods, true).stream()
                .map(m -> m.get("acronym").toString()).toList();
        assertTrue(acronyms.containsAll(List.of("CL", "1K", "2K", "3K", "4K", "5K", "6K", "7K", "8K", "9K", "FI", "MR", "SV2", "RD", "CO")));

        assertTrue(UserResponseBuilder.isRankedMod("DC", 0));
        assertTrue(UserResponseBuilder.isScoreRankedForPp(List.of(Map.of("acronym", "DC", "settings", Map.of("speed_change", 0.75))), 0, 0));
        assertFalse(UserResponseBuilder.isScoreRankedForPp(List.of(Map.of("acronym", "DC", "settings", Map.of("speed_change", 0.6))), 0, 0));
        assertFalse(UserResponseBuilder.isScoreRankedForPp(List.of(Map.of("acronym", "DT", "settings", Map.of("speed_change", 1.25))), 64, 0));
        assertTrue(UserResponseBuilder.isScoreRankedForPp(List.of(Map.of("acronym", "DT", "settings", Map.of("speed_change", 1.5))), 64, 0));
        assertFalse(UserResponseBuilder.isScoreRankedForPp(List.of(Map.of("acronym", "DA")), 0, 0));
    }

    @Test
    void tokenStoreRevokeAccessAndRevokeUser() {
        TokenStore store = new TokenStore();
        TokenStore.TokenPair p1 = store.issue(7, "alice", 3, "*");
        TokenStore.TokenPair p2 = store.issue(7, "alice", 3, "*");
        TokenStore.TokenPair other = store.issue(8, "bob", 3, "*");

        assertTrue(store.revokeAccessToken(p1.accessToken));
        assertNull(store.resolve(p1.accessToken));
        assertNotNull(store.resolve(p2.accessToken));

        store.revokeUser(7);
        assertNull(store.resolve(p2.accessToken));
        assertEquals(-1, store.peekRefreshUserId(p1.refreshToken));
        assertEquals(-1, store.peekRefreshUserId(p2.refreshToken));
        assertNotNull(store.resolve(other.accessToken));
    }

    @Test
    void authServiceRefreshReloadsPrivilegesAndRejectsRestricted() {
        AtomicReference<User> currentUser = new AtomicReference<>();
        UserRepository stubUsers = new UserRepository(null) {
            @Override
            public User findUserById(int id) {
                User u = currentUser.get();
                return u != null && u.id == id ? u : null;
            }
        };
        DatabaseManager stubDb = new DatabaseManager(null) {
            @Override
            public UserRepository users() {
                return stubUsers;
            }
        };
        TokenStore store = new TokenStore();
        AuthService auth = new AuthService(stubDb, store, "");

        User alice = new User();
        alice.id = 42;
        alice.name = "OldName";
        alice.privileges = 3;
        currentUser.set(alice);

        TokenStore.TokenPair initial = store.issue(42, "OldName", 3, "*");

        // Rename + grant mod bit before refresh
        User updated = new User();
        updated.id = 42;
        updated.name = "NewName";
        updated.privileges = 3 | (1 << 12);
        currentUser.set(updated);

        TokenStore.TokenPair refreshed = auth.authenticateRefresh(initial.refreshToken);
        assertNotNull(refreshed);
        TokenStore.TokenData data = auth.resolveToken(refreshed.accessToken);
        assertEquals("NewName", data.username);
        assertEquals(3 | (1 << 12), data.privileges);

        // Restrict user and confirm refresh is rejected and token is revoked
        User restricted = new User();
        restricted.id = 42;
        restricted.name = "NewName";
        restricted.privileges = 0;
        currentUser.set(restricted);

        assertNull(auth.authenticateRefresh(refreshed.refreshToken));
        assertEquals(-1, store.peekRefreshUserId(refreshed.refreshToken));
    }

    @Test
    void crossServerBridgeDispatchesAllEventsAndInvalidatesBeatmapCache() {
        List<String> invalidated = new ArrayList<>();
        BeatmapRepository stubBeatmaps = new BeatmapRepository(null) {
            @Override
            public void invalidate(String md5, int setId) {
                invalidated.add(md5 + ":" + setId);
            }
        };
        DatabaseManager stubDb = new DatabaseManager(null) {
            @Override
            public BeatmapRepository beatmaps() {
                return stubBeatmaps;
            }
        };
        TokenStore store = new TokenStore();
        TokenStore.TokenPair pair = store.issue(99, "charlie", 3, "*");

        AtomicInteger restricted = new AtomicInteger();
        AtomicInteger silencedUser = new AtomicInteger();
        AtomicLong silencedUntil = new AtomicLong();
        AtomicReference<String> alert = new AtomicReference<>();
        List<String> chats = new ArrayList<>();

        CrossServerBridge bridge = new CrossServerBridge(
                store,
                stubDb,
                restricted::set,
                (u, t) -> { silencedUser.set(u); silencedUntil.set(t); },
                alert::set,
                (ch, uid, name, msg) -> chats.add(ch + "|" + uid + "|" + name + "|" + msg)
        );

        bridge.dispatchEvent("{\"type\":\"beatmap_status\",\"md5\":\"abc123\",\"set_id\":55}");
        assertEquals(List.of("abc123:55"), invalidated);

        bridge.dispatchEvent("{\"type\":\"user_restrict\",\"user_id\":99}");
        assertEquals(99, restricted.get());
        assertNull(store.resolve(pair.accessToken));

        bridge.dispatchEvent("{\"type\":\"user_silence\",\"user_id\":77,\"until\":1700000000}");
        assertEquals(77, silencedUser.get());
        assertEquals(1700000000L, silencedUntil.get());

        bridge.dispatchEvent("{\"type\":\"server_alert\",\"message\":\"Maintenance\"}");
        assertEquals("Maintenance", alert.get());

        // Ignore echo from lazer itself
        bridge.dispatchEvent("{\"type\":\"chat_message\",\"source\":\"lazer\",\"channel\":\"#osu\",\"user_id\":1,\"username\":\"a\",\"message\":\"echo\"}");
        assertTrue(chats.isEmpty());

        // Accept messages from bancho
        bridge.dispatchEvent("{\"type\":\"chat_message\",\"source\":\"bancho\",\"channel\":\"#lobby\",\"user_id\":5,\"username\":\"dave\",\"message\":\"hi\"}");
        assertEquals(List.of("#lobby|5|dave|hi"), chats);
    }

    @Test
    void crossServerBridgeHandlesUnknownAndMalformedEventsSafely() {
        CrossServerBridge bridge = new CrossServerBridge(new TokenStore(), null, null, null, null, null);
        assertDoesNotThrow(() -> bridge.dispatchEvent(""));
        assertDoesNotThrow(() -> bridge.dispatchEvent("not json"));
        assertDoesNotThrow(() -> bridge.dispatchEvent("{\"type\":\"unknown\"}"));
    }
}
