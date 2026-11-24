package io.github.dcc5480.dragonbackup.core.io.zlib;

import io.github.dcc5480.dragonbackup.core.io.Compression;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * How much slower the engine's own deflate (the port) is than this JVM's zlib, on this
 * machine (tools/zlib_speed.py runs it): each input deflated at levels 6 and 9 by both, the
 * best of three rounds after one to warm up. Inputs: the files named (jars are read entry by
 * entry, region chunk files chunk by chunk). Also says whether the JVM writes standard zlib's
 * bytes, which decides whether restores use the port at all.
 */
public final class DeflateSpeed {
    private DeflateSpeed() {
    }

    public static void main(String[] args) throws Exception {
        List<byte[]> inputs = new ArrayList<>();
        for (String a : args) {
            Path p = Paths.get(a);
            if (Files.isDirectory(p)) {
                try (Stream<Path> files = Files.walk(p)) {
                    for (Path f : files.filter(Files::isRegularFile).sorted().collect(Collectors.toList())) {
                        add(f, inputs);
                    }
                }
            } else {
                add(p, inputs);
            }
        }
        long total = 0;
        for (byte[] b : inputs) {
            total += b.length;
        }
        System.out.printf(Locale.ROOT, "inputs: %d, %.1f MB; Java %s on %s %s%n", inputs.size(), total / 1e6,
                System.getProperty("java.version"), System.getProperty("os.name"), System.getProperty("os.arch"));
        System.out.println("JVM zlib writes standard zlib's bytes: " + ExactDeflate.jvmIsStandard());
        for (int level : new int[]{6, 9}) {
            double jvm = Double.MAX_VALUE;
            double port = Double.MAX_VALUE;
            boolean same = true;
            for (int round = 0; round < 4; round++) {
                long t = System.nanoTime();
                List<byte[]> a = new ArrayList<>(inputs.size());
                for (byte[] in : inputs) {
                    a.add(Compression.deflate(in, level, true));
                }
                double tj = (System.nanoTime() - t) / 1e9;
                t = System.nanoTime();
                for (int i = 0; i < inputs.size(); i++) {
                    byte[] b = ExactDeflate.deflate(inputs.get(i), level);
                    if (round == 0 && !Arrays.equals(a.get(i), b)) {
                        same = false;
                    }
                }
                double tp = (System.nanoTime() - t) / 1e9;
                if (round > 0) {
                    jvm = Math.min(jvm, tj);
                    port = Math.min(port, tp);
                }
            }
            System.out.printf(Locale.ROOT, "level %d: JVM zlib %.2f s (%.0f MB/s), port %.2f s (%.0f MB/s): port takes %.2fx as long;"
                            + " same bytes: %s%n", level, jvm, total / 1e6 / jvm, port, total / 1e6 / port, port / jvm, same);
        }
    }

    private static void add(Path f, List<byte[]> inputs) throws IOException {
        String name = f.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".jar") || name.endsWith(".zip")) {
            try (ZipFile z = new ZipFile(f.toFile())) {
                Enumeration<? extends ZipEntry> entries = z.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry e = entries.nextElement();
                    if (!e.isDirectory() && e.getSize() > 0 && e.getSize() < 32 << 20) {
                        try (InputStream in = z.getInputStream(e)) {
                            ByteArrayOutputStream out = new ByteArrayOutputStream();
                            byte[] buf = new byte[1 << 16];
                            int n;
                            while ((n = in.read(buf)) > 0) {
                                out.write(buf, 0, n);
                            }
                            inputs.add(out.toByteArray());
                        }
                    }
                }
            }
        } else if (name.contains("_region_")) {
            byte[] raw = Compression.decompressChunk(Files.readAllBytes(f));
            if (raw != null) {
                inputs.add(raw);
            }
        } else if (name.endsWith(".mca") || name.endsWith(".mcr")) {
            byte[] region = Files.readAllBytes(f);
            for (int i = 0; i < 1024 && region.length >= 8192; i++) {
                int off = ((region[i * 4] & 0xFF) << 16 | (region[i * 4 + 1] & 0xFF) << 8 | (region[i * 4 + 2] & 0xFF)) * 4096;
                int sectors = region[i * 4 + 3] & 0xFF;
                if (off >= 8192 && sectors > 0 && off + sectors * 4096L <= region.length) {
                    byte[] raw = Compression.decompressChunk(Arrays.copyOfRange(region, off, off + sectors * 4096));
                    if (raw != null) {
                        inputs.add(raw);
                    }
                }
            }
        }
    }
}
