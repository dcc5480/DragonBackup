package io.github.dcc5480.dragonbackup.core.io.zlib;

import io.github.dcc5480.dragonbackup.core.io.Compression;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.Adler32;
import java.util.zip.Inflater;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The port writes what zlib writes, at every level, on real chunks and on the inputs that tell deflates apart. */
class ExactDeflateTest {
    private static final Path CORPUS = Paths.get("..", "tests", "fixtures", "corpus");

    private static List<byte[]> inputs() throws Exception {
        List<byte[]> out = new ArrayList<>();
        Random random = new Random(7);
        for (int size : new int[]{0, 1, 2, 3, 4, 5, 257, 258, 259, 32767, 32768, 32769, 65535, 65536, 200000}) {
            byte[] noise = new byte[size];
            random.nextBytes(noise);
            out.add(noise);
            byte[] runs = new byte[size];
            for (int i = 0; i < size; i++) {
                runs[i] = (byte) (i / 300 % 5);
            }
            out.add(runs);
            byte[] mixed = new byte[size];
            for (int i = 0; i < size; ) {
                int length = Math.min(size - i, 1 + random.nextInt(600));
                if (i > 0 && random.nextBoolean()) {
                    int from = random.nextInt(i);
                    for (int j = 0; j < length; j++) {
                        mixed[i + j] = mixed[from + j];
                    }
                } else {
                    for (int j = 0; j < length; j++) {
                        mixed[i + j] = (byte) ('a' + random.nextInt(8));
                    }
                }
                i += length;
            }
            out.add(mixed);
        }
        try (Stream<Path> files = Files.walk(CORPUS)) {
            for (Path p : files.filter(f -> f.getFileName().toString().contains("_region_")).sorted().limit(120).collect(Collectors.toList())) {
                byte[] raw = Compression.decompressChunk(Files.readAllBytes(p));
                if (raw != null) {
                    out.add(raw);
                }
            }
        }
        return out;
    }

    @Test
    void writesWhatZlibWritesAtEveryLevel() throws Exception {
        for (byte[] input : inputs()) {
            for (int level = 1; level <= 9; level++) {
                byte[] zlib = ExactDeflate.jvm(input, level);
                assertArrayEquals(zlib, ExactDeflate.deflate(input, level), input.length + " bytes at level " + level);
                assertTrue(ExactDeflate.matches(input, zlib, 0, zlib.length, level));
            }
        }
    }

    @Test
    void aSliceOfALargerArrayIsDeflatedAlone() {
        byte[] data = new byte[100000];
        new Random(3).nextBytes(data);
        Arrays.fill(data, 2000, 60000, (byte) 9);
        byte[] slice = Arrays.copyOfRange(data, 1000, 70000);
        assertArrayEquals(ExactDeflate.jvm(slice, 6), ExactDeflate.deflate(data, 1000, 69000, 6));
    }

    @Test
    void matchesFindsOnlyTheRightBytes() {
        byte[] input = new byte[50000];
        for (int i = 0; i < input.length; i++) {
            input[i] = (byte) (i * i >>> 5);
        }
        byte[] six = ExactDeflate.deflate(input, 6);
        byte[] framed = new byte[six.length + 8];
        System.arraycopy(six, 0, framed, 4, six.length);
        assertTrue(ExactDeflate.matches(input, framed, 4, six.length, 6));
        assertFalse(ExactDeflate.matches(input, framed, 4, six.length - 1, 6));
        assertFalse(ExactDeflate.matches(input, framed, 3, six.length, 6));
        framed[4 + six.length / 2] ^= 1;
        assertFalse(ExactDeflate.matches(input, framed, 4, six.length, 6));
        assertThrows(IllegalArgumentException.class, () -> ExactDeflate.deflate(input, 0));
    }

    @Test
    void thisJvmIsStandardAndRestoresAgree() throws IOException {
        assertTrue(ExactDeflate.jvmIsStandard());
        assertFalse(Compression.usesPortedDeflate());
    }

    @Test
    void zlibWrapperOfThePortIsZlibs() throws Exception {
        byte[] input = new byte[9000];
        new Random(1).nextBytes(input);
        Arrays.fill(input, 100, 6000, (byte) 4);
        for (int level : new int[]{1, 2, 5, 6, 7, 9}) {
            byte[] body = ExactDeflate.deflate(input, level);
            java.util.zip.Deflater d = new java.util.zip.Deflater(level);
            d.setInput(input);
            d.finish();
            byte[] zlib = new byte[20000];
            int n = d.deflate(zlib);
            d.end();
            assertEquals(body.length + 6, n);
            assertArrayEquals(body, Arrays.copyOfRange(zlib, 2, n - 4));
            Adler32 adler = new Adler32();
            adler.update(input);
            Inflater inflater = new Inflater();
            inflater.setInput(zlib, 0, n);
            byte[] back = new byte[input.length];
            assertEquals(input.length, inflater.inflate(back));
            inflater.end();
            assertArrayEquals(input, back);
        }
    }
}
