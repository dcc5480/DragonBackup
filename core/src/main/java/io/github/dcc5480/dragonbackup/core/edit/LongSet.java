package io.github.dcc5480.dragonbackup.core.edit;

/** A set of longs without boxing (open addressing): 8 to 16 bytes per element. */
final class LongSet {
    private static final long EMPTY = Long.MIN_VALUE;
    private long[] slots = new long[16];
    private int size;
    private boolean hasEmpty;

    LongSet() {
        java.util.Arrays.fill(slots, EMPTY);
    }

    boolean add(long v) {
        if (v == EMPTY) {
            boolean added = !hasEmpty;
            hasEmpty = true;
            return added;
        }
        if (size * 2 >= slots.length) {
            grow();
        }
        int i = index(v, slots.length);
        while (slots[i] != EMPTY) {
            if (slots[i] == v) {
                return false;
            }
            i = (i + 1) & (slots.length - 1);
        }
        slots[i] = v;
        size++;
        return true;
    }

    boolean contains(long v) {
        if (v == EMPTY) {
            return hasEmpty;
        }
        int i = index(v, slots.length);
        while (slots[i] != EMPTY) {
            if (slots[i] == v) {
                return true;
            }
            i = (i + 1) & (slots.length - 1);
        }
        return false;
    }

    private void grow() {
        long[] old = slots;
        slots = new long[old.length * 2];
        java.util.Arrays.fill(slots, EMPTY);
        for (long v : old) {
            if (v != EMPTY) {
                int i = index(v, slots.length);
                while (slots[i] != EMPTY) {
                    i = (i + 1) & (slots.length - 1);
                }
                slots[i] = v;
            }
        }
    }

    private static int index(long v, int length) {
        long h = v * 0x9E3779B97F4A7C15L;
        return (int) (h ^ (h >>> 32)) & (length - 1);
    }
}
