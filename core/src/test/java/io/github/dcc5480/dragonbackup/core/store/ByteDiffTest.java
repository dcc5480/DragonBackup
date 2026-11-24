package io.github.dcc5480.dragonbackup.core.store;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ByteDiffTest {
    private static byte[] edited(byte[] base, Random random, int edits) {
        byte[] out = base.clone();
        for (int i = 0; i < edits; i++) {
            int at = random.nextInt(out.length);
            int kind = random.nextInt(3);
            int length = 1 + random.nextInt(Math.min(400, out.length - at));
            if (kind == 0) {
                for (int j = 0; j < length; j++) {
                    out[at + j] = (byte) random.nextInt(256);
                }
            } else if (kind == 1) {
                byte[] shorter = new byte[out.length - length];
                System.arraycopy(out, 0, shorter, 0, at);
                System.arraycopy(out, at + length, shorter, at, out.length - at - length);
                out = shorter.length > 100 ? shorter : out;
            } else {
                byte[] longer = new byte[out.length + length];
                System.arraycopy(out, 0, longer, 0, at);
                for (int j = 0; j < length; j++) {
                    longer[at + j] = (byte) random.nextInt(256);
                }
                System.arraycopy(out, at, longer, at + length, out.length - at);
                out = longer;
            }
        }
        return out;
    }

    @Test
    void rebuildsWhatItEncodes() throws IOException {
        Random random = new Random(11);
        for (int round = 0; round < 300; round++) {
            byte[] base = new byte[200 + random.nextInt(60000)];
            random.nextBytes(base);
            byte[] target = edited(base, random, random.nextInt(12));
            byte[] diff = ByteDiff.encode(base, target);
            assertNotNull(diff);
            assertArrayEquals(target, ByteDiff.apply(base, diff, target.length));
        }
    }

    @Test
    void aSmallEditCostsLittle() throws IOException {
        Random random = new Random(2);
        byte[] base = new byte[1 << 20];
        random.nextBytes(base);
        byte[] target = base.clone();
        Arrays.fill(target, 5000, 5010, (byte) 7);
        byte[] diff = ByteDiff.encode(base, target);
        assertTrue(diff.length < 64, diff.length + " bytes");
        assertArrayEquals(target, ByteDiff.apply(base, diff, target.length));
    }

    @Test
    void movedBlocksAreCopied() throws IOException {
        Random random = new Random(3);
        byte[] a = new byte[20000];
        byte[] b = new byte[20000];
        random.nextBytes(a);
        random.nextBytes(b);
        byte[] base = new byte[40000];
        System.arraycopy(a, 0, base, 0, a.length);
        System.arraycopy(b, 0, base, a.length, b.length);
        byte[] target = new byte[40000];
        System.arraycopy(b, 0, target, 0, b.length);
        System.arraycopy(a, 0, target, b.length, a.length);
        byte[] diff = ByteDiff.encode(base, target);
        assertTrue(diff.length < 64, diff.length + " bytes");
        assertArrayEquals(target, ByteDiff.apply(base, diff, target.length));
    }

    @Test
    void tooSmallOrTooLargeGetsNoDiff() {
        assertNull(ByteDiff.encode(new byte[8], new byte[100]));
        assertNull(ByteDiff.encode(new byte[100], new byte[8]));
        assertNull(ByteDiff.encode(new byte[ByteDiff.MAX_INPUT + 1], new byte[100]));
    }

    @Test
    void aDamagedDiffFailsCleanly() throws IOException {
        Random random = new Random(5);
        byte[] base = new byte[5000];
        random.nextBytes(base);
        byte[] target = edited(base, random, 6);
        byte[] diff = ByteDiff.encode(base, target);
        for (int round = 0; round < 3000; round++) {
            byte[] broken = diff.clone();
            int flips = 1 + random.nextInt(4);
            for (int i = 0; i < flips; i++) {
                broken[random.nextInt(broken.length)] ^= (byte) (1 << random.nextInt(8));
            }
            try {
                byte[] out = ByteDiff.apply(base, broken, target.length);
                assertTrue(out.length == target.length);
            } catch (IOException expected) {
                // the only other outcome: never another exception
            }
        }
        assertThrows(IOException.class, () -> ByteDiff.apply(base, new byte[0], 10));
        assertThrows(IOException.class, () -> ByteDiff.apply(base, diff, target.length + 1));
    }
}
