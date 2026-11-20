package io.github.dcc5480.dragonbackup.core.diff;

import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.nbt.Nbt;
import io.github.dcc5480.dragonbackup.core.nbt.NbtCopy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Chunk and NBT file diffs with verify-on-write: a diff is only returned if replaying it
 * exactly as a restore will reproduces the new version byte for byte.
 */
public final class ChunkDiffs {
    private ChunkDiffs() {
    }

    /** Outcome counters of verify-on-write (per snapshot). */
    public static final class VerifyStats {
        static final int MAX_SAMPLES = 20;
        public int verified;
        public int mismatch;
        public int error;
        public int unsupported;
        /** Changed chunks found not to compress again to their own bytes (sampled; see SnapshotCreator.checkCompression). */
        public int compressedDifferently;
        /** Some of the chunks or files whose diff did not rebuild them exactly. */
        public final List<String> mismatchSamples = new ArrayList<>();

        public synchronized void add(VerifyStats other) {
            verified += other.verified;
            mismatch += other.mismatch;
            error += other.error;
            unsupported += other.unsupported;
            compressedDifferently += other.compressedDifferently;
            for (String s : other.mismatchSamples) {
                if (mismatchSamples.size() < MAX_SAMPLES) {
                    mismatchSamples.add(s);
                }
            }
        }

        public void sampleMismatch(String where) {
            if (mismatchSamples.size() < MAX_SAMPLES) {
                mismatchSamples.add(where);
            }
        }
    }

    /**
     * A decoded, canonicalized chunk after applying its diff chain: the state a restore
     * holds just before re-encoding. {@code rawOrNull} is the uncompressed base when the
     * chain has no diffs.
     */
    public static final class ChainState {
        final Object rootName;
        final Map<String, Object> state;
        final byte[] baseRawIfNoDiffs;
        public final int compressionType;
        /** The palettes mode the chain replays with (see {@link #exactPalettes}). */
        final boolean exactPalettes;
        /** Whether state's block palettes are in one form (a Diff.namedPalettes diff was replayed). */
        final boolean named;
        /** With named: the form the version this chain ends at is written in (Level2.FORM_*). */
        final int form;

        ChainState(Object rootName, Map<String, Object> state, byte[] baseRawIfNoDiffs, int compressionType,
                   boolean exactPalettes, boolean named, int form) {
            this.rootName = rootName;
            this.state = state;
            this.baseRawIfNoDiffs = baseRawIfNoDiffs;
            this.compressionType = compressionType;
            this.exactPalettes = exactPalettes;
            this.named = named;
            this.form = form;
        }

        /** A copy of state with its block palettes in one form, as a namedPalettes diff applies to. */
        Map<String, Object> namedState() {
            Map<String, Object> copy = NbtCopy.deepCopyMap(state);
            if (!named && Level2.paletteForm(copy) == Level2.FORM_26) {
                Level2.toNamed(copy);
            }
            return copy;
        }

        /** Uncompressed NBT of the version this chain ends at. */
        public byte[] raw() {
            if (baseRawIfNoDiffs != null) {
                return baseRawIfNoDiffs;
            }
            Map<String, Object> copy = NbtCopy.deepCopyMap(state);
            return Nbt.write(rootName, Level2.reencode(copy, named ? form : Level2.FORM_AS_IS));
        }
    }

    /**
     * Applies diffs (oldest first) to a canonical state, in place. Diffs made before store
     * format 12's block palette forms apply to palettes as written; at the first
     * Diff.namedPalettes diff the state's palettes are put in one form (Level2.toNamed, if the
     * version before it is in 26.1's form), and every diff after must be one too (a chain
     * written by an older engine, then extended by a newer one). Returns {named, form}: form
     * the one the last such diff gives its version.
     */
    static int[] applyAll(Map<String, Object> state, List<Diff> diffs) throws IOException {
        boolean named = false;
        int form = Level2.FORM_AS_IS;
        for (Diff diff : diffs) {
            if (diff.namedPalettes && !named) {
                if (Level2.paletteForm(state) == Level2.FORM_26) {
                    Level2.toNamed(state);
                }
                named = true;
            } else if (!diff.namedPalettes && named) {
                throw new IOException("A chunk diff without block palette forms follows one with them");
            }
            DiffApply.apply(state, diff.ops);
            if (named) {
                form = diff.paletteForm;
            }
        }
        return new int[]{named ? 1 : 0, form};
    }

    /**
     * Whether a chain replays with exact palettes (Level2.canonicalize): only when every diff
     * in it is in the store format 4 layout. Older diffs were computed and verified without
     * them and must replay exactly as they were written.
     */
    public static boolean exactPalettes(List<Diff> diffs) {
        for (Diff d : diffs) {
            if (!d.compact) {
                return false;
            }
        }
        return true;
    }

