package io.github.dcc5480.dragonbackup;

import io.github.dcc5480.dragonbackup.core.io.RegionFile;
import io.github.dcc5480.dragonbackup.core.io.RegionWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The mods' chunk range copy (mod-common ChunkCopier): only the range's chunks, byte for byte. */
class ChunkCopierTest {
    @TempDir
    Path dir;

    private static byte[] chunk(Random random, int size, int compression) {
        ByteBuffer b = ByteBuffer.allocate(4 + size);
        b.putInt(size).put((byte) compression);
        byte[] payload = new byte[size - 1];
        random.nextBytes(payload);
        b.put(payload);
        return b.array();
    }

    private void writeRegion(Path path, int seed) throws IOException {
        Random random = new Random(seed);
        RegionWriter writer = new RegionWriter();
        for (int x = 0; x < 32; x++) {
            for (int z = 0; z < 32; z++) {
                if ((x + z) % 3 != 0) {  // some chunks missing
                    writer.addChunk(x, z, chunk(random, 100 + random.nextInt(9000), 2), 1000 + x * 32 + z);
                }
            }
        }
        writer.write(path);
    }

    @Test
    void copiesOnlyTheRangeAcrossRegionFiles() throws IOException {
        Path world = dir.resolve("world");
        writeRegion(world.resolve("region/r.-1.0.mca"), 1);
        writeRegion(world.resolve("region/r.0.0.mca"), 2);
        writeRegion(world.resolve("entities/r.0.0.mca"), 3);
        ChunkCopier.Location location = ChunkCopier.locate(Collections.singletonList(world), "overworld");
        assertEquals("region", location.storeKey);
        Path dest = dir.resolve("copy");
        int copied = ChunkCopier.copy(location, -3, 2, 4, 5, dest);

        int expected = 0;
        for (String folder : new String[] {"region", "entities"}) {
            for (int rx = -1; rx <= 0; rx++) {
                Path original = world.resolve(folder + "/r." + rx + ".0.mca");
                Path copy = dest.resolve(folder + "/r." + rx + ".0.mca");
                if (!Files.exists(original)) {
                    assertFalse(Files.exists(copy));
                    continue;
                }
                RegionFile a = new RegionFile(original);
                RegionFile b = new RegionFile(copy);
                for (int x = 0; x < 32; x++) {
                    for (int z = 0; z < 32; z++) {
                        int wx = rx * 32 + x;
                        boolean inRange = wx >= -3 && wx <= 4 && z >= 2 && z <= 5;
                        byte[] blob = a.chunkBlob(x, z);
                        if (inRange && blob != null) {
                            expected++;
                            assertArrayEquals(blob, b.chunkBlob(x, z), folder + " " + wx + "," + z);
                            assertEquals(a.timestamp(x, z), b.timestamp(x, z));
                        } else {
                            assertNull(b.chunkBlob(x, z));
                            assertEquals(0, b.timestamp(x, z));
                        }
                    }
                }
                assertTrue(Files.size(copy) < Files.size(original) / 10, "a small range copies a small file");
                assertEquals(0, Files.size(copy) % ChunkCopier.SECTOR);
            }
        }
        assertEquals(expected, copied);
    }

    @Test
    void aRegionFolderIsAlwaysOneInTheWorld() throws IOException {
        Path world = dir.resolve("world");
        writeRegion(world.resolve("DIM7/region/r.0.0.mca"), 1);
        writeRegion(dir.resolve("elsewhere/region/r.0.0.mca"), 2);
        java.util.List<Path> roots = Collections.singletonList(world);
        assertEquals("DIM7/region", ChunkCopier.locate(roots, "DIM7/region").storeKey);
        // The world's own folder by its full path would make the copy write over the live file.
        for (String folder : new String[] {world.resolve("DIM7/region").toString(), "../elsewhere/region", "DIM7/../../elsewhere/region",
            "/region", "C:/world/region", "\\\\server\\share/region"}) {
            assertThrows(IOException.class, () -> ChunkCopier.locate(roots, folder), folder);
        }
    }

    @Test
    void bringsOversizedChunksAndFindsDimensions() throws IOException {
        Path world = dir.resolve("world");
        RegionWriter writer = new RegionWriter();
        writer.addChunk(1, 1, new byte[] {0, 0, 0, 1, (byte) 0x82}, 7);  // stored in c.1.1.mcc
        writer.write(world.resolve("DIM-1/region/r.0.0.mca"));
        Files.write(world.resolve("DIM-1/region/c.1.1.mcc"), new byte[] {1, 2, 3});
        Files.write(world.resolve("DIM-1/region/c.9.9.mcc"), new byte[] {4});
        ChunkCopier.Location location = ChunkCopier.locate(Collections.singletonList(world), "the_nether");
        assertEquals("DIM-1/region", location.storeKey);
        Path dest = dir.resolve("copy");
        assertEquals(1, ChunkCopier.copy(location, 0, 0, 1, 1, dest));
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(dest.resolve("DIM-1/region/c.1.1.mcc")));
        assertFalse(Files.exists(dest.resolve("DIM-1/region/c.9.9.mcc")));
        assertThrows(IOException.class, () -> ChunkCopier.locate(Collections.singletonList(world), "the_end"));

        // A server that keeps each dimension in its own world folder (Bukkit): store keys carry the folder's name.
        Path nether = dir.resolve("world_nether");
        writer.write(nether.resolve("DIM-1/region/r.0.0.mca"));
        ChunkCopier.Location split = ChunkCopier.locate(Arrays.asList(dir.resolve("main"), nether), "the_nether");
        assertEquals("world_nether/DIM-1/region", split.storeKey);
        assertEquals("world_nether/DIM-1/region",
            ChunkCopier.locate(Arrays.asList(dir.resolve("main"), nether), "world_nether/DIM-1/region").storeKey);
    }
}
