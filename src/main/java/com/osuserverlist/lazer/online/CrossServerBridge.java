package com.osuserverlist.lazer.online;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.database.DatabaseManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPubSub;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Bidirectional Redis Pub/Sub bridge on channel {@code bjar:events} connecting
 * bancho.jar and lazer.jar (beatmap status invalidation, restrictions, silences,
 * server alerts, and public chat).
 */
public class CrossServerBridge {
    public static final String CHANNEL = "bjar:events";
    public static final String SOURCE = "lazer";

    private static final Logger logger = LoggerFactory.getLogger(CrossServerBridge.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    @FunctionalInterface
    public interface ChatMessageListener {
        void onChatMessage(String channel, int userId, String username, String message);
    }

    @FunctionalInterface
    public interface PrivateMessageListener {
        void onPrivateMessage(int userId, String username, int targetId, String message, boolean isMail);
    }

    private volatile PrivateMessageListener onPrivateMessage;

    public void setPrivateMessageListener(PrivateMessageListener listener) {
        this.onPrivateMessage = listener;
    }

    private final TokenStore tokenStore;
    private final DatabaseManager db;
    private final IntConsumer onUserRestrict;
    private final BiConsumer<Integer, Long> onUserSilence;
    private final Consumer<String> onServerAlert;
    private final ChatMessageListener onChatMessage;

    private volatile boolean running = false;
    private volatile JedisPubSub activeSub;
    private Thread thread;

    public CrossServerBridge(
            TokenStore tokenStore,
            DatabaseManager db,
            IntConsumer onUserRestrict,
            BiConsumer<Integer, Long> onUserSilence,
            Consumer<String> onServerAlert,
            ChatMessageListener onChatMessage
    ) {
        this.tokenStore = tokenStore;
        this.db = db;
        this.onUserRestrict = onUserRestrict;
        this.onUserSilence = onUserSilence;
        this.onServerAlert = onServerAlert;
        this.onChatMessage = onChatMessage;
    }

    public void start() {
        if (running) return;
        JedisPool pool = tokenStore != null ? tokenStore.getJedisPool() : null;
        if (pool == null) {
            logger.info("CrossServerBridge disabled (Redis unavailable)");
            return;
        }
        running = true;
        thread = Thread.ofPlatform().name("cross-server-bridge").daemon(true).start(() -> runLoop(pool));
    }

    private void runLoop(JedisPool pool) {
        while (running) {
            JedisPubSub sub = new JedisPubSub() {
                @Override
                public void onMessage(String channel, String message) {
                    dispatchEvent(message);
                }
            };
            this.activeSub = sub;
            try (Jedis jedis = pool.getResource()) {
                logger.info("CrossServerBridge subscribed to Redis channel '{}'", CHANNEL);
                jedis.subscribe(sub, CHANNEL);
            } catch (Exception e) {
                if (running) {
                    logger.warn("CrossServerBridge disconnected from Redis: {}", e.getMessage());
                    try { Thread.sleep(2000); } catch (InterruptedException ignored) { break; }
                }
            } finally {
                this.activeSub = null;
            }
        }
    }

    public void shutdown() {
        running = false;
        JedisPubSub sub = this.activeSub;
        if (sub != null) {
            try { sub.unsubscribe(); } catch (Exception ignored) {}
        }
        if (thread != null) {
            thread.interrupt();
        }
    }

    /** Handles a single JSON event payload from {@code bjar:events}. */
    public void dispatchEvent(String json) {
        if (json == null || json.isBlank()) return;
        try {
            JsonNode node = JSON.readTree(json);
            if (node == null || !node.has("type")) return;
            String type = node.get("type").asText("");
            switch (type) {
                case "beatmap_status" -> {
                    String md5 = node.path("md5").asText("");
                    int setId = node.path("set_id").asInt(0);
                    if (db != null) {
                        db.beatmaps().invalidate(md5, setId);
                        // The set may have a new version on osu!: its PP must not come from the old files.
                        com.osuserverlist.lazer.calculators.PerformanceCalculator.forgetFiles(db.beatmaps().findOfficialIds(setId));
                    }
                }
                case "pp_system" -> com.osuserverlist.lazer.calculators.PerformanceCalculator.use(
                        com.osuserverlist.lazer.calculators.PpSystem.byId(node.path("system").asText("")));
                case "user_restrict" -> {
                    int userId = node.path("user_id").asInt(0);
                    if (userId > 0) {
                        if (tokenStore != null) tokenStore.revokeUser(userId);
                        if (onUserRestrict != null) onUserRestrict.accept(userId);
                    }
                }
                case "user_silence" -> {
                    int userId = node.path("user_id").asInt(0);
                    long until = node.path("until").asLong(0L);
                    if (userId > 0 && onUserSilence != null) {
                        onUserSilence.accept(userId, until);
                    }
                }
                case "server_alert" -> {
                    String message = node.path("message").asText("");
                    if (!message.isBlank() && onServerAlert != null) {
                        onServerAlert.accept(message);
                    }
                }
                case "chat_message" -> {
                    String source = node.path("source").asText("");
                    if (SOURCE.equalsIgnoreCase(source)) return;
                    String channel = node.path("channel").asText("#osu");
                    int userId = node.path("user_id").asInt(0);
                    String username = node.path("username").asText("");
                    String message = node.path("message").asText("");
                    if (!message.isBlank() && onChatMessage != null) {
                        onChatMessage.onChatMessage(channel, userId, username, message);
                    }
                }
                case "private_message" -> {
                    if (SOURCE.equalsIgnoreCase(node.path("source").asText("")) || onPrivateMessage == null) return;
                    onPrivateMessage.onPrivateMessage(node.path("user_id").asInt(0), node.path("username").asText(""),
                            node.path("target_id").asInt(0), node.path("message").asText(""), node.path("mail").asBoolean(false));
                }
                default -> logger.debug("Ignoring unknown bjar:events type '{}'", type);
            }
        } catch (Exception e) {
            logger.debug("Failed to dispatch bjar:events payload: {}", e.getMessage());
        }
    }

    /** Tells the staff who are online in the stable client. */
    public void publishReport(String reporter, String target, String reason) {
        publish(Map.of("type", "report", "source", SOURCE, "reporter", reporter, "target", target, "reason", reason));
    }

    public void publishChatMessage(String channel, int userId, String username, String message) {
        if (message == null || message.isBlank()) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "chat_message");
        payload.put("source", SOURCE);
        payload.put("channel", channel != null && !channel.isBlank() ? channel : "#osu");
        payload.put("user_id", userId);
        payload.put("username", username != null ? username : "");
        payload.put("message", message);
        publish(payload);
    }

    public void publishPrivateMessage(int userId, String username, int targetId, String message) {
        publish(Map.of("type", "private_message", "source", SOURCE, "user_id", userId, "username", username,
                "target_id", targetId, "message", message));
    }

    /** bancho.jar knows which country an address belongs to and fills in the one of the player. */
    public void publishLocation(int userId, String ip) {
        publish(Map.of("type", "player_location", "source", SOURCE, "user_id", userId, "ip", ip));
    }

    private void publish(Map<String, Object> payload) {
        JedisPool pool = tokenStore != null ? tokenStore.getJedisPool() : null;
        if (pool == null) return;
        try (Jedis jedis = pool.getResource()) {
            jedis.publish(CHANNEL, JSON.writeValueAsString(payload));
        } catch (Exception e) {
            logger.debug("Failed to publish {} to {}: {}", payload.get("type"), CHANNEL, e.getMessage());
        }
    }
}
