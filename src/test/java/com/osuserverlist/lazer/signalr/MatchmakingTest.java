package com.osuserverlist.lazer.signalr;

import com.osuserverlist.lazer.database.MatchmakingRepository;
import com.osuserverlist.lazer.handlers.rooms.RoomResponseMapper;
import com.osuserverlist.lazer.models.MatchmakingData.Pool;
import com.osuserverlist.lazer.models.MatchmakingData.QuickPlayState;
import com.osuserverlist.lazer.models.MatchmakingData.RankedPlayState;
import com.osuserverlist.lazer.models.MultiplayerRoomData.PlaylistItem;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Room;
import com.osuserverlist.lazer.models.MultiplayerRoomData.RoomState;
import com.osuserverlist.lazer.multiplayer.MultiplayerManager;
import com.osuserverlist.lazer.signalr.MultiplayerHub.ClientSession;
import com.osuserverlist.lazer.signalr.MultiplayerHub.InvocationEncoder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.msgpack.core.MessagePack;
import org.msgpack.core.MessagePacker;
import org.msgpack.core.MessageUnpacker;
import org.msgpack.value.ArrayValue;
import org.msgpack.value.Value;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;

import static org.junit.jupiter.api.Assertions.*;

/** Plays whole matches over the hub, with fake connections, a fake map store and timers that only run when the test says so. */
class MatchmakingTest {

    private static final int QUICK = 1;
    private static final int RANKED = 11;

    private static class FakeMaps extends MatchmakingRepository {
        int maps = 60;
        final Map<Integer, Integer> ratings = new HashMap<>();
        final List<Integer> blocked = new ArrayList<>();

        FakeMaps() { super(null); }

        @Override public int countMaps(Pool pool) { return maps; }

        @Override public List<PlaylistItem> pickMaps(Pool pool, Collection<Integer> players, int count) {
            List<PlaylistItem> items = new ArrayList<>();
            for (int i = 1; i <= Math.min(count, maps); i++) {
                PlaylistItem item = new PlaylistItem();
                item.beatmapId = 1000 + i;
                item.beatmapChecksum = "md5-" + i;
                item.rulesetId = pool.rulesetId();
                item.starRating = 4;
                items.add(item);
            }
            return items;
        }

        @Override public int findRating(int userId, int poolId) { return ratings.getOrDefault(userId, START_RATING); }
        @Override public void saveResults(int poolId, Map<Integer, Result> results) { results.forEach((id, result) -> ratings.put(id, result.rating())); }
        @Override public List<int[]> ratingDistribution(int poolId) { return List.of(new int[] {1500, 2}); }
        @Override public boolean isBlockedEitherWay(int a, int b) { return blocked.contains(a) || blocked.contains(b); }
    }

    private static class ManualHub extends MultiplayerHub {
        private record Timer(Runnable task, ScheduledFuture<?> future) {}
        private final List<Timer> timers = new ArrayList<>();

        ManualHub(MultiplayerManager manager, MatchmakingRepository maps) { super(null, manager, null, maps); }

        @Override ScheduledFuture<?> scheduleCountdown(Runnable task, long delayMs) {
            ScheduledFuture<?> future = super.scheduleCountdown(() -> {}, 3_600_000L);
            timers.add(new Timer(task, future));
            return future;
        }

        /** Lets the time of the running stage pass. */
        void elapse() {
            for (int i = timers.size() - 1; i >= 0; i--) {
                Timer timer = timers.remove(i);
                if (timer.future.isCancelled()) continue;
                timer.future.cancel(false);
                timer.task.run();
                return;
            }
            fail("no timer is running");
        }
    }

    private class Player extends ClientSession {
        final List<Map.Entry<String, ArrayValue>> received = new ArrayList<>();
        final List<ArrayValue> completions = new ArrayList<>();

        Player(int userId) {
            super(null, userId);
            handshaken = true;
            hub.register(this);
        }

        @Override public synchronized void sendBinary(byte[] data) {
            ByteArrayInputStream in = new ByteArrayInputStream(data);
            byte[] packet = new byte[MultiplayerHubCodec.readVarInt(in)];
            assertEquals(packet.length, in.read(packet, 0, packet.length));
            try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(packet)) {
                ArrayValue message = unpacker.unpackValue().asArrayValue();
                if (message.get(0).asIntegerValue().asInt() == 1) {
                    received.add(Map.entry(message.get(3).asStringValue().asString(), message.get(4).asArrayValue()));
                } else {
                    completions.add(message);
                }
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }

