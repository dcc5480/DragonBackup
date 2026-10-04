package io.github.dcc5480.dragonbackup.core.nbt;

/**
 * An integer without an NBT tag type, as stored in diffs for values whose type did not
 * change. Applying a diff gives it the type of the value it replaces; where there is none
 * it is written with the smallest integer tag that fits.
 */
public final class UntypedInt {
    public final long value;

    public UntypedInt(long value) {
        this.value = value;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof UntypedInt && ((UntypedInt) other).value == value;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(value);
    }

    @Override
    public String toString() {
        return Long.toString(value);
    }
}
