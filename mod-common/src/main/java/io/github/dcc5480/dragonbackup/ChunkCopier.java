package io.github.dcc5480.dragonbackup;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Copies one rectangle of chunks out of a live world's region files while saving is
 * paused, for a chunk range backup: each region file that holds some of them is written
 * again with only those chunks (and their timestamps), so a small range reads and writes
 * a few kilobytes instead of whole region files. A region file the range covers entirely
 * is copied whole (a clone on APFS, Btrfs and XFS), and one a quarter or more covered is
 * read in one go, which measured faster than reading its chunks one by one. A 1.17+
 * "region" folder brings the entities/ and poi/ files beside it; an oversized chunk brings
 * its .mcc file.
 */
final class ChunkCopier {
    static final int SECTOR = 4096;
    private static final String[] RELATED_FOLDERS = {"entities", "poi"};

    private ChunkCopier() {
    }

    /** A dimension's region folder in a live world: the world folder holding it and its path there. */
    static final class Location {
        final Path root;
        final String folder;
        /** The folder as the store names it (a Bukkit server keeps each world folder under its name). */
        final String storeKey;

        Location(Path root, String folder, String storeKey) {
            this.root = root;
            this.folder = folder;
            this.storeKey = storeKey;
        }
    }

    /**
     * Finds a dimension's region folder among the server's world folders, as the engine's
     * restore-chunks does: overworld, the_nether, the_end (before and from Minecraft 26.1),
     * a namespaced dimension id, or a region folder given as a path.
     */
    static Location locate(List<Path> roots, String dimension) throws IOException {
        boolean bundle = roots.size() > 1;
        List<String> candidates = dimension.contains("/") || dimension.equals("region")
            ? Collections.singletonList(dimension.replaceAll("/+$", "")) : regionFolders(dimension);
        for (Path root : roots) {
            String name = root.getFileName().toString();
            for (String candidate : candidates) {
                String folder = candidate;
                if (bundle && folder.startsWith(name + "/")) {
                    folder = folder.substring(name.length() + 1);  // given with the world folder's name
                }
                if (Files.isDirectory(inside(root, folder))) {
                    return new Location(root, folder, bundle ? name + "/" + folder : folder);
                }
            }
        }
        throw new IOException("The world has no region folder for dimension " + dimension + " (looked for "
            + String.join(", ", candidates) + ")");
    }

    /**
     * A region folder given as a path, in its world folder: never one outside it, nor the same
     * one by its full path, which as a place in the copy would be the world's own files.
     */
    private static Path inside(Path root, String folder) throws IOException {
        try {
            Path given = java.nio.file.Paths.get(folder);
            boolean plain = given.getRoot() == null && !folder.startsWith("/") && !folder.startsWith("\\");
            for (Path part : given) {
                plain &= !part.toString().equals("..");
            }
            Path resolved = plain ? root.resolve(given).normalize() : null;
            if (resolved != null && resolved.startsWith(root.normalize()) && !resolved.equals(root.normalize())) {
                return resolved;
            }
        } catch (java.nio.file.InvalidPathException e) {
            // not a path here
        }
        throw new IOException("\"" + folder + "\" is not a region folder in the world: give a dimension's name (the_nether, mod:name),"
            + " or a folder in the world such as DIM-1/region");
    }

    /** Same as the engine's ChunkRestorer.dimensionRegionFolders. */
    static List<String> regionFolders(String dimension) {
        int colon = dimension.lastIndexOf(':');
        String namespace = colon < 0 ? "" : dimension.substring(0, colon);
        String name = dimension.substring(colon + 1).toLowerCase(Locale.ROOT);
        if (name.equals("nether")) {
            name = "the_nether";
        } else if (name.equals("end")) {
            name = "the_end";
        }
        if (namespace.isEmpty() || namespace.equals("minecraft")) {
            if (name.equals("overworld")) {
                return Arrays.asList("region", "dimensions/minecraft/overworld/region");
            }
            if (name.equals("the_nether")) {
                return Arrays.asList("DIM-1/region", "dimensions/minecraft/the_nether/region");
            }
            if (name.equals("the_end")) {
                return Arrays.asList("DIM1/region", "dimensions/minecraft/the_end/region");
            }
        }
        return Collections.singletonList("dimensions/" + (namespace.isEmpty() ? "minecraft" : namespace) + "/" + name + "/region");
    }