        void call(String target, int args, InvocationEncoder encoder) {
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                MessagePacker packer = MessagePack.newDefaultPacker(out);
                if (encoder != null) encoder.encode(packer);
                packer.close();
                hub.actions().handleHubInvocation(this, "1", target, MessagePack.newDefaultUnpacker(out.toByteArray()), args);
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }

        void call(String target) { call(target, 0, null); }
        void call(String target, long arg) { call(target, 1, packer -> packer.packLong(arg)); }

        List<ArrayValue> all(String target) {
            return received.stream().filter(m -> m.getKey().equals(target)).map(Map.Entry::getValue).toList();
        }

        ArrayValue last(String target) {
            List<ArrayValue> messages = all(target);
            assertFalse(messages.isEmpty(), target + " was not sent to player " + userId);
            return messages.get(messages.size() - 1);
        }

        boolean failed() { return completions.get(completions.size() - 1).get(3).asIntegerValue().asInt() == 1; }

        void acceptAndJoin() {
            call("MatchmakingAcceptInvitation");
        }

        void join() {
            ArrayValue ready = last("MatchmakingRoomReady");
            call("JoinRoomWithPassword", 2, packer -> {
                packer.packLong(ready.get(0).asIntegerValue().asLong());
                packer.packString(ready.get(1).asStringValue().asString());
            });
        }

        void hasMap(boolean yes) {
            call("ChangeBeatmapAvailability", 1, packer -> {
                packer.packArrayHeader(2);
                packer.packInt(yes ? 4 : 1);
                packer.packNil();
            });
        }

        void play(long score) {
            call("ChangeState", 4);
            pendingScores.put(userId, score);
        }

        void finish() {
            Room room = manager.getRoom(currentRoomId);
            long score = pendingScores.get(userId);
            manager.recordScore(room.roomId, room.settings.playlistItemId, new HashMap<>(Map.of("id", 1L, "user", Map.of("id", userId),
                    "total_score", score, "accuracy", 0.98, "max_combo", 100, "statistics", Map.of("great", 99, "miss", 1))),
                    userId, score, 0.98, 100, 0);
            call("ChangeState", 6);
        }
    }

    private final MultiplayerManager manager = new MultiplayerManager(null);
    private final FakeMaps maps = new FakeMaps();
    private final ManualHub hub = new ManualHub(manager, maps);
    private final Map<Integer, Long> pendingScores = new HashMap<>();
    private long now = System.currentTimeMillis();

    @AfterEach
    void stop() {
        hub.shutdown();
    }

    private void tick(long seconds) {
        now += seconds * 1000;
        hub.actions().matchmaking().tick(now);
    }

    private List<Player> queued(int pool, int... ids) {
        List<Player> players = Arrays.stream(ids).mapToObj(Player::new).toList();
        for (Player player : players) player.call("MatchmakingJoinQueue", pool);
        return players;
    }

    private Room match(List<Player> players) {
        tick(60);
        for (Player player : players) player.acceptAndJoin();
        for (Player player : players) player.join();
        return manager.getRoom(players.get(0).currentRoomId);
    }

    private void playRound(List<Player> players, long... scores) {
        for (int i = 0; i < scores.length; i++) players.get(i).play(scores[i]);
        for (int i = 0; i < scores.length; i++) players.get(i).finish();
    }

    private static Player active(List<Player> players, RankedPlayState state) {
        return players.stream().filter(p -> p.userId == state.activeUserId).findFirst().orElseThrow();
    }

    private static void playCard(Player player, RankedPlayState state, int index) {
        String card = state.users.get(player.userId).hand.get(index).id();
        player.call("PlayCard", 1, packer -> packCard(packer, card));
    }

    private static void packCard(MessagePacker packer, String id) throws IOException {
        packer.packArrayHeader(1);
        packer.packString(id);
    }

