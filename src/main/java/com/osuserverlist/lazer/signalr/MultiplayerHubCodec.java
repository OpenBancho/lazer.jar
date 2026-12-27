package com.osuserverlist.lazer.signalr;

import com.osuserverlist.lazer.models.MultiplayerRoomData.BeatmapAvailability;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Countdown;
import com.osuserverlist.lazer.models.MultiplayerRoomData.PlaylistItem;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Room;
import com.osuserverlist.lazer.models.MultiplayerRoomData.RoomSettings;
import com.osuserverlist.lazer.models.MultiplayerRoomData.RoomUser;
import org.msgpack.core.MessagePacker;
import org.msgpack.value.ArrayValue;
import org.msgpack.value.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** MessagePack and SignalR varint framing helpers for {@link MultiplayerHub}. */
public final class MultiplayerHubCodec {
    private static final Logger logger = LoggerFactory.getLogger(MultiplayerHubCodec.class);

    private MultiplayerHubCodec() {}

    public static void packMultiplayerRoom(MessagePacker packer, Room room) throws IOException {
        packer.packArrayHeader(9);

        // Key 0: RoomID
        packer.packLong(room.roomId);

        // Key 1: State
        packer.packInt(room.state.value);

        // Key 2: Settings
        packRoomSettings(packer, room.settings);

        // Key 3: Users list
        packer.packArrayHeader(room.users.size());
        for (RoomUser u : room.users.values()) {
            packRoomUser(packer, u, room.settings.matchType);
        }

        // Key 4: Host
        RoomUser host = room.users.get(room.hostUserId);
        if (host != null) {
            packRoomUser(packer, host, room.settings.matchType);
        } else {
            packer.packNil();
        }

        // Key 5: MatchState (union tag 0 = TeamVersusRoomState when matchType == 2)
        if (room.matchState != null) {
            MatchmakingCodec.packState(packer, room.matchState);
        } else if (room.settings.matchType == 2) {
            packTeamVersusRoomState(packer);
        } else {
            packer.packNil();
        }

        // Key 6: Playlist
        packer.packArrayHeader(room.playlist.size());
        for (PlaylistItem item : room.playlist) {
            packPlaylistItem(packer, item);
        }

        // Key 7: ActiveCountdowns
        long now = System.currentTimeMillis();
        packer.packArrayHeader(room.activeCountdowns.size());
        for (Countdown cd : room.activeCountdowns) {
            packCountdown(packer, cd, now);
        }

        // Key 8: ChannelID
        packer.packInt(room.channelId);
    }

    public static void packTeamVersusRoomState(MessagePacker packer) throws IOException {
        packer.packArrayHeader(2);
        packer.packInt(0); // MatchRoomState union tag for TeamVersusRoomState
        packer.packArrayHeader(1);
        packer.packMapHeader(2);
        packer.packInt(0);
        packer.packString("Red");
        packer.packInt(1);
        packer.packString("Blue");
    }

    public static void packTeamVersusUserState(MessagePacker packer, int team) throws IOException {
        packer.packArrayHeader(2);
        packer.packInt(0); // MatchUserState union tag for TeamVersusUserState
        packer.packArrayHeader(1);
        packer.packInt(team);
    }

    public static void packCountdown(MessagePacker packer, Countdown cd, long nowMs) throws IOException {
        long remainingMs = Math.max(0L, cd.endsAtMs - nowMs);
        packer.packArrayHeader(2);
        packer.packInt(cd.typeTag());
        boolean hasStage = cd.typeTag() >= 3;
        packer.packArrayHeader(hasStage ? 3 : 2);
        packer.packInt(cd.id);
        packer.packLong(remainingMs * 10_000L); // TimeSpan ticks
        if (hasStage) packer.packInt(cd.stage);
    }

    public static void packRoomSettings(MessagePacker packer, RoomSettings s) throws IOException {
        packer.packArrayHeader(8);
        packer.packString(s.name != null ? s.name : "Multiplayer Room"); // 0: Name
        packer.packLong(s.playlistItemId); // 1: PlaylistItemId
        packer.packString(s.password != null ? s.password : ""); // 2: Password
        packer.packInt(s.matchType); // 3: MatchType
        packer.packInt(s.queueMode); // 4: QueueMode
        packer.packLong(s.autoStartDurationMs * 10000L); // 5: AutoStartDuration (ticks)
        packer.packBoolean(s.autoSkip); // 6: AutoSkip
        if (s.maxParticipants != null) packer.packInt(s.maxParticipants); // 7: MaxParticipants
        else packer.packNil();
    }

