package io.github.dcc5480.dragonbackup.core.snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Dimension names for restore-chunks (same cases as tests/ci/test_chunk_restore.py). */
class ChunkRestorerTest {
    private static Map<String, Object> regions(String... keys) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : keys) {
            m.put(k, new LinkedHashMap<String, Object>());
        }
        return m;
    }

    @Test
    void dimensionNamesResolveToTheSnapshotsFolders(@TempDir Path world) {
        assertEquals("region", ChunkRestorer.resolveRegionDir(regions("region/r.0.0.mca", "DIM-1/region/r.0.0.mca"), world, "overworld"));
        assertEquals("DIM-1/region", ChunkRestorer.resolveRegionDir(regions("region/r.0.0.mca", "DIM-1/region/r.0.0.mca"), world, "the_nether"));
        assertEquals("dimensions/minecraft/the_end/region",
            ChunkRestorer.resolveRegionDir(regions("dimensions/minecraft/the_end/region/r.0.0.mca"), world, "minecraft:the_end"));
        assertEquals("dimensions/mymod/mining/region",
            ChunkRestorer.resolveRegionDir(regions("dimensions/mymod/mining/region/r.1.0.mca"), world, "mymod:mining"));
        Map<String, Object> bukkit = regions("survival/region/r.0.0.mca", "survival_nether/DIM-1/region/r.0.0.mca");
        assertEquals("survival_nether/DIM-1/region", ChunkRestorer.resolveRegionDir(bukkit, world, "the_nether"));
        assertEquals("survival/region", ChunkRestorer.resolveRegionDir(bukkit, world, "overworld"));
        assertEquals("DIM7/region", ChunkRestorer.resolveRegionDir(regions(), world, "DIM7/region"));
    }

    @Test
    void ambiguousOrMissingDimensionsAreRefused(@TempDir Path world) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
            ChunkRestorer.resolveRegionDir(regions("survival/region/r.0.0.mca", "lobby/region/r.0.0.mca"), world, "overworld"));
        assertTrue(e.getMessage().contains("several world folders"));
        e = assertThrows(IllegalArgumentException.class, () ->
            ChunkRestorer.resolveRegionDir(regions("region/r.0.0.mca"), world, "the_end"));
        assertTrue(e.getMessage().contains("no chunks of dimension the_end"));
    }
}
