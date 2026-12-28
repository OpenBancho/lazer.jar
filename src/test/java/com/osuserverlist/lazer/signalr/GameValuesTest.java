package com.osuserverlist.lazer.signalr;

import org.junit.jupiter.api.Test;
import org.msgpack.core.MessagePack;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class GameValuesTest {
    /** The settings of a mod have a header of n and 2n values after it. What follows them must still be read right. */
    @Test
    void theSettingsOfModsAreReadAndWrittenTheWayTheGameDoes() throws Exception {
        var packer = MessagePack.newDefaultBufferPacker();
        packer.packArrayHeader(2);
        packer.packArrayHeader(2);
        packer.packArrayHeader(2).packString("DT").packArrayHeader(2);
        packer.packString("speed_change").packDouble(1.3).packString("adjust_pitch").packBoolean(true);
        packer.packArrayHeader(2).packString("HD").packArrayHeader(0);
        packer.packInt(42);
        byte[] sent = packer.toByteArray();

        var read = GameValues.read(MessagePack.newDefaultUnpacker(sent)).asArrayValue();
        assertEquals(42, read.get(1).asIntegerValue().asInt());
        List<Map<String, Object>> mods = MultiplayerHubCodec.parseMods(read.get(0));
        assertEquals(Map.of("acronym", "DT", "settings", Map.of("speed_change", 1.3, "adjust_pitch", true)), mods.get(0));
        assertEquals(Map.of("acronym", "HD"), mods.get(1));

        var again = MessagePack.newDefaultBufferPacker();
        GameValues.write(again, read);
        assertArrayEquals(sent, again.toByteArray());
    }
}