    public static RoomSettings parseRoomSettings(Value v) {
        if (v == null) return null;
        RoomSettings s = new RoomSettings();
        try {
            if (v.isArrayValue()) {
                ArrayValue arr = v.asArrayValue();
                if (arr.size() > 0 && !arr.get(0).isNilValue()) s.name = arr.get(0).asStringValue().asString();
                if (arr.size() > 1 && !arr.get(1).isNilValue()) s.playlistItemId = arr.get(1).asIntegerValue().asLong();
                if (arr.size() > 2 && !arr.get(2).isNilValue()) s.password = arr.get(2).asStringValue().asString();
                if (arr.size() > 3 && !arr.get(3).isNilValue()) s.matchType = arr.get(3).asIntegerValue().asInt();
                if (arr.size() > 4 && !arr.get(4).isNilValue()) s.queueMode = arr.get(4).asIntegerValue().asInt();
                if (arr.size() > 5 && !arr.get(5).isNilValue()) s.autoStartDurationMs = arr.get(5).asIntegerValue().asLong() / 10000L;
                if (arr.size() > 6 && !arr.get(6).isNilValue()) s.autoSkip = arr.get(6).asBooleanValue().getBoolean();
                if (arr.size() > 7 && !arr.get(7).isNilValue()) s.maxParticipants = arr.get(7).asIntegerValue().asInt();
            } else if (v.isMapValue()) {
                Map<Value, Value> map = v.asMapValue().map();
                for (Map.Entry<Value, Value> entry : map.entrySet()) {
                    String key = entry.getKey().asStringValue().asString().toLowerCase();
                    Value val = entry.getValue();
                    if (key.equals("name") && !val.isNilValue()) s.name = val.asStringValue().asString();
                    else if (key.equals("playlistitemid") && !val.isNilValue()) s.playlistItemId = val.asIntegerValue().asLong();
                    else if (key.equals("password") && !val.isNilValue()) s.password = val.asStringValue().asString();
                    else if (key.equals("matchtype") && !val.isNilValue()) s.matchType = val.asIntegerValue().asInt();
                    else if (key.equals("queuemode") && !val.isNilValue()) s.queueMode = val.asIntegerValue().asInt();
                    else if (key.equals("autostartduration") && !val.isNilValue()) s.autoStartDurationMs = val.asIntegerValue().asLong() / 10000L;
                    else if (key.equals("autoskip") && !val.isNilValue()) s.autoSkip = val.asBooleanValue().getBoolean();
                    else if (key.equals("maxparticipants") && !val.isNilValue()) s.maxParticipants = val.asIntegerValue().asInt();
                }
            }
        } catch (Exception e) {
            logger.warn("Error parsing RoomSettings: {}", e.getMessage());
        }
        return s;
    }

    public static void packRoomUser(MessagePacker packer, RoomUser u) throws IOException {
        packRoomUser(packer, u, 1);
    }

    public static void packRoomUser(MessagePacker packer, RoomUser u, int matchType) throws IOException {
        packer.packArrayHeader(9);
        packer.packInt(u.userId); // 0: UserID
        packer.packInt(u.state.value); // 1: State

        // 2: BeatmapAvailability
        packer.packArrayHeader(2);
        packer.packInt(u.beatmapAvailability.state);
        if (u.beatmapAvailability.downloadProgress != null) packer.packDouble(u.beatmapAvailability.downloadProgress);
        else packer.packNil();

        // 3: Mods
        packMods(packer, u.mods);

        // 4: MatchState (union tag 0 = TeamVersusUserState when matchType == 2)
        if (matchType == 2) {
            packTeamVersusUserState(packer, u.team);
        } else {
            packer.packNil();
        }

        // 5: RulesetId
        if (u.rulesetId != null) packer.packInt(u.rulesetId);
        else packer.packNil();

        // 6: BeatmapId
        if (u.beatmapId != null) packer.packInt(u.beatmapId);
        else packer.packNil();

        // 7: VotedToSkipIntro
        packer.packBoolean(u.votedToSkipIntro);

        // 8: Role
        packer.packInt(u.role);
    }

