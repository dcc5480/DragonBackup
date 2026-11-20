package io.github.dcc5480.dragonbackup.core.diff;

import java.util.List;

/**
 * A chunk or NBT file diff: the operations that turn the base version into the new one.
 *
 * <p>{@code base} names the base version ("region:x,z:version" or "path:version"); its
 * last ':'-separated field is the base version number. For NBT files, {@code fileRoot}
 * and {@code fileContainer} record the new file's root tag name and compression.
 */
public final class Diff {
    public final String base;
    public final List<Op> ops;
    /** Root tag name of an NBT file diff's result (String or RawString), or null. */
    public final Object fileRoot;
    /** Container of an NBT file diff's result (see Compression), or null. */
    public final String fileContainer;
    /** Whether the diff carried file metadata. */
    public final boolean hasFileMeta;
    /** Serialized (stored) form, when known. */
    public byte[] serialized;
    /** In the compact layout of store format 4 (new diffs are); see ChunkDiffs.exactPalettes. */
    public boolean compact = true;
    /**
     * A chunk diff made with block palettes in one form (tag 0x03, store format 12): its
     * chain's state has them so (Level2.toNamed) from this diff on, and {@link #paletteForm}
     * says which form the version it makes is written in. See ChunkDiffs.replay.
     */
    public boolean namedPalettes;
    /** With namedPalettes: Level2.FORM_AS_IS or FORM_26, the form of the version it makes. */
    public int paletteForm;

    public Diff(String base, List<Op> ops) {
        this(base, ops, false, null, null);
    }

    public Diff(String base, List<Op> ops, boolean hasFileMeta, Object fileRoot, String fileContainer) {
        this.base = base;
        this.ops = ops;
        this.hasFileMeta = hasFileMeta;
        this.fileRoot = fileRoot;
        this.fileContainer = fileContainer;
    }

    /** The base version number encoded in {@link #base}, or null. */
    public Integer baseVersion() {
        int colon = base == null ? -1 : base.lastIndexOf(':');
        if (colon < 0) {
            return null;
        }
        try {
            return Integer.parseInt(base.substring(colon + 1).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
