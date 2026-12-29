package io.github.dcc5480.dragonbackup.core.io;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Writes a region file: chunks are laid out in the order added, each padded to whole
 * 4 KiB sectors, after the location and timestamp tables.
 */
public final class RegionWriter {
    private final int[] locations = new int[1024];
    private int[] timestamps = new int[1024];
    /** Chunk blobs in sector order (written directly, not copied into one buffer). */
    private final List<byte[]> blobs = new ArrayList<>();
    private int nextSector = 2;
    private int chunks;

    public void addChunk(int x, int z, byte[] blob, int timestamp) {
        int index = (x & 31) + (z & 31) * 32;
        int sectors = (blob.length + RegionFile.SECTOR - 1) / RegionFile.SECTOR;
        // The table's sector count has 8 bits. Forge (1.7.10-1.12.2) keeps a larger chunk in the
        // region file with 255 there and reads its size from its own header; so does the file
        // it came from, or it was a damaged chunk, which the game takes as missing either way.
        locations[index] = (nextSector << 8) | Math.min(sectors, 255);
        timestamps[index] = timestamp;
        blobs.add(blob);
        nextSector += sectors;
        chunks++;
    }

    public int chunkCount() {
        return chunks;
    }

    /** Replaces the whole timestamp table (big-endian 4 KiB). */
    public void setTimestampTable(byte[] table) {
        int[] ts = new int[1024];
        for (int i = 0; i < 1024; i++) {
            ts[i] = RegionFile.be32(table, i * 4);
        }
        timestamps = ts;
    }

    public void write(Path path) throws IOException {
        Files.createDirectories(path.toAbsolutePath().getParent());
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(path), 1 << 16)) {
            write(out);
        }
    }

    /** The region file's bytes (restore checks compare them without writing a file). */
    public byte[] toBytes() throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(nextSector * RegionFile.SECTOR);
        write(out);
        return out.toByteArray();
    }

    private void write(OutputStream out) throws IOException {
        byte[] header = new byte[2 * RegionFile.SECTOR];
        for (int i = 0; i < 1024; i++) {
            put32(header, i * 4, locations[i]);
            put32(header, RegionFile.SECTOR + i * 4, timestamps[i]);
        }
        out.write(header);
        byte[] padding = new byte[RegionFile.SECTOR];
        for (byte[] blob : blobs) {
            out.write(blob);
            int pad = (RegionFile.SECTOR - blob.length % RegionFile.SECTOR) % RegionFile.SECTOR;
            out.write(padding, 0, pad);
        }
    }

    private static void put32(byte[] b, int i, int v) {
        b[i] = (byte) (v >>> 24);
        b[i + 1] = (byte) (v >>> 16);
        b[i + 2] = (byte) (v >>> 8);
        b[i + 3] = (byte) v;
    }
}
