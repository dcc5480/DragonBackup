package io.github.dcc5480.dragonbackup.core.nbt;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * A TAG_String whose bytes are not canonical modified UTF-8. Keeps the exact bytes so
 * the tag can be written back unchanged; {@link #toString()} is a lossy decode.
 */
public final class RawString {
    public final byte[] raw;

    public RawString(byte[] raw) {
        this.raw = raw;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof RawString && Arrays.equals(raw, ((RawString) other).raw);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(raw);
    }

    @Override
    public String toString() {
        return new String(raw, StandardCharsets.UTF_8);
    }
}
