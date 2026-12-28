package com.osuserverlist.lazer.signalr;

import com.osuserverlist.lazer.database.MatchmakingRepository;
import com.osuserverlist.lazer.models.MultiplayerRoomData.BeatmapAvailability;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Countdown;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static com.osuserverlist.lazer.signalr.MultiplayerHubCodec.*;

/** Room, playlist, and match state mutations invoked over {@link MultiplayerHub}. */
class MultiplayerHubActions {
    private static final Logger logger = LoggerFactory.getLogger(MultiplayerHubActions.class);

    private static final Set<String> HOST_ONLY_TARGETS = Set.of(
            "changesettings", "startmatch", "abortmatch", "transferhost", "kickuser");

    /** What nobody may do in the room of a quick play or ranked play match, where the server decides about the maps. */
    private static final Set<String> NOT_IN_A_MATCH = Set.of(
            "addplaylistitem", "editplaylistitem", "removeplaylistitem", "changeusermods", "changeuserstyle", "inviteplayer");

    private final MultiplayerHub hub;
    private final MultiplayerManager multiplayerManager;
    private final Matchmaking matchmaking;
    private final AtomicInteger nextCountdownId = new AtomicInteger(1);
    private final Map<Long, Map<Integer, ScheduledFuture<?>>> countdownFutures = new ConcurrentHashMap<>();

    MultiplayerHubActions(MultiplayerHub hub, MultiplayerManager multiplayerManager, MatchmakingRepository matchmakingRepository) {
        this.hub = hub;
        this.multiplayerManager = multiplayerManager;
        this.matchmaking = new Matchmaking(hub, this, multiplayerManager, matchmakingRepository);
    }

    Matchmaking matchmaking() {
        return matchmaking;
    }