    /** From the start of round one to the moment both play the map of a card. */
    private void toRankedGameplay(List<Player> players, RankedPlayState state) {
        if (state.currentRound == 1) {
            hub.elapse(); // intro
            hub.elapse(); // discard
            hub.elapse(); // finished discarding
        } else {
            hub.elapse(); // warmup
        }
        assertEquals(RankedPlayState.CARD_PLAY, state.stage);
        playCard(active(players, state), state, 0);
        for (Player player : players) player.hasMap(true);
        hub.elapse(); // the card is shown
        assertEquals(RankedPlayState.GAMEPLAY_WARMUP, state.stage);
        hub.elapse();
        assertEquals(RankedPlayState.GAMEPLAY, state.stage);
    }

    // --- queue -----------------------------------------------------------------------------------------------------------------------

    @Test
    void poolsAreOnlyOfferedWithEnoughMaps() {
        Player player = new Player(1);
        player.call("GetMatchmakingPoolsOfType", 1);
        ArrayValue pools = player.completions.get(0).get(4).asArrayValue();
        assertEquals(5, pools.size());
        ArrayValue first = pools.get(0).asArrayValue();
        assertEquals(RANKED, first.get(0).asIntegerValue().asInt());
        assertEquals(5, first.size());
        assertEquals(1, first.get(4).asIntegerValue().asInt());

        maps.maps = 3;
        player.call("GetMatchmakingPoolsOfType", 0);
        assertEquals(0, player.completions.get(1).get(4).asArrayValue().size());
    }

    @Test
    void twoPlayersOfTheRankedQueueGetARoomOnceBothAccept() {
        List<Player> players = queued(RANKED, 1, 2);
        assertEquals(1, players.get(0).all("MatchmakingQueueJoined").size());
        assertEquals(0, players.get(0).last("MatchmakingQueueStatusChanged").get(0).asArrayValue().get(0).asIntegerValue().asInt());

        tick(1);
        assertEquals(1, players.get(1).last("MatchmakingRoomInvitedWithParams").get(0).asArrayValue().get(0).asIntegerValue().asInt());
        players.get(0).acceptAndJoin();
        assertTrue(players.get(0).all("MatchmakingRoomReady").isEmpty());
        players.get(1).acceptAndJoin();
        players.get(0).join();
        assertTrue(players.get(0).currentRoomId > 0);
        assertFalse(players.get(0).failed());

        // even with the password, nobody else gets in
        Player stranger = new Player(3);
        stranger.received.add(Map.entry("MatchmakingRoomReady", players.get(0).last("MatchmakingRoomReady")));
        stranger.join();
        assertTrue(stranger.failed());
        assertEquals(0, stranger.currentRoomId);
    }

    @Test
    void playersOfVeryDifferentRatingOnlyMeetAfterAWhile() {
        maps.ratings.put(1, 1200);
        maps.ratings.put(2, 1900);
        List<Player> players = queued(RANKED, 1, 2);
        tick(1);
        assertTrue(players.get(0).all("MatchmakingRoomInvitedWithParams").isEmpty());
        tick(90);
        assertEquals(1, players.get(0).all("MatchmakingRoomInvitedWithParams").size());
    }

    @Test
    void whoDoesNotAcceptLeavesTheQueueAndTheOtherSearchesOn() {
        List<Player> players = queued(RANKED, 1, 2);
        tick(1);
        players.get(0).acceptAndJoin();
        tick(60);
        assertEquals(1, players.get(1).all("MatchmakingQueueLeft").size());
        assertEquals(2, players.get(0).all("MatchmakingQueueJoined").size());

        Player third = queued(RANKED, 3).get(0);
        tick(1);
        assertEquals(2, players.get(0).all("MatchmakingRoomInvitedWithParams").size());
        assertEquals(1, third.all("MatchmakingRoomInvitedWithParams").size());
    }

    @Test
    void quickPlayWaitsForMorePlayersUnlessTheRoomIsFull() {
        List<Player> two = queued(QUICK, 1, 2);
        tick(1);
        assertTrue(two.get(0).all("MatchmakingRoomInvitedWithParams").isEmpty());
        queued(QUICK, 3, 4, 5, 6, 7, 8);
        tick(1);
        assertEquals(1, two.get(0).all("MatchmakingRoomInvitedWithParams").size());
    }

