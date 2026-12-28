package com.osuserverlist.lazer.handlers.chat;

import com.osuserverlist.lazer.handlers.system.ReportHandler;
import com.osuserverlist.lazer.handlers.users.UserResponseBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.RateLimiter;
import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.models.User;
import com.osuserverlist.lazer.multiplayer.MultiplayerManager;
import com.osuserverlist.lazer.online.OnlineManager;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class ChatHandler implements Handler {
    private static final Logger logger = LoggerFactory.getLogger(ChatHandler.class);
    private static final DateTimeFormatter ISO_FORMATTER = DateTimeFormatter.ISO_INSTANT;
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final int MAX_MESSAGE_LENGTH = 1000;
    private static final int MAX_HISTORY_PER_CHANNEL = 500;

    private final AuthService authService;
    private final DatabaseManager databaseManager;
    private final OnlineManager onlineManager;
    private final ServerConfig config;
    private final com.osuserverlist.lazer.signalr.NotificationHub notificationHub;

    private final AtomicLong nextMessageId = new AtomicLong(System.currentTimeMillis());
    private final AtomicInteger nextPmChannelId = new AtomicInteger(100_000);
    private final Map<Integer, List<Map<String, Object>>> channelMessages = new ConcurrentHashMap<>();
    private final List<Map<String, Object>> allMessages = new CopyOnWriteArrayList<>();
    private final Map<Integer, Set<Integer>> userJoinedChannels = new ConcurrentHashMap<>();
    private final Map<String, Integer> pmChannelsByPair = new ConcurrentHashMap<>();
    private final Map<Integer, int[]> pmPairsByChannel = new ConcurrentHashMap<>();
    private volatile MultiplayerManager multiplayerManager;
    private volatile ChatBridgePublisher bridgePublisher;
    private volatile PrivateBridgePublisher privatePublisher;
    private final PublicChannels publicChannels;
    private volatile NotificationsHandler notifications;
    /** Per player: up to which message they have read a channel. */
    private final Map<Integer, Map<Integer, Long>> readMarks = new ConcurrentHashMap<>();

    @FunctionalInterface
    public interface ChatBridgePublisher {
        void publish(String channelName, int userId, String username, String message);
    }

    @FunctionalInterface
    public interface PrivateBridgePublisher {
        void publish(int userId, String username, int targetId, String message);
    }

    public ChatHandler(AuthService authService, DatabaseManager databaseManager, OnlineManager onlineManager, ServerConfig config,
                       com.osuserverlist.lazer.signalr.NotificationHub notificationHub) {
        this.authService = authService;
        this.databaseManager = databaseManager;
        this.onlineManager = onlineManager;
        this.config = config;
        this.notificationHub = notificationHub;
        this.publicChannels = new PublicChannels(databaseManager);
    }

    public void setMultiplayerManager(MultiplayerManager manager) {
        this.multiplayerManager = manager;
    }

    public void setNotificationsHandler(NotificationsHandler notifications) {
        this.notifications = notifications;
    }

    public void setBridgePublisher(ChatBridgePublisher publisher, PrivateBridgePublisher privatePublisher) {
        this.bridgePublisher = publisher;
        this.privatePublisher = privatePublisher;
    }

    @Override
    public void handle(@NotNull Context ctx) throws Exception {
        String path = ctx.path();

        if (path.endsWith("/ack")) {
            handleAck(ctx);
            return;
        }

        if (path.endsWith("/channels") || path.endsWith("/channels/")) {
            handleGetChannels(ctx);
            return;
        }

        if (path.endsWith("/updates")) {
            handleGetUpdates(ctx);
            return;
        }

        ctx.status(200).json(Collections.emptyMap());
    }

    public void handleAck(@NotNull Context ctx) {
        ctx.status(200).json(Map.of("silences", buildSilencesForUser(resolveUserId(ctx))));
    }

    private List<Map<String, Object>> buildSilencesForUser(int userId) {
        if (userId <= 0) return Collections.emptyList();
        User u = databaseManager.users().findUserById(userId);
        if (u != null && u.silenceEnd > System.currentTimeMillis() / 1000) {
            Map<String, Object> silence = new LinkedHashMap<>();
            silence.put("id", u.id);
            silence.put("user_id", u.id);
            return List.of(silence);
        }
        return Collections.emptyList();
    }

    public void handleGetChannels(@NotNull Context ctx) {
        int userId = resolveUserId(ctx);
        List<Map<String, Object>> list = new ArrayList<>();
        Set<Integer> joined = joinedChannels(userId);
        int privileges = privilegesOf(userId);
        for (PublicChannels.Channel channel : publicChannels.all()) {
            if (channel.mayRead(privileges)) list.add(describe(channel.id(), userId, joined.contains(channel.id())));
        }
        for (int id : joined) {
            if (publicChannels.byId(id) == null) list.add(describe(id, userId, true));
        }

        ctx.status(200).json(list);
    }

    public void handleGetChannel(@NotNull Context ctx) {
        int channelId = parseChannelId(ctx.pathParam("channel_id"));
        int userId = resolveUserId(ctx);
        if (!canAccessChannel(userId, channelId)) {
            ctx.status(403).json(Map.of("error", "You cannot access this channel"));
            return;
        }
        Map<String, Object> channel = describe(channelId, userId, joinedChannels(userId).contains(channelId));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("channel", channel);
        resp.put("users", Collections.emptyList());

        ctx.status(200).json(resp);
    }

    public void handleGetChannelMessages(@NotNull Context ctx) {
        int channelId = parseChannelId(ctx.pathParam("channel_id"));
        long since = 0;
        String sinceParam = ctx.queryParam("since");
        if (sinceParam != null) {
            try { since = Long.parseLong(sinceParam); } catch (NumberFormatException ignored) {}
        }
        int limit = 50;
        String limitParam = ctx.queryParam("limit");
        if (limitParam != null) {
            try { limit = Math.min(Math.max(Integer.parseInt(limitParam), 1), 100); } catch (NumberFormatException ignored) {}
        }

        int userId = resolveUserId(ctx);
        if (!canAccessChannel(userId, channelId)) {
            ctx.status(200).json(Collections.emptyList());
            return;
        }

        Set<Integer> blocked = userId > 0 ? new HashSet<>(databaseManager.users().findBlockedUserIds(userId)) : Collections.emptySet();
        List<Map<String, Object>> msgs = channelMessages.getOrDefault(channelId, Collections.emptyList());
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> m : msgs) {
            long mId = (m.get("message_id") instanceof Number n) ? n.longValue() : 0;
            if (since > 0 && mId <= since) continue;
            int senderId = (m.get("sender_id") instanceof Number n) ? n.intValue() : -1;
            if (senderId > 0 && blocked.contains(senderId)) continue;
            result.add(m);
        }
        // A channel that is opened shows what was written last, somebody who missed something gets what came next.
        if (result.size() > limit) {
            result = new ArrayList<>(since > 0 ? result.subList(0, limit) : result.subList(result.size() - limit, result.size()));
        }

        ctx.status(200).json(result);
    }

    public void handlePostChannelMessage(@NotNull Context ctx) {
        int channelId = parseChannelId(ctx.pathParam("channel_id"));
        int userId = resolveUserId(ctx);

        User user = (userId > 0) ? databaseManager.users().findUserById(userId) : null;
        if (user == null) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }

        String content = ctx.formParam("message");
        String uuid = ctx.formParam("uuid");
        String isActionStr = ctx.formParam("is_action");
        boolean isAction = Boolean.parseBoolean(isActionStr);

        if (content == null || content.isBlank()) {
            try {
                JsonNode body = mapper.readTree(ctx.body());
                if (body != null) {
                    if (body.has("message")) content = body.get("message").asText();
                    if (body.has("content")) content = body.get("content").asText();
                    if (body.has("uuid")) uuid = body.get("uuid").asText();
                    if (body.has("is_action")) isAction = body.get("is_action").asBoolean();
                }
            } catch (Exception ignored) {}
        }

        if (content == null) content = "";
        content = content.strip();
        if (content.isEmpty()) {
            ctx.status(422).json(Map.of("error", "Empty message"));
            return;
        }
        if (content.length() > MAX_MESSAGE_LENGTH) {
            content = content.substring(0, MAX_MESSAGE_LENGTH);
        }
        if (uuid == null || uuid.isBlank()) uuid = UUID.randomUUID().toString();
        if (uuid.length() > 64) uuid = uuid.substring(0, 64);

        // Restricted or silenced accounts cannot talk.
        if ((user.privileges & 1) == 0 || user.silenceEnd > System.currentTimeMillis() / 1000) {
            ctx.status(403).json(Map.of("error", "You cannot send messages right now"));
            return;
        }
        if (isSpam(messages, user)) {
            ctx.status(429).json(Map.of("error", "You are writing too fast. Wait a few seconds."));
            return;
        }

        // Only public channels, or channels the user is a member of.
        if (!canAccessChannel(user.id, channelId)) {
            ctx.status(403).json(Map.of("error", "You are not in this channel"));
            return;
        }

        PublicChannels.Channel publicChannel = publicChannels.byId(channelId);
        if (publicChannel != null && !publicChannel.mayWrite(user.privileges)) {
            ctx.status(403).json(Map.of("error", "You cannot write in this channel"));
            return;
        }

        int[] pmPair = pmPairsByChannel.get(channelId);
        if (pmPair != null) {
            int otherId = pmPair[0] == user.id ? pmPair[1] : pmPair[0];
            User other = databaseManager.users().findUserById(otherId);
            if (other == null || isBlockedEitherWay(user.id, otherId) || !acceptsMessages(other, user)) {
                ctx.status(403).json(Map.of("error", "Cannot send message to this user"));
                return;
            }
        }

        // Whoever closed the talk gets it back.
        if (pmPair != null) getOrCreatePmChannel(pmPair[0], pmPair[1]);
        Map<String, Object> message = storeAndBroadcastMessage(channelId, user, content, isAction, uuid, true);

        logger.info("Chat message [{}] sent by user {} ({}) in channel {}: {}",
                message.get("message_id"), user.id, user.name, channelId, content);

        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(message);
    }

    /** POST /api/v2/chat/new -- sends a direct message, respecting blocks and silences. */
    public void handleNewPrivateMessage(@NotNull Context ctx) {
        int userId = resolveUserId(ctx);
        User user = (userId > 0) ? databaseManager.users().findUserById(userId) : null;
        if (user == null) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }
        if ((user.privileges & 1) == 0 || user.silenceEnd > System.currentTimeMillis() / 1000) {
            ctx.status(403).json(Map.of("error", "You cannot send messages right now"));
            return;
        }
        if (isSpam(messages, user)) {
            ctx.status(429).json(Map.of("error", "You are writing too fast. Wait a few seconds."));
            return;
        }

        int targetId = -1;
        String content = ctx.formParam("message");
        String uuid = ctx.formParam("uuid");
        boolean isAction = Boolean.parseBoolean(ctx.formParam("is_action"));
        String targetParam = ctx.formParam("target_id");
        if (targetParam != null) {
            try { targetId = Integer.parseInt(targetParam.trim()); } catch (NumberFormatException ignored) {}
        }

        if (targetId <= 0 || content == null || content.isBlank()) {
            try {
                JsonNode body = mapper.readTree(ctx.body());
                if (body != null) {
                    if (targetId <= 0 && body.has("target_id")) targetId = body.get("target_id").asInt(-1);
                    if ((content == null || content.isBlank()) && body.has("message")) content = body.get("message").asText();
                    if ((content == null || content.isBlank()) && body.has("content")) content = body.get("content").asText();
                    if (uuid == null && body.has("uuid")) uuid = body.get("uuid").asText();
                    if (body.has("is_action")) isAction = body.get("is_action").asBoolean();
                }
            } catch (Exception ignored) {}
        }

        content = content == null ? "" : content.strip();
        if (targetId <= 0 || targetId == user.id || content.isEmpty()) {
            ctx.status(422).json(Map.of("error", "Invalid target_id or empty message"));
            return;
        }
        if (content.length() > MAX_MESSAGE_LENGTH) content = content.substring(0, MAX_MESSAGE_LENGTH);
        if (uuid == null || uuid.isBlank()) uuid = UUID.randomUUID().toString();
        if (uuid.length() > 64) uuid = uuid.substring(0, 64);

        User target = databaseManager.users().findUserById(targetId);
        if (target == null || AuthService.isRestricted(target)) {
            ctx.status(404).json(Map.of("error", "Target user not found"));
            return;
        }
        if (isBlockedEitherWay(user.id, targetId) || !acceptsMessages(target, user)) {
            ctx.status(403).json(Map.of("error", "Cannot send message to this user"));
            return;
        }

        int channelId = getOrCreatePmChannel(user.id, targetId);
        Map<String, Object> message = storeAndBroadcastMessage(channelId, user, content, isAction, uuid, true);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("new_channel_id", channelId);
        resp.put("channel", describe(channelId, user.id, true));
        resp.put("message", message);
        ctx.status(200).json(resp);
    }

    /** POST /api/v2/chat/channels -- creates/opens a PM channel. */
    public void handleCreateChannel(@NotNull Context ctx) {
        int userId = resolveUserId(ctx);
        User user = (userId > 0) ? databaseManager.users().findUserById(userId) : null;
        if (user == null) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }
        String type = ctx.formParam("type");
        String targetParam = ctx.formParam("target_id");
        int targetId = -1;
        if (targetParam != null) {
            try { targetId = Integer.parseInt(targetParam.trim()); } catch (NumberFormatException ignored) {}
        }
        try {
            JsonNode body = mapper.readTree(ctx.body());
            if (body != null) {
                if (type == null && body.has("type")) type = body.get("type").asText();
                if (targetId <= 0 && body.has("target_id")) targetId = body.get("target_id").asInt(-1);
            }
        } catch (Exception ignored) {}

        if ("PM".equalsIgnoreCase(type) || targetId > 0) {
            if (targetId <= 0 || targetId == user.id) {
                ctx.status(422).json(Map.of("error", "Invalid target_id"));
                return;
            }
            User target = databaseManager.users().findUserById(targetId);
            if (target == null || AuthService.isRestricted(target)) {
                ctx.status(404).json(Map.of("error", "User not found"));
                return;
            }
            if (isBlockedEitherWay(user.id, targetId)) {
                ctx.status(403).json(Map.of("error", "Cannot open channel with this user"));
                return;
            }
            // The other one sees the talk with the first message.
            int channelId = pmChannel(user.id, targetId);
            joinPmChannel(user.id, channelId);
            Map<String, Object> ch = describe(channelId, user.id, true);
            List<Map<String, Object>> history = channelMessages.getOrDefault(channelId, List.of());
            ch.put("recent_messages", List.copyOf(history).subList(Math.max(0, history.size() - 50), history.size()));
            ctx.status(200).json(ch);
            return;
        }
        ctx.status(422).json(Map.of("error", "Unsupported channel type"));
    }

    /** Routes a message bridged from bancho.jar into lazer without echoing back to Redis. */
    public void receiveBridgedMessage(String channelName, int userId, String username, String content) {
        if (content == null || content.isBlank()) return;
        PublicChannels.Channel channel = publicChannels.byName(channelName);
        if (channel == null) return;
        receive(channel.id(), userId, username, content);
    }

    /**
     * Somebody who plays stable wrote to a player of this server.
     *
     * @param isMail whether it was written earlier. The player may have it already, if it came from here.
     */
    public void receiveBridgedPrivateMessage(int userId, String username, int targetId, String content, boolean isMail) {
        if (content == null || content.isBlank() || userId <= 0 || targetId <= 0 || userId == targetId) return;
        int channelId = getOrCreatePmChannel(userId, targetId);
        if (isMail && channelMessages.getOrDefault(channelId, List.of()).stream()
                .anyMatch(m -> m.get("sender_id").equals(userId) && m.get("content").equals(Action.of(content).text()))) return;
        receive(channelId, userId, username, content);
    }

    private void receive(int channelId, int userId, String username, String content) {
        User u = userId > 0 ? databaseManager.users().findUserById(userId) : null;
        if (u == null) {
            u = new User();
            u.id = Math.max(userId, 0);
            u.name = username != null && !username.isBlank() ? username : "Player";
            u.country = "XX";
        }
        Action action = Action.of(content);
        storeAndBroadcastMessage(channelId, u, action.text(), action.isAction(), UUID.randomUUID().toString(), false);
    }

    /** "/me does something", which stable writes into the text and lazer next to it. */
    record Action(String text, boolean isAction) {
        private static final String START = "\u0001ACTION";

        static Action of(String content) {
            if (!content.startsWith(START)) return new Action(content.strip(), false);
            return new Action(content.substring(START.length()).replace("\u0001", "").strip(), true);
        }

        String forStable() {
            return isAction ? START + " " + text + "\u0001" : text;
        }
    }

    private Map<String, Object> storeAndBroadcastMessage(int channelId, User user, String content, boolean isAction,
                                                         String uuid, boolean publishBridge) {
        long messageId = nextMessageId.getAndIncrement();
        String timestamp = ISO_FORMATTER.format(Instant.now());

        Map<String, Object> senderObj = buildSenderObject(user);

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("message_id", messageId);
        message.put("channel_id", channelId);
        message.put("is_action", isAction);
        message.put("timestamp", timestamp);
        message.put("content", content);
        message.put("sender_id", user.id);
        message.put("uuid", uuid);
        message.put("sender", senderObj);

        List<Map<String, Object>> history = channelMessages.computeIfAbsent(channelId, k -> new CopyOnWriteArrayList<>());
        history.add(message);
        while (history.size() > MAX_HISTORY_PER_CHANNEL) {
            history.remove(0);
        }
        allMessages.add(message);
        if (allMessages.size() > 5000) {
            allMessages.remove(0);
        }

        markRead(user.id, channelId, messageId);

        if (notificationHub != null) {
            notificationHub.broadcastChatMessage(message, uid -> canAccessChannel(uid, channelId));
        }
        int[] pair = pmPairsByChannel.get(channelId);
        NotificationsHandler bell = this.notifications;
        if (pair != null && bell != null) {
            int reader = pair[0] == user.id ? pair[1] : pair[0];
            if (!isBlockedEitherWay(user.id, reader)) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("channel_id", channelId);
                details.put("user_id", user.id);
                details.put("username", user.name);
                details.put("title", content.length() > 100 ? content.substring(0, 100) + "…" : content);
                details.put("type", "pm");
                details.put("cover_url", UserResponseBuilder.getAvatarUrl(user.id, config));
                bell.pushPrivateMessage(reader, details);
            }
        }
        if (publishBridge) publish(channelId, user, new Action(content, isAction).forStable());
        return message;
    }

    private void publish(int channelId, User user, String content) {
        PublicChannels.Channel channel = publicChannels.byId(channelId);
        int[] pair = pmPairsByChannel.get(channelId);
        if (channel != null && bridgePublisher != null) {
            bridgePublisher.publish(channel.name(), user.id, user.name, content);
        } else if (pair != null && privatePublisher != null) {
            privatePublisher.publish(user.id, user.name, pair[0] == user.id ? pair[1] : pair[0], content);
        }
    }

    public void handleGetUpdates(@NotNull Context ctx) {
        int userId = resolveUserId(ctx);
        long since = 0;
        String sinceParam = ctx.queryParam("since");
        if (sinceParam != null) {
            try { since = Long.parseLong(sinceParam); } catch (NumberFormatException ignored) {}
        }

        List<Map<String, Object>> newMsgs = new ArrayList<>();
        Set<Integer> joined = joinedChannels(userId);
        Set<Integer> blocked = userId > 0 ? new HashSet<>(databaseManager.users().findBlockedUserIds(userId)) : Collections.emptySet();

        for (Map<String, Object> msg : allMessages) {
            long mId = (msg.get("message_id") instanceof Number n) ? n.longValue() : 0;
            if (mId > since) {
                int chId = (msg.get("channel_id") instanceof Number n) ? n.intValue() : 0;
                int senderId = (msg.get("sender_id") instanceof Number n) ? n.intValue() : -1;
                if (senderId > 0 && blocked.contains(senderId)) continue;
                if (joined.contains(chId)) {
                    newMsgs.add(msg);
                }
            }
        }

        List<Map<String, Object>> presence = new ArrayList<>();
        for (int id : joined) presence.add(describe(id, userId, true));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("messages", newMsgs);
        resp.put("presence", presence);
        resp.put("silences", buildSilencesForUser(userId));

        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(resp);
    }

    public void handleJoinChannel(@NotNull Context ctx) {
        int channelId = parseChannelId(ctx.pathParam("channel_id"));
        int userId = resolveUserId(ctx);
        if (userId <= 0) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }
        PublicChannels.Channel publicChannel = publicChannels.byId(channelId);
        if (publicChannel != null ? !publicChannel.mayRead(privilegesOf(userId)) : !isRoomChannel(channelId)) {
            ctx.status(403).json(Map.of("error", "This channel cannot be joined"));
            return;
        }
        if (isRoomChannel(channelId) && !canJoinRoomChannel(userId, channelId, ctx.queryParam("password"))) {
            ctx.status(403).json(Map.of("error", "Join the room first"));
            return;
        }
        userJoinedChannels.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet()).add(channelId);
        Map<String, Object> ch = describe(channelId, userId, true);
        if (notificationHub != null && userId > 0) {
            notificationHub.notifyChannelJoin(userId, ch);
        }
        ctx.status(200).json(ch);
    }

    public void handleLeaveChannel(@NotNull Context ctx) {
        int channelId = parseChannelId(ctx.pathParam("channel_id"));
        int userId = resolveUserId(ctx);
        if (userId > 0) {
            Set<Integer> set = userJoinedChannels.get(userId);
            if (set != null) set.remove(channelId);
        }
        Map<String, Object> ch = describe(channelId, userId, false);
        if (notificationHub != null && userId > 0) {
            notificationHub.notifyChannelPart(userId, ch);
        }
        ctx.status(200).json(Map.of("success", true));
    }

    private void markRead(int userId, int channelId, long messageId) {
        if (userId > 0) readMarks.computeIfAbsent(userId, k -> new ConcurrentHashMap<>()).merge(channelId, messageId, Math::max);
    }

    public void handleMarkAsRead(@NotNull Context ctx) {
        int userId = resolveUserId(ctx);
        int channelId = parseChannelId(ctx.pathParam("channel_id"));
        String message = ctx.pathParam("message_id");
        if (userId > 0 && message.matches("\\d{1,18}") && canAccessChannel(userId, channelId)) {
            markRead(userId, channelId, Long.parseLong(message));
            NotificationsHandler bell = this.notifications;
            if (bell != null && pmPairsByChannel.containsKey(channelId)) bell.markPrivateMessageRead(userId, channelId);
        }
        ctx.status(200).json(Map.of("success", true));
    }

    /** The channels the player has open: those everybody is in, and what they joined. */
    private Set<Integer> joinedChannels(int userId) {
        Set<Integer> joined = new LinkedHashSet<>();
        int privileges = privilegesOf(userId);
        for (PublicChannels.Channel channel : publicChannels.all()) {
            if (channel.autoJoin() && channel.mayRead(privileges)) joined.add(channel.id());
        }
        for (int id : userJoinedChannels.getOrDefault(userId, Set.of())) {
            if (canAccessChannel(userId, id)) joined.add(id);
        }
        return joined;
    }

    private int privilegesOf(int userId) {
        User user = userId > 0 ? databaseManager.users().findUserById(userId) : null;
        return user != null ? user.privileges : 1;
    }

    private Map<String, Object> describe(int channelId, int viewerId, boolean joined) {
        PublicChannels.Channel known = publicChannels.byId(channelId);
        int[] pair = pmPairsByChannel.get(channelId);
        String name = "#multiplayer";
        String description = "Multiplayer Room";
        String type = "MULTIPLAYER";
        if (known != null) {
            name = known.name();
            description = known.topic();
            type = channelId == 3 ? "ANNOUNCE" : "PUBLIC";
        } else if (pair != null) {
            User other = databaseManager.users().findUserById(pair[0] == viewerId ? pair[1] : pair[0]);
            name = other != null ? other.name : "Unknown";
            description = "Direct message";
            type = "PM";
        }

        Map<String, Object> channel = new LinkedHashMap<>();
        channel.put("channel_id", channelId);
        channel.put("name", name);
        channel.put("description", description);
        channel.put("type", type);
        channel.put("moderated", false);
        channel.put("joined", joined);
        channel.put("message_length_limit", MAX_MESSAGE_LENGTH);
        List<Map<String, Object>> history = channelMessages.get(channelId);
        channel.put("last_message_id", history == null || history.isEmpty() ? null : history.getLast().get("message_id"));
        channel.put("last_read_id", readMarks.getOrDefault(viewerId, Map.of()).get(channelId));
        // The game needs to know who a private channel is with.
        if (pair != null) channel.put("users", List.of(pair[0], pair[1]));
        return channel;
    }

    private Map<String, Object> buildSenderObject(User user) {
        Map<String, Object> senderObj = new LinkedHashMap<>();
        senderObj.put("id", user.id);
        senderObj.put("username", user.name);
        String countryCode = (user.country != null && !user.country.isBlank()) ? user.country.toUpperCase() : "XX";
        senderObj.put("country_code", countryCode);

        Map<String, Object> country = new LinkedHashMap<>();
        country.put("code", countryCode);
        country.put("name", countryCode);
        senderObj.put("country", country);

        String avatarUrl = UserResponseBuilder.getAvatarUrl(user.id, config);
        senderObj.put("avatar_url", avatarUrl);
        senderObj.put("custom_avatar_url", avatarUrl);

        String coverUrl = UserResponseBuilder.getCoverUrl(user.customBanner, user.id, config);
        Map<String, Object> cover = new LinkedHashMap<>();
        cover.put("custom_url", coverUrl);
        cover.put("url", coverUrl);
        cover.put("id", null);
        senderObj.put("cover", cover);
        senderObj.put("cover_url", coverUrl);

        senderObj.put("is_active", true);
        senderObj.put("is_bot", UserResponseBuilder.isBot(user.id));
        senderObj.put("is_deleted", false);
        senderObj.put("is_online", true);
        senderObj.put("is_supporter", user.donorEnd > (System.currentTimeMillis() / 1000));
        senderObj.put("profile_colour", null);
        return senderObj;
    }

    /** The private channel of two players, open for both of them from now on. */
    private int getOrCreatePmChannel(int userA, int userB) {
        int channelId = pmChannel(userA, userB);
        joinPmChannel(userA, channelId);
        joinPmChannel(userB, channelId);
        return channelId;
    }

    /** Opens the talk for one of the two. A game that does not show it yet does so at once. */
    private void joinPmChannel(int userId, int channelId) {
        boolean isNew = userJoinedChannels.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet()).add(channelId);
        if (isNew && notificationHub != null) notificationHub.notifyChannelJoin(userId, describe(channelId, userId, true));
    }

    private int pmChannel(int userA, int userB) {
        int lo = Math.min(userA, userB);
        int hi = Math.max(userA, userB);
        String key = lo + ":" + hi;
        return pmChannelsByPair.computeIfAbsent(key, k -> {
            int id = nextPmChannelId.getAndIncrement();
            pmPairsByChannel.put(id, new int[] { lo, hi });
            return id;
        });
    }

    private boolean acceptsMessages(User target, User sender) {
        return acceptsMessages(target, target.pmFriendsOnly ? databaseManager.users().findFriendUserIds(target.id) : List.of(), sender);
    }

    private final RateLimiter messages = newMessageLimit();

    static RateLimiter newMessageLimit() {
        return new RateLimiter(10, 5_000L);
    }

    /** Counts a message. True when its writer sent too many at once. */
    static boolean isSpam(RateLimiter messages, User user) {
        if ((user.privileges & AuthService.STAFF_MASK) != 0) return false;
        String key = "user:" + user.id;
        if (messages.isBlocked(key)) return true;
        messages.recordFailure(key);
        return false;
    }

    static boolean acceptsMessages(User target, List<Integer> friends, User sender) {
        return !target.pmFriendsOnly || friends.contains(sender.id) || (sender.privileges & AuthService.STAFF_MASK) != 0;
    }

    /** A message somebody reports, if they could read it at all. */
    public ReportHandler.Subject findMessage(long messageId, int readerId) {
        for (Map<String, Object> message : allMessages) {
            if (((Number) message.get("message_id")).longValue() == messageId) {
                return canAccessChannel(readerId, (int) message.get("channel_id"))
                        ? new ReportHandler.Subject((int) message.get("sender_id"), (String) message.get("content")) : null;
            }
        }
        return null;
    }

    private boolean isBlockedEitherWay(int a, int b) {
        return databaseManager.users().findBlockedUserIds(a).contains(b)
                || databaseManager.users().findBlockedUserIds(b).contains(a);
    }

    private boolean isRoomChannel(int channelId) {
        return channelId > 1000 && !pmPairsByChannel.containsKey(channelId);
    }

    private boolean canJoinRoomChannel(int userId, int channelId, String password) {
        MultiplayerManager mgr = this.multiplayerManager;
        if (mgr == null) return true;
        long roomId = channelId - 1000L;
        var room = mgr.getRoom(roomId);
        if (room == null) return false;
        if (room.users.containsKey(userId)) return true;
        String roomPass = room.settings.password;
        return roomPass == null || roomPass.isBlank() || roomPass.equals(password);
    }

    /** Public channels depend on the privileges; PM and room channels require membership. */
    private boolean canAccessChannel(int userId, int channelId) {
        PublicChannels.Channel publicChannel = publicChannels.byId(channelId);
        if (publicChannel != null) return publicChannel.mayRead(privilegesOf(userId));
        if (userId <= 0) return false;
        int[] pmPair = pmPairsByChannel.get(channelId);
        if (pmPair != null) {
            return pmPair[0] == userId || pmPair[1] == userId;
        }
        MultiplayerManager mgr = this.multiplayerManager;
        if (isRoomChannel(channelId) && mgr != null) {
            var room = mgr.getRoom(channelId - 1000L);
            if (room != null && room.settings.password != null && !room.settings.password.isBlank()) {
                return room.users.containsKey(userId);
            }
        }
        Set<Integer> joined = userJoinedChannels.get(userId);
        return joined != null && joined.contains(channelId);
    }

    private int resolveUserId(Context ctx) {
        String authHeader = ctx.header("Authorization");
        if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            TokenStore.TokenData tokenData = authService.resolveToken(authHeader.substring(7).trim());
            if (tokenData != null) {
                return tokenData.userId;
            }
        }
        return -1;
    }

    private static int parseChannelId(String param) {
        if (param == null) return 1;
        try {
            return Integer.parseInt(param.trim());
        } catch (NumberFormatException e) {
            return 1;
        }
    }
}
