package com.osuserverlist.lazer.signalr;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.online.OnlineManager;
import io.javalin.websocket.WsCloseContext;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsConnectContext;
import io.javalin.websocket.WsContext;
import io.javalin.websocket.WsMessageContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class NotificationHub {
    private static final Logger logger = LoggerFactory.getLogger(NotificationHub.class);
    private static final ObjectMapper mapper = new ObjectMapper();

    private final AuthService authService;
    private final DatabaseManager databaseManager;
    private final OnlineManager onlineManager;

    private final Map<String, NotificationSession> sessions = new ConcurrentHashMap<>();
    private final Map<Integer, Set<NotificationSession>> userSessions = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "notification-hub-scheduler");
        t.setDaemon(true);
        return t;
    });

    public void shutdown() {
        scheduler.shutdownNow();
    }

    public static class NotificationSession {
        public final WsContext ws;
        public final int userId;
        public volatile boolean listeningChat = true;

        public NotificationSession(WsContext ws, int userId) {
            this.ws = ws;
            this.userId = userId;
        }

        public synchronized void sendText(String text) {
            ws.send(text);
        }
    }

    public NotificationHub(AuthService authService, DatabaseManager databaseManager, OnlineManager onlineManager) {
        this.authService = authService;
        this.databaseManager = databaseManager;
        this.onlineManager = onlineManager;

        // Periodic keepalive ping to notification websocket clients
        this.scheduler.scheduleAtFixedRate(this::broadcastPing, 10, 10, TimeUnit.SECONDS);
    }

    public void configureWs(WsConfig ws) {
        ws.onConnect(this::onConnect);
        ws.onMessage(this::onTextMessage);
        ws.onClose(this::onClose);
        ws.onError(ctx -> logger.debug("NotificationHub WebSocket error: {}", ctx.error() != null ? ctx.error().getMessage() : "unknown"));
    }

    private void onConnect(WsConnectContext ctx) {
        int userId = resolveUserId(ctx);
        if (userId <= 0) {
            ctx.closeSession(4401, "Unauthorized");
            return;
        }
        NotificationSession session = new NotificationSession(ctx, userId);
        sessions.put(ctx.sessionId(), session);

        if (userId > 0) {
            userSessions.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet()).add(session);
            onlineManager.markUserActive(userId);
            logger.info("User {} connected to NotificationHub [{}]", userId, ctx.sessionId());
        }
    }

    private void onClose(WsCloseContext ctx) {
        NotificationSession session = sessions.remove(ctx.sessionId());
        if (session != null && session.userId > 0) {
            Set<NotificationSession> set = userSessions.get(session.userId);
            if (set != null) {
                set.remove(session);
                if (set.isEmpty()) {
                    userSessions.remove(session.userId);
                }
            }
            logger.info("User {} disconnected from NotificationHub [{}]", session.userId, ctx.sessionId());
        }
    }

    private void onTextMessage(WsMessageContext ctx) {
        NotificationSession session = sessions.get(ctx.sessionId());
        if (session == null) return;

        String msg = ctx.message();
        if (msg == null || msg.isBlank()) return;

        try {
            JsonNode node = mapper.readTree(msg);
            if (node != null && node.has("event")) {
                String event = node.get("event").asText();
                if ("chat.start".equalsIgnoreCase(event)) {
                    session.listeningChat = true;
                    // Send default #osu channel join event
                    Map<String, Object> defaultChannel = new LinkedHashMap<>();
                    defaultChannel.put("channel_id", 1);
                    defaultChannel.put("name", "#osu");
                    defaultChannel.put("description", "General chat");
                    defaultChannel.put("type", "PUBLIC");
                    defaultChannel.put("moderated", false);
                    defaultChannel.put("joined", true);

                    sendEvent(session, "chat.channel.join", defaultChannel);
                    logger.info("User {} started listening to chat notifications", session.userId);
                } else if ("chat.end".equalsIgnoreCase(event)) {
                    session.listeningChat = false;
                }
            }
        } catch (Exception e) {
            logger.debug("Failed to parse notification client message: {}", e.getMessage());
        }
    }

    public void broadcastChatMessage(Map<String, Object> messageMap, java.util.function.IntPredicate canReceive) {
        if (messageMap == null) return;
        int senderId = messageMap.get("sender_id") instanceof Number n ? n.intValue() : -1;
        List<Object> users = new ArrayList<>();
        if (messageMap.containsKey("sender") && messageMap.get("sender") != null) {
            users.add(messageMap.get("sender"));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("messages", List.of(messageMap));
        data.put("users", users);

        Set<WsContext> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (NotificationSession s : sessions.values()) {
            if (!s.listeningChat || s.userId <= 0 || s.ws == null) continue;
            if (!canReceive.test(s.userId)) continue;
            if (senderId > 0 && senderId != s.userId && databaseManager != null) {
                try {
                    if (databaseManager.users().findBlockedUserIds(s.userId).contains(senderId)) continue;
                } catch (Exception ignored) {}
            }
            if (seen.add(s.ws)) {
                sendEvent(s, "chat.message.new", data);
            }
        }
    }

    public void sendSilence(int userId, long untilEpochSec) {
        if (userId <= 0) return;
        Set<NotificationSession> set = userSessions.get(userId);
        if (set == null) return;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("user_id", userId);
        data.put("until", untilEpochSec);
        for (NotificationSession s : set) {
            sendEvent(s, "chat.silence", data);
        }
    }

    public void broadcastAnnouncement(String message) {
        if (message == null || message.isBlank()) return;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("message", message);
        Set<WsContext> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (NotificationSession s : sessions.values()) {
            if (s.ws != null && seen.add(s.ws)) {
                sendEvent(s, "server.alert", data);
            }
        }
    }

    public void sendNotification(int userId, Map<String, Object> notification) {
        if (userId <= 0 || notification == null) return;
        Set<NotificationSession> set = userSessions.get(userId);
        if (set == null) return;
        for (NotificationSession s : set) {
            sendEvent(s, "notification.new", notification);
        }
    }

    public Set<Integer> getConnectedUserIds() {
        return new HashSet<>(userSessions.keySet());
    }

    public void disconnectUser(int userId, boolean sendLogout) {
        Set<NotificationSession> set = userSessions.remove(userId);
        if (set == null) return;
        for (NotificationSession s : set) {
            if (sendLogout) {
                sendEvent(s, "logout", Collections.emptyMap());
            }
            sessions.remove(s.ws.sessionId());
            try {
                s.ws.closeSession(4401, "Account restricted");
            } catch (Exception ignored) {}
        }
    }

    public void notifyChannelJoin(int userId, Map<String, Object> channelMap) {
        if (userId <= 0 || channelMap == null) return;
        Set<NotificationSession> set = userSessions.get(userId);
        if (set != null) {
            for (NotificationSession s : set) {
                sendEvent(s, "chat.channel.join", channelMap);
            }
        }
    }

    public void notifyChannelPart(int userId, Map<String, Object> channelMap) {
        if (userId <= 0 || channelMap == null) return;
        Set<NotificationSession> set = userSessions.get(userId);
        if (set != null) {
            for (NotificationSession s : set) {
                sendEvent(s, "chat.channel.part", channelMap);
            }
        }
    }

    private void sendEvent(NotificationSession session, String event, Object data) {
        try {
            Map<String, Object> packet = new LinkedHashMap<>();
            packet.put("event", event);
            packet.put("data", data);
            String json = mapper.writeValueAsString(packet);
            session.sendText(json);
        } catch (Exception e) {
            logger.debug("Failed to send notification event {}: {}", event, e.getMessage());
            sessions.remove(session.ws.sessionId());
            Set<NotificationSession> userSet = userSessions.get(session.userId);
            if (userSet != null) {
                userSet.remove(session);
                if (userSet.isEmpty()) userSessions.remove(session.userId, userSet);
            }
        }
    }

    private void broadcastPing() {
        for (NotificationSession s : sessions.values()) {
            try {
                s.sendText("{\"event\":\"ping\"}");
            } catch (Exception ignored) {}
        }
    }

    private int resolveUserId(WsContext ctx) {
        String token = ctx.queryParam("access_token");
        if (token == null || token.isBlank()) {
            token = ctx.queryParam("token");
        }
        if (token == null || token.isBlank()) {
            String authHeader = ctx.header("Authorization");
            if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
                token = authHeader.substring(7).trim();
            }
        }
        if (token != null && !token.isBlank()) {
            TokenStore.TokenData data = authService.resolveToken(token);
            if (data != null) {
                return data.userId;
            }
        }
        return -1;
    }
}