    @Test
    void leavingTheQueueOrTheServerStopsTheSearch() {
        List<Player> players = queued(RANKED, 1, 2);
        players.get(0).call("MatchmakingLeaveQueue");
        assertEquals(1, players.get(0).all("MatchmakingQueueLeft").size());
        tick(60);
        assertTrue(players.get(1).all("MatchmakingRoomInvitedWithParams").isEmpty());

        hub.actions().disconnected(players.get(1));
        Player third = queued(RANKED, 3).get(0);
        tick(60);
        assertTrue(third.all("MatchmakingRoomInvitedWithParams").isEmpty());
    }

    @Test
    void lobbyShowsTheQueueTheRatingsAndFinishedMatches() {
        Player watcher = new Player(9);
        maps.ratings.put(9, 1612);
        watcher.call("MatchmakingJoinLobbyWithParams", 1, packer -> { packer.packArrayHeader(1); packer.packInt(RANKED); });
        assertEquals(1612, watcher.last("MatchmakingLobbyStatusChanged").get(0).asArrayValue().get(2).asIntegerValue().asInt());

        List<Player> players = queued(RANKED, 1, 2);
        Room room = match(players);
        players.get(0).call("LeaveRoom");
        assertNotNull(room.matchState);
        tick(1);
        ArrayValue status = watcher.last("MatchmakingLobbyStatusChanged").get(0).asArrayValue();
        assertTrue(status.get(2).isNilValue());
        assertEquals(1, status.get(3).asArrayValue().size());
        assertEquals(2, status.get(3).asArrayValue().get(0).asArrayValue().get(0).asIntegerValue().asInt());
    }

    // --- duels -----------------------------------------------------------------------------------------------------------------------

    private static void duel(Player from, int to) {
        from.call("MatchmakingIssueDuel", 1, packer -> { packer.packArrayHeader(2); packer.packInt(to); packer.packInt(RANKED); });
    }

    @Test
    void anAcceptedDuelLeadsToAMatchThatLeavesTheRatingsAlone() {
        List<Player> players = List.of(new Player(1), new Player(2));
        duel(players.get(0), 2);
        ArrayValue issued = players.get(1).last("MatchmakingDuelIssued").get(0).asArrayValue();
        assertEquals(1, issued.get(1).asIntegerValue().asInt());
        players.get(1).call("MatchmakingAcceptDuel", 1, packer -> { packer.packArrayHeader(1); packer.packValue(issued.get(0)); });
        for (Player player : players) player.acceptAndJoin();
        for (Player player : players) player.join();
        players.get(1).call("LeaveRoom");
        RankedPlayState state = (RankedPlayState) manager.getRoom(players.get(0).currentRoomId).matchState;
        assertEquals(1, state.winningUserId);
        assertEquals(1500, state.users.get(1).ratingAfter);
        assertTrue(maps.ratings.isEmpty());
    }

    @Test
    void nobodyIsChallengedByAPlayerTheyBlockedNorWhenOffline() {
        Player first = new Player(1);
        Player second = new Player(2);
        duel(first, 77);
        assertTrue(first.failed());
        maps.blocked.add(2);
        duel(first, 2);
        assertTrue(first.failed());
        assertTrue(second.all("MatchmakingDuelIssued").isEmpty());
    }

    // --- ranked play ----------------------------------------------------------------------------------------------------------------

    @Test
    void everyoneSeesOnlyTheirOwnCards() {
        List<Player> players = queued(RANKED, 1, 2);
        RankedPlayState state = (RankedPlayState) match(players).matchState;
        assertEquals(RankedPlayState.ROUND_WARMUP, state.stage);
        for (Player player : players) {
            List<String> own = state.users.get(player.userId).hand.stream().map(c -> c.id()).toList();
            assertEquals(5, own.size());
            assertEquals(own, player.all("RankedPlayCardRevealed").stream()
                    .map(m -> m.get(0).asArrayValue().get(0).asStringValue().asString()).toList());
        }
    }

