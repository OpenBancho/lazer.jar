package com.osuserverlist.lazer;

import com.osuserverlist.lazer.database.UserRepository;
import com.osuserverlist.lazer.handlers.rooms.RoomResponseMapper;
import com.osuserverlist.lazer.replay.ReplayStore;
import com.osuserverlist.lazer.signalr.MultiplayerHubCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.msgpack.core.MessagePack;
import org.msgpack.core.MessagePacker;
import org.msgpack.core.MessageUnpacker;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LazerCoreTest {

    @Test
    void levelAndProgressHandleBoundaries() {
        assertEquals(1, UserRepository.calculateLevel(0));
        assertEquals(0.0, UserRepository.calculateLevelProgress(0), 1e-6);

        int lvl = UserRepository.calculateLevel(5_000_000_000L);
        assertTrue(lvl > 1 && lvl < 200);
        double progress = UserRepository.calculateLevelProgress(5_000_000_000L);
        assertTrue(progress >= 0.0 && progress <= 100.0);

        assertEquals(200, UserRepository.calculateLevel(Long.MAX_VALUE));
        assertEquals(100.0, UserRepository.calculateLevelProgress(Long.MAX_VALUE), 1e-6);
    }

    @Test
    void varIntFramingRoundTripsSmallAndMultiByteLengths() {
        for (int len : new int[] { 0, 1, 127, 128, 300, 16_384, 70_000 }) {
            byte[] payload = new byte[len];
            for (int i = 0; i < len; i++) payload[i] = (byte) (i & 0xFF);

            byte[] framed = MultiplayerHubCodec.encodeLengthPrefixed(payload);
            ByteArrayInputStream in = new ByteArrayInputStream(framed);
            assertEquals(len, MultiplayerHubCodec.readVarInt(in));
            assertEquals(len, in.available());
        }
    }

    @Test
    void packApiModPreservesMapSettings() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (MessagePacker packer = MessagePack.newDefaultPacker(out)) {
            MultiplayerHubCodec.packAPIMod(packer, Map.of(
                    "acronym", "DT",
                    "settings", Map.of("speed_change", 1.25)
            ));
        }

        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(out.toByteArray())) {
            assertEquals(2, unpacker.unpackArrayHeader());
            assertEquals("DT", unpacker.unpackString());
            assertEquals(1, unpacker.unpackArrayHeader()); // the number of settings, name and value follow one after the other
            assertEquals("speed_change", unpacker.unpackString());
            assertEquals(1.25, unpacker.unpackDouble(), 1e-9);
        }
    }

    @Test
    void roomResponseMapperMapsCategoryAndModes() {
        assertEquals("normal", RoomResponseMapper.toApiCategory(null));
        assertEquals("normal", RoomResponseMapper.toApiCategory("realtime"));
        assertEquals("daily_challenge", RoomResponseMapper.toApiCategory("daily_challenge"));

        assertEquals(0, RoomResponseMapper.parseMatchType("playlists"));
        assertEquals(2, RoomResponseMapper.parseMatchType("team_versus"));
        assertEquals(1, RoomResponseMapper.parseMatchType("unknown"));

        assertEquals(1, RoomResponseMapper.parseQueueMode("all_players"));
        assertEquals(2, RoomResponseMapper.parseQueueMode("all_players_round_robin"));
        assertEquals(0, RoomResponseMapper.parseQueueMode(null));
    }

    @Test
    void replayStoreBareLzmaRoundTrip(@TempDir Path tempDir) throws Exception {
        ReplayStore.configure(tempDir.toString());
        assertEquals(tempDir.resolve("42.osr"), ReplayStore.replayPath(42L));
        assertFalse(ReplayStore.exists(42L));

        byte[] sampleFrames = "0|0|0|0,100|256|192|1,-12345|0|0|1".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream lzmaOut = new java.io.ByteArrayOutputStream();
        org.tukaani.xz.LZMA2Options opts = new org.tukaani.xz.LZMA2Options();
        // Write a bare .osr LZMA stream (5-byte props + 8-byte LE size + raw payload) via XZInputStream fallback test
        try (org.tukaani.xz.LZMAOutputStream los = new org.tukaani.xz.LZMAOutputStream(lzmaOut, opts, sampleFrames.length)) {
            los.write(sampleFrames);
        }
        byte[] stored = lzmaOut.toByteArray();
        com.osuserverlist.lazer.models.ScoreRecord sc = new com.osuserverlist.lazer.models.ScoreRecord();
        sc.id = 42L;
        sc.username = "Tester";
        sc.mapMd5 = "d41d8cd98f00b204e9800998ecf8427e";
        sc.mode = 0;
        sc.grade = "S";
        sc.score = 100000;
        byte[] osr = ReplayStore.forDownload(sc, stored);
        assertNotNull(osr);
        assertTrue(osr.length > stored.length);
    }
}