    /**
     * Copies chunks minX..maxX, minZ..maxZ of the location's folders into dest, at their
     * store paths (dest/storeKey/r.x.z.mca). Returns the number of chunks copied.
     */
    static int copy(Location location, int minX, int minZ, int maxX, int maxZ, Path dest) throws IOException {
        List<String[]> folders = new ArrayList<String[]>();
        folders.add(new String[] {location.folder, location.storeKey});
        if (location.folder.equals("region") || location.folder.endsWith("/region")) {
            String parent = location.folder.substring(0, location.folder.length() - "region".length());
            String keyParent = location.storeKey.substring(0, location.storeKey.length() - "region".length());
            for (String related : RELATED_FOLDERS) {
                folders.add(new String[] {parent + related, keyParent + related});
            }
        }
        int copied = 0;
        for (String[] folder : folders) {
            Path source = location.root.resolve(folder[0]);
            if (!Files.isDirectory(source)) {
                continue;
            }
            List<Path> mccs = null;  // listed once per folder, when a region file is copied whole
            for (int rx = Math.floorDiv(minX, 32); rx <= Math.floorDiv(maxX, 32); rx++) {
                for (int rz = Math.floorDiv(minZ, 32); rz <= Math.floorDiv(maxZ, 32); rz++) {
                    for (String extension : new String[] {".mca", ".mcr"}) {
                        Path region = source.resolve("r." + rx + "." + rz + extension);
                        if (Files.isRegularFile(region)) {
                            Path target = dest.resolve(folder[1]).resolve(region.getFileName().toString());
                            if (covers(rx, rz, minX, minZ, maxX, maxZ)) {
                                if (mccs == null) {
                                    mccs = oversizedChunkFiles(source);
                                }
                                copied += copyWhole(region, target, rx, rz, mccs);
                            } else {
                                copied += copyRegion(region, target, rx, rz, minX, minZ, maxX, maxZ);
                            }
                            break;
                        }
                    }
                }
            }
        }
        return copied;
    }