    @Test
    void discardedCardsAreReplacedOnce() {
        List<Player> players = queued(RANKED, 1, 2);
        RankedPlayState state = (RankedPlayState) match(players).matchState;
        hub.elapse();
        assertEquals(RankedPlayState.CARD_DISCARD, state.stage);

        Player player = players.get(0);
        List<String> before = state.users.get(1).hand.stream().map(c -> c.id()).toList();
        for (int i = 0; i < 2; i++) {
            player.call("DiscardCards", 1, packer -> {
                packer.packArrayHeader(2);
                packCard(packer, before.get(0));
                packCard(packer, before.get(3));
            });
        }
        List<String> after = state.users.get(1).hand.stream().map(c -> c.id()).toList();
        assertEquals(5, after.size());
        assertEquals(3, after.stream().filter(before::contains).count());
        assertEquals(2, players.get(1).all("RankedPlayCardRemoved").size());
        assertEquals(2, players.get(1).all("RankedPlayCardAdded").size());
        assertEquals(5, players.get(1).all("RankedPlayCardRevealed").size());
    }

    @Test
    void onlyThePlayerWhoseTurnItIsPlaysACard() {
        List<Player> players = queued(RANKED, 1, 2);
        Room room = match(players);
        RankedPlayState state = (RankedPlayState) room.matchState;
        hub.elapse();
        hub.elapse();
        hub.elapse();
        Player active = active(players, state);
        Player other = players.get(active.userId == 1 ? 1 : 0);
        playCard(other, state, 0);
        assertEquals(RankedPlayState.CARD_PLAY, state.stage);

        long before = room.settings.playlistItemId;
        String card = state.users.get(active.userId).hand.get(2).id();
        playCard(active, state, 2);
        assertEquals(RankedPlayState.FINISH_CARD_PLAY, state.stage);
        assertEquals(card, other.last("RankedPlayCardPlayed").get(0).asArrayValue().get(0).asStringValue().asString());
        assertEquals(card, other.last("RankedPlayCardRevealed").get(0).asArrayValue().get(0).asStringValue().asString());
        assertEquals(4, state.users.get(active.userId).hand.size());
        assertNotEquals(before, room.settings.playlistItemId);

        // nothing starts before both have the map
        players.get(0).hasMap(true);
        hub.elapse();
        assertEquals(RankedPlayState.FINISH_CARD_PLAY, state.stage);
        players.get(1).hasMap(true);
        assertEquals(RankedPlayState.GAMEPLAY_WARMUP, state.stage);
    }

    @Test
    void aCardIsPickedForWhoeverTakesTooLong() {
        List<Player> players = queued(RANKED, 1, 2);
        RankedPlayState state = (RankedPlayState) match(players).matchState;
        for (int i = 0; i < 4; i++) hub.elapse();
        assertEquals(RankedPlayState.FINISH_CARD_PLAY, state.stage);
        assertEquals(4, state.users.get(state.activeUserId).hand.size());
    }

    @Test
    void theLowerScoreCostsLifeAndTheMatchGoesOnUntilNoneIsLeft() {
        List<Player> players = queued(RANKED, 1, 2);
        Room room = match(players);
        RankedPlayState state = (RankedPlayState) room.matchState;
        toRankedGameplay(players, state);
        assertEquals(1, players.get(0).all("LoadRequested").size());
        int firstActive = state.activeUserId;
        playRound(players, 900_000, 500_000);

        assertEquals(RankedPlayState.RESULTS, state.stage);
        assertEquals(RoomState.OPEN, room.state);
        assertEquals(1_000_000, state.users.get(1).life);
        assertEquals(800_000, state.users.get(2).life); // 400,000 points less, at half damage
        assertEquals(400_000, state.users.get(2).damage.directDamage());
        assertEquals(0, state.users.get(1).damage.damage());
        assertEquals(1, state.users.get(1).roundsWon);

        hub.elapse();
        assertEquals(2, state.currentRound);
        assertEquals(1.0, state.damageMultiplier);
        toRankedGameplay(players, state);
        assertNotEquals(firstActive, state.activeUserId);
        playRound(players, 900_000, 0);
        assertEquals(0, state.users.get(2).life);
        hub.elapse();
        assertEquals(RankedPlayState.ENDED, state.stage);
        assertEquals(1, state.winningUserId);
        assertEquals(1520, maps.ratings.get(1));
        assertEquals(1480, maps.ratings.get(2));
        assertEquals(1480, state.users.get(2).ratingAfter);

        players.get(0).call("LeaveRoom");
        players.get(1).call("LeaveRoom");
        assertTrue(room.isEnded());
        assertEquals(1520, maps.ratings.get(1));
    }

