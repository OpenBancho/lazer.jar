package com.osuserverlist.lazer.signalr;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.database.MatchmakingRepository;
import com.osuserverlist.lazer.models.MultiplayerRoomData.PlaylistItem;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Room;
import com.osuserverlist.lazer.multiplayer.MultiplayerManager;
import com.osuserverlist.lazer.online.OnlineManager;
import io.javalin.http.Context;
import io.javalin.websocket.WsBinaryMessageContext;
import io.javalin.websocket.WsCloseContext;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsConnectContext;
import io.javalin.websocket.WsContext;
import io.javalin.websocket.WsMessageContext;
import org.msgpack.core.MessageFormat;
import org.msgpack.core.MessagePack;
import org.msgpack.core.MessagePacker;
import org.msgpack.core.MessageUnpacker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static com.osuserverlist.lazer.signalr.MultiplayerHubCodec.encodeLengthPrefixed;
import static com.osuserverlist.lazer.signalr.MultiplayerHubCodec.packMultiplayerRoom;
import static com.osuserverlist.lazer.signalr.MultiplayerHubCodec.readVarInt;

public class MultiplayerHub {
    private static final Logger logger = LoggerFactory.getLogger(MultiplayerHub.class);
    private static final byte RECORD_SEPARATOR = 0x1E;

    private final AuthService authService;
    private final OnlineManager onlineManager;
    private final MultiplayerHubActions actions;