    public static void packPlaylistItem(MessagePacker packer, PlaylistItem item) throws IOException {
        packer.packArrayHeader(12);
        packer.packLong(item.id); // 0: ID
        packer.packInt(item.ownerId); // 1: OwnerID
        packer.packInt(item.beatmapId); // 2: BeatmapID
        packer.packString(item.beatmapChecksum != null ? item.beatmapChecksum : ""); // 3: BeatmapChecksum
        packer.packInt(item.rulesetId); // 4: RulesetID

        // 5: RequiredMods
        packMods(packer, item.requiredMods);

        // 6: AllowedMods
        packMods(packer, item.allowedMods);

        packer.packBoolean(item.expired); // 7: Expired
        packer.packInt(item.playlistOrder); // 8: PlaylistOrder
        packer.packNil(); // 9: PlayedAt
        packer.packDouble(item.starRating); // 10: StarRating
        packer.packBoolean(item.freestyle); // 11: Freestyle
    }

    public static void packBeatmapAvailability(MessagePacker packer, BeatmapAvailability ba) throws IOException {
        packer.packArrayHeader(2);
        packer.packInt(ba != null ? ba.state : 4);
        if (ba != null && ba.downloadProgress != null) {
            packer.packDouble(ba.downloadProgress);
        } else {
            packer.packNil();
        }
    }

    public static void packMods(MessagePacker packer, List<Map<String, Object>> mods) throws IOException {
        if (mods == null || mods.isEmpty()) {
            packer.packArrayHeader(0);
            return;
        }
        packer.packArrayHeader(mods.size());
        for (Map<String, Object> mod : mods) {
            packAPIMod(packer, mod);
        }
    }

    public static void packAPIMod(MessagePacker packer, Map<String, Object> mod) throws IOException {
        packer.packArrayHeader(2);
        String acronym = "";
        if (mod != null && mod.containsKey("acronym")) {
            Object a = mod.get("acronym");
            if (a != null) acronym = a.toString();
        }
        packer.packString(acronym);
        Object rawSettings = mod != null ? mod.get("settings") : null;
        if (rawSettings instanceof Map<?, ?> settings && !settings.isEmpty()) {
            packer.packMapHeader(settings.size());
            for (Map.Entry<?, ?> entry : settings.entrySet()) {
                packer.packString(String.valueOf(entry.getKey()));
                Object val = entry.getValue();
                if (val == null) {
                    packer.packNil();
                } else if (val instanceof Boolean b) {
                    packer.packBoolean(b);
                } else if (val instanceof Integer i) {
                    packer.packInt(i);
                } else if (val instanceof Long l) {
                    packer.packLong(l);
                } else if (val instanceof Double d) {
                    packer.packDouble(d);
                } else if (val instanceof Float f) {
                    packer.packFloat(f);
                } else if (val instanceof Number n) {
                    packer.packDouble(n.doubleValue());
                } else {
                    packer.packString(val.toString());
                }
            }
        } else {
            packer.packMapHeader(0);
        }
    }