    @Test
    void leavingARankedMatchLosesItAndThereIsNoWayBack() {
        List<Player> players = queued(RANKED, 1, 2);
        Room room = match(players);
        RankedPlayState state = (RankedPlayState) room.matchState;
        toRankedGameplay(players, state);
        hub.actions().disconnected(players.get(0));
        assertEquals(RankedPlayState.ENDED, state.stage);
        assertEquals(2, state.winningUserId);
        assertEquals(1520, maps.ratings.get(2));
        assertEquals(2, state.users.size());

        Player back = new Player(1);
        back.received.addAll(players.get(0).received);
        back.join();
        assertTrue(back.failed());
    }

    @Test
    void aMatchNobodyJoinsEndsWithoutAWinner() {
        List<Player> players = queued(RANKED, 1, 2);
        tick(1);
        for (Player player : players) player.acceptAndJoin();
        players.get(0).join();
        Room room = manager.getRoom(players.get(0).currentRoomId);
        hub.elapse();
        RankedPlayState state = (RankedPlayState) room.matchState;
        assertEquals(RankedPlayState.ENDED, state.stage);
        assertNull(state.winningUserId);
        assertTrue(maps.ratings.isEmpty());
    }

    @Test
    void aPlayerWithoutTheMapSitsTheRoundOut() {
        List<Player> players = queued(RANKED, 1, 2);
        Room room = match(players);
        RankedPlayState state = (RankedPlayState) room.matchState;
        for (int i = 0; i < 3; i++) hub.elapse();
        playCard(active(players, state), state, 0);
        players.get(0).hasMap(true);
        players.get(1).hasMap(false);
        hub.elapse(); // the card is shown
        hub.elapse(); // the time to download is over
        hub.elapse(); // warmup
        assertEquals(RankedPlayState.GAMEPLAY, state.stage);
        assertTrue(players.get(1).all("LoadRequested").isEmpty());
        players.get(0).play(300_000);
        assertEquals(RoomState.PLAYING, room.state);
        players.get(0).finish();
        assertEquals(RankedPlayState.RESULTS, state.stage);
        assertEquals(850_000, state.users.get(2).life);
    }

    @Test
    void aGameThatNeverLoadsDoesNotHoldUpTheMatch() {
        List<Player> players = queued(RANKED, 1, 2);
        Room room = match(players);
        RankedPlayState state = (RankedPlayState) room.matchState;
        toRankedGameplay(players, state);
        players.get(0).play(200_000);
        assertEquals(RoomState.WAITING_FOR_LOAD, room.state);
        hub.elapse();
        assertEquals(RoomState.PLAYING, room.state);
        assertEquals(1, players.get(1).all("GameplayAborted").size());
        players.get(0).finish();
        assertEquals(RankedPlayState.RESULTS, state.stage);
    }

    // --- quick play -----------------------------------------------------------------------------------------------------------------

    @Test
    void quickPlayGoesThroughFiveRoundsAndHandsOutPoints() {
        List<Player> players = queued(QUICK, 1, 2, 3);
        Room room = match(players);
        QuickPlayState state = (QuickPlayState) room.matchState;
        assertEquals(3, room.settings.matchType);

        for (int round = 1; round <= 5; round++) {
            assertEquals(QuickPlayState.ROUND_WARMUP, state.stage);
            assertEquals(round, state.currentRound);
            hub.elapse();
            assertEquals(QuickPlayState.USER_BEATMAP_SELECT, state.stage);

            long first = room.playlist.stream().filter(i -> !i.expired).findFirst().orElseThrow().id;
            players.get(0).call("MatchmakingToggleSelection", first);
            players.get(1).call("MatchmakingToggleSelection", first);
            hub.elapse();
            assertEquals(QuickPlayState.SERVER_BEATMAP_FINALISED, state.stage);
            assertArrayEquals(new long[] {first}, state.candidateItems);
            assertEquals(first, state.gameplayItem);

            hub.elapse();
            assertEquals(QuickPlayState.WAITING_FOR_CLIENTS_BEATMAP_DOWNLOAD, state.stage);
            assertEquals(first, room.settings.playlistItemId);
            for (Player player : players) player.hasMap(true);
            assertEquals(QuickPlayState.GAMEPLAY_WARMUP, state.stage);
            hub.elapse();
            assertEquals(QuickPlayState.GAMEPLAY, state.stage);
            playRound(players, 500_000, 900_000, 500_000);
            assertEquals(QuickPlayState.RESULTS_DISPLAYING, state.stage);
            hub.elapse();
        }

        assertEquals(QuickPlayState.ENDED, state.stage);
        // the winner takes 15 a round; two equal scores share the lower place, which is worth 10
        assertEquals(75, state.users.get(2).points);
        assertEquals(50, state.users.get(1).points);
        assertEquals(50, state.users.get(3).points);
        assertEquals(1, state.users.get(2).placement);
        assertEquals(2, state.users.get(1).placement);
        assertEquals(3, state.users.get(1).rounds.get(1).placement());
    }