    private final Map<String, ClientSession> sessions = new ConcurrentHashMap<>();
    private final Map<Integer, ClientSession> userSessions = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "multiplayer-hub-scheduler");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService countdownScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "multiplayer-countdown-scheduler");
        t.setDaemon(true);
        return t;
    });

    public void shutdown() {
        countdownScheduler.shutdownNow();
        scheduler.shutdownNow();
    }

    ScheduledFuture<?> scheduleCountdown(Runnable task, long delayMs) {
        return countdownScheduler.schedule(task, Math.max(delayMs, 0L), TimeUnit.MILLISECONDS);
    }

    MultiplayerHubActions actions() {
        return actions;
    }

    public static class ClientSession {
        public final WsContext ws;
        public final int userId;
        public volatile boolean handshaken = false;
        public volatile boolean isMessagePack = true;
        public volatile long currentRoomId = 0;

        public ClientSession(WsContext ws, int userId) {
            this.ws = ws;
            this.userId = userId;
        }

        public synchronized void sendBinary(byte[] data) {
            ws.send(ByteBuffer.wrap(data));
        }
    }

    @FunctionalInterface
    public interface InvocationEncoder {
        void encode(MessagePacker packer) throws IOException;
    }

    public MultiplayerHub(AuthService authService, DatabaseManager databaseManager,
                          MultiplayerManager multiplayerManager, OnlineManager onlineManager) {
        this(authService, multiplayerManager, onlineManager, databaseManager != null ? databaseManager.matchmaking() : null);
        this.scheduler.scheduleWithFixedDelay(() -> actions.matchmaking().tick(System.currentTimeMillis()), 1, 1, TimeUnit.SECONDS);
    }

    /** Without the clock of matchmaking, which the tests turn themselves. */
    MultiplayerHub(AuthService authService, MultiplayerManager multiplayerManager, OnlineManager onlineManager,
                   MatchmakingRepository matchmakingRepository) {
        this.authService = authService;
        this.onlineManager = onlineManager;
        this.actions = new MultiplayerHubActions(this, multiplayerManager, matchmakingRepository);

        this.scheduler.scheduleAtFixedRate(this::broadcastPing, 5, 5, TimeUnit.SECONDS);
    }

    ClientSession getUserSession(int userId) {
        return userSessions.get(userId);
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
        ws.onError(ctx -> logger.debug("MultiplayerHub WebSocket error: {}", ctx.error() != null ? ctx.error().getMessage() : "unknown"));
    }

    public void updatePlaylistOrder(Room room) {
        actions.updatePlaylistOrder(room);
    }

    public PlaylistItem updateCurrentItem(Room room) {
        return actions.updateCurrentItem(room);
    }

    private void onConnect(WsConnectContext ctx) {
        int userId = resolveUserId(ctx);
        if (userId <= 0) {
            ctx.closeSession(4401, "Unauthorized");
            return;
        }
        ClientSession session = new ClientSession(ctx, userId);
        sessions.put(ctx.sessionId(), session);
        register(session);
        onlineManager.markUserActive(userId);
        logger.info("User {} connected to MultiplayerHub [{}]", userId, ctx.sessionId());
    }

    void register(ClientSession session) {
        ClientSession old = userSessions.put(session.userId, session);
        if (old == null || old == session) return;
        // The player reconnected before the old connection was noticed to be gone. Its seat would stay taken for good.
        actions.disconnected(old);
        if (old.handshaken) sendInvocation(old, "DisconnectRequested", 0, null);
    }

    public void disconnectUser(int userId) {
        ClientSession s = userSessions.remove(userId);
        if (s == null) return;
        sessions.remove(s.ws.sessionId());
        actions.disconnected(s);
        try {
            s.ws.closeSession(4401, "Account restricted");
        } catch (Exception ignored) {}
    }

    private void onClose(WsCloseContext ctx) {
        ClientSession session = sessions.remove(ctx.sessionId());
        if (session != null && session.userId > 0) {
            boolean removed = userSessions.remove(session.userId, session);
            if (removed) actions.disconnected(session);
            logger.info("User {} disconnected from MultiplayerHub [{}]", session.userId, ctx.sessionId());
        }
    }

    private void onTextMessage(WsMessageContext ctx) {
        ClientSession session = sessions.get(ctx.sessionId());
        if (session == null) return;

        String msg = ctx.message();
        if (msg == null || msg.isEmpty()) return;

        if (!session.handshaken) {
            int sepIndex = msg.indexOf((char) RECORD_SEPARATOR);
            String handshakeJson = (sepIndex >= 0) ? msg.substring(0, sepIndex) : msg;
            session.handshaken = true;
            session.isMessagePack = handshakeJson.contains("messagepack");

            try {
                ctx.send("{}" + (char) RECORD_SEPARATOR);
            } catch (Exception e) {
                logger.warn("Failed to send MultiplayerHub handshake ack: {}", e.getMessage());
            }
        }
    }

    private void onBinaryMessage(WsBinaryMessageContext ctx) {
        ClientSession session = sessions.get(ctx.sessionId());
        if (session == null) return;

        ByteBuffer buf = ctx.data();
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
                logger.info("MultiplayerHub handshake (binary frame) completed for session {}", ctx.sessionId());
                try {
                    ctx.send("{}" + (char) RECORD_SEPARATOR);
                } catch (Exception e) {
                    logger.warn("Failed to send MultiplayerHub handshake ack: {}", e.getMessage());
                }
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
            logger.debug("Error processing binary MultiplayerHub packet: {}", e.getMessage());
        }
    }

    private void handleMessagePackPacket(ClientSession session, byte[] packet) {
        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(packet)) {
            if (!unpacker.hasNext()) return;

            int arrayLen = unpacker.unpackArrayHeader();
            if (arrayLen < 1) return;

            int msgType = unpacker.unpackInt();
            if (msgType == 6) {
                sendPing(session);
                return;
            }
            if (msgType == 1) {
                int headersCount = unpacker.unpackMapHeader();
                for (int i = 0; i < headersCount; i++) {
                    unpacker.unpackValue();
                    unpacker.unpackValue();
                }

                String invocationId = null;
                if (unpacker.getNextFormat() == MessageFormat.NIL) {
                    unpacker.unpackNil();
                } else {
                    invocationId = unpacker.unpackString();
                }

                String target = unpacker.unpackString();
                int argCount = unpacker.hasNext() ? unpacker.unpackArrayHeader() : 0;
                actions.handleHubInvocation(session, invocationId, target, unpacker, argCount);
            }
        } catch (Exception e) {
            logger.debug("Error handling MessagePack multiplayer packet: {}", e.getMessage());
        }
    }

    void broadcastToRoom(Room room, String target, int argCount, InvocationEncoder encoder) {
        broadcastToRoomExcept(room, -1, target, argCount, encoder);
    }

    void broadcastToRoomExcept(Room room, int excludedUserId, String target, int argCount, InvocationEncoder encoder) {
        for (int uid : room.users.keySet()) {
            if (uid == excludedUserId) continue;
            ClientSession s = userSessions.get(uid);
            if (s != null && s.handshaken) {
                sendInvocation(s, target, argCount, encoder);
            }
        }
    }

    public void sendInvocation(ClientSession session, String target, int argCount, InvocationEncoder encoder) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            MessagePacker packer = MessagePack.newDefaultPacker(baos);

            packer.packArrayHeader(5);
            packer.packInt(1);
            packer.packMapHeader(0);
            packer.packNil();
            packer.packString(target);
            packer.packArrayHeader(argCount);
            if (encoder != null) {
                encoder.encode(packer);
            }

            packer.close();
            session.sendBinary(encodeLengthPrefixed(baos.toByteArray()));
        } catch (Exception e) {
            logger.debug("Failed to send invocation {}: {}", target, e.getMessage());
        }
    }

    void sendRoomCompletion(ClientSession session, String invocationId, Room room) {
        sendCompletion(session, invocationId, packer -> packMultiplayerRoom(packer, room));
    }

    void sendCompletion(ClientSession session, String invocationId, InvocationEncoder result) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            MessagePacker packer = MessagePack.newDefaultPacker(baos);

            packer.packArrayHeader(5);
            packer.packInt(3);
            packer.packMapHeader(0);
            packer.packString(invocationId);
            packer.packInt(3);
            result.encode(packer);

            packer.close();
            session.sendBinary(encodeLengthPrefixed(baos.toByteArray()));
        } catch (Exception e) {
            logger.debug("Failed to send completion: {}", e.getMessage());
        }
    }

    void sendVoidCompletion(ClientSession session, String invocationId) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            MessagePacker packer = MessagePack.newDefaultPacker(baos);

            packer.packArrayHeader(4);
            packer.packInt(3);
            packer.packMapHeader(0);
            packer.packString(invocationId);
            packer.packInt(2);

            packer.close();
            session.sendBinary(encodeLengthPrefixed(baos.toByteArray()));
        } catch (Exception e) {
            logger.debug("Failed to send void completion: {}", e.getMessage());
        }
    }

    void sendErrorCompletion(ClientSession session, String invocationId, String error) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            MessagePacker packer = MessagePack.newDefaultPacker(baos);

            packer.packArrayHeader(5);
            packer.packInt(3);
            packer.packMapHeader(0);
            packer.packString(invocationId);
            packer.packInt(1);
            packer.packString(error);

            packer.close();
            session.sendBinary(encodeLengthPrefixed(baos.toByteArray()));
        } catch (Exception e) {
            logger.debug("Failed to send error completion: {}", e.getMessage());
        }
    }

    private void sendPing(ClientSession session) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            MessagePacker packer = MessagePack.newDefaultPacker(baos);
            packer.packArrayHeader(1);
            packer.packInt(6);
            packer.close();
            session.sendBinary(encodeLengthPrefixed(baos.toByteArray()));
        } catch (Exception e) {
            logger.debug("Failed to send ping: {}", e.getMessage());
        }
    }

    private void broadcastPing() {
        for (ClientSession s : sessions.values()) {
            if (s.handshaken) {
                sendPing(s);
            }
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
}