    public static PlaylistItem parsePlaylistItem(Value v) {
        if (v == null) return null;
        PlaylistItem item = new PlaylistItem();
        try {
            if (v.isArrayValue()) {
                ArrayValue arr = v.asArrayValue();
                if (arr.size() > 0 && !arr.get(0).isNilValue()) item.id = arr.get(0).asIntegerValue().asLong();
                if (arr.size() > 1 && !arr.get(1).isNilValue()) item.ownerId = arr.get(1).asIntegerValue().asInt();
                if (arr.size() > 2 && !arr.get(2).isNilValue()) item.beatmapId = arr.get(2).asIntegerValue().asInt();
                if (arr.size() > 3 && !arr.get(3).isNilValue()) item.beatmapChecksum = arr.get(3).asStringValue().asString();
                if (arr.size() > 4 && !arr.get(4).isNilValue()) item.rulesetId = arr.get(4).asIntegerValue().asInt();
                if (arr.size() > 5 && !arr.get(5).isNilValue()) item.requiredMods.addAll(parseMods(arr.get(5)));
                if (arr.size() > 6 && !arr.get(6).isNilValue()) item.allowedMods.addAll(parseMods(arr.get(6)));
                if (arr.size() > 7 && !arr.get(7).isNilValue()) item.expired = arr.get(7).asBooleanValue().getBoolean();
                if (arr.size() > 8 && !arr.get(8).isNilValue()) item.playlistOrder = arr.get(8).asIntegerValue().asInt();
                if (arr.size() > 10 && !arr.get(10).isNilValue()) {
                    if (arr.get(10).isFloatValue()) item.starRating = arr.get(10).asFloatValue().toDouble();
                    else if (arr.get(10).isIntegerValue()) item.starRating = (double) arr.get(10).asIntegerValue().asLong();
                }
                if (arr.size() > 11 && !arr.get(11).isNilValue()) item.freestyle = arr.get(11).asBooleanValue().getBoolean();
            } else if (v.isMapValue()) {
                Map<Value, Value> map = v.asMapValue().map();
                for (Map.Entry<Value, Value> entry : map.entrySet()) {
                    String key = entry.getKey().asStringValue().asString().toLowerCase();
                    Value val = entry.getValue();
                    if (key.equals("id") && !val.isNilValue()) item.id = val.asIntegerValue().asLong();
                    else if (key.equals("ownerid") && !val.isNilValue()) item.ownerId = val.asIntegerValue().asInt();
                    else if (key.equals("beatmapid") && !val.isNilValue()) item.beatmapId = val.asIntegerValue().asInt();
                    else if (key.equals("beatmapchecksum") && !val.isNilValue()) item.beatmapChecksum = val.asStringValue().asString();
                    else if (key.equals("rulesetid") && !val.isNilValue()) item.rulesetId = val.asIntegerValue().asInt();
                    else if (key.equals("requiredmods") && !val.isNilValue()) item.requiredMods.addAll(parseMods(val));
                    else if (key.equals("allowedmods") && !val.isNilValue()) item.allowedMods.addAll(parseMods(val));
                    else if (key.equals("expired") && !val.isNilValue()) item.expired = val.asBooleanValue().getBoolean();
                    else if (key.equals("playlistorder") && !val.isNilValue()) item.playlistOrder = val.asIntegerValue().asInt();
                    else if (key.equals("starrating") && !val.isNilValue()) {
                        if (val.isFloatValue()) item.starRating = val.asFloatValue().toDouble();
                        else if (val.isIntegerValue()) item.starRating = (double) val.asIntegerValue().asLong();
                    } else if (key.equals("freestyle") && !val.isNilValue()) item.freestyle = val.asBooleanValue().getBoolean();
                }
            }
        } catch (Exception e) {
            logger.warn("Error parsing PlaylistItem: {}", e.getMessage());
        }
        return item;
    }

    public static List<Map<String, Object>> parseMods(Value v) {
        List<Map<String, Object>> list = new ArrayList<>();
        if (v == null || !v.isArrayValue()) return list;
        ArrayValue arr = v.asArrayValue();
        for (Value mv : arr) {
            if (mv.isArrayValue()) {
                ArrayValue mArr = mv.asArrayValue();
                if (mArr.size() > 0 && !mArr.get(0).isNilValue()) {
                    String acronym = mArr.get(0).asStringValue().asString();
                    list.add(Map.of("acronym", acronym));
                }
            } else if (mv.isMapValue()) {
                Map<Value, Value> map = mv.asMapValue().map();
                for (Map.Entry<Value, Value> e : map.entrySet()) {
                    if (e.getKey().asStringValue().asString().equalsIgnoreCase("acronym") && !e.getValue().isNilValue()) {
                        list.add(Map.of("acronym", e.getValue().asStringValue().asString()));
                        break;
                    }
                }
            }
        }
        return list;
    }

    public static byte[] encodeLengthPrefixed(byte[] payload) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        writeVarInt(baos, payload.length);
        baos.write(payload, 0, payload.length);
        return baos.toByteArray();
    }

    public static void writeVarInt(ByteArrayOutputStream stream, int value) {
        do {
            byte b = (byte) (value & 0x7F);
            value >>>= 7;
            if (value != 0) {
                b |= 0x80;
            }
            stream.write(b);
        } while (value != 0);
    }

    public static int readVarInt(ByteArrayInputStream stream) {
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
