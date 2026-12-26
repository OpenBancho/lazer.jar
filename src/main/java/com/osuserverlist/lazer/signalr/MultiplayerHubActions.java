package com.osuserverlist.lazer.signalr;

import com.osuserverlist.lazer.models.MultiplayerRoomData.BeatmapAvailability;
import com.osuserverlist.lazer.models.MultiplayerRoomData.PlaylistItem;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Room;
import com.osuserverlist.lazer.models.MultiplayerRoomData.RoomSettings;
import com.osuserverlist.lazer.models.MultiplayerRoomData.RoomState;
import com.osuserverlist.lazer.models.MultiplayerRoomData.RoomUser;
import com.osuserverlist.lazer.models.MultiplayerRoomData.UserState;
import com.osuserverlist.lazer.multiplayer.MultiplayerManager;
import com.osuserverlist.lazer.signalr.MultiplayerHub.ClientSession;
import org.msgpack.core.MessageFormat;
import org.msgpack.core.MessageUnpacker;
import org.msgpack.value.ArrayValue;
import org.msgpack.value.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.osuserverlist.lazer.signalr.MultiplayerHubCodec.*;

/** Room, playlist, and match state mutations invoked over {@link MultiplayerHub}. */
class MultiplayerHubActions {
    private static final Logger logger = LoggerFactory.getLogger(MultiplayerHubActions.class);

    private static final Set<String> HOST_ONLY_TARGETS = Set.of(
            "changesettings", "startmatch", "abortmatch", "abortgameplay", "transferhost", "kickuser");

    private final MultiplayerHub hub;
    private final MultiplayerManager multiplayerManager;

    MultiplayerHubActions(MultiplayerHub hub, MultiplayerManager multiplayerManager) {
        this.hub = hub;
        this.multiplayerManager = multiplayerManager;
    }

    void handleHubInvocation(ClientSession session, String invocationId, String target,
                             MessageUnpacker unpacker, int argCount) throws IOException {
        logger.info("MultiplayerHub invoke target={} id={} userId={}", target, invocationId, session.userId);

        if (session.userId <= 0) {
            if (invocationId != null) {
                hub.sendVoidCompletion(session, invocationId);
            }
            return;
        }

        if (HOST_ONLY_TARGETS.contains(target.toLowerCase(Locale.ROOT))) {
            Room guarded = multiplayerManager.getRoom(session.currentRoomId);
            if (guarded == null || !guarded.users.containsKey(session.userId) || guarded.hostUserId != session.userId) {
                logger.warn("MultiplayerHub: user {} tried {} without being the host", session.userId, target);
                if (invocationId != null) {
                    hub.sendVoidCompletion(session, invocationId);
                }
                return;
            }
        }

        if ("CreateRoom".equalsIgnoreCase(target)) {
            handleCreateRoom(session, invocationId, unpacker, argCount);
            return;
        }
        if ("JoinRoom".equalsIgnoreCase(target) || "JoinRoomWithPassword".equalsIgnoreCase(target)) {
            handleJoinRoom(session, invocationId, unpacker, argCount);
            return;
        }
        if ("LeaveRoom".equalsIgnoreCase(target)) {
            if (session.currentRoomId > 0) {
                handleUserLeaveRoom(session.currentRoomId, session.userId);
                session.currentRoomId = 0;
            }
            if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
            return;
        }
        if ("ChangeSettings".equalsIgnoreCase(target)) {
            handleChangeSettings(session, invocationId, unpacker, argCount);
            return;
        }
        if ("ChangeState".equalsIgnoreCase(target)) {
            handleChangeState(session, invocationId, unpacker, argCount);
            return;
        }
        if ("ChangeBeatmapAvailability".equalsIgnoreCase(target)) {
            handleChangeBeatmapAvailability(session, invocationId, unpacker, argCount);
            return;
        }
        if ("ChangeUserMods".equalsIgnoreCase(target)) {
            handleChangeUserMods(session, invocationId, unpacker, argCount);
            return;
        }
        if ("ChangeUserStyle".equalsIgnoreCase(target)) {
            handleChangeUserStyle(session, invocationId, unpacker, argCount);
            return;
        }
        if ("VoteToSkipIntro".equalsIgnoreCase(target)) {
            handleVoteToSkipIntro(session, invocationId);
            return;
        }
        if ("AddPlaylistItem".equalsIgnoreCase(target)) {
            handleAddPlaylistItem(session, invocationId, unpacker, argCount);
            return;
        }
        if ("EditPlaylistItem".equalsIgnoreCase(target)) {
            handleEditPlaylistItem(session, invocationId, unpacker, argCount);
            return;
        }
        if ("RemovePlaylistItem".equalsIgnoreCase(target)) {
            handleRemovePlaylistItem(session, invocationId, unpacker, argCount);
            return;
        }
        if ("StartMatch".equalsIgnoreCase(target)) {
            handleStartMatch(session, invocationId);
            return;
        }
        if ("AbortMatch".equalsIgnoreCase(target) || "AbortGameplay".equalsIgnoreCase(target)) {
            handleAbortMatch(session, invocationId);
            return;
        }
        if ("TransferHost".equalsIgnoreCase(target)) {
            handleTransferHost(session, invocationId, unpacker, argCount);
            return;
        }
        if ("KickUser".equalsIgnoreCase(target)) {
            handleKickUser(session, invocationId, unpacker, argCount);
            return;
        }
        if ("InvitePlayer".equalsIgnoreCase(target)) {
            handleInvitePlayer(session, invocationId, unpacker, argCount);
            return;
        }

        if (invocationId != null) {
            hub.sendVoidCompletion(session, invocationId);
        }
    }

