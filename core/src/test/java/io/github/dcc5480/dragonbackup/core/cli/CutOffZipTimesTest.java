package io.github.dcc5480.dragonbackup.core.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The save times of a zip cut off before its end come from one pass over it, however many
 * region files it holds: identical copies of one tie on level.dat, and the tie-break reads
 * every region file's chunk times, which once cost a pass per region file (hours for a
 * large world, before the import had made its store).
 */
class CutOffZipTimesTest {
    @Test
    void oneCutOffZipIsReadInOnePass(@TempDir Path dir) throws Exception {
        int regions = 60;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("world/level.dat"));
            zip.write(new byte[]{0x1f, (byte) 0x8b});  // not NBT: the member's time stands in
            for (int r = 0; r < regions; r++) {
                ByteBuffer region = ByteBuffer.allocate(3 * 4096);
                region.putInt(0, (2 << 8) | 1);  // one chunk, at sector 2
                region.putInt(4096, 1_000_000 + r);  // its save time, in seconds
                zip.putNextEntry(new ZipEntry("world/region/r." + r + ".0.mca"));
                zip.write(region.array());
            }
            zip.putNextEntry(new ZipEntry("world/data/lost.dat"));
            byte[] noise = new byte[100_000];
            new java.util.Random(1).nextBytes(noise);  // stays about 100 KB deflated
            zip.write(noise);
        }
        byte[] whole = bytes.toByteArray();
        Path cut = dir.resolve("world.zip");
        Files.write(cut, java.util.Arrays.copyOf(whole, whole.length - 60_000));  // into lost.dat, no end record
        SourceTimes.cutOffZips = true;
        try {
            assertTrue(ImportSources.cutOff(cut));
            long before = SourceTimes.cutOffPasses.get();
            SourceTimes times = SourceTimes.read(cut.toString(), true, null, true);
            assertEquals(1, SourceTimes.cutOffPasses.get() - before, "passes over the cut-off zip");
            assertEquals((1_000_000L + regions - 1) * 1000, times.newestChunk);
        } finally {
            SourceTimes.cutOffZips = false;
        }
    }
}
