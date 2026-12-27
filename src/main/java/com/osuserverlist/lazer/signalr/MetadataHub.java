package com.osuserverlist.lazer.signalr;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.online.OnlineManager;
import com.osuserverlist.lazer.online.SharedActivity;
import io.javalin.http.Context;
import io.javalin.websocket.WsBinaryMessageContext;
import io.javalin.websocket.WsCloseContext;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsConnectContext;
import io.javalin.websocket.WsContext;
import io.javalin.websocket.WsMessageContext;
import org.msgpack.core.MessagePack;
import org.msgpack.core.MessagePacker;
import org.msgpack.core.MessageUnpacker;
import org.msgpack.value.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class MetadataHub {
    private static final Logger logger = LoggerFactory.getLogger(MetadataHub.class);
    private static final byte RECORD_SEPARATOR = 0x1E;

    private final AuthService authService;
    private final DatabaseManager databaseManager;
    private final OnlineManager onlineManager;

    private final Map<String, ClientSession> sessions = new ConcurrentHashMap<>();
    private final Map<Integer, Value> userActivities = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> userStatuses = new ConcurrentHashMap<>();
    /** Of the players of the stable client. Replaced as a whole. */
    private volatile Map<Integer, SharedActivity> stableActivities = Map.of();

    /** Room of today's daily challenge, or null when there is none. The client shows its "Daily Challenge" button from it. */
    private volatile Long dailyChallengeRoomId = null;

    private volatile com.osuserverlist.lazer.multiplayer.MultiplayerManager multiplayerManager;

    public void setMultiplayerManager(com.osuserverlist.lazer.multiplayer.MultiplayerManager manager) {
        this.multiplayerManager = manager;
    }
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "metadata-hub-scheduler");
        t.setDaemon(true);
        return t;
    });

    public void shutdown() {
        scheduler.shutdownNow();
    }

    public static class ClientSession {
        public final WsContext ws;
        public final int userId;
        public volatile boolean handshaken = false;
        public volatile boolean isMessagePack = true;
        public volatile boolean watchingPresence = false;
        /** Rooms this client asked to hear about (the daily challenge screen watches its own room). */
        public final java.util.Set<Long> watchedRooms = java.util.concurrent.ConcurrentHashMap.newKeySet();
        public volatile int currentStatus = 2; // 2 = UserStatus.Online

        public ClientSession(WsContext ws, int userId) {
            this.ws = ws;
            this.userId = userId;
        }

        public synchronized void sendBinary(byte[] data) {
            ws.send(ByteBuffer.wrap(data));
        }
    }

    public MetadataHub(AuthService authService, DatabaseManager databaseManager, OnlineManager onlineManager) {
        this.authService = authService;
        this.databaseManager = databaseManager;
        this.onlineManager = onlineManager;
        if (onlineManager != null) onlineManager.forgetActivities();

        // Periodic ping & presence sync to active watchers
        this.scheduler.scheduleAtFixedRate(this::broadcastPeriodicSync, 5, 5, TimeUnit.SECONDS);
    }

    public void handleNegotiate(Context ctx) {
        String connectionId = UUID.randomUUID().toString();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("negotiateVersion", 1);
        resp.put("connectionId", connectionId);
        resp.put("connectionToken", connectionId);

        List<Map<String, Object>> transports = new ArrayList<>();
        Map<String, Object> wsTransport = new LinkedHashMap<>();
        wsTransport.put("transport", "WebSockets");
        wsTransport.put("transferFormats", List.of("Text", "Binary"));
        transports.add(wsTransport);

        resp.put("availableTransports", transports);

        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(resp);
    }

    public void configureWs(WsConfig ws) {
        ws.onConnect(this::onConnect);
        ws.onMessage(this::onTextMessage);
        ws.onBinaryMessage(this::onBinaryMessage);
        ws.onClose(this::onClose);
        ws.onError(ctx -> logger.debug("MetadataHub WebSocket error: {}", ctx.error() != null ? ctx.error().getMessage() : "unknown"));
    }

    private void onConnect(WsConnectContext ctx) {
        int userId = resolveUserId(ctx);
        if (userId <= 0) {
            ctx.closeSession(4401, "Unauthorized");
            return;
        }
        ClientSession session = new ClientSession(ctx, userId);
        sessions.put(ctx.sessionId(), session);

        if (userId > 0) {
            userStatuses.putIfAbsent(userId, session.currentStatus);
            onlineManager.markUserActive(userId);
            broadcastUserPresence(userId, currentStatusOf(userId));
            logger.info("User {} connected to MetadataHub [{}]", userId, ctx.sessionId());
        }
    }

    public void disconnectUser(int userId) {
        userActivities.remove(userId);
        userStatuses.remove(userId);
        onlineManager.markUserOffline(userId);
        List<ClientSession> toClose = new ArrayList<>();
        for (ClientSession s : sessions.values()) {
            if (s.userId == userId) toClose.add(s);
        }
        for (ClientSession s : toClose) {
            sessions.remove(s.ws.sessionId());
            try {
                s.ws.closeSession(4401, "Account restricted");
            } catch (Exception ignored) {}
        }
        broadcastUserPresence(userId, 0);
    }

    private int currentStatusOf(int userId) {
        Integer st = userStatuses.get(userId);
        // 0 is somebody who chose to appear offline.
        return st != null ? st : 2;
    }

    private Value activityOf(int userId) {
        Value here = userActivities.get(userId);
        if (here != null) return here;
        SharedActivity inStable = stableActivities.get(userId);
        return inStable == null ? null : inStable.toClient();
    }

    private void shareActivity(int userId) {
        onlineManager.shareActivity(userId, currentStatusOf(userId) == 0
                ? SharedActivity.HIDDEN : SharedActivity.fromClient(userActivities.get(userId)));
    }

    private void onClose(WsCloseContext ctx) {
        ClientSession session = sessions.remove(ctx.sessionId());
        if (session != null && session.userId > 0) {
            boolean stillConnected = false;
            for (ClientSession s : sessions.values()) {
                if (s.userId == session.userId) {
                    stillConnected = true;
                    break;
                }
            }
            if (!stillConnected) {
                userActivities.remove(session.userId);
                userStatuses.remove(session.userId);
                onlineManager.markUserOffline(session.userId);
                broadcastUserPresence(session.userId, 0); // 0 = Offline
            }
            logger.info("User {} disconnected from MetadataHub [{}]", session.userId, ctx.sessionId());
        }
    }

    private void onTextMessage(WsMessageContext ctx) {
        ClientSession session = sessions.get(ctx.sessionId());
        if (session == null) return;

        String msg = ctx.message();
        if (msg == null || msg.isEmpty()) return;

        // Handshake phase
        if (!session.handshaken) {
            int sepIndex = msg.indexOf((char) RECORD_SEPARATOR);
            String handshakeJson = (sepIndex >= 0) ? msg.substring(0, sepIndex) : msg;
            session.handshaken = true;
            session.isMessagePack = handshakeJson.contains("messagepack");

            // Complete handshake: send empty JSON object + 0x1E
            try {
                ctx.send("{}" + (char) RECORD_SEPARATOR);
            } catch (Exception e) {
                logger.warn("Failed to send handshake ack: {}", e.getMessage());
            }

            if (session.userId > 0) {
                onlineManager.markUserActive(session.userId);
            }

            sendDailyChallenge(session);
            return;
        }

        // Handle JSON SignalR invocations if text is used
        if (msg.contains("BeginWatchingUserPresence")) {
            session.watchingPresence = true;
            sendInitialPresences(session);
        }
    }

    private void onBinaryMessage(WsBinaryMessageContext ctx) {
        ClientSession session = sessions.get(ctx.sessionId());
        if (session == null) return;

        java.nio.ByteBuffer buf = ctx.data();
        if (buf == null || !buf.hasRemaining()) return;

        byte[] raw = new byte[buf.remaining()];
        buf.get(raw);

        if (!session.handshaken) {
            int sepByte = -1;
            for (int i = 0; i < raw.length; i++) {
                if (raw[i] == RECORD_SEPARATOR) {
                    sepByte = i;
                    break;
                }
            }
            String text = new String(raw, 0, sepByte >= 0 ? sepByte : raw.length, StandardCharsets.UTF_8);
            if (text.contains("protocol")) {
                session.handshaken = true;
                session.isMessagePack = text.contains("messagepack");
                logger.info("SignalR handshake (binary frame) completed for session {}", ctx.sessionId());
                try {
                    ctx.send("{}" + (char) RECORD_SEPARATOR);
                } catch (Exception e) {
                    logger.warn("Failed to send handshake ack: {}", e.getMessage());
                }
                if (session.userId > 0) {
                    onlineManager.markUserActive(session.userId);
                }

                // The game client handshakes in a binary frame: it has to learn about the daily challenge here too
                sendDailyChallenge(session);

                // Process any MessagePack packets coalesced after the 0x1E handshake separator.
                if (sepByte >= 0 && sepByte + 1 < raw.length) {
                    byte[] trailing = new byte[raw.length - sepByte - 1];
                    System.arraycopy(raw, sepByte + 1, trailing, 0, trailing.length);
                    raw = trailing;
                } else {
                    return;
                }
            }
        }

        if (session.userId > 0) {
            onlineManager.markUserActive(session.userId);
        }

        try {
            ByteArrayInputStream in = new ByteArrayInputStream(raw);
            while (in.available() > 0) {
                int length = readVarInt(in);
                if (length <= 0 || in.available() < length) break;

                byte[] packet = new byte[length];
                in.read(packet, 0, length);

                handleMessagePackPacket(session, packet);
            }
        } catch (Exception e) {
            logger.debug("Error processing binary SignalR packet: {}", e.getMessage());
        }
    }

    private void handleMessagePackPacket(ClientSession session, byte[] packet) {
        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(packet)) {
            if (!unpacker.hasNext()) return;

            int arrayLen = unpacker.unpackArrayHeader();
            if (arrayLen < 1) return;

            int msgType = unpacker.unpackInt();

            if (msgType == 6) { // Ping
                sendPing(session);
                return;
            }

            if (msgType == 1) { // Invocation
                // Headers map
                int headersCount = unpacker.unpackMapHeader();
                for (int i = 0; i < headersCount; i++) {
                    unpacker.unpackValue();
                    unpacker.unpackValue();
                }

                String invocationId = null;
                if (unpacker.getNextFormat() == org.msgpack.core.MessageFormat.NIL) {
                    unpacker.unpackNil();
                } else {
                    invocationId = unpacker.unpackString();
                }

                String target = unpacker.unpackString();
                int argCount = unpacker.hasNext() ? unpacker.unpackArrayHeader() : 0;

                handleHubInvocation(session, invocationId, target, unpacker, argCount);
            }
        } catch (Exception e) {
            logger.debug("Error handling MessagePack hub packet: {}", e.getMessage());
        }
    }

    private void handleHubInvocation(ClientSession session, String invocationId, String target, MessageUnpacker unpacker, int argCount) throws IOException {
        logger.debug("MetadataHub invoke target={} id={}", target, invocationId);

        if ("GetChangesSince".equalsIgnoreCase(target)) {
            int queueId = -1;
            if (argCount > 0 && unpacker.hasNext()) {
                queueId = unpacker.unpackInt();
            }
            sendBeatmapChangesCompletion(session, invocationId, queueId);
            return;
        }

        if ("BeginWatchingUserPresence".equalsIgnoreCase(target)) {
            session.watchingPresence = true;
            if (invocationId != null) {
                sendVoidCompletion(session, invocationId);
            }
            sendInitialPresences(session);
            return;
        }

        if ("EndWatchingUserPresence".equalsIgnoreCase(target)) {
            session.watchingPresence = false;
            if (invocationId != null) {
                sendVoidCompletion(session, invocationId);
            }
            return;
        }

        if ("UpdateActivity".equalsIgnoreCase(target)) {
            if (argCount > 0 && unpacker.hasNext()) {
                Value val = unpacker.unpackValue();
                if (session.userId > 0) {
                    if (val == null || val.isNilValue()) {
                        userActivities.remove(session.userId);
                    } else {
                        userActivities.put(session.userId, val);
                    }
                    shareActivity(session.userId);
                    broadcastUserPresence(session.userId, session.currentStatus);
                }
            }
            if (invocationId != null) {
                sendVoidCompletion(session, invocationId);
            }
            return;
        }

        if ("UpdateStatus".equalsIgnoreCase(target)) {
            if (argCount > 0 && unpacker.hasNext()) {
                try {
                    session.currentStatus = unpacker.unpackInt();
                    if (session.userId > 0) {
                        userStatuses.put(session.userId, session.currentStatus);
                        shareActivity(session.userId);
                        broadcastUserPresence(session.userId, session.currentStatus);
                    }
                } catch (Exception ignored) {}
            }
            if (invocationId != null) {
                sendVoidCompletion(session, invocationId);
            }
            return;
        }

        // The daily challenge screen subscribes to its room and gets the score statistics back
        if ("BeginWatchingMultiplayerRoom".equalsIgnoreCase(target)) {
            long roomId = (argCount > 0 && unpacker.hasNext()) ? unpacker.unpackLong() : -1;

            if (roomId >= 0) session.watchedRooms.add(roomId);

            sendRoomStatsCompletion(session, invocationId, roomId);
            return;
        }

        if ("EndWatchingMultiplayerRoom".equalsIgnoreCase(target)) {
            long roomId = (argCount > 0 && unpacker.hasNext()) ? unpacker.unpackLong() : -1;

            session.watchedRooms.remove(roomId);

            if (invocationId != null) {
                sendVoidCompletion(session, invocationId);
            }
            return;
        }

        if ("RefreshFriends".equalsIgnoreCase(target)) {
            if (invocationId != null) {
                sendVoidCompletion(session, invocationId);
            }
            sendFriendPresences(session);
            return;
        }

        // Default: void completion
        if (invocationId != null) {
            sendVoidCompletion(session, invocationId);
        }
    }

    /**
     * Sets (or clears, with null) the room of the daily challenge and tells every connected client.
     * Clients that connect later are told right after their handshake.
     */
    public void setDailyChallenge(Long roomId) {
        this.dailyChallengeRoomId = roomId;

        for (ClientSession session : sessions.values()) {
            if (session.handshaken) {
                sendDailyChallenge(session);
            }
        }

        logger.info("Daily challenge announced to {} metadata client(s): room {}", sessions.size(), roomId);
    }

    /** Completion of BeginWatchingMultiplayerRoom: MultiplayerPlaylistItemStats[] of the room (empty when unknown). */
    private void sendRoomStatsCompletion(ClientSession session, String invocationId, long roomId) {
        if (invocationId == null) return;

        try {
            var manager = multiplayerManager;
            var stats = manager != null && roomId >= 0
                    ? manager.getRoomItemStats(roomId)
                    : java.util.List.<com.osuserverlist.lazer.multiplayer.MultiplayerManager.ItemStats>of();

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            MessagePacker packer = MessagePack.newDefaultPacker(baos);

            // Completion with a result: [3, {}, invocationId, 3, MultiplayerPlaylistItemStats[]]
            packer.packArrayHeader(5);
            packer.packInt(3);
            packer.packMapHeader(0);
            packer.packString(invocationId);
            packer.packInt(3);

            packer.packArrayHeader(stats.size());

            for (var item : stats) {
                // MultiplayerPlaylistItemStats: [PlaylistItemID, TotalScoreDistribution[13], CumulativeScore, LastProcessedScoreID]
                packer.packArrayHeader(4);
                packer.packLong(item.playlistItemId());
                packer.packArrayHeader(item.totalScoreDistribution().length);

                for (long bin : item.totalScoreDistribution()) {
                    packer.packLong(bin);
                }

                packer.packLong(item.cumulativeScore());
                packer.packLong(item.lastProcessedScoreId());
            }

            packer.close();
            session.sendBinary(encodeLengthPrefixed(baos.toByteArray()));
        } catch (Exception e) {
            logger.debug("Failed to send room stats completion: {}", e.getMessage());
        }
    }

    /**
     * A score was set in a playlist room: every client watching that room is told, which is what makes the
     * leaderboard and the event feed of the daily challenge move without a refresh.
     */
    public void onRoomScoreSet(long roomId, long playlistItemId, long scoreId, int userId, long totalScore, Integer newRank) {
        for (ClientSession session : sessions.values()) {
            if (!session.handshaken || !session.isMessagePack || !session.watchedRooms.contains(roomId)) continue;

            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                MessagePacker packer = MessagePack.newDefaultPacker(baos);

                // Invocation: [1, {}, null, "MultiplayerRoomScoreSet", [ [roomId, itemId, scoreId, userId, total, newRank] ]]
                packer.packArrayHeader(5);
                packer.packInt(1);
                packer.packMapHeader(0);
                packer.packNil();
                packer.packString("MultiplayerRoomScoreSet");
                packer.packArrayHeader(1);

                packer.packArrayHeader(6);
                packer.packLong(roomId);
                packer.packLong(playlistItemId);
                packer.packLong(scoreId);
                packer.packInt(userId);
                packer.packLong(totalScore);

                if (newRank == null) {
                    packer.packNil();
                } else {
                    packer.packInt(newRank);
                }

                packer.close();
                session.sendBinary(encodeLengthPrefixed(baos.toByteArray()));
            } catch (Exception e) {
                logger.debug("Failed to send MultiplayerRoomScoreSet: {}", e.getMessage());
            }
        }
    }

    /** DailyChallengeUpdated(DailyChallengeInfo?): [roomId] while a challenge runs, nil when it does not. */
    private void sendDailyChallenge(ClientSession session) {
        if (!session.isMessagePack) return;

        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            MessagePacker packer = MessagePack.newDefaultPacker(baos);

            // Invocation: [1, {}, null, "DailyChallengeUpdated", [ info ]]
            packer.packArrayHeader(5);
            packer.packInt(1);
            packer.packMapHeader(0);
            packer.packNil();
            packer.packString("DailyChallengeUpdated");

            packer.packArrayHeader(1);

            Long roomId = dailyChallengeRoomId;

            if (roomId == null) {
                packer.packNil();
            } else {
                // DailyChallengeInfo is a MessagePack object with the room id as its only key
                packer.packArrayHeader(1);
                packer.packLong(roomId);
            }

            packer.close();
            session.sendBinary(encodeLengthPrefixed(baos.toByteArray()));
        } catch (Exception e) {
            logger.debug("Failed to send DailyChallengeUpdated: {}", e.getMessage());
        }
    }

    public void broadcastUserPresence(int userId, int status) {
        List<Integer> reverseFriends = Collections.emptyList();
        if (userId > 0 && databaseManager != null) {
            try {
                reverseFriends = databaseManager.users().findReverseFriendUserIds(userId);
            } catch (Exception ignored) {}
        }
        Set<Integer> friendWatchers = reverseFriends.isEmpty() ? Collections.emptySet() : new HashSet<>(reverseFriends);
        for (ClientSession session : sessions.values()) {
            if (!session.handshaken) continue;
            if (session.watchingPresence) {
                sendUserPresence(session, userId, status);
            }
            if (friendWatchers.contains(session.userId)) {
                sendFriendPresence(session, userId, status);
            }
        }
    }

    private void sendInitialPresences(ClientSession session) {
        Set<Integer> onlineIds = onlineManager.getCombinedOnlineUserIds();
        if (session.userId > 0) {
            onlineIds.add(session.userId);
        }

        for (int uid : onlineIds) {
            sendUserPresence(session, uid, currentStatusOf(uid));
        }

        sendFriendPresences(session);
    }

    private void sendFriendPresences(ClientSession session) {
        if (session.userId <= 0) return;
        List<Integer> friends = databaseManager.users().findFriendUserIds(session.userId);
        for (int friendId : friends) {
            boolean isOnline = onlineManager.isUserOnline(friendId);
            sendFriendPresence(session, friendId, isOnline ? currentStatusOf(friendId) : 0);
        }
    }

    public void sendUserPresence(ClientSession session, int userId, int status) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            MessagePacker packer = MessagePack.newDefaultPacker(baos);

            // Invocation: [1, {}, null, "UserPresenceUpdated", [userId, [activity, status]]]
            packer.packArrayHeader(5);
            packer.packInt(1);
            packer.packMapHeader(0);
            packer.packNil();
            packer.packString("UserPresenceUpdated");

            packer.packArrayHeader(2);
            packer.packInt(userId);

            // UserPresence struct: [Activity, Status]
            if (status <= 0) {
                packer.packNil();
            } else {
                packer.packArrayHeader(2);
                Value act = activityOf(userId);
                if (act != null && !act.isNilValue()) {
                    packer.packValue(act);
                } else {
                    packer.packNil();
                }
                packer.packInt(status);
            }

            packer.close();
            byte[] msg = encodeLengthPrefixed(baos.toByteArray());
            session.sendBinary(msg);
        } catch (Exception e) {
            logger.debug("Failed to send UserPresenceUpdated: {}", e.getMessage());
        }
    }

    public void sendFriendPresence(ClientSession session, int friendId, int status) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            MessagePacker packer = MessagePack.newDefaultPacker(baos);

            packer.packArrayHeader(5);
            packer.packInt(1);
            packer.packMapHeader(0);
            packer.packNil();
            packer.packString("FriendPresenceUpdated");

            packer.packArrayHeader(2);
            packer.packInt(friendId);

            if (status <= 0) {
                packer.packNil();
            } else {
                packer.packArrayHeader(2);
                Value act = activityOf(friendId);
                if (act != null && !act.isNilValue()) {
                    packer.packValue(act);
                } else {
                    packer.packNil();
                }
                packer.packInt(status);
            }

            packer.close();
            byte[] msg = encodeLengthPrefixed(baos.toByteArray());
            session.sendBinary(msg);
        } catch (Exception e) {
            logger.debug("Failed to send FriendPresenceUpdated: {}", e.getMessage());
        }
    }

    private void sendBeatmapChangesCompletion(ClientSession session, String invocationId, int queueId) {
        if (invocationId == null) return;
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            MessagePacker packer = MessagePack.newDefaultPacker(baos);

            // Completion with result: [3, {}, invocationId, 3, BeatmapUpdates]
            packer.packArrayHeader(5);
            packer.packInt(3);
            packer.packMapHeader(0);
            packer.packString(invocationId);
            packer.packInt(3); // ResultKind = NonVoid

            // BeatmapUpdates: [LastProcessedQueueID, BeatmapSetIDs]
            packer.packArrayHeader(2);
            packer.packInt(queueId >= 0 ? queueId : 0);
            packer.packArrayHeader(0); // empty updates

            packer.close();
            byte[] msg = encodeLengthPrefixed(baos.toByteArray());
            session.sendBinary(msg);
        } catch (Exception e) {
            logger.debug("Failed to send BeatmapChanges completion: {}", e.getMessage());
        }
    }

    private void sendVoidCompletion(ClientSession session, String invocationId) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            MessagePacker packer = MessagePack.newDefaultPacker(baos);

            // [3, {}, invocationId, 2]
            packer.packArrayHeader(4);
            packer.packInt(3);
            packer.packMapHeader(0);
            packer.packString(invocationId);
            packer.packInt(2); // Void

            packer.close();
            byte[] msg = encodeLengthPrefixed(baos.toByteArray());
            session.sendBinary(msg);
        } catch (Exception e) {
            logger.debug("Failed to send void completion: {}", e.getMessage());
        }
    }

    private void sendPing(ClientSession session) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            MessagePacker packer = MessagePack.newDefaultPacker(baos);
            packer.packArrayHeader(1);
            packer.packInt(6); // Ping
            packer.close();
            byte[] msg = encodeLengthPrefixed(baos.toByteArray());
            session.sendBinary(msg);
        } catch (Exception e) {
            logger.debug("Failed to send ping: {}", e.getMessage());
        }
    }

    private Set<Integer> lastOnline = Set.of();

    /** Those who play stable come and go without a connection to this hub. */
    private void announceChanges(Set<Integer> online) {
        Map<Integer, SharedActivity> before = stableActivities;
        stableActivities = onlineManager.getStableActivities();
        for (int userId : lastOnline) {
            if (!online.contains(userId)) broadcastUserPresence(userId, 0);
        }
        for (int userId : online) {
            if (!lastOnline.contains(userId) || !Objects.equals(before.get(userId), stableActivities.get(userId))) broadcastUserPresence(userId, currentStatusOf(userId));
        }
        lastOnline = Set.copyOf(online);
    }

    private void broadcastPeriodicSync() {
        try {
            Set<Integer> onlineIds = onlineManager.getCombinedOnlineUserIds();
            announceChanges(onlineIds);

            for (ClientSession session : sessions.values()) {
                if (!session.handshaken) continue;

                // Send ping to keep WebSocket connection alive
                sendPing(session);

                if (session.watchingPresence) {
                    for (int uid : onlineIds) {
                        sendUserPresence(session, uid, currentStatusOf(uid));
                    }
                    if (session.userId > 0) {
                        sendUserPresence(session, session.userId, currentStatusOf(session.userId));
                    }
                }
            }
        } catch (Exception e) {
            logger.debug("Error during periodic metadata sync: {}", e.getMessage());
        }
    }

    private int resolveUserId(WsContext ctx) {
        String token = ctx.queryParam("access_token");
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

    private static byte[] encodeLengthPrefixed(byte[] payload) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        writeVarInt(baos, payload.length);
        baos.write(payload, 0, payload.length);
        return baos.toByteArray();
    }

    private static void writeVarInt(ByteArrayOutputStream stream, int value) {
        do {
            byte b = (byte) (value & 0x7F);
            value >>>= 7;
            if (value != 0) {
                b |= 0x80;
            }
            stream.write(b);
        } while (value != 0);
    }

    private static int readVarInt(ByteArrayInputStream stream) {
        int result = 0;
        int shift = 0;
        while (stream.available() > 0) {
            int b = stream.read();
            if (b == -1) break;
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return result;
            }
            shift += 7;
            if (shift >= 35) {
                throw new IllegalArgumentException("Variable length quantity is too long");
            }
        }
        return result;
    }
}
