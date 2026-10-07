package io.github.dcc5480.dragonbackup.core.cli;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ImportLabelsTest {
    @Test
    void namesAreTheSourcesOwnUnlessShared() {
        assertEquals(Arrays.asList("daily.1", "world", "export"), ImportSources.labels(Arrays.asList(
                "/b/daily.1.zip", "/b/daily.0/world", "https://example.com/files/export.tar.gz?x=1")));
    }

    @Test
    void sharedNamesGetTheFoldersWhereTheyDiffer() {
        assertEquals(Arrays.asList("monthly.1/.../world", "monthly.2/.../world",
                        "monthly.1/.../Backup-world-1", "monthly.2/.../Backup-world-1", "Backup-world-2"),
                ImportSources.labels(Arrays.asList(
                        "/a/snap/monthly.1/home/s/world/", "/a/snap/monthly.2/home/s/world",
                        "/a/snap/monthly.1/home/s/backups/Backup-world-1.zip", "/a/snap/monthly.2/home/s/backups/Backup-world-1.zip",
                        "/a/snap/monthly.2/home/s/backups/Backup-world-2.zip")));
        // Paths of different shapes keep every folder where they differ.
        assertEquals(Arrays.asList("snap/monthly.1/home/s/world", "old/world"),
                ImportSources.labels(Arrays.asList("/a/snap/monthly.1/home/s/world", "/a/old/world")));
    }
}
