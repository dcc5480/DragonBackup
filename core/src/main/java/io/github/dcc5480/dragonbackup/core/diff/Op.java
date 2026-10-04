package io.github.dcc5480.dragonbackup.core.diff;

/**
 * One diff operation: a path into the NBT tree, an operation and its value.
 *
 * <p>Values of SET, REPLACE, INSERT and REMOVE are NBT values. The other operations
 * carry structural values built from Long, String, List and Map (for example
 * {@code {"runs": [0, 3]}} for ORDER), whose integers are plain (untyped).
 */
public final class Op {
    public enum Kind {
        SET("set"), DELETE("delete"), INSERT("insert"), REMOVE("remove"), REPLACE("replace"),
        ARRAY_PATCH("array_patch"), BLOCK_CHANGES("block_changes"), TRUNCATE("truncate"),
        ORDER("order"), ALIGN("align");

        public final String wire;

        Kind(String wire) {
            this.wire = wire;
        }

        public static Kind fromWire(String wire) {
            for (Kind k : values()) {
                if (k.wire.equals(wire)) {
                    return k;
                }
            }
            throw new IllegalArgumentException("Unknown diff operation: " + wire);
        }

        /** Whether the value is an NBT value (as opposed to a structural one). */
        public boolean hasNbtValue() {
            return this == SET || this == REPLACE || this == INSERT || this == REMOVE;
        }
    }

    public final String path;
    public final Kind kind;
    public final Object value;

    public Op(String path, Kind kind, Object value) {
        this.path = path;
        this.kind = kind;
        this.value = value;
    }

    @Override
    public String toString() {
        return kind.wire + " " + path;
    }
}
