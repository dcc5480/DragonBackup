package io.github.dcc5480.dragonbackup.core.io;

import io.github.dcc5480.dragonbackup.core.util.FileOps;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Reader for region files (.mca Anvil and .mcr McRegion share the container): a 4 KiB
 * location table, a 4 KiB timestamp table, then chunks in 4 KiB sectors. Each chunk
 * entry is read as a blob: 4-byte length, compression type, data.
 */
public final class RegionFile {
    public static final int SECTOR = 4096;

    /** A chunk entry: local coordinates and its blob. */
    public static final class Chunk {
        public final int x;
        public final int z;
        public final byte[] blob;

        Chunk(int x, int z, byte[] blob) {
            this.x = x;
            this.z = z;
            this.blob = blob;
        }
    }

    public final Path path;
    /** True if the file is shorter than one sector (Minecraft's empty region files). */
    public final boolean isEmpty;
    public final byte[] data;
    private final int[] locations = new int[1024];

    public RegionFile(Path path) throws IOException {
        this(path, FileOps.readAllBytes(path));
    }

    public RegionFile(Path path, byte[] data) {
        this.path = path;
        this.data = data;
        this.isEmpty = data.length < SECTOR;
        if (!isEmpty) {
            for (int i = 0; i < 1024; i++) {
                locations[i] = be32(data, i * 4);
            }
        }
    }

    static int be32(byte[] b, int i) {
        return ((b[i] & 0xFF) << 24) | ((b[i + 1] & 0xFF) << 16) | ((b[i + 2] & 0xFF) << 8) | (b[i + 3] & 0xFF);
    }

    /** The 4 KiB timestamp table, or null if the file is too short to hold one. */
    public byte[] timestampTable() {
        if (data.length < 2 * SECTOR) {
            return null;
        }
        byte[] out = new byte[SECTOR];
        System.arraycopy(data, SECTOR, out, 0, SECTOR);
        return out;
    }

    public int timestamp(int x, int z) {
        int i = (x & 31) + (z & 31) * 32;
        if (data.length < 2 * SECTOR) {
            return 0;
        }
        return be32(data, SECTOR + i * 4);
    }

    /** The chunk blob at local coordinates, or null if absent. */
    public byte[] chunkBlob(int x, int z) throws IOException {
        if (isEmpty) {
            return null;
        }
        int entry = locations[(x & 31) + (z & 31) * 32];
        int sectorOffset = entry >>> 8;
        int sectorCount = entry & 0xFF;
        if (sectorOffset == 0 || sectorCount == 0) {
            return null;
        }
        long offset = (long) sectorOffset * SECTOR;
        if (offset + 5 > data.length) {
            return null;
        }
        long length = be32(data, (int) offset) & 0xFFFFFFFFL;
        if (offset + 4 + length > data.length) {
            throw new IOException("Truncated chunk data at (" + x + ", " + z + ")");
        }
        if (length == 0) {
            throw new IOException("Empty chunk data at (" + x + ", " + z + ")");
        }
        byte[] blob = new byte[(int) (4 + length)];
        System.arraycopy(data, (int) offset, blob, 0, blob.length);
        return blob;
    }

    /**
     * Why this file cannot be read as a region file (a chunk whose data runs past the end of
     * the file, or that has none, as zeros a crash left), or null.
     */
    public String damage() {
        if (isEmpty) {
            return null;
        }
        for (int i = 0; i < 1024; i++) {
            long offset = (long) (locations[i] >>> 8) * SECTOR;
            if (offset == 0 || (locations[i] & 0xFF) == 0 || offset + 5 > data.length) {
                continue;  // absent, as for chunkBlob
            }
            long length = be32(data, (int) offset) & 0xFFFFFFFFL;
            if (length == 0 || offset + 4 + length > data.length) {
                return (length == 0 ? "Empty" : "Truncated") + " chunk data at (" + (i & 31) + ", " + (i >> 5) + ")";
            }
        }
        return null;
    }

    /** All chunks, in location-table order (z outer, x inner). */
    public List<Chunk> chunks() throws IOException {
        List<Chunk> out = new ArrayList<>();
        if (isEmpty) {
            return out;
        }
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                byte[] blob = chunkBlob(x, z);
                if (blob != null) {
                    out.add(new Chunk(x, z, blob));
                }
            }
        }
        return out;
    }
}