    @Test
    void selectionsCanBeChangedAndTakenBackAndNoSelectionMeansRandom() {
        List<Player> players = queued(QUICK, 1, 2);
        Room room = match(players);
        QuickPlayState state = (QuickPlayState) room.matchState;
        hub.elapse();
        long a = room.playlist.get(0).id;
        long b = room.playlist.get(1).id;
        Player player = players.get(0);
        player.call("MatchmakingToggleSelection", a);
        player.call("MatchmakingToggleSelection", b);
        player.call("MatchmakingToggleSelection", b);
        player.call("MatchmakingToggleSelection", 987654L); // no such map
        assertEquals(2, players.get(1).all("MatchmakingItemSelected").size());
        assertEquals(2, players.get(1).all("MatchmakingItemDeselected").size());

        hub.elapse();
        assertArrayEquals(new long[] {-1}, state.candidateItems);
        assertEquals(-1, state.candidateItem);
        assertTrue(room.hasPlaylistItem(state.gameplayItem));
    }

    @Test
    void quickPlayEndsWhenOnlyOnePlayerIsLeft() throws InterruptedException {
        List<Player> players = queued(QUICK, 1, 2, 3);
        QuickPlayState state = (QuickPlayState) match(players).matchState;
        players.get(0).call("LeaveRoom");
        assertEquals(QuickPlayState.ROUND_WARMUP, state.stage);
        Thread.sleep(20); // the clock of Windows only moves every few milliseconds
        players.get(2).call("LeaveRoom");
        assertEquals(QuickPlayState.ENDED, state.stage);
        assertEquals(1, state.users.get(2).placement);
        assertEquals(2, state.users.get(3).placement); // left last
        assertEquals(3, state.users.get(1).placement);
    }

    // --- what is sent and what is refused --------------------------------------------------------------------------------------------

    @Test
    void joiningTellsTheGameTheStateAndTheCountdown() {
        List<Player> players = queued(RANKED, 1, 2);
        tick(1);
        for (Player player : players) player.acceptAndJoin();
        players.get(0).join();
        ArrayValue room = players.get(0).completions.get(players.get(0).completions.size() - 1).get(4).asArrayValue();
        assertEquals(4, room.get(2).asArrayValue().get(3).asIntegerValue().asInt());
        assertTrue(room.get(4).isNilValue());

        ArrayValue state = room.get(5).asArrayValue();
        assertEquals(2, state.get(0).asIntegerValue().asInt());
        ArrayValue body = state.get(1).asArrayValue();
        assertEquals(7, body.size());
        ArrayValue user = body.get(3).asMapValue().map().values().iterator().next().asArrayValue();
        assertEquals(7, user.size());
        assertEquals(1_000_000, user.get(1).asIntegerValue().asInt());
        assertEquals(36, user.get(2).asArrayValue().get(0).asArrayValue().get(0).asStringValue().asString().length());

        ArrayValue countdown = room.get(7).asArrayValue().get(0).asArrayValue();
        assertEquals(4, countdown.get(0).asIntegerValue().asInt());
        assertEquals(3, countdown.get(1).asArrayValue().size());
    }

