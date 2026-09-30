package com.example.mcbackup.core.io;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Writes a region file: chunks are laid out in the order added, each padded to whole
 * 4 KiB sectors, after the location and timestamp tables.
 */
public final class RegionWriter {
    private final int[] locations = new int[1024];
    private int[] timestamps = new int[1024];
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private int nextSector = 2;
    private int chunks;

    public void addChunk(int x, int z, byte[] blob, int timestamp) throws IOException {
        int index = (x & 31) + (z & 31) * 32;
        int sectors = (blob.length + RegionFile.SECTOR - 1) / RegionFile.SECTOR;
        if (sectors > 255) {
            throw new IOException("Chunk too large: " + blob.length + " bytes");
        }
        locations[index] = (nextSector << 8) | sectors;
        timestamps[index] = timestamp;
        body.write(blob);
        int pad = sectors * RegionFile.SECTOR - blob.length;
        body.write(new byte[pad]);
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
        try (OutputStream out = Files.newOutputStream(path)) {
            byte[] header = new byte[2 * RegionFile.SECTOR];
            for (int i = 0; i < 1024; i++) {
                put32(header, i * 4, locations[i]);
                put32(header, RegionFile.SECTOR + i * 4, timestamps[i]);
            }
            out.write(header);
            body.writeTo(out);
        }
    }

    private static void put32(byte[] b, int i, int v) {
        b[i] = (byte) (v >>> 24);
        b[i + 1] = (byte) (v >>> 16);
        b[i + 2] = (byte) (v >>> 8);
        b[i + 3] = (byte) v;
    }
}