    private void handleCreateRoom(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        String name = "Multiplayer Room";
        String password = "";
        int matchType = 1;
        int queueMode = 0;
        int beatmapId = 1;
        String checksum = "";
        int rulesetId = 0;
        List<Map<String, Object>> requiredMods = new ArrayList<>();
        List<Map<String, Object>> allowedMods = new ArrayList<>();

        if (argCount > 0 && unpacker.hasNext()) {
            try {
                Value v = unpacker.unpackValue();
                if (v.isArrayValue()) {
                    ArrayValue roomArr = v.asArrayValue();
                    if (roomArr.size() > 2 && !roomArr.get(2).isNilValue() && roomArr.get(2).isArrayValue()) {
                        ArrayValue sArr = roomArr.get(2).asArrayValue();
                        if (sArr.size() > 0 && !sArr.get(0).isNilValue()) name = sArr.get(0).asStringValue().asString();
                        if (sArr.size() > 2 && !sArr.get(2).isNilValue()) password = sArr.get(2).asStringValue().asString();
                        if (sArr.size() > 3 && !sArr.get(3).isNilValue()) matchType = sArr.get(3).asIntegerValue().asInt();
                        if (sArr.size() > 4 && !sArr.get(4).isNilValue()) queueMode = sArr.get(4).asIntegerValue().asInt();
                    }
                    if (roomArr.size() > 6 && !roomArr.get(6).isNilValue() && roomArr.get(6).isArrayValue()) {
                        ArrayValue plArr = roomArr.get(6).asArrayValue();
                        if (plArr.size() > 0) {
                            PlaylistItem item = parsePlaylistItem(plArr.get(0));
                            if (item != null) {
                                if (item.beatmapId > 0) beatmapId = item.beatmapId;
                                if (item.beatmapChecksum != null && !item.beatmapChecksum.isBlank()) {
                                    checksum = item.beatmapChecksum;
                                }
                                rulesetId = item.rulesetId;
                                if (item.requiredMods != null) requiredMods.addAll(item.requiredMods);
                                if (item.allowedMods != null) allowedMods.addAll(item.allowedMods);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                logger.warn("Error unpacking CreateRoom payload: {}", e.getMessage());
            }
        }

        Room room = multiplayerManager.createRoom(session.userId, name, password, matchType, queueMode,
                beatmapId, checksum, rulesetId, requiredMods, allowedMods, "realtime");

        session.currentRoomId = room.roomId;
        if (invocationId != null) {
            hub.sendRoomCompletion(session, invocationId, room);
        }
    }

    private void handleJoinRoom(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        long roomId = 0;
        String password = "";
        if (argCount > 0 && unpacker.hasNext()) roomId = unpacker.unpackLong();
        if (argCount > 1 && unpacker.hasNext()) password = unpacker.unpackString();

        Room room = multiplayerManager.joinRoom(roomId, session.userId, password);
        if (room != null) {
            session.currentRoomId = room.roomId;
            if (invocationId != null) hub.sendRoomCompletion(session, invocationId, room);

            RoomUser joinedUser = room.users.get(session.userId);
            if (joinedUser != null) {
                hub.broadcastToRoomExcept(room, session.userId, "UserJoined", 1, packer -> packRoomUser(packer, joinedUser));
            }
        } else if (invocationId != null) {
            hub.sendErrorCompletion(session, invocationId, "Failed to join room");
        }
    }

    private void handleChangeSettings(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null && argCount > 0 && unpacker.hasNext()) {
            try {
                Value v = unpacker.unpackValue();
                RoomSettings newSettings = parseRoomSettings(v);
                if (newSettings != null) {
                    int oldQueueMode = room.settings.queueMode;
                    if (newSettings.name != null && !newSettings.name.isBlank()) {
                        room.settings.name = newSettings.name;
                    }
                    room.settings.password = newSettings.password != null ? newSettings.password : "";
                    room.settings.matchType = newSettings.matchType;
                    room.settings.queueMode = newSettings.queueMode;
                    room.settings.autoStartDurationMs = newSettings.autoStartDurationMs;
                    room.settings.autoSkip = newSettings.autoSkip;
                    room.settings.maxParticipants = newSettings.maxParticipants;
                    if (newSettings.playlistItemId > 0 && room.hasPlaylistItem(newSettings.playlistItemId)) {
                        room.settings.playlistItemId = newSettings.playlistItemId;
                    }

                    if (oldQueueMode != newSettings.queueMode) updatePlaylistOrder(room);
                    updateCurrentItem(room);
                }
            } catch (Exception e) {
                logger.warn("Failed to unpack settings: {}", e.getMessage());
            }

            if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
            hub.broadcastToRoom(room, "SettingsChanged", 1, packer -> packRoomSettings(packer, room.settings));
        } else if (invocationId != null) {
            hub.sendVoidCompletion(session, invocationId);
        }
    }

    private void handleChangeState(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null && argCount > 0 && unpacker.hasNext()) {
            int stateInt = unpacker.unpackInt();
            UserState newState = UserState.fromInt(stateInt);
            multiplayerManager.changeUserState(room.roomId, session.userId, newState);

            if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
            hub.broadcastToRoom(room, "UserStateChanged", 2, packer -> {
                packer.packInt(session.userId);
                packer.packInt(newState.value);
            });

            if (room.state == RoomState.WAITING_FOR_LOAD) {
                if (allReadyForGameplay(room) && (newState == UserState.READY_FOR_GAMEPLAY || newState == UserState.LOADED)) {
                    startGameplay(room);
                }
            }

            if ((room.state == RoomState.PLAYING || room.state == RoomState.WAITING_FOR_LOAD)
                    && (newState == UserState.FINISHED_PLAY || newState == UserState.RESULTS)) {
                if (allFinishedGameplay(room)) {
                    completeGameplay(room);
                }
            }

            if ((newState == UserState.IDLE || newState == UserState.READY) && room.state != RoomState.OPEN) {
                boolean anyonePlaying = false;
                for (RoomUser u : room.users.values()) {
                    if (u.state == UserState.PLAYING || u.state == UserState.WAITING_FOR_LOAD
                            || u.state == UserState.LOADED || u.state == UserState.READY_FOR_GAMEPLAY) {
                        anyonePlaying = true;
                        break;
                    }
                }
                if (!anyonePlaying) {
                    room.state = RoomState.OPEN;
                    hub.broadcastToRoom(room, "RoomStateChanged", 1, packer -> packer.packInt(RoomState.OPEN.value));
                }
            }
        } else if (invocationId != null) {
            hub.sendVoidCompletion(session, invocationId);
        }
    }

    private void handleChangeBeatmapAvailability(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null && argCount > 0 && unpacker.hasNext()) {
            BeatmapAvailability ba = new BeatmapAvailability();
            try {
                int arrLen = unpacker.unpackArrayHeader();
                if (arrLen >= 1) ba.state = unpacker.unpackInt();
                if (arrLen >= 2) {
                    if (unpacker.getNextFormat() == MessageFormat.NIL) unpacker.unpackNil();
                    else ba.downloadProgress = unpacker.unpackDouble();
                }
            } catch (Exception ignored) {}
            multiplayerManager.changeBeatmapAvailability(room.roomId, session.userId, ba);

            if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
            hub.broadcastToRoom(room, "UserBeatmapAvailabilityChanged", 2, packer -> {
                packer.packInt(session.userId);
                packBeatmapAvailability(packer, ba);
            });
        } else if (invocationId != null) {
            hub.sendVoidCompletion(session, invocationId);
        }
    }

    private void handleChangeUserMods(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null && argCount > 0 && unpacker.hasNext()) {
            try {
                Value v = unpacker.unpackValue();
                List<Map<String, Object>> mods = parseMods(v);
                multiplayerManager.changeUserMods(room.roomId, session.userId, mods);
                if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
                hub.broadcastToRoom(room, "UserModsChanged", 2, packer -> {
                    packer.packInt(session.userId);
                    packMods(packer, mods);
                });
                return;
            } catch (Exception e) {
                logger.debug("Failed to handle ChangeUserMods: {}", e.getMessage());
            }
        }
        if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
    }

