package io.github.dcc5480.dragonbackup.core.nbt;

import java.util.ArrayList;
import java.util.Collection;

/**
 * A TAG_List. Non-empty lists take their element type from their first element when
 * written. An empty list read from NBT remembers its declared element type
 * ({@link #emptyType}); an empty list with element type 0 is a plain empty list.
 *
 * <p>Diffs treat the two as different types (the retired Python engine's {@code EmptyList},
 * which stored diffs still name as extension 9; see DiffCodec).
 */
public final class NbtList extends ArrayList<Object> {
    private static final long serialVersionUID = 1L;

    /** Declared element type of an empty list read from NBT, or 0 for a plain list. */
    public final int emptyType;

    public NbtList() {
        this.emptyType = 0;
    }

    public NbtList(int capacity) {
        super(capacity);
        this.emptyType = 0;
    }

    public NbtList(Collection<?> items) {
        super(items);
        this.emptyType = 0;
    }

    private NbtList(int emptyType, boolean marker) {
        this.emptyType = emptyType;
    }

    /** An empty list with a declared element type (Python's EmptyList). */
    public static NbtList typedEmpty(int elemType) {
        return elemType == 0 ? new NbtList() : new NbtList(elemType, true);
    }

    /** Whether this is an empty list with a declared element type (an EmptyList to diffs). */
    public boolean isTypedEmpty() {
        return emptyType != 0;
    }
}
