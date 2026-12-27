package com.osuserverlist.lazer.signalr;

import com.osuserverlist.lazer.database.MatchmakingRepository;
import com.osuserverlist.lazer.models.MatchmakingData;
import com.osuserverlist.lazer.models.MatchmakingData.Pool;
import com.osuserverlist.lazer.models.MatchmakingData.QuickPlayState;
import com.osuserverlist.lazer.models.MatchmakingData.RankedPlayState;
import com.osuserverlist.lazer.models.MatchmakingData.RankedPlayUser;
import com.osuserverlist.lazer.models.MultiplayerRoomData.PlaylistItem;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Room;
import com.osuserverlist.lazer.multiplayer.MultiplayerManager;
import com.osuserverlist.lazer.signalr.MultiplayerHub.ClientSession;
import com.osuserverlist.lazer.signalr.MultiplayerHub.InvocationEncoder;
import org.msgpack.core.MessageUnpacker;
import org.msgpack.value.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The queues of quick play and ranked play, the duels, and the matches that come out of them.
 *
 * <p>One lock covers all of it, the matches included: they talk to each other in both directions, and there is little to do per message.
 * shortcut: the maps and ratings are also read under the lock, move that out once hundreds of matches start per minute.
 */
class Matchmaking {
    private static final Logger logger = LoggerFactory.getLogger(Matchmaking.class);

    /** A pool with fewer maps is not offered: the same ones would come up again and again. */
    private static final int MIN_MAPS = 20;
    private static final int MAPS_PER_MATCH = 50;
    private static final int RECENT_MATCHES = 20;
    private static final long ACCEPT_MS = 30_000;
    /** How long two players wait in the quick play queue for more to come. */
    private static final long QUICK_PLAY_WAIT_MS = 15_000;

    private record Waiting(int userId, Pool pool, int rating, long since) {}

    private record Duel(String id, int from, int to, Pool pool) {}

    private static final class Invitation {
        final Pool pool;
        final Map<Integer, Waiting> players = new LinkedHashMap<>();
        final Set<Integer> accepted = new HashSet<>();
        final boolean duel;
        final long expiresAt;

        Invitation(Pool pool, Collection<Waiting> players, boolean duel, long expiresAt) {
            this.pool = pool;
            for (Waiting player : players) this.players.put(player.userId, player);
            this.duel = duel;
            this.expiresAt = expiresAt;
        }
    }

    final MultiplayerHubActions actions;
    final MatchmakingRepository repository;
    private final MultiplayerHub hub;
    private final MultiplayerManager manager;

    private final Map<Integer, Waiting> queue = new LinkedHashMap<>();
    private final Map<Integer, Invitation> invitations = new HashMap<>();
    /** The open challenge of each player. */
    private final Map<Integer, Duel> duels = new HashMap<>();
    private final Map<Long, MatchmakingMatch> matches = new HashMap<>();

    /** Who looks at the queue screen, and which pool they have chosen there. */
    private final Map<Integer, Pool> lobby = new HashMap<>();
    private final Set<Pool> changedPools = new HashSet<>();
    // shortcut: the finished matches are forgotten with a restart, save them when they get a page of their own
    private final Map<Pool, List<RankedPlayState>> recent = new HashMap<>();
    /** Those of them that the lobby has not been told about. */
    private final Map<Pool, List<RankedPlayState>> unsent = new HashMap<>();

    Matchmaking(MultiplayerHub hub, MultiplayerHubActions actions, MultiplayerManager manager, MatchmakingRepository repository) {
        this.hub = hub;
        this.actions = actions;
        this.manager = manager;
        this.repository = repository;
    }

