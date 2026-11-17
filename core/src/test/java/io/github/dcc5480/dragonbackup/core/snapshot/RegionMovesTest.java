package io.github.dcc5480.dragonbackup.core.snapshot;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The paths Minecraft moved region files from (SnapshotCreator.movedFrom): 26.1's vanilla dimensions, 1.16's mod ones. */
class RegionMovesTest {
    @Test
    void eachDimensionsRegionFilesComeFromTheirOldFolder() {
        assertEquals("region/r.0.0.mca", SnapshotCreator.movedFrom("dimensions/minecraft/overworld/region/r.0.0.mca"));
        assertEquals("entities/r.-1.2.mca", SnapshotCreator.movedFrom("dimensions/minecraft/overworld/entities/r.-1.2.mca"));
        assertEquals("poi/r.3.-4.mca", SnapshotCreator.movedFrom("dimensions/minecraft/overworld/poi/r.3.-4.mca"));
        assertEquals("DIM-1/region/r.0.0.mca", SnapshotCreator.movedFrom("dimensions/minecraft/the_nether/region/r.0.0.mca"));
        assertEquals("DIM1/poi/r.0.0.mca", SnapshotCreator.movedFrom("dimensions/minecraft/the_end/poi/r.0.0.mca"));
        // A server's dimensions in folders of their own.
        assertEquals("world_nether/DIM-1/region/r.0.0.mca",
                SnapshotCreator.movedFrom("world_nether/dimensions/minecraft/the_nether/region/r.0.0.mca"));
    }

    @Test
    void modDimensionsCameFromTheWorldsTopIn116() {
        assertEquals("examplemod/skylands/region/r.0.0.mca",
                SnapshotCreator.movedFrom("dimensions/examplemod/skylands/region/r.0.0.mca"));
        assertEquals("world/somemod/deep/poi/r.1.1.mca", SnapshotCreator.movedFrom("world/dimensions/somemod/deep/poi/r.1.1.mca"));
    }

    @Test
    void otherPathsWereNotMoved() {
        assertNull(SnapshotCreator.movedFrom("region/r.0.0.mca"));
        assertNull(SnapshotCreator.movedFrom("dimensions/minecraft/custom/region/r.0.0.mca"));
        assertNull(SnapshotCreator.movedFrom("dimensions/somemod/a/b/region/r.0.0.mca"));
        assertNull(SnapshotCreator.movedFrom("dimensions/minecraft/overworld/data/raids.dat"));
        assertNull(SnapshotCreator.movedFrom("dimensions/minecraft/overworld/region/r.0.0.mcr"));
        assertNull(SnapshotCreator.movedFrom("dimensions/minecraft/overworld/region/c.0.0.mcc"));
        assertNull(SnapshotCreator.movedFrom("xdimensions/minecraft/overworld/region/r.0.0.mca"));
    }
}
