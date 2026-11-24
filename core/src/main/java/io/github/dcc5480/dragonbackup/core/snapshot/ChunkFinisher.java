package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns stored chunk blobs back into what the world held (store format 5): writes a
 * re-saved chunk's LastUpdate/InhabitedTime back, and splits an oversized chunk into its
 * region-file entry and the contents of its .mcc file. One per region of a manifest.
 */
public final class ChunkFinisher {
    /** A region-file blob and, for an oversized chunk, its .mcc file's contents (else null). */
    public static final class Finished {
        public final byte[] blob;
        public final byte[] mcc;

        Finished(byte[] blob, byte[] mcc) {
            this.blob = blob;
            this.mcc = mcc;
        }
    }

    private final BackupStore store;
    private final String region;
    public final Map<String, Object> volatileRefs;
    public final Set<String> external;
    private final Map<Long, Map<Integer, Map<String, Long>>> rows = new HashMap<>();

    @SuppressWarnings("unchecked")
    public ChunkFinisher(BackupStore store, String region, Object entry) {
        this.store = store;
        this.region = Manifests.rowsRegion(region, entry);
        Map<String, Object> e = entry instanceof Map ? (Map<String, Object>) entry : Collections.emptyMap();
        Object vol = e.get(Manifests.VOLATILE_KEY);
        Object ext = e.get(Manifests.EXTERNAL_KEY);
        this.volatileRefs = vol instanceof Map ? (Map<String, Object>) vol : Collections.emptyMap();
        Set<String> extSet = new HashSet<>();
        if (ext instanceof List) {
            for (Object c : (List<Object>) ext) {
                extSet.add(String.valueOf(c));
            }
        }
        this.external = extSet;
    }

    /** The chunk's recorded values, or null if it has none; IOException if they are lost. */
    public Map<String, Long> volatileValues(String coord) throws IOException {
        Object ref = volatileRefs.get(coord);
        if (ref == null) {
            return null;
        }
        long version = ((Number) ref).longValue();
        Map<Integer, Map<String, Long>> row = rows.get(version);
        if (row == null) {
            byte[] data = store.getVolatile(region, (int) version);
            if (data == null) {
                throw new IOException("saved LastUpdate/InhabitedTime row v" + version + " is missing");
            }
            row = VolatileFields.decodeRow(data);
            rows.put(version, row);
        }
        Map<String, Long> values = row.get(VolatileFields.chunkIndex(coord));
        if (values == null) {
            throw new IOException("saved LastUpdate/InhabitedTime row v" + version + " has no entry for chunk " + coord);
        }
        return values;
    }

    /** The region-file blob (and .mcc contents) for a stored chunk blob. */
    public Finished finish(String coord, byte[] blob) throws IOException {
        Map<String, Long> values = volatileValues(coord);
        if (values != null) {
            byte[] raw = Compression.decompressChunk(blob);
            VolatileFields.Located located = VolatileFields.locate(raw);
            if (located == null) {
                throw new IOException("chunk " + coord + " has no LastUpdate/InhabitedTime to restore");
            }
            int type = blob[4] & 0x7F;
            if (type == Compression.LZ4 && Compression.lz4Compressor(raw, blob) == Compression.LZ4_NATIVE) {
                type = Compression.LZ4_NATIVE;  // written by lz4-java's native library: so is the patched chunk
            } else if (type == 2 && Compression.usesPortedDeflate() && Arrays.equals(Compression.compressChunk(raw, Compression.ZLIB_JVM), blob)) {
                type = Compression.ZLIB_JVM;  // written by this JVM's zlib, which is not standard: so is the patched chunk
            }
            byte[] rebuilt = Compression.compressChunk(VolatileFields.patch(raw, located, values), type);
            if (rebuilt == null) {
                throw new IOException("chunk " + coord + " uses unsupported compression type " + type);
            }
            blob = rebuilt;
        }
        if (external.contains(coord)) {
            byte[] stub = {0, 0, 0, 1, (byte) (blob[4] | 0x80)};
            return new Finished(stub, Arrays.copyOfRange(blob, 5, blob.length));
        }
        return new Finished(blob, null);
    }

    /** A full chunk blob (length, type, data) from an oversized chunk's entry and .mcc contents. */
    public static byte[] joinExternal(byte[] stub, byte[] mcc) {
        byte[] full = new byte[5 + mcc.length];
        int length = mcc.length + 1;
        full[0] = (byte) (length >>> 24);
        full[1] = (byte) (length >>> 16);
        full[2] = (byte) (length >>> 8);
        full[3] = (byte) length;
        full[4] = (byte) (stub[4] & 0x7F);
        System.arraycopy(mcc, 0, full, 5, mcc.length);
        return full;
    }
}