    private boolean isHostOrReferee(Room room, int userId) {
        if (room == null || !room.users.containsKey(userId)) return false;
        if (room.hostUserId == userId) return true;
        RoomUser u = room.users.get(userId);
        return u != null && u.role == 1;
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
        if (matchmaking.handle(session, invocationId, target, unpacker)) return;

        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room == null || room.matchState == null) {
            handleRoomInvocation(session, invocationId, target, unpacker, argCount);
            return;
        }
        synchronized (matchmaking) {
            if (NOT_IN_A_MATCH.contains(target.toLowerCase(Locale.ROOT))) {
                if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
            } else {
                handleRoomInvocation(session, invocationId, target, unpacker, argCount);
            }
        }
    }

    private void handleRoomInvocation(ClientSession session, String invocationId, String target,
                                      MessageUnpacker unpacker, int argCount) throws IOException {
        if (HOST_ONLY_TARGETS.contains(target.toLowerCase(Locale.ROOT))) {
            Room guarded = multiplayerManager.getRoom(session.currentRoomId);
            if (!isHostOrReferee(guarded, session.userId)) {
                logger.warn("MultiplayerHub: user {} tried {} without host/referee role", session.userId, target);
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
            leaveCurrentRoom(session);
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
        if ("AbortMatch".equalsIgnoreCase(target)) {
            handleAbortMatch(session, invocationId);
            return;
        }
        if ("AbortGameplay".equalsIgnoreCase(target)) {
            handleAbortGameplay(session, invocationId);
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
        if ("SendMatchRequest".equalsIgnoreCase(target)) {
            handleSendMatchRequest(session, invocationId, unpacker, argCount);
            return;
        }

        if (invocationId != null) {
            hub.sendVoidCompletion(session, invocationId);
        }
    }

    private void leaveCurrentRoom(ClientSession session) {
        if (session.currentRoomId > 0) handleUserLeaveRoom(session.currentRoomId, session.userId);
        session.currentRoomId = 0;
    }

    /** The connection is gone, and with it everything the player took part in or waited for. */
    void disconnected(ClientSession session) {
        matchmaking.disconnected(session.userId);
        leaveCurrentRoom(session);
    }

    /** Rooms of matches are only made by the server. */
    private static int playerMatchType(int requested) {
        return requested == 3 || requested == 4 ? 1 : requested;
    }

    private void handleCreateRoom(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        RoomSettings wanted = new RoomSettings();
        PlaylistItem first = new PlaylistItem();
        first.beatmapId = 1;

        if (argCount > 0 && unpacker.hasNext()) {
            try {
                Value v = GameValues.read(unpacker);
                if (v.isArrayValue()) {
                    ArrayValue roomArr = v.asArrayValue();
                    if (roomArr.size() > 2 && !roomArr.get(2).isNilValue() && roomArr.get(2).isArrayValue()) {
                        wanted = parseRoomSettings(roomArr.get(2));
                    }
                    if (roomArr.size() > 6 && !roomArr.get(6).isNilValue() && roomArr.get(6).isArrayValue()) {
                        ArrayValue plArr = roomArr.get(6).asArrayValue();
                        if (plArr.size() > 0) {
                            PlaylistItem item = parsePlaylistItem(plArr.get(0));
                            if (item != null && item.beatmapId > 0) first = item;
                        }
                    }
                }
            } catch (Exception e) {
                logger.warn("Error unpacking CreateRoom payload: {}", e.getMessage());
            }
        }

        leaveCurrentRoom(session);
        first.id = 0;
        first.ownerId = session.userId;
        first.expired = false;
        Room room = multiplayerManager.createRoom(session.userId, wanted.name, wanted.password, playerMatchType(wanted.matchType), wanted.queueMode,
                null, null, List.of(first), "realtime");
        room.settings.autoStartDurationMs = wanted.autoStartDurationMs;
        room.settings.autoSkip = wanted.autoSkip;
        room.settings.maxParticipants = wanted.maxParticipants;
        room.arrangeSlots();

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

        Room wanted = multiplayerManager.getRoom(roomId);
        if (session.currentRoomId != roomId) leaveCurrentRoom(session);
        if (wanted == null || wanted.matchState == null) {
            joinRoom(session, invocationId, roomId, password);
            return;
        }
        synchronized (matchmaking) {
            if (!matchmaking.mayJoin(wanted, session.userId)) {
                if (invocationId != null) hub.sendErrorCompletion(session, invocationId, "Failed to join room");
                return;
            }
            joinRoom(session, invocationId, roomId, password);
            if (session.currentRoomId == roomId) matchmaking.joined(wanted, session.userId);
        }
    }

    private void joinRoom(ClientSession session, String invocationId, long roomId, String password) {
        Room room = multiplayerManager.joinRoom(roomId, session.userId, password);
        if (room != null) {
            session.currentRoomId = room.roomId;
            RoomUser joinedUser = room.users.get(session.userId);
            if (joinedUser != null && room.settings.matchType == 2) {
                // into the smaller team
                long red = room.users.values().stream().filter(u -> u != joinedUser && u.team == 0).count();
                joinedUser.team = red > room.users.size() - 1 - red ? 1 : 0;
            }
            boolean seated = room.arrangeSlots();
            if (invocationId != null) hub.sendRoomCompletion(session, invocationId, room);

            if (joinedUser != null) {
                hub.broadcastToRoomExcept(room, session.userId, "UserJoined", 1,
                        packer -> packRoomUser(packer, joinedUser, room.settings.matchType));
                if (seated) roomStateChanged(room);
            }
        } else if (invocationId != null) {
            hub.sendErrorCompletion(session, invocationId, "Failed to join room");
        }
    }

    private void roomStateChanged(Room room) {
        hub.broadcastToRoom(room, "MatchRoomStateChanged", 1, packer -> packMatchState(packer, room));
    }

    private void handleChangeSettings(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null && argCount > 0 && unpacker.hasNext()) {
            try {
                Value v = GameValues.read(unpacker);
                RoomSettings newSettings = parseRoomSettings(v);
                if (newSettings != null) {
                    newSettings.matchType = playerMatchType(newSettings.matchType);
                    int oldQueueMode = room.settings.queueMode;
                    int oldMatchType = room.settings.matchType;
                    if (newSettings.name != null && !newSettings.name.isBlank()) {
                        room.settings.name = newSettings.name;
                        room.name = newSettings.name;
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

                    boolean seated = room.arrangeSlots();
                    if (oldMatchType != room.settings.matchType) {
                        int teamIdx = 0;
                        for (RoomUser u : room.users.values()) u.team = teamIdx++ % 2;
                        roomStateChanged(room);
                        for (RoomUser u : room.users.values()) {
                            hub.broadcastToRoom(room, "MatchUserStateChanged", 2, packer -> {
                                packer.packInt(u.userId);
                                if (room.settings.matchType == 2) packTeamVersusUserState(packer, u.team);
                                else packer.packNil();
                            });
                        }
                    } else if (seated) {
                        roomStateChanged(room);
                    }
                }
            } catch (Exception e) {
                logger.warn("Failed to unpack settings: {}", e.getMessage());
            }

            if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
            hub.broadcastToRoom(room, "SettingsChanged", 1, packer -> packRoomSettings(packer, room.settings));
            dropForbiddenMods(room);
            checkAutoStart(room);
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

            if (room.state == RoomState.WAITING_FOR_LOAD && allReadyForGameplay(room) && anyoneLoaded(room)) {
                startGameplay(room);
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
                if (!anyonePlaying && room.matchState != null) {
                    completeGameplay(room);
                } else if (!anyonePlaying) {
                    reopen(room);
                }
            }
            checkAutoStart(room);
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
            if (room.matchState != null) matchmaking.availabilityChanged(room);
        } else if (invocationId != null) {
            hub.sendVoidCompletion(session, invocationId);
        }
    }

    private void handleChangeUserMods(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) throws IOException {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null && argCount > 0 && unpacker.hasNext()) {
            try {
                Value v = GameValues.read(unpacker);
                List<Map<String, Object>> mods = parseMods(v);
                PlaylistItem item = room.currentItem();
                if (room.matchState == null && item != null && !mods.stream().allMatch(item::allowsMod)) {
                    if (invocationId != null) hub.sendErrorCompletion(session, invocationId, "Some of these mods are not allowed in this room.");
                    return;
                }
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

    /** The next map may allow other mods than the last one. */
    private void dropForbiddenMods(Room room) {
        PlaylistItem item = room.currentItem();
        if (item == null || room.matchState != null) return;
        for (RoomUser user : room.users.values()) {
            List<Map<String, Object>> kept = user.mods.stream().filter(item::allowsMod).toList();
            if (kept.size() == user.mods.size()) continue;
            multiplayerManager.changeUserMods(room.roomId, user.userId, kept);
            hub.broadcastToRoom(room, "UserModsChanged", 2, packer -> {
                packer.packInt(user.userId);
                packMods(packer, kept);
            });
        }
    }

    private void handleChangeUserStyle(ClientSession session, String invocationId, MessageUnpacker unpacker, int argCount) {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null) {
            Integer beatmapId = null;
            Integer rulesetId = null;
            try {
                if (argCount > 0 && unpacker.hasNext()) {
                    Value v1 = GameValues.read(unpacker);
                    if (!v1.isNilValue()) beatmapId = v1.asIntegerValue().asInt();
                }
                if (argCount > 1 && unpacker.hasNext()) {
                    Value v2 = GameValues.read(unpacker);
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
                PlaylistItem item = parsePlaylistItem(GameValues.read(unpacker));
                boolean mayAdd = room.settings.queueMode != 0 || isHostOrReferee(room, session.userId);
                if (item != null && mayAdd) {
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
                PlaylistItem item = parsePlaylistItem(GameValues.read(unpacker));
                boolean mayEdit = item != null && room.playlist.stream().anyMatch(existing -> existing.id == item.id && !existing.expired
                        && (existing.ownerId == session.userId || isHostOrReferee(room, session.userId)));
                if (mayEdit) {
                    PlaylistItem edited = multiplayerManager.editPlaylistItem(room.roomId, session.userId, item);
                    if (edited != null) {
                        if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
                        hub.broadcastToRoom(room, "PlaylistItemChanged", 1, packer -> packPlaylistItem(packer, edited));
                        if (room.settings.playlistItemId == edited.id) {
                            dropForbiddenMods(room);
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
                    dropForbiddenMods(room);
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

    private void handleSendMatchRequest(ClientSession session, String invocationId,
                                        MessageUnpacker unpacker, int argCount) throws IOException {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null && room.users.containsKey(session.userId) && argCount > 0 && unpacker.hasNext()) {
            try {
                Value v = GameValues.read(unpacker);
                if (v.isArrayValue() && v.asArrayValue().size() >= 1) {
                    ArrayValue union = v.asArrayValue();
                    Value tagVal = union.get(0);
                    Value payload = union.size() > 1 ? union.get(1) : null;
                    int tag = tagVal.isIntegerValue() ? tagVal.asIntegerValue().asInt() : -1;
                    String tagName = tagVal.isStringValue() ? tagVal.asStringValue().asString() : "";

                    if (tag == 0 || "ChangeTeamRequest".equalsIgnoreCase(tagName)) {
                        RoomUser u = room.users.get(session.userId);
                        if (u != null && room.settings.matchType == 2 && (!room.locked || isHostOrReferee(room, session.userId))) {
                            int team = (u.team + 1) % 2;
                            if (payload != null && payload.isArrayValue() && payload.asArrayValue().size() > 0
                                    && payload.asArrayValue().get(0).isIntegerValue()) {
                                int requested = payload.asArrayValue().get(0).asIntegerValue().asInt();
                                if (requested == 0 || requested == 1) team = requested;
                            }
                            u.team = team;
                            final int finalTeam = team;
                            hub.broadcastToRoom(room, "MatchUserStateChanged", 2, packer -> {
                                packer.packInt(session.userId);
                                packTeamVersusUserState(packer, finalTeam);
                            });
                        }
                    } else if (tag == 1 || "StartMatchCountdownRequest".equalsIgnoreCase(tagName)) {
                        if (isHostOrReferee(room, session.userId)) {
                            long durationMs = 5000L;
                            if (payload != null && payload.isArrayValue() && payload.asArrayValue().size() > 0
                                    && payload.asArrayValue().get(0).isIntegerValue()) {
                                durationMs = decodeDurationMs(payload.asArrayValue().get(0).asIntegerValue().asLong());
                            }
                            startCountdown(room, durationMs, "match_start");
                        }
                    } else if (tag == 2 || "StopCountdownRequest".equalsIgnoreCase(tagName)) {
                        if (isHostOrReferee(room, session.userId)) {
                            int cdId = -1;
                            if (payload != null && payload.isArrayValue() && payload.asArrayValue().size() > 0
                                    && payload.asArrayValue().get(0).isIntegerValue()) {
                                cdId = payload.asArrayValue().get(0).asIntegerValue().asInt();
                            }
                            stopCountdown(room, cdId);
                        }
                    } else if (tag == 5 && room.matchState == null && isHostOrReferee(room, session.userId)) {
                        room.locked = payload.asArrayValue().get(0).asBooleanValue().getBoolean();
                        roomStateChanged(room);
                    } else if (tag == 6 && room.matchState == null) {
                        Value max = payload.asArrayValue().get(0);
                        long sides = max.isIntegerValue() ? Math.clamp(max.asIntegerValue().toLong(), 1L, 1_000_000L) : 100;
                        long result = ThreadLocalRandom.current().nextLong(1, sides + 1);
                        hub.broadcastToRoom(room, "MatchEvent", 1, packer -> {
                            packer.packArrayHeader(2);
                            packer.packInt(4);
                            packer.packArrayHeader(3);
                            packer.packInt(session.userId);
                            packer.packLong(sides);
                            packer.packLong(result);
                        });
                    } else if (tag == 7 && (!room.locked || isHostOrReferee(room, session.userId))) {
                        if (room.takeSlot(session.userId, payload.asArrayValue().get(0).asIntegerValue().asInt())) roomStateChanged(room);
                    } else if ((tag == 3 || tag == 4) && room.matchState != null && payload != null) {
                        // a jump, or the cards the player is moving in their hand: shown to the others as it came, the cards not to the player
                        hub.broadcastToRoomExcept(room, tag == 4 ? session.userId : -1, "MatchEvent", 1, packer -> {
                            packer.packArrayHeader(2);
                            packer.packInt(tag - 1);
                            packer.packArrayHeader(2);
                            packer.packInt(session.userId);
                            packer.packValue(payload.asArrayValue().get(0));
                        });
                    }
                }
            } catch (Exception e) {
                logger.debug("Failed to process SendMatchRequest: {}", e.getMessage());
            }
        }
        if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
    }

    private static long decodeDurationMs(long raw) {
        if (raw <= 0) return 5000L;
        if (raw >= 100_000L) return raw / 10_000L; // .NET TimeSpan ticks
        if (raw >= 1000L) return raw; // milliseconds
        return raw * 1000L; // seconds
    }

    Countdown startCountdown(Room room, long durationMs, String type) {
        return startCountdown(room, durationMs, type, 0, () -> {
            if (room.state == RoomState.OPEN && !room.users.isEmpty()) triggerMatchStart(room, room.hostUserId);
        });
    }

    /** @param stage of the match, for the countdowns of quick play and ranked play */
    Countdown startCountdown(Room room, long durationMs, String type, int stage, Runnable onElapsed) {
        if (room == null) return null;
        long clampedMs = Math.max(0L, durationMs);
        int id = nextCountdownId.getAndIncrement();
        long now = System.currentTimeMillis();
        Countdown cd = new Countdown(id, clampedMs, now + clampedMs, type, stage);
        room.activeCountdowns.add(cd);

        hub.broadcastToRoom(room, "MatchEvent", 1, packer -> {
            // MatchEvent union tag 0 = CountdownStartedEvent
            packer.packArrayHeader(2);
            packer.packInt(0);
            packer.packArrayHeader(1);
            packCountdown(packer, cd, now);
        });

        ScheduledFuture<?> future = hub.scheduleCountdown(() -> onCountdownElapsed(room, cd, onElapsed), clampedMs);
        countdownFutures.computeIfAbsent(room.roomId, k -> new ConcurrentHashMap<>()).put(id, future);
        return cd;
    }

    boolean stopCountdown(Room room, int countdownId) {
        if (room == null) return false;
        Map<Integer, ScheduledFuture<?>> futures = countdownFutures.get(room.roomId);
        List<Countdown> removed = new ArrayList<>();
        for (Countdown cd : room.activeCountdowns) {
            if (countdownId <= 0 || cd.id == countdownId) {
                if (room.activeCountdowns.remove(cd)) {
                    removed.add(cd);
                    if (futures != null) {
                        ScheduledFuture<?> f = futures.remove(cd.id);
                        if (f != null) f.cancel(false);
                    }
                }
            }
        }
        for (Countdown cd : removed) broadcastCountdownStopped(room, cd);
        return !removed.isEmpty();
    }

    private void broadcastCountdownStopped(Room room, Countdown cd) {
        hub.broadcastToRoom(room, "MatchEvent", 1, packer -> {
            // MatchEvent union tag 1 = CountdownStoppedEvent, which only has the id
            packer.packArrayHeader(2);
            packer.packInt(1);
            packer.packArrayHeader(1);
            packer.packInt(cd.id);
        });
    }

    private void onCountdownElapsed(Room room, Countdown cd, Runnable onElapsed) {
        if (!room.activeCountdowns.remove(cd)) return;
        Map<Integer, ScheduledFuture<?>> futures = countdownFutures.get(room.roomId);
        if (futures != null) futures.remove(cd.id);

        broadcastCountdownStopped(room, cd);
        onElapsed.run();
    }

    void checkAutoStart(Room room) {
        if (room == null || room.settings == null || room.settings.autoStartDurationMs <= 0) return;
        if (room.state != RoomState.OPEN) return;

        boolean allReady = !room.users.isEmpty() && allUsersReady(room);
        boolean hasCountdown = !room.activeCountdowns.isEmpty();

        if (allReady && !hasCountdown) {
            startCountdown(room, room.settings.autoStartDurationMs, "match_start");
        } else if (!allReady && hasCountdown) {
            stopCountdown(room, -1);
        }
    }

    private boolean allUsersReady(Room room) {
        int participants = 0;
        for (RoomUser u : room.users.values()) {
            if (u.state == UserState.SPECTATING) continue;
            participants++;
            if (u.state != UserState.READY) return false;
        }
        return participants > 0;
    }

    /** How long the games have to load the map. */
    private static final long LOAD_MS = 30_000;

    private void triggerMatchStart(Room room, int initiatorUserId) {
        List<RoomUser> players = room.users.values().stream().filter(MultiplayerHubActions::canPlay).toList();
        if (players.isEmpty()) return;
        stopCountdown(room, -1);
        if (!multiplayerManager.startMatch(room.roomId, initiatorUserId)) return;

        startGameplayFor(room, players);
        // One game that hangs must not keep everybody else waiting.
        startCountdown(room, LOAD_MS, "force_start", 0, () -> stopLoading(room));
    }

    /** Whoever has the map plays, ready or not. The others stay in the room. */
    private static boolean canPlay(RoomUser user) {
        return user.state == UserState.READY
                || user.state == UserState.IDLE && user.beatmapAvailability.state == MatchmakingMatch.LOCALLY_AVAILABLE;
    }

    // --- used by the matches of quick play and ranked play, which have no host who would do it ---

    void broadcast(Room room, String target, int argCount, MultiplayerHub.InvocationEncoder encoder) {
        hub.broadcastToRoom(room, target, argCount, encoder);
    }

    PlaylistItem addItem(Room room, PlaylistItem item) {
        PlaylistItem added = multiplayerManager.addPlaylistItem(room.roomId, 0, item);
        hub.broadcastToRoom(room, "PlaylistItemAdded", 1, packer -> packPlaylistItem(packer, added));
        return added;
    }

    List<Map<String, Object>> scoresOf(Room room) {
        return multiplayerManager.getPlaylistScores(room.roomId, room.settings.playlistItemId);
    }

    private void changeState(Room room, RoomUser user, UserState state) {
        user.state = state;
        hub.broadcastToRoom(room, "UserStateChanged", 2, packer -> {
            packer.packInt(user.userId);
            packer.packInt(state.value);
        });
    }

    void startGameplayFor(Room room, List<RoomUser> players) {
        room.introSkipPassed = false;
        room.state = RoomState.WAITING_FOR_LOAD;
        for (RoomUser user : players) {
            user.votedToSkipIntro = false;
            changeState(room, user, UserState.WAITING_FOR_LOAD);
        }
        hub.broadcastToRoom(room, "RoomStateChanged", 1, packer -> packer.packInt(RoomState.WAITING_FOR_LOAD.value));
        for (RoomUser user : players) matchmaking.send(user.userId, "LoadRequested", 0, null);
    }

    /** Whoever has not loaded the map by now is left behind. */
    void stopLoading(Room room) {
        if (room.state != RoomState.WAITING_FOR_LOAD) return;
        abortFor(room, Set.of(UserState.WAITING_FOR_LOAD));
        startGameplay(room);
    }

    /** Ends the round for whoever is still playing. */
    void stopGameplay(Room room) {
        if (room.state == RoomState.OPEN) return;
        abortFor(room, Set.of(UserState.WAITING_FOR_LOAD, UserState.LOADED, UserState.READY_FOR_GAMEPLAY, UserState.PLAYING));
        completeGameplay(room);
    }

    private void abortFor(Room room, Set<UserState> states) {
        for (RoomUser user : room.users.values()) {
            if (!states.contains(user.state)) continue;
            changeState(room, user, UserState.IDLE);
            matchmaking.send(user.userId, "GameplayAborted", 1, packer -> packer.packInt(0));
        }
    }

    private void handleStartMatch(ClientSession session, String invocationId) {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null) {
            if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
            if (room.state == RoomState.OPEN && room.hostUserId == session.userId) triggerMatchStart(room, session.userId);
        } else if (invocationId != null) {
            hub.sendVoidCompletion(session, invocationId);
        }
    }

    private void handleAbortGameplay(ClientSession session, String invocationId) {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null && room.users.containsKey(session.userId)) {
            if (room.hostUserId == session.userId) {
                handleAbortMatch(session, invocationId);
                return;
            }
            multiplayerManager.changeUserState(room.roomId, session.userId, UserState.IDLE);
            hub.broadcastToRoom(room, "UserStateChanged", 2, packer -> {
                packer.packInt(session.userId);
                packer.packInt(UserState.IDLE.value);
            });
            hub.sendInvocation(session, "GameplayAborted", 1, packer -> packer.packInt(0));
            if (room.state == RoomState.WAITING_FOR_LOAD && allReadyForGameplay(room)) {
                startGameplay(room);
            } else if (room.matchState != null && room.state != RoomState.OPEN && allFinishedGameplay(room)) {
                completeGameplay(room);
            } else if (allFinishedGameplay(room) && room.state != RoomState.OPEN) {
                reopen(room);
            }
        }
        if (invocationId != null) hub.sendVoidCompletion(session, invocationId);
    }

    private void handleAbortMatch(ClientSession session, String invocationId) {
        Room room = multiplayerManager.getRoom(session.currentRoomId);
        if (room != null) {
            stopCountdown(room, -1);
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
                boolean seated = room.arrangeSlots();
                hub.broadcastToRoom(room, "UserKicked", 1, packer -> packRoomUser(packer, kicked));
                ClientSession kickedSession = hub.getUserSession(targetId);
                if (kickedSession != null && kickedSession.handshaken) {
                    kickedSession.currentRoomId = 0;
                    hub.sendInvocation(kickedSession, "UserKicked", 1, packer -> packRoomUser(packer, kicked));
                }
                if (seated) roomStateChanged(room);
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

        if (room.matchState == null) {
            leaveRoom(room, userId);
        } else {
            synchronized (matchmaking) {
                leaveRoom(room, userId);
            }
        }
    }

    private void leaveRoom(Room room, int userId) {
        long roomId = room.roomId;
        RoomUser left = multiplayerManager.leaveRoom(roomId, userId);
        if (left == null) return;

        hub.broadcastToRoom(room, "UserLeft", 1, packer -> packRoomUser(packer, left));
        if (room.arrangeSlots()) roomStateChanged(room);
        if (room.matchState != null) matchmaking.left(room, userId);
        if (room.hostUserId > 0) {
            hub.broadcastToRoom(room, "HostChanged", 1, packer -> packer.packInt(room.hostUserId));
        }
        if (room.state == RoomState.WAITING_FOR_LOAD && !room.users.isEmpty()) {
            if (allReadyForGameplay(room)) startGameplay(room);
        } else if (room.state == RoomState.PLAYING && !room.users.isEmpty()) {
            if (allFinishedGameplay(room)) completeGameplay(room);
            else checkVoteToSkipIntro(room);
        } else {
            checkAutoStart(room);
        }
        if (room.users.isEmpty()) {
            stopCountdown(room, -1);
            countdownFutures.remove(room.roomId);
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
            dropForbiddenMods(room);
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
        // players without the map are not waited for
        return room.users.values().stream().noneMatch(u -> u.state == UserState.WAITING_FOR_LOAD);
    }

    private static boolean anyoneLoaded(Room room) {
        return room.users.values().stream()
                .anyMatch(u -> u.state == UserState.LOADED || u.state == UserState.READY_FOR_GAMEPLAY);
    }

    /** The round ended without anybody having played it, so its map stays the next one. */
    private void reopen(Room room) {
        if (room.matchState == null) stopCountdown(room, -1);
        room.state = RoomState.OPEN;
        hub.broadcastToRoom(room, "RoomStateChanged", 1, packer -> packer.packInt(RoomState.OPEN.value));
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
        if (room.matchState != null && allFinishedGameplay(room)) {
            // everyone gave up or left before it began
            completeGameplay(room);
            return;
        }
        if (room.matchState == null) {
            if (allFinishedGameplay(room)) {
                reopen(room);
                return;
            }
            stopCountdown(room, -1);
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
        if (room.matchState != null) {
            completeRound(room);
            return;
        }
        finishCurrentPlaylistItem(room);
    }

    /** Unlike in other rooms the map stays the current one, because the game looks up the results of it. */
    private void completeRound(Room room) {
        PlaylistItem played = room.getCurrentPlaylistItem();
        played.expired = true;
        played.playedAt = System.currentTimeMillis();
        hub.broadcastToRoom(room, "PlaylistItemChanged", 1, packer -> packPlaylistItem(packer, played));
        // this is what brings the game back from its results to the match
        for (RoomUser user : room.users.values()) changeState(room, user, UserState.IDLE);
        matchmaking.gameplayDone(room);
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

    static PlaylistItem copyPlaylistItem(PlaylistItem src) {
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