    /** Parses and canonicalizes a full base blob, then applies diffs (oldest first). */
    public static ChainState replay(byte[] baseBlob, List<Diff> diffs) throws IOException {
        byte[] baseRaw = Compression.decompressChunk(baseBlob);
        if (baseRaw == null) {
            throw new IOException("Cannot decompress chunk");
        }
        Nbt.Root root = Nbt.parse(baseRaw);
        if (root.lossyKeys) {
            throw new IOException("Chunk has compound keys that are not valid modified UTF-8");
        }
        boolean exact = exactPalettes(diffs);
        Map<String, Object> state = Level2.canonicalize(root.value, exact);
        int[] mode = applyAll(state, diffs);
        return new ChainState(root.name, state, diffs.isEmpty() ? baseRaw : null, baseBlob[4] & 0xFF, exact, mode[0] == 1, mode[1]);
    }

    /** Uncompressed NBT rebuilt from a base blob and diffs (rebuild_chunk_raw). */
    public static byte[] rebuildRaw(byte[] baseBlob, List<Diff> diffs) throws IOException {
        byte[] baseRaw = Compression.decompressChunk(baseBlob);
        if (baseRaw == null) {
            throw new IOException("Cannot decompress chunk");
        }
        Nbt.Root root = Nbt.parse(baseRaw);
        Map<String, Object> state = Level2.canonicalize(root.value, exactPalettes(diffs));
        int[] mode = applyAll(state, diffs);
        return Nbt.write(root.name, Level2.reencode(state, mode[0] == 1 ? mode[1] : Level2.FORM_AS_IS));
    }

    /** A chunk blob rebuilt from a base blob and diffs, recompressed as Minecraft does. */
    public static byte[] rebuildBlob(byte[] baseBlob, List<Diff> diffs) throws IOException {
        if (diffs.isEmpty()) {
            return baseBlob;
        }
        byte[] blob = Compression.compressChunk(rebuildRaw(baseBlob, diffs), baseBlob[4] & 0xFF);
        if (blob == null) {
            throw new IOException("Unsupported chunk compression type " + (baseBlob[4] & 0xFF));
        }
        return blob;
    }

    private static boolean rebuildable(int type) {
        return type >= 1 && type <= 4;
    }

    /**
     * Diff from the chunk version held by {@code chain} to {@code newBlob}, verified by
     * replaying it on the chain exactly as a restore will. Returns null (and counts the
     * reason) when no exact diff exists; the caller then stores the full chunk.
     *
     * @param newRaw uncompressed NBT of newBlob, if already known (else null)
     */
    public static Diff computeChunkDiff(ChainState chain, byte[] baseBlob, byte[] newBlob, byte[] newRaw, String baseRef, VerifyStats stats) {
        return computeChunkDiff(chain, baseBlob, newBlob, newRaw, baseRef, stats, Long.MAX_VALUE);
    }

    /**
     * As above, but returns null without verifying when the diff is not smaller than
     * maxSize bytes (the caller would store the full chunk anyway): diffs between unrelated
     * versions, such as a chunk regenerated or upgraded across a format change, are large,
     * and replaying them is most of their cost.
     */
    public static Diff computeChunkDiff(ChainState chain, byte[] baseBlob, byte[] newBlob, byte[] newRaw, String baseRef, VerifyStats stats,
                                        long maxSize) {
        // The new version may use another compression type than its base (the diff row
        // records it): the server switched region-file-compression.
        if (baseBlob.length < 5 || newBlob.length < 5 || !rebuildable(newBlob[4] & 0xFF)) {
            stats.unsupported++;
            return null;
        }
        return diffOf(chain, newBlob, newRaw, baseRef, stats, maxSize);
    }

    /**
     * As above, for a new version given by its NBT and the compression type it is restored
     * with (not compressed, which only storing it whole needs).
     */
    public static Diff computeChunkDiff(ChainState chain, int newType, byte[] newRaw, String baseRef, VerifyStats stats, long maxSize) {
        if (!rebuildable(newType & 0xFF)) {
            stats.unsupported++;
            return null;
        }
        return diffOf(chain, null, newRaw, baseRef, stats, maxSize);
    }

