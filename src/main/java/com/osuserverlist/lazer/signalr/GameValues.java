package com.osuserverlist.lazer.signalr;

import org.msgpack.core.MessagePacker;
import org.msgpack.core.MessageUnpacker;
import org.msgpack.value.ArrayValue;
import org.msgpack.value.Value;
import org.msgpack.value.ValueFactory;
import org.msgpack.value.ValueType;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads and writes values the way the game does. It is MessagePack but for the settings of a mod: those are an array header with
 * the number of settings, followed by twice as many values (name, value, name, value). An ordinary reader loses its place there.
 */
final class GameValues {
    private GameValues() {}

    /** The next value, with the settings of mods as maps. */
    static Value read(MessageUnpacker in) throws IOException {
        ValueType type = in.getNextFormat().getValueType();
        if (type == ValueType.ARRAY) {
            Value[] items = new Value[in.unpackArrayHeader()];
            for (int i = 0; i < items.length; i++) {
                boolean settings = items.length == 2 && i == 1 && isAcronym(items[0])
                        && in.getNextFormat().getValueType() == ValueType.ARRAY;
                items[i] = settings ? readSettings(in) : read(in);
            }
            return ValueFactory.newArray(items, true);
        }
        if (type == ValueType.MAP) {
            Map<Value, Value> map = new LinkedHashMap<>();
            for (int left = in.unpackMapHeader(); left > 0; left--) map.put(read(in), read(in));
            return ValueFactory.newMap(map);
        }
        return in.unpackValue();
    }

    private static Value readSettings(MessageUnpacker in) throws IOException {
        Map<Value, Value> settings = new LinkedHashMap<>();
        for (int left = in.unpackArrayHeader(); left > 0; left--) settings.put(read(in), read(in));
        return ValueFactory.newMap(settings);
    }

    private static boolean isAcronym(Value value) {
        return value.isStringValue() && value.asStringValue().asString().matches("[A-Z0-9]{1,4}");
    }

    /** Writes what {@link #read} has read, so that the game understands it. */
    static void write(MessagePacker out, Value value) throws IOException {
        if (value.isArrayValue()) {
            ArrayValue array = value.asArrayValue();
            out.packArrayHeader(array.size());
            for (int i = 0; i < array.size(); i++) {
                if (array.size() == 2 && i == 1 && isAcronym(array.get(0)) && array.get(1).isMapValue()) {
                    Map<Value, Value> settings = array.get(1).asMapValue().map();
                    out.packArrayHeader(settings.size());
                    for (Map.Entry<Value, Value> one : settings.entrySet()) {
                        write(out, one.getKey());
                        write(out, one.getValue());
                    }
                } else {
                    write(out, array.get(i));
                }
            }
        } else if (value.isMapValue()) {
            Map<Value, Value> map = value.asMapValue().map();
            out.packMapHeader(map.size());
            for (Map.Entry<Value, Value> one : map.entrySet()) {
                write(out, one.getKey());
                write(out, one.getValue());
            }
        } else {
            out.packValue(value);
        }
    }

    /** What a setting is worth in Java. Only what the game itself sends: yes or no, numbers and text. */
    static Object plain(Value value) {
        return switch (value.getValueType()) {
            case BOOLEAN -> value.asBooleanValue().getBoolean();
            case INTEGER -> value.asIntegerValue().isInLongRange() ? value.asIntegerValue().toLong() : 0L;
            case FLOAT -> value.asFloatValue().toDouble();
            case STRING -> value.asStringValue().asString();
            default -> null;
        };
    }
}