    /** For timers, where nobody else would notice an error. */
    synchronized void locked(Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            logger.error("A matchmaking step failed", e);
        }
    }

    void later(long delayMs, Runnable task) {
        hub.scheduleCountdown(task, delayMs);
    }

    void send(int userId, String target, int argCount, InvocationEncoder encoder) {
        ClientSession session = hub.getUserSession(userId);
        if (session != null && session.handshaken) hub.sendInvocation(session, target, argCount, encoder);
    }

    // --- calls of the game ----------------------------------------------------------------------------------------------------------

    /** @return whether the call was one of matchmaking */
    synchronized boolean handle(ClientSession session, String invocationId, String target, MessageUnpacker unpacker) throws IOException {
        int userId = session.userId;
        InvocationEncoder result = null;
        try {
            switch (target) {
                case "GetMatchmakingPoolsOfType" -> {
                    int type = unpacker.unpackInt();
                    List<Pool> pools = MatchmakingData.POOLS.stream().filter(p -> p.type() == type && repository.countMaps(p) >= MIN_MAPS).toList();
                    result = packer -> {
                        packer.packArrayHeader(pools.size());
                        for (Pool pool : pools) MatchmakingCodec.packPool(packer, pool);
                    };
                }
                case "MatchmakingJoinLobbyWithParams" -> {
                    joinLobby(userId, pool(argument(unpacker, 0).asIntegerValue().asInt()));
                    result = packer -> packer.packArrayHeader(0);
                }
                case "MatchmakingLeaveLobby" -> lobby.remove(userId);
                case "MatchmakingJoinQueue" -> joinQueue(userId, pool(unpacker.unpackInt()));
                case "MatchmakingLeaveQueue", "MatchmakingDeclineInvitation" -> leaveQueue(userId);
                case "MatchmakingAcceptInvitation" -> accept(userId);
                case "MatchmakingIssueDuel" -> {
                    Value request = unpacker.unpackValue();
                    issueDuel(userId, request.asArrayValue().get(0).asIntegerValue().asInt(),
                            pool(request.asArrayValue().get(1).asIntegerValue().asInt()));
                    result = packer -> packer.packArrayHeader(0);
                }
                case "MatchmakingAcceptDuel" -> {
                    acceptDuel(userId, argument(unpacker, 0).asStringValue().asString());
                    result = packer -> packer.packArrayHeader(0);
                }
                case "MatchmakingToggleSelection" -> {
                    if (matches.get(session.currentRoomId) instanceof QuickPlayMatch match) match.toggleSelection(userId, unpacker.unpackLong());
                }
                case "DiscardCards" -> {
                    if (matches.get(session.currentRoomId) instanceof RankedPlayMatch match) {
                        Set<String> cards = new HashSet<>();
                        for (Value card : unpacker.unpackValue().asArrayValue()) cards.add(card.asArrayValue().get(0).asStringValue().asString());
                        match.discard(userId, cards);
                    }
                }
                case "PlayCard" -> {
                    if (matches.get(session.currentRoomId) instanceof RankedPlayMatch match) {
                        match.playCard(userId, argument(unpacker, 0).asStringValue().asString());
                    }
                }
                default -> {
                    return false;
                }
            }
        } catch (RuntimeException e) {
            // an unknown pool, a player who cannot be challenged, or a message that is not what it should be
            logger.debug("{} of user {} refused: {}", target, userId, e.getMessage());
            if (invocationId != null) hub.sendErrorCompletion(session, invocationId, "This is not possible right now");
            return true;
        }
        if (invocationId != null) {
            if (result == null) hub.sendVoidCompletion(session, invocationId);
            else hub.sendCompletion(session, invocationId, result);
        }
        return true;
    }

    private static Value argument(MessageUnpacker unpacker, int key) throws IOException {
        return unpacker.unpackValue().asArrayValue().get(key);
    }

    private static Pool pool(int id) {
        return MatchmakingData.POOLS.stream().filter(p -> p.id() == id).findFirst().orElseThrow(() -> new IllegalArgumentException("no pool " + id));
    }

    // --- queue ----------------------------------------------------------------------------------------------------------------------

    private void joinQueue(int userId, Pool pool) {
        requireFree(userId);
        withdraw(userId);
        search(new Waiting(userId, pool, rating(userId, pool), System.currentTimeMillis()));
    }

    private int rating(int userId, Pool pool) {
        return pool.type() == MatchmakingData.RANKED_PLAY ? repository.findRating(userId, pool.id()) : 0;
    }

    private void requireFree(int userId) {
        if (matches.values().stream().anyMatch(match -> match.room.users.containsKey(userId))) {
            throw new IllegalStateException("already in a match");
        }
    }

    private void search(Waiting player) {
        queue.put(player.userId, player);
        changedPools.add(player.pool);
        send(player.userId, "MatchmakingQueueJoined", 0, null);
        sendStatus(player.userId, 0);
    }

    /** @param status 0 for searching, 1 for a match that was found, 2 for one that is about to be joined */
    private void sendStatus(int userId, int status) {
        send(userId, "MatchmakingQueueStatusChanged", 1, packer -> MatchmakingCodec.packEmptyUnion(packer, status));
    }

    private void leaveQueue(int userId) {
        withdraw(userId);
        send(userId, "MatchmakingQueueLeft", 0, null);
    }

    /** Takes the player out of everything they were waiting for. */
    private void withdraw(int userId) {
        Waiting waiting = queue.remove(userId);
        if (waiting != null) changedPools.add(waiting.pool);
        duels.remove(userId);
        Invitation invitation = invitations.get(userId);
        if (invitation != null) drop(invitation, List.of(userId));
    }

    synchronized void disconnected(int userId) {
        lobby.remove(userId);
        withdraw(userId);
    }

    void tick(long now) {
        locked(() -> {
            for (Invitation invitation : new HashSet<>(invitations.values())) {
                if (invitation.expiresAt > now) continue;
                List<Integer> late = invitation.players.keySet().stream().filter(id -> !invitation.accepted.contains(id)).toList();
                drop(invitation, late);
                for (int userId : late) send(userId, "MatchmakingQueueLeft", 0, null);
            }
            for (Pool pool : MatchmakingData.POOLS) {
                List<Waiting> group;
                while (!(group = nextGroup(pool, now)).isEmpty()) {
                    for (Waiting player : group) queue.remove(player.userId);
                    changedPools.add(pool);
                    invite(new Invitation(pool, group, false, now + ACCEPT_MS));
                }
            }
            updateLobby();
        });
    }

    private List<Waiting> nextGroup(Pool pool, long now) {
        List<Waiting> waiting = queue.values().stream().filter(player -> player.pool == pool).toList();
        if (waiting.size() < 2) return List.of();

        if (pool.type() == MatchmakingData.QUICK_PLAY) {
            boolean full = waiting.size() >= pool.maxPlayers();
            return full || now - waiting.get(0).since >= QUICK_PLAY_WAIT_MS ? waiting.subList(0, Math.min(waiting.size(), pool.maxPlayers())) : List.of();
        }
        for (int i = 0; i < waiting.size(); i++) {
            Waiting first = waiting.get(i);
            // the longer the wait, the less equal the opponent may be
            long allowed = 100 + 10 * Math.max(0, now - first.since) / 1000;
            Waiting closest = null;
            for (Waiting other : waiting.subList(i + 1, waiting.size())) {
                int difference = Math.abs(other.rating - first.rating);
                if (difference <= allowed && (closest == null || difference < Math.abs(closest.rating - first.rating))) closest = other;
            }
            if (closest != null) return List.of(first, closest);
        }
        return List.of();
    }

    // --- invitations -----------------------------------------------------------------------------------------------------------------

    private void invite(Invitation invitation) {
        for (int userId : invitation.players.keySet()) {
            invitations.put(userId, invitation);
            sendStatus(userId, 1);
            send(userId, "MatchmakingRoomInvitedWithParams", 1, packer -> {
                packer.packArrayHeader(1);
                packer.packInt(invitation.pool.type());
            });
        }
    }

    private void accept(int userId) {
        Invitation invitation = invitations.get(userId);
        if (invitation == null) return;
        invitation.accepted.add(userId);
        sendStatus(userId, 2);
        if (invitation.accepted.size() == invitation.players.size()) open(invitation);
    }

    /** The match goes on with who is left, if that is enough. Otherwise they go back to the queue, with the time they have already waited. */
    private void drop(Invitation invitation, List<Integer> userIds) {
        for (int userId : userIds) {
            invitations.remove(userId);
            invitation.players.remove(userId);
            invitation.accepted.remove(userId);
        }
        if (invitation.players.size() >= 2) {
            if (invitation.accepted.size() == invitation.players.size()) open(invitation);
            return;
        }
        for (Waiting player : invitation.players.values()) {
            invitations.remove(player.userId);
            if (invitation.duel) send(player.userId, "MatchmakingQueueLeft", 0, null);
            else search(player);
        }
    }

    // --- duels -----------------------------------------------------------------------------------------------------------------------

    private void issueDuel(int from, int to, Pool pool) {
        requireFree(from);
        Duel theirs = duels.get(to);
        if (theirs != null && theirs.to == from && theirs.pool == pool) {
            // both want a rematch
            acceptDuel(from, theirs.id);
            return;
        }
        if (from == to || hub.getUserSession(to) == null || repository.isBlockedEitherWay(from, to)) {
            throw new IllegalStateException("user " + to + " cannot be challenged");
        }
        withdraw(from);
        Duel duel = new Duel(UUID.randomUUID().toString(), from, to, pool);
        duels.put(from, duel);
        send(from, "MatchmakingQueueJoined", 0, null);
        sendStatus(from, 0);
        send(to, "MatchmakingDuelIssued", 1, packer -> {
            packer.packArrayHeader(3);
            packer.packString(duel.id);
            packer.packInt(from);
            MatchmakingCodec.packPool(packer, pool);
        });
    }

    private void acceptDuel(int userId, String duelId) {
        Duel duel = duels.values().stream().filter(d -> d.id.equals(duelId) && d.to == userId).findFirst()
                .orElseThrow(() -> new IllegalStateException("the duel is over"));
        requireFree(userId);
        requireFree(duel.from);
        withdraw(userId);
        duels.remove(duel.from);
        // the game only reacts to an invitation while it is searching
        send(userId, "MatchmakingQueueJoined", 0, null);
        long now = System.currentTimeMillis();
        invite(new Invitation(duel.pool, List.of(new Waiting(duel.from, duel.pool, rating(duel.from, duel.pool), now),
                new Waiting(userId, duel.pool, rating(userId, duel.pool), now)), true, now + ACCEPT_MS));
    }

    // --- matches ---------------------------------------------------------------------------------------------------------------------

    private void open(Invitation invitation) {
        Set<Integer> players = new LinkedHashSet<>(invitation.players.keySet());
        invitations.keySet().removeAll(players);
        Pool pool = invitation.pool;
        List<PlaylistItem> maps = new ArrayList<>(repository.pickMaps(pool, players, MAPS_PER_MATCH));
        if (maps.size() < MIN_MAPS) {
            logger.error("No match for {}: pool {} has only {} maps", players, pool.id(), maps.size());
            for (int userId : players) send(userId, "MatchmakingQueueLeft", 0, null);
            return;
        }

        boolean ranked = pool.type() == MatchmakingData.RANKED_PLAY;
        String password = UUID.randomUUID().toString();
        // a room is never without a map, so ranked play starts with a copy of one from the deck
        Room room = manager.createRoom(0, ranked ? "Ranked play" : "Quick play", password, ranked ? 4 : 3, 0, null, null,
                ranked ? List.of(MultiplayerHubActions.copyPlaylistItem(maps.get(maps.size() - 1))) : maps, "realtime");
        MatchmakingMatch match;
        if (ranked) {
            RankedPlayState state = new RankedPlayState();
            for (Waiting player : invitation.players.values()) state.users.put(player.userId, new RankedPlayUser(player.rating));
            room.matchState = state;
            match = new RankedPlayMatch(this, pool, players, room, maps, !invitation.duel);
        } else {
            room.matchState = new QuickPlayState();
            match = new QuickPlayMatch(this, pool, players, room);
        }
        matches.put(room.roomId, match);
        match.start();
        for (int userId : players) {
            send(userId, "MatchmakingRoomReady", 2, packer -> {
                packer.packLong(room.roomId);
                packer.packString(password);
            });
        }
    }

    boolean mayJoin(Room room, int userId) {
        MatchmakingMatch match = matches.get(room.roomId);
        return match != null && match.mayJoin(userId);
    }

    void joined(Room room, int userId) {
        MatchmakingMatch match = matches.get(room.roomId);
        if (match != null) match.joined(userId);
    }

    void left(Room room, int userId) {
        MatchmakingMatch match = matches.get(room.roomId);
        if (match != null) match.left(userId);
    }

    void availabilityChanged(Room room) {
        MatchmakingMatch match = matches.get(room.roomId);
        if (match != null) match.availabilityChanged();
    }

    void gameplayDone(Room room) {
        MatchmakingMatch match = matches.get(room.roomId);
        if (match != null) match.gameplayDone();
    }

    void ended(MatchmakingMatch match) {
        matches.remove(match.room.roomId);
        // nobody came, so nobody will leave either
        if (match.room.users.isEmpty()) manager.closeRoom(match.room.roomId, 0);
        if (match.room.matchState instanceof RankedPlayState state && state.currentRound > 0) {
            List<RankedPlayState> kept = recent.computeIfAbsent(match.pool, k -> new ArrayList<>());
            kept.add(state);
            if (kept.size() > RECENT_MATCHES) kept.remove(0);
            unsent.computeIfAbsent(match.pool, k -> new ArrayList<>()).add(state);
            changedPools.add(match.pool);
        }
    }

    // --- the queue screen ------------------------------------------------------------------------------------------------------------

    private void joinLobby(int userId, Pool pool) {
        lobby.put(userId, pool);
        boolean ranked = pool.type() == MatchmakingData.RANKED_PLAY;
        sendLobbyStatus(List.of(userId), pool, ranked ? repository.findRating(userId, pool.id()) : null, recent.getOrDefault(pool, List.of()));
    }

    /** The game adds the matches it is sent to those it already shows, so only new ones go out here. */
    private void updateLobby() {
        for (Pool pool : changedPools) {
            List<Integer> watching = lobby.entrySet().stream().filter(e -> e.getValue() == pool).map(Map.Entry::getKey).toList();
            List<RankedPlayState> finished = unsent.getOrDefault(pool, List.of());
            if (!watching.isEmpty()) sendLobbyStatus(watching, pool, null, finished);
        }
        changedPools.clear();
        unsent.clear();
    }

    private void sendLobbyStatus(List<Integer> to, Pool pool, Integer ownRating, List<RankedPlayState> finished) {
        List<Integer> searching = queue.values().stream().filter(p -> p.pool == pool).map(Waiting::userId).limit(50).toList();
        List<int[]> ratings = pool.type() == MatchmakingData.RANKED_PLAY ? repository.ratingDistribution(pool.id()) : List.of();
        for (int userId : to) {
            send(userId, "MatchmakingLobbyStatusChanged", 1,
                    packer -> MatchmakingCodec.packLobbyStatus(packer, searching, ratings, ownRating, finished));
        }
    }
}