    private void handleChangeUserStyle(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null) {
            Integer beatmapId = null;
            Integer rulesetId = null;
            try {
                if (argCount > 0 && unpacker.hasNext()) {
                    Value v1 = unpacker.unpackValue();
                    if (!v1.isNilValue()) beatmapId = v1.asIntegerValue().asInt();
                }
                if (argCount > 1 && unpacker.hasNext()) {
                    Value v2 = unpacker.unpackValue();
                    if (!v2.isNilValue()) rulesetId = v2.asIntegerValue().asInt();
                }
            } catch (Exception ignored) {}
            multiplayerManager.changeUserStyle(room.roomId, session.userId, beatmapId, rulesetId);
            if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
            final Integer fbm = beatmapId;
            final Integer frs = rulesetId;
            hub.broadcastToRoom(room, "UserStyleChanged", 3, packer -> {
                packer.packInt(session.userId);
                if (fbm != null) packer.packInt(fbm); else packer.packNil();
                if (frs != null) packer.packInt(frs); else packer.packNil();
            });
            return;
        }
        if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
    }

    private void handleVoteToSkipIntro(ClientSession session, String invocationId) {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null) {
            RoomUser u = room.users.get(session.userId);
            if (u != null) {
                u.votedToSkipIntro = true;
                if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
                hub.broadcastToRoom(room, "UserVotedToSkipIntro", 2, packer -> {
                    packer.packInt(session.userId);
                    packer.packBoolean(true);
                });
                checkVoteToSkipIntro(room);
                return;
            }
        }
        if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
    }

    private void handleAddPlaylistItem(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null && argCount > 0 && unpacker.hasNext()) {
            try {
                PlaylistItem item = parsePlaylistItem(unpacker.unpackValue());
                if (item != null) {
                    PlaylistItem added = multiplayerManager.addPlaylistItem(room.roomId, session.userId, item);
                    if (added != null) {
                        if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
                        hub.broadcastToRoom(room, "PlaylistItemAdded", 1, packer -> packPlaylistItem(packer, added));
                        updatePlaylistOrder(room);
                        updateCurrentItem(room);
                        return;
                    }
                }
            } catch (Exception e) {
                logger.warn("Failed to add playlist item: {}", e.getMessage());
            }
        }
        if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
    }

    private void handleEditPlaylistItem(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null && argCount > 0 && unpacker.hasNext()) {
            try {
                PlaylistItem item = parsePlaylistItem(unpacker.unpackValue());
                if (item != null) {
                    PlaylistItem edited = multiplayerManager.editPlaylistItem(room.roomId, session.userId, item);
                    if (edited != null) {
                        if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
                        hub.broadcastToRoom(room, "PlaylistItemChanged", 1, packer -> packPlaylistItem(packer, edited));
                        if (room.settings.playlistItemId == edited.id) {
                            unreadyAll(room);
                        }
                        return;
                    }
                }
            } catch (Exception e) {
                logger.warn("Failed to edit playlist item: {}", e.getMessage());
            }
        }
        if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
    }

    private void handleRemovePlaylistItem(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null && argCount > 0 && unpacker.hasNext()) {
            try {
                long itemId = unpacker.unpackLong();
                PlaylistItem itemToRemove = null;
                for (PlaylistItem it : room.playlist) {
                    if (it.id == itemId) {
                        itemToRemove = it;
                        break;
                    }
                }
                if (itemToRemove == null) {
                    if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
                    return;
                }
                if (itemToRemove.ownerId != session.userId && room.hostUserId != session.userId) {
                    logger.warn("User {} not allowed to remove playlist item {} in room {}", session.userId, itemId, room.roomId);
                    if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
                    return;
                }

                List<PlaylistItem> remainingActive = new ArrayList<>();
                for (PlaylistItem it : room.playlist) {
                    if (!it.expired && it.id != itemId) remainingActive.add(it);
                }

                if (remainingActive.isEmpty()) {
                    PlaylistItem duplicate = copyPlaylistItem(itemToRemove);
                    PlaylistItem added = multiplayerManager.addPlaylistItem(room.roomId, room.hostUserId, duplicate);
                    if (added != null) {
                        remainingActive.add(added);
                        hub.broadcastToRoom(room, "PlaylistItemAdded", 1, packer -> packPlaylistItem(packer, added));
                    }
                }

                if (room.settings.playlistItemId == itemId && !remainingActive.isEmpty()) {
                    room.settings.playlistItemId = remainingActive.get(0).id;
                    hub.broadcastToRoom(room, "SettingsChanged", 1, packer -> packRoomSettings(packer, room.settings));
                    unreadyAll(room);
                }

                if (multiplayerManager.removePlaylistItem(room.roomId, session.userId, itemId)) {
                    if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
                    hub.broadcastToRoom(room, "PlaylistItemRemoved", 1, packer -> packer.packLong(itemId));
                    updatePlaylistOrder(room);
                    return;
                }
            } catch (Exception e) {
                logger.warn("Failed to remove playlist item: {}", e.getMessage());
            }
        }
        if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
    }

    private void handleStartMatch(ClientSession session, String invocationId) {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null) {
            multiplayerManager.startMatch(room.roomId, session.userId);
            if (invocationId != null) hub.sendVoidCompletion(session, invocationId);

            room.introSkipPassed = false;
            for (RoomUser u : room.users.values()) {
                u.votedToSkipIntro = false;
                if (u.state != UserState.SPECTATING) {
                    u.state = UserState.WAITING_FOR_LOAD;
                    hub.broadcastToRoom(room, "UserStateChanged", 2, packer -> {
                        packer.packInt(u.userId);
                        packer.packInt(UserState.WAITING_FOR_LOAD.value);
                    });
                }
            }

            hub.broadcastToRoom(room, "RoomStateChanged", 1, packer -> packer.packInt(RoomState.WAITING_FOR_LOAD.value));
            hub.broadcastToRoom(room, "LoadRequested", 0, null);
        } else if (invocationId != null) {
            hub.sendVoidCompletion(session, invocationId);
        }
    }

    private void handleAbortMatch(ClientSession session, String invocationId) {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null) {
            multiplayerManager.abortMatch(room.roomId);
            for (RoomUser u : room.users.values()) {
                u.state = UserState.IDLE;
                hub.broadcastToRoom(room, "UserStateChanged", 2, packer -> {
                    packer.packInt(u.userId);
                    packer.packInt(UserState.IDLE.value);
                });
            }
            room.state = RoomState.OPEN;
            hub.broadcastToRoom(room, "RoomStateChanged", 1, packer -> packer.packInt(RoomState.OPEN.value));
            hub.broadcastToRoom(room, "GameplayAborted", 1, packer -> packer.packInt(0));
        }
        if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
    }

    private void handleTransferHost(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null && argCount > 0 && unpacker.hasNext()) {
            int targetId = unpacker.unpackInt();
            boolean ok = multiplayerManager.transferHost(room.roomId, session.userId, targetId);
            if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
            if (ok) hub.broadcastToRoom(room, "HostChanged", 1, packer -> packer.packInt(targetId));
        } else if (invocationId != null) {
            hub.sendVoidCompletion(session, invocationId);
        }
    }

    private void handleKickUser(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null && argCount > 0 && unpacker.hasNext()) {
            int targetId = unpacker.unpackInt();
            RoomUser kicked = multiplayerManager.kickUser(room.roomId, session.userId, targetId);
            if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
            if (kicked != null) {
                hub.broadcastToRoom(room, "UserKicked", 1, packer -> packRoomUser(packer, kicked));
                ClientSession kickedSession = hub.getUserSession(targetId);
                if (kickedSession != null && kickedSession.handshaken) {
                    kickedSession.currentRoomId = 0;
                    hub.sendInvocation(kickedSession, "UserKicked", 1, packer -> packRoomUser(packer, kicked));
                }
            }
        } else if (invocationId != null) {
            hub.sendVoidCompletion(session, invocationId);
        }
    }

    private void handleInvitePlayer(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null && argCount > 0 && unpacker.hasNext()) {
            int targetId = unpacker.unpackInt();
            ClientSession targetSession = hub.getUserSession(targetId);
            if (targetSession != null && targetSession.handshaken) {
                hub.sendInvocation(targetSession, "Invited", 3, packer -> {
                    packer.packInt(session.userId);
                    packer.packLong(room.roomId);
                    packer.packString(room.settings.password != null ? room.settings.password : "");
                });
            }
        }
        if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
    }

    void handleUserLeaveRoom(long roomId, int userId) {
        Room room = multiplayerManager.getRoom(roomId);
        if (room == null) return;

        RoomUser left = multiplayerManager.leaveRoom(roomId, userId);
        if (left == null) return;

        hub.broadcastToRoom(room, "UserLeft", 1, packer -> packRoomUser(packer, left));
        if (room.hostUserId > 0) {
            hub.broadcastToRoom(room, "HostChanged", 1, packer -> packer.packInt(room.hostUserId));
        }
        if (room.state == RoomState.WAITING_FOR_LOAD && !room.users.isEmpty()) {
            if (allReadyForGameplay(room)) startGameplay(room);
        } else if (room.state == RoomState.PLAYING && !room.users.isEmpty()) {
            if (allFinishedGameplay(room)) completeGameplay(room);
            else checkVoteToSkipIntro(room);
        }
    }

    void finishCurrentPlaylistItem(Room room) {
        if (room == null) return;
        PlaylistItem current = room.getCurrentPlaylistItem();
        if (current == null) return;

        current.expired = true;
        current.playedAt = System.currentTimeMillis();
        hub.broadcastToRoom(room, "PlaylistItemChanged", 1, packer -> packPlaylistItem(packer, current));

        updatePlaylistOrder(room);
        updateCurrentItem(room);
    }

    void updatePlaylistOrder(Room room) {
        if (room == null || room.playlist.isEmpty()) return;

        List<PlaylistItem> activeItems = new ArrayList<>();
        for (PlaylistItem it : room.playlist) {
            if (!it.expired) activeItems.add(it);
        }

        if (room.settings.queueMode == 2) {
            Map<Integer, List<PlaylistItem>> byOwner = new LinkedHashMap<>();
            for (PlaylistItem it : activeItems) {
                byOwner.computeIfAbsent(it.ownerId, k -> new ArrayList<>()).add(it);
            }
            List<PlaylistItem> roundRobin = new ArrayList<>();
            int maxPerUser = 0;
            for (List<PlaylistItem> list : byOwner.values()) {
                maxPerUser = Math.max(maxPerUser, list.size());
            }
            for (int i = 0; i < maxPerUser; i++) {
                for (List<PlaylistItem> list : byOwner.values()) {
                    if (i < list.size()) roundRobin.add(list.get(i));
                }
            }
            activeItems = roundRobin;
        } else {
            activeItems.sort(Comparator.comparingLong(a -> a.id));
        }

        for (int i = 0; i < activeItems.size(); i++) {
            PlaylistItem it = activeItems.get(i);
            if (it.playlistOrder != i) {
                it.playlistOrder = i;
                hub.broadcastToRoom(room, "PlaylistItemChanged", 1, packer -> packPlaylistItem(packer, it));
            }
        }
    }

    PlaylistItem updateCurrentItem(Room room) {
        if (room == null || room.playlist.isEmpty()) return null;

        PlaylistItem nextItem = null;
        for (PlaylistItem it : room.playlist) {
            if (!it.expired && (nextItem == null || it.playlistOrder < nextItem.playlistOrder)) {
                nextItem = it;
            }
        }

        if (nextItem == null) {
            PlaylistItem lastPlayed = room.playlist.get(room.playlist.size() - 1);
            nextItem = multiplayerManager.addPlaylistItem(room.roomId, room.hostUserId, copyPlaylistItem(lastPlayed));
            if (nextItem != null) {
                PlaylistItem finalNext = nextItem;
                hub.broadcastToRoom(room, "PlaylistItemAdded", 1, packer -> packPlaylistItem(packer, finalNext));
            }
        }

        if (nextItem != null && room.settings.playlistItemId != nextItem.id) {
            long oldId = room.settings.playlistItemId;
            room.settings.playlistItemId = nextItem.id;
            hub.broadcastToRoom(room, "SettingsChanged", 1, packer -> packRoomSettings(packer, room.settings));
            if (oldId > 0 && oldId != nextItem.id) unreadyAll(room);
        }

        return nextItem;
    }

    private void checkVoteToSkipIntro(Room room) {
        if (room == null || room.introSkipPassed) return;
        if (room.settings != null && room.settings.autoSkip) {
            room.introSkipPassed = true;
            hub.broadcastToRoom(room, "VoteToSkipIntroPassed", 0, null);
            return;
        }
        int countTotal = 0;
        int countSkipped = 0;
        for (RoomUser u : room.users.values()) {
            if (u.state == UserState.PLAYING || u.state == UserState.READY_FOR_GAMEPLAY || u.state == UserState.LOADED) {
                countTotal++;
                if (u.votedToSkipIntro) countSkipped++;
            }
        }
        if (countTotal == 0) {
            for (RoomUser u : room.users.values()) {
                if (u.state != UserState.SPECTATING) {
                    countTotal++;
                    if (u.votedToSkipIntro) countSkipped++;
                }
            }
        }
        if (countTotal > 0 && countSkipped >= countTotal / 2 + 1) {
            room.introSkipPassed = true;
            hub.broadcastToRoom(room, "VoteToSkipIntroPassed", 0, null);
        }
    }

    private boolean allReadyForGameplay(Room room) {
        for (RoomUser u : room.users.values()) {
            if (u.state != UserState.READY_FOR_GAMEPLAY && u.state != UserState.LOADED && u.state != UserState.SPECTATING) {
                return false;
            }
        }
        return true;
    }

    private boolean allFinishedGameplay(Room room) {
        for (RoomUser u : room.users.values()) {
            if (u.state == UserState.PLAYING || u.state == UserState.WAITING_FOR_LOAD
                    || u.state == UserState.READY_FOR_GAMEPLAY || u.state == UserState.LOADED) {
                return false;
            }
        }
        return true;
    }

    private void startGameplay(Room room) {
        for (RoomUser u : room.users.values()) {
            if (u.state == UserState.READY_FOR_GAMEPLAY || u.state == UserState.LOADED) {
                u.state = UserState.PLAYING;
                hub.broadcastToRoom(room, "UserStateChanged", 2, packer -> {
                    packer.packInt(u.userId);
                    packer.packInt(UserState.PLAYING.value);
                });
            }
        }
        room.state = RoomState.PLAYING;
        hub.broadcastToRoom(room, "RoomStateChanged", 1, packer -> packer.packInt(RoomState.PLAYING.value));
        hub.broadcastToRoom(room, "GameplayStarted", 0, null);
        checkVoteToSkipIntro(room);
    }

    private void completeGameplay(Room room) {
        for (RoomUser u : room.users.values()) {
            if (u.state == UserState.FINISHED_PLAY) {
                u.state = UserState.RESULTS;
                hub.broadcastToRoom(room, "UserStateChanged", 2, packer -> {
                    packer.packInt(u.userId);
                    packer.packInt(UserState.RESULTS.value);
                });
            }
        }
        room.state = RoomState.OPEN;
        hub.broadcastToRoom(room, "RoomStateChanged", 1, packer -> packer.packInt(RoomState.OPEN.value));
        hub.broadcastToRoom(room, "ResultsReady", 0, null);
        finishCurrentPlaylistItem(room);
    }

    private void unreadyAll(Room room) {
        for (RoomUser u : room.users.values()) {
            if (u.state == UserState.READY) {
                u.state = UserState.IDLE;
                hub.broadcastToRoom(room, "UserStateChanged", 2, packer -> {
                    packer.packInt(u.userId);
                    packer.packInt(UserState.IDLE.value);
                });
            }
        }
    }

    private static PlaylistItem copyPlaylistItem(PlaylistItem src) {
        PlaylistItem copy = new PlaylistItem();
        copy.beatmapId = src.beatmapId;
        copy.beatmapChecksum = src.beatmapChecksum;
        copy.rulesetId = src.rulesetId;
        copy.requiredMods.addAll(src.requiredMods);
        copy.allowedMods.addAll(src.allowedMods);
        copy.starRating = src.starRating;
        copy.freestyle = src.freestyle;
        return copy;
    }
}