    private static Diff diffOf(ChainState chain, byte[] newBlob, byte[] newRaw, String baseRef, VerifyStats stats, long maxSize) {
        try {
            byte[] oldRaw = chain.raw();
            if (newRaw == null) {
                newRaw = Compression.decompressChunk(newBlob);
            }
            if (oldRaw == null || newRaw == null) {
                stats.error++;
                return null;
            }
            Nbt.Root oldRoot = Nbt.parse(oldRaw);
            Nbt.Root newRoot = Nbt.parse(newRaw);
            if (oldRoot.lossyKeys || newRoot.lossyKeys) {
                stats.unsupported++;
                return null;
            }
            // Block palettes in one form on both sides (Level2.FORM_26), so a chunk crossing
            // into 26.x diffs as what changed in it; the new version's form goes with the diff.
            Map<String, Object> oldC = Level2.canonicalize(oldRoot.value, chain.exactPalettes);
            if (Level2.paletteForm(oldC) == Level2.FORM_26) {
                Level2.toNamed(oldC);
            }
            Map<String, Object> newC = Level2.canonicalize(newRoot.value, chain.exactPalettes);
            int form = Level2.paletteForm(newC);
            if (form == Level2.FORM_26) {
                Level2.toNamed(newC);
            }
            List<Op> ops = DiffEngine.diff(oldC, newC);
            Diff diff = new Diff(baseRef, ops);
            diff.namedPalettes = true;
            diff.paletteForm = form;
            byte[] serialized = DiffCodec.serialize(diff);
            diff.serialized = serialized;
            if (serialized.length >= maxSize) {
                return null;
            }

            Diff replayed = DiffCodec.deserialize(serialized);
            Map<String, Object> state = chain.namedState();  // as replay puts it before this diff
            DiffApply.apply(state, replayed.ops);
            byte[] rebuilt = Nbt.write(chain.rootName, Level2.reencode(state, replayed.paletteForm));
            if (!Arrays.equals(rebuilt, newRaw)) {
                stats.mismatch++;
                return null;
            }
            stats.verified++;
            return diff;
        } catch (Exception | StackOverflowError e) {
            stats.error++;
            return null;
        }
    }

    /**
     * An empty diff of chain, whose content is newRaw's (as computeChunkDiff would find,
     * without comparing the two): verified, or null if the chain does not rebuild to newRaw.
     */
    public static Diff emptyChunkDiff(ChainState chain, byte[] newRaw, String baseRef, VerifyStats stats) {
        try {
            // Re-encoded as a restore replays it (not the base's bytes when there are no diffs).
            byte[] replayed = Nbt.write(chain.rootName, Level2.reencode(NbtCopy.deepCopyMap(chain.state),
                    chain.named ? chain.form : Level2.FORM_AS_IS));
            if (!Arrays.equals(replayed, newRaw)) {
                stats.mismatch++;
                return null;
            }
            Diff diff = new Diff(baseRef, new ArrayList<>());
            diff.namedPalettes = chain.named;  // what the chain holds: no change of state
            diff.paletteForm = chain.form;
            diff.serialized = DiffCodec.serialize(diff);
            stats.verified++;
            return diff;
        } catch (Exception | StackOverflowError e) {
            stats.error++;
            return null;
        }
    }

    // ------------------------------------------------------------------------------
    // NBT files
    // ------------------------------------------------------------------------------

    public static final String[] NBT_FILE_EXTENSIONS = {".dat", ".dat_old", ".nbt", ".dat_mcr", ".schematic", ".mclevel"};

    public static boolean isNbtFile(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        if (dot <= 0) {
            return false;
        }
        String ext = name.substring(dot).toLowerCase(java.util.Locale.ROOT);
        for (String e : NBT_FILE_EXTENSIONS) {
            if (e.equals(ext)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isNbtData(byte[] data) {
        if (data == null || data.length < 2) {
            return false;
        }
        if ((data[0] & 0xFF) == 0x1f && (data[1] & 0xFF) == 0x8b) {
            return true;
        }
        return data[0] == 0x0a;
    }

    public static Diff computeFileDiff(byte[] oldData, byte[] newData, String baseRef, VerifyStats stats) {
        Compression.Container oldC;
        Compression.Container newC;
        Nbt.Root newRoot;
        try {
            oldC = Compression.decompressNbtContainer(oldData);
            newC = Compression.decompressNbtContainer(newData);
            newRoot = Nbt.parse(newC.raw);
        } catch (Exception e) {
            stats.error++;
            return null;
        }
        Nbt.Root oldRoot;
        try {
            oldRoot = Nbt.parse(oldC.raw);
        } catch (Exception e) {
            // The previous version is not valid NBT (e.g. an empty file written mid-save).
            stats.unsupported++;
            return null;
        }
        if (oldRoot.lossyKeys || newRoot.lossyKeys) {
            stats.unsupported++;
            return null;
        }
        try {
            List<Op> ops = DiffEngine.diff(oldRoot.value, newRoot.value);
            Diff diff = new Diff(baseRef, ops, true, newRoot.name, newC.container);
            byte[] serialized = DiffCodec.serialize(diff);
            diff.serialized = serialized;
            byte[] applied = applyFileDiff(oldData, DiffCodec.deserialize(serialized));
            if (!Arrays.equals(applied, newData)) {
                stats.mismatch++;
                return null;
            }
            stats.verified++;
            return diff;
        } catch (Exception | StackOverflowError e) {
            stats.error++;
            return null;
        }
    }

    public static byte[] applyFileDiff(byte[] baseData, Diff diff) throws IOException {
        Compression.Container base = Compression.decompressNbtContainer(baseData);
        Nbt.Root root = Nbt.parse(base.raw);
        Map<String, Object> result = DiffApply.apply(root.value, diff.ops);
        Object name = diff.hasFileMeta && diff.fileRoot != null ? diff.fileRoot : root.name;
        String container = diff.hasFileMeta && diff.fileContainer != null ? diff.fileContainer : base.container;
        return Compression.compressNbtContainer(Nbt.write(name, result), container);
    }
}