    @Test
    void quickPlayStateIsPackedTheWayTheGameReadsIt() {
        List<Player> players = queued(QUICK, 1, 2);
        Room room = match(players);
        QuickPlayState state = (QuickPlayState) room.matchState;
        hub.elapse();
        hub.elapse();
        hub.elapse();
        for (Player player : players) player.hasMap(true);
        hub.elapse();
        playRound(players, 700_000, 600_000);
        players.get(1).call("LeaveRoom");
        assertEquals(QuickPlayState.ENDED, state.stage);

        ArrayValue packed = players.get(0).last("MatchRoomStateChanged").get(0).asArrayValue();
        assertEquals(1, packed.get(0).asIntegerValue().asInt());
        ArrayValue body = packed.get(1).asArrayValue();
        assertEquals(6, body.size());
        Map<Value, Value> users = body.get(4).asArrayValue().get(0).asMapValue().map();
        assertEquals(2, users.size());
        for (Value value : users.values()) {
            ArrayValue user = value.asArrayValue();
            assertEquals(5, user.size());
            ArrayValue round = user.get(3).asArrayValue().get(0).asMapValue().map().values().iterator().next().asArrayValue();
            assertEquals(6, round.size());
            assertEquals("{5:99,1:1}".length(), round.get(5).toJson().replace("\"", "").length());
            boolean left = user.get(0).asIntegerValue().asInt() == 2;
            assertEquals(!left, user.get(4).isNilValue());
            if (left) assertTrue(user.get(4).asArrayValue().get(0).isTimestampValue());
        }
    }

    @Test
    void aStoppedCountdownIsNamedByItsNumber() {
        List<Player> players = queued(RANKED, 1, 2);
        match(players);
        ArrayValue stopped = players.get(1).all("MatchEvent").stream().map(m -> m.get(0).asArrayValue())
                .filter(e -> e.get(0).asIntegerValue().asInt() == 1).findFirst().orElseThrow();
        assertTrue(stopped.get(1).asArrayValue().get(0).isIntegerValue());
    }

    @Test
    void cardMovementsGoToTheOpponentAndJumpsToEveryone() {
        List<Player> players = queued(RANKED, 1, 2);
        match(players);
        int before = players.get(0).all("MatchEvent").size();
        players.get(0).call("SendMatchRequest", 1, packer -> {
            packer.packArrayHeader(2);
            packer.packInt(4);
            packer.packArrayHeader(1);
            packer.packArrayHeader(0);
        });
        ArrayValue event = players.get(1).last("MatchEvent").get(0).asArrayValue();
        assertEquals(3, event.get(0).asIntegerValue().asInt());
        assertEquals(1, event.get(1).asArrayValue().get(0).asIntegerValue().asInt());
        assertEquals(before, players.get(0).all("MatchEvent").size());

        players.get(0).call("SendMatchRequest", 1, packer -> {
            packer.packArrayHeader(2);
            packer.packInt(3);
            packer.packArrayHeader(1);
            packer.packInt(0);
        });
        assertEquals(before + 1, players.get(0).all("MatchEvent").size());
        assertEquals(2, players.get(1).last("MatchEvent").get(0).asArrayValue().get(0).asIntegerValue().asInt());
    }

    @Test
    void playersCannotChangeTheRoomOfAMatchNorOpenOneThemselves() {
        List<Player> players = queued(RANKED, 1, 2);
        Room room = match(players);
        int items = room.playlist.size();
        players.get(0).call("AddPlaylistItem", 1, packer -> MultiplayerHubCodec.packPlaylistItem(packer, room.playlist.get(0)));
        players.get(0).call("StartMatch");
        assertEquals(items, room.playlist.size());
        assertEquals(RoomState.OPEN, room.state);
        assertEquals(0, room.hostUserId);
        assertTrue(manager.getRooms("all", "open", null).isEmpty());

        Player other = new Player(5);
        Room copy = new Room(0, 5);
        copy.settings.matchType = 4;
        other.call("CreateRoom", 1, packer -> MultiplayerHubCodec.packMultiplayerRoom(packer, copy));
        assertEquals(1, manager.getRoom(other.currentRoomId).settings.matchType);
        assertEquals(1, RoomResponseMapper.parseMatchType("matchmaking"));

        // the web API would move players around without the match noticing
        assertTrue(manager.isPartOfMatch(room.roomId, 5));
        assertTrue(manager.isPartOfMatch(other.currentRoomId, 1));
        assertFalse(manager.isPartOfMatch(other.currentRoomId, 5));
    }
}