    private static int copyRegion(Path source, Path target, int rx, int rz, int minX, int minZ, int maxX, int maxZ)
        throws IOException {
        int x0 = Math.max(minX, rx * 32);
        int x1 = Math.min(maxX, rx * 32 + 31);
        int z0 = Math.max(minZ, rz * 32);
        int z1 = Math.min(maxZ, rz * 32 + 31);
        int covered = (x1 - x0 + 1) * (z1 - z0 + 1);
        try (FileChannel in = FileChannel.open(source, StandardOpenOption.READ)) {
            long size = in.size();
            if (size < 2 * SECTOR) {
                return 0;
            }
            ByteBuffer whole = null;
            if (covered >= 256 && size <= Integer.MAX_VALUE) {
                whole = ByteBuffer.allocate((int) size);
                readFully(in, whole, 0);
            }
            ByteBuffer header = ByteBuffer.allocate(2 * SECTOR);
            if (whole != null) {
                header.put(whole.array(), 0, 2 * SECTOR).flip();
            } else {
                readFully(in, header, 0);
            }
            ByteBuffer newHeader = ByteBuffer.allocate(2 * SECTOR);
            List<ByteBuffer> chunks = new ArrayList<ByteBuffer>();
            int nextSector = 2;
            for (int lz = 0; lz < 32; lz++) {
                for (int lx = 0; lx < 32; lx++) {
                    int x = rx * 32 + lx;
                    int z = rz * 32 + lz;
                    if (x < minX || x > maxX || z < minZ || z > maxZ) {
                        continue;
                    }
                    int index = lx + lz * 32;
                    int location = header.getInt(index * 4);
                    long offset = (long) (location >>> 8) * SECTOR;
                    if (location >>> 8 < 2 || offset + 5 > size) {
                        continue;  // no chunk, or a damaged entry Minecraft would skip too
                    }
                    ByteBuffer prefix;
                    if (whole != null) {
                        prefix = ByteBuffer.wrap(whole.array(), (int) offset, 5).slice();
                    } else {
                        prefix = ByteBuffer.allocate(5);
                        readFully(in, prefix, offset);
                    }
                    int length = prefix.getInt(0);
                    if (length <= 0 || offset + 4 + length > size) {
                        continue;
                    }
                    ByteBuffer chunk;
                    if (whole != null) {
                        chunk = ByteBuffer.wrap(whole.array(), (int) offset, 4 + length).slice();
                    } else {
                        chunk = ByteBuffer.allocate(4 + length);
                        readFully(in, chunk, offset);
                    }
                    int sectors = (4 + length + SECTOR - 1) / SECTOR;
                    newHeader.putInt(index * 4, (nextSector << 8) | Math.min(255, sectors));
                    newHeader.putInt(SECTOR + index * 4, header.getInt(SECTOR + index * 4));
                    nextSector += sectors;
                    chunk.rewind();
                    chunks.add(chunk);
                    if ((prefix.get(4) & 0x80) != 0) {
                        // Oversized: the chunk itself is in c.<x>.<z>.mcc beside the region file.
                        Path mcc = source.resolveSibling("c." + x + "." + z + ".mcc");
                        if (Files.isRegularFile(mcc)) {
                            Files.createDirectories(target.getParent());
                            Files.copy(mcc, target.resolveSibling(mcc.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                }
            }
            if (chunks.isEmpty()) {
                return 0;
            }
            Files.createDirectories(target.getParent());
            try (FileChannel out = FileChannel.open(target, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE)) {
                newHeader.rewind();
                writeFully(out, newHeader, 0);
                long position = 2L * SECTOR;
                for (ByteBuffer chunk : chunks) {
                    int length = chunk.remaining();
                    writeFully(out, chunk, position);
                    position += (long) (length + SECTOR - 1) / SECTOR * SECTOR;
                }
                if (out.size() < position) {
                    writeFully(out, ByteBuffer.allocate((int) (position - out.size())), out.size());  // pad the last sector
                }
            }
            return chunks.size();
        }
    }

    private static boolean covers(int rx, int rz, int minX, int minZ, int maxX, int maxZ) {
        return minX <= rx * 32 && maxX >= rx * 32 + 31 && minZ <= rz * 32 && maxZ >= rz * 32 + 31;
    }

    private static List<Path> oversizedChunkFiles(Path folder) throws IOException {
        List<Path> out = new ArrayList<Path>();
        try (java.nio.file.DirectoryStream<Path> mccs = Files.newDirectoryStream(folder, "c.*.mcc")) {
            for (Path mcc : mccs) {
                out.add(mcc);
            }
        }
        return out;
    }

    /** A region file the range covers entirely, with the .mcc files of its oversized chunks. */
    private static int copyWhole(Path source, Path target, int rx, int rz, List<Path> mccs) throws IOException {
        if (Files.size(source) < 2 * SECTOR) {
            return 0;
        }
        Files.createDirectories(target.getParent());
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        for (Path mcc : mccs) {
            String[] parts = mcc.getFileName().toString().split("\\.");
            try {
                if (Math.floorDiv(Integer.parseInt(parts[1]), 32) == rx && Math.floorDiv(Integer.parseInt(parts[2]), 32) == rz) {
                    Files.copy(mcc, target.resolveSibling(mcc.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (RuntimeException ignored) {
                // not a c.<x>.<z>.mcc name
            }
        }
        ByteBuffer header = ByteBuffer.allocate(SECTOR);
        try (FileChannel in = FileChannel.open(target, StandardOpenOption.READ)) {
            readFully(in, header, 0);
        }
        int chunks = 0;
        for (int i = 0; i < 1024; i++) {
            if (header.getInt(i * 4) >>> 8 >= 2) {
                chunks++;
            }
        }
        return chunks;
    }

    private static void readFully(FileChannel in, ByteBuffer buffer, long position) throws IOException {
        while (buffer.hasRemaining()) {
            int n = in.read(buffer, position + buffer.position());
            if (n < 0) {
                throw new IOException("Unexpected end of region file");
            }
        }
        buffer.flip();
    }

    private static void writeFully(FileChannel out, ByteBuffer buffer, long position) throws IOException {
        long start = position;
        while (buffer.hasRemaining()) {
            start += out.write(buffer, start);
        }
    }
}
