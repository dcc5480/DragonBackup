package io.github.dcc5480.dragonbackup.core.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The extended attributes kept (store format 12): a Finder alias's flag, reduced, and nothing else. */
class FileAttrsTest {
    @TempDir
    Path dir;

    private static byte[] finderInfo(String typeAndCreator, int flags, int position) {
        byte[] info = new byte[32];
        System.arraycopy(typeAndCreator.getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, info, 0, 8);
        info[8] = (byte) (flags >> 8);
        info[9] = (byte) flags;
        info[11] = (byte) position;
        info[20] = 7;  // an extended field
        return info;
    }

    @Test
    void onlyAnAliasKeepsItsFinderInfoAndOnlyItsTypeCreatorAndFlag() {
        byte[] expected = new byte[32];
        System.arraycopy("fdrpMACS".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, expected, 0, 8);
        expected[8] = (byte) 0x80;
        assertArrayEquals(expected, FileAttrs.keptFinderInfo(finderInfo("fdrpMACS", 0x8000 | 0x0400 | 0x000E, 40)));
        assertNull(FileAttrs.keptFinderInfo(finderInfo("TEXTttxt", 0x000C, 40)));  // a colour label only
        assertNull(FileAttrs.keptFinderInfo(new byte[16]));
        assertNull(FileAttrs.keptFinderInfo(null));
    }

    @Test
    void aFileThatIsNotBookmarkDataIsNotAsked() throws Exception {
        Path file = Files.write(dir.resolve("notes.txt"), "notes".getBytes());
        assertNull(FileAttrs.read(file, Files.readAllBytes(file)));
    }

    @Test
    void aRestoreSetsNoAttributeOutsideTheList() throws Exception {
        Path file = Files.write(dir.resolve("file"), new byte[]{1});
        Map<String, Object> attrs = new HashMap<>();
        attrs.put("com.apple.quarantine", "30303831");
        attrs.put("security.capability", "01000002");
        assertTrue(FileAttrs.apply(file, attrs));
        assertTrue(FileAttrs.apply(file, Collections.singletonMap(FileAttrs.FINDER_INFO, "not hex")));
        if (FileAttrs.MAC) {
            Process p = new ProcessBuilder("/usr/bin/xattr", file.toString()).redirectErrorStream(true).start();
            assertTrue(new String(readAll(p.getInputStream())).trim().isEmpty(), "no attribute was set");
        }
    }

    private static byte[] readAll(java.io.InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[256];
        for (int n; (n = in.read(buf)) > 0; ) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
