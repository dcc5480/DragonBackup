package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.io.RegionFile;
import io.github.dcc5480.dragonbackup.core.nbt.Nbt;
import io.github.dcc5480.dragonbackup.core.snapshot.Restorer;
import io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy;
import io.github.dcc5480.dragonbackup.core.snapshot.SourceScan;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Where the import command's snapshots come from: downloads, archive extraction, the world
 * inside each source, and the byte-for-byte comparison of a restored world.
 */
final class ImportSources {
    private ImportSources() {
    }

    static final List<String> ARCHIVE_SUFFIXES = Arrays.asList(
            ".zip", ".tar", ".tar.gz", ".tgz", ".tar.xz", ".txz", ".tar.bz2", ".tbz2", ".tar.zst", ".7z", ".rar");

    static boolean isUrl(String source) {
        String s = source.toLowerCase(Locale.ROOT);
        return s.startsWith("http://") || s.startsWith("https://");
    }

    static String archiveSuffix(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        String best = null;
        for (String suffix : ARCHIVE_SUFFIXES) {
            if (lower.endsWith(suffix) && (best == null || suffix.length() > best.length())) {
                best = suffix;
            }
        }
        return best;
    }

    static boolean isArchive(Path file) {
        return Files.isRegularFile(file) && archiveSuffix(file.getFileName().toString()) != null;
    }

    /** A short name for a source: its file or directory name without the archive suffix. */
    static String label(String source) {
        String s = source;
        if (isUrl(s)) {
            s = s.replaceAll("[?#].*$", "");
            try {
                s = URLDecoder.decode(s, "UTF-8");
            } catch (IllegalArgumentException | java.io.UnsupportedEncodingException ignored) {
                // keep the raw text
            }
        }
        s = s.replace('\\', '/');
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        String name = s.substring(s.lastIndexOf('/') + 1);
        String suffix = archiveSuffix(name);
        return suffix == null ? name : name.substring(0, name.length() - suffix.length());
    }

    /**
     * Short names that tell the sources apart: their last path components without archive
     * suffixes when those differ, else the part of each path that differs from the others
     * (".../monthly.39/Minecraft/world" and ".../monthly.40/Minecraft/world" become
     * "monthly.39" and "monthly.40").
     */
    static List<String> labels(List<String> sources) {
        List<String> plain = new ArrayList<>();
        for (String s : sources) {
            plain.add(label(s));
        }
        if (new HashSet<>(plain).size() == plain.size()) {
            return plain;
        }
        List<String[]> parts = new ArrayList<>();
        int shortest = Integer.MAX_VALUE;
        for (String s : sources) {
            String path = s;
            if (isUrl(s)) {
                try {
                    path = URLDecoder.decode(s.replaceAll("[?#].*$", ""), "UTF-8");
                } catch (IllegalArgumentException | java.io.UnsupportedEncodingException e) {
                    path = s;
                }
            }
            String[] p = path.replace('\\', '/').replaceAll("/+$", "").split("/");
            String suffix = archiveSuffix(p[p.length - 1]);
            if (suffix != null) {
                p[p.length - 1] = p[p.length - 1].substring(0, p[p.length - 1].length() - suffix.length());
            }
            parts.add(p);
            shortest = Math.min(shortest, p.length);
        }
        int prefix = 0;
        while (prefix < shortest - 1 && sameComponent(parts, prefix, false)) {
            prefix++;
        }
        int suffix = 0;
        while (prefix + suffix < shortest - 1 && sameComponent(parts, suffix, true)) {
            suffix++;
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < sources.size(); i++) {
            String[] p = parts.get(i);
            String name = String.join("/", Arrays.asList(p).subList(prefix, p.length - suffix));
            out.add(sources.size() == 1 || name.isEmpty() ? label(sources.get(i)) : name);
        }
        return new HashSet<>(out).size() < out.size() ? plain : out;  // the same path twice: plain names
    }

    /** True if path component k (counted from the end if fromEnd) is the same in all paths. */
    private static boolean sameComponent(List<String[]> parts, int k, boolean fromEnd) {
        String first = null;
        for (String[] p : parts) {
            String c = p[fromEnd ? p.length - 1 - k : k];
            if (first == null) {
                first = c;
            } else if (!first.equals(c)) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------------------
    // Downloads
    // ------------------------------------------------------------------------------

    private static final Pattern DISPOSITION = Pattern.compile("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?", Pattern.CASE_INSENSITIVE);

    /**
     * Downloads url into the empty directory dir, under the server's file name. Retries
     * (resuming where the server allows it) and checks the length the server announced.
     */
    static Path download(String url, Path dir, Consumer<String> log) throws IOException {
        Files.createDirectories(dir);
        IOException last = null;
        Path target = null;
        for (int attempt = 1; attempt <= 6; attempt++) {
            if (attempt > 1) {
                long wait = Math.min(60, 1L << attempt);
                log.accept("download failed (" + last.getMessage() + "); retrying in " + wait + " s");
                try {
                    TimeUnit.SECONDS.sleep(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("download interrupted", e);
                }
            }
            try {
                target = downloadOnce(url, dir, target);
                return target;
            } catch (IOException e) {
                last = e;
            }
        }
        throw new IOException("could not download " + url + ": " + last.getMessage(), last);
    }

    private static Path downloadOnce(String url, Path dir, Path partial) throws IOException {
        long have = partial != null && Files.exists(partial) ? Files.size(partial) : 0;
        HttpURLConnection c = open(url, have);
        int code = c.getResponseCode();
        if (code != 200 && code != 206) {
            c.disconnect();
            throw new IOException("HTTP " + code);
        }
        Path target = partial;
        if (target == null) {
            target = dir.resolve(fileName(c, url));
        }
        boolean append = code == 206 && have > 0;
        long expected = c.getContentLengthLong();
        if (expected >= 0 && append) {
            expected += have;
        }
        try (InputStream in = c.getInputStream();
             OutputStream out = Files.newOutputStream(target, append
                     ? new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.APPEND}
                     : new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE})) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } finally {
            c.disconnect();
        }
        long size = Files.size(target);
        if (expected >= 0 && size != expected) {
            throw new IOException("received " + size + " of " + expected + " bytes");
        }
        return target;
    }

    /** Opens url, following redirects (also between http and https, which Java will not). */
    private static HttpURLConnection open(String url, long rangeStart) throws IOException {
        return open(url, rangeStart > 0 ? "bytes=" + rangeStart + "-" : null);
    }

    /**
     * Bytes start..end (inclusive) of url, or its last -start bytes when start is negative;
     * null if the server does not send ranges. total[0] receives the file's length.
     */
    static byte[] fetchRange(String url, long start, long end, long[] total) throws IOException {
        HttpURLConnection c = open(url, start < 0 ? "bytes=" + start : "bytes=" + start + "-" + end);
        try {
            if (c.getResponseCode() != 206) {
                return null;
            }
            String range = c.getHeaderField("Content-Range");  // bytes a-b/total
            if (range != null && range.contains("/") && total != null) {
                String t = range.substring(range.indexOf('/') + 1).trim();
                total[0] = t.equals("*") ? -1 : Long.parseLong(t);
            }
            try (InputStream in = c.getInputStream()) {
                return readAll(in);
            }
        } finally {
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String url, String range) throws IOException {
        String current = url;
        for (int hops = 0; hops < 10; hops++) {
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(30_000);
            c.setReadTimeout(120_000);
            c.setRequestProperty("User-Agent", "DragonBackup-import");
            if (range != null) {
                c.setRequestProperty("Range", range);
            }
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                current = new URL(new URL(current), c.getHeaderField("Location")).toString();
                c.disconnect();
                continue;
            }
            return c;
        }
        throw new IOException("too many redirects");
    }

    private static String fileName(HttpURLConnection c, String url) {
        String name = null;
        String disposition = c.getHeaderField("Content-Disposition");
        if (disposition != null) {
            Matcher m = DISPOSITION.matcher(disposition);
            if (m.find()) {
                name = m.group(1);
                try {
                    name = URLDecoder.decode(name, "UTF-8");
                } catch (IllegalArgumentException | java.io.UnsupportedEncodingException ignored) {
                    // keep it as sent
                }
            }
        }
        if (name == null || name.trim().isEmpty()) {
            name = label(c.getURL().toString());
            String suffix = archiveSuffix(c.getURL().getPath());
            if (suffix != null) {
                name += suffix;
            }
        }
        name = name.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\x00-\\x1f:*?\"<>|]", "_");
        return name.isEmpty() || name.equals(".") || name.equals("..") ? "download" : name;
    }

    // ------------------------------------------------------------------------------
    // Archives
    // ------------------------------------------------------------------------------

    /** Extracts archive into the directory dest (created). Damaged members are errors. */
    static void extract(Path archive, Path dest) throws IOException {
        Files.createDirectories(dest);
        String suffix = archiveSuffix(archive.getFileName().toString());
        if (".zip".equals(suffix)) {
            extractZip(archive, dest);
        } else if (".tar".equals(suffix)) {
            try (InputStream in = new BufferedInputStream(Files.newInputStream(archive), 1 << 16)) {
                extractTar(in, dest);
            }
        } else if (".tar.gz".equals(suffix) || ".tgz".equals(suffix)) {
            try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(archive), 1 << 16), 1 << 16)) {
                extractTar(in, dest);
            }
        } else {
            extractExternal(archive, dest);
        }
    }

    /** Resolves an archive member's name inside dest, refusing names that leave it. */
    private static Path member(Path dest, String name) throws IOException {
        String n = name.replace('\\', '/');  // zips made on Windows may use backslashes
        while (n.startsWith("/")) {
            n = n.substring(1);
        }
        Path p = dest.resolve(n).normalize();
        if (!p.startsWith(dest)) {
            throw new IOException("archive member outside the archive: " + name);
        }
        return p;
    }

    private static void extractZip(Path archive, Path dest) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile(), StandardCharsets.UTF_8)) {
            extractZipEntries(zip, dest);
        } catch (IllegalArgumentException e) {  // names that are not UTF-8: old zip tools wrote CP437
            try (ZipFile zip = new ZipFile(archive.toFile(), java.nio.charset.Charset.forName("IBM437"))) {
                extractZipEntries(zip, dest);
            }
        }
    }

    private static void extractZipEntries(ZipFile zip, Path dest) throws IOException {
        byte[] buf = new byte[1 << 16];
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry e = entries.nextElement();
            Path out = member(dest, e.getName());
            if (e.isDirectory() || e.getName().endsWith("\\")) {
                Files.createDirectories(out);
                continue;
            }
            Files.createDirectories(out.getParent());
            CRC32 crc = new CRC32();
            try (InputStream in = zip.getInputStream(e); OutputStream o = Files.newOutputStream(out)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    crc.update(buf, 0, n);
                    o.write(buf, 0, n);
                }
            } catch (IOException ex) {
                throw new IOException("damaged archive member " + e.getName() + ": " + ex.getMessage(), ex);
            }
            if (e.getCrc() != -1 && crc.getValue() != e.getCrc()) {
                throw new IOException("damaged archive member " + e.getName() + " (checksum mismatch)");
            }
            if (e.getTime() != -1) {
                Files.setLastModifiedTime(out, FileTime.fromMillis(e.getTime()));
            }
        }
    }

    /** Reads a tar stream: ustar and GNU long names, pax path records. */
    static void extractTar(InputStream in, Path dest) throws IOException {
        byte[] buf = new byte[1 << 16];
        readTar(in, (name, type, size, mtime, data) -> {
            Path out = member(dest, name);
            if (type == '5') {
                Files.createDirectories(out);
            } else if (type == '0' || type == '\0' || type == '7') {
                Files.createDirectories(out.getParent());
                try (OutputStream o = Files.newOutputStream(out)) {
                    int n;
                    while ((n = data.read(buf)) > 0) {
                        o.write(buf, 0, n);
                    }
                }
                Files.setLastModifiedTime(out, FileTime.fromMillis(mtime * 1000));
            }
            // links, devices: not part of a world
        });
    }

    /** One tar member: data holds exactly its bytes (what the visitor leaves unread is skipped). */
    interface TarVisitor {
        void member(String name, char type, long size, long mtimeSeconds, InputStream data) throws IOException;
    }

    /** Reads a tar stream (ustar, GNU long names, pax paths), calling the visitor for each member. */
    static void readTar(InputStream in, TarVisitor visitor) throws IOException {
        byte[] header = new byte[512];
        String longName = null;
        while (true) {
            if (!readFully(in, header)) {
                return;
            }
            boolean zero = true;
            for (byte b : header) {
                if (b != 0) {
                    zero = false;
                    break;
                }
            }
            if (zero) {
                return;
            }
            String name = cString(header, 0, 100);
            String prefix = cString(header, 345, 155);
            if (!prefix.isEmpty() && "ustar".equals(cString(header, 257, 5))) {
                name = prefix + "/" + name;
            }
            long size = octal(header, 124, 12);
            long mtime = octal(header, 136, 12);
            char type = (char) header[156];
            if (type == 'L' || type == 'x') {
                byte[] data = readBytes(in, size);
                skipPadding(in, size);
                if (type == 'L') {
                    longName = cString(data, 0, data.length);
                } else {
                    String path = paxPath(data);
                    if (path != null) {
                        longName = path;
                    }
                }
                continue;
            }
            if (longName != null) {
                name = longName;
                longName = null;
            }
            boolean hasData = type == '0' || type == '\0' || type == '7';
            Limited data = new Limited(in, hasData ? size : 0, name);
            visitor.member(name, type, size, mtime, data);
            data.skipRest();
            if (!hasData) {
                skip(in, size);
            }
            skipPadding(in, size);
        }
    }

    /** The next n bytes of a stream, without closing it. */
    private static final class Limited extends InputStream {
        private final InputStream in;
        private final String name;
        private long left;

        Limited(InputStream in, long n, String name) {
            this.in = in;
            this.left = n;
            this.name = name;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) {
                return -1;
            }
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) {
                throw new EOFException("archive ends inside " + name);
            }
            left -= n;
            return n;
        }

        void skipRest() throws IOException {
            byte[] buf = new byte[1 << 16];
            while (read(buf, 0, buf.length) > 0) {
                // discard
            }
        }

        @Override
        public void close() {
            // the archive stream stays open
        }
    }

    private static String paxPath(byte[] data) {
        String text = new String(data, StandardCharsets.UTF_8);
        for (String record : text.split("\n")) {
            int space = record.indexOf(' ');
            if (space > 0 && record.startsWith("path=", space + 1)) {
                return record.substring(space + 6);
            }
        }
        return null;
    }

    private static boolean readFully(InputStream in, byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            int n = in.read(b, off, b.length - off);
            if (n < 0) {
                if (off == 0) {
                    return false;
                }
                throw new EOFException("archive ends inside a header");
            }
            off += n;
        }
        return true;
    }

    private static byte[] readBytes(InputStream in, long size) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) size);
        byte[] buf = new byte[8192];
        long left = size;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) {
                throw new EOFException();
            }
            out.write(buf, 0, n);
            left -= n;
        }
        return out.toByteArray();
    }

    private static void skip(InputStream in, long n) throws IOException {
        while (n > 0) {
            long s = in.skip(n);
            if (s <= 0) {
                if (in.read() < 0) {
                    throw new EOFException();
                }
                s = 1;
            }
            n -= s;
        }
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        skip(in, (512 - size % 512) % 512);
    }

    private static String cString(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && end < b.length && b[end] != 0) {
            end++;
        }
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static long octal(byte[] b, int off, int len) {
        if ((b[off] & 0x80) != 0) {  // GNU base-256 for sizes over 8 GiB
            long v = b[off] & 0x7F;
            for (int i = off + 1; i < off + len; i++) {
                v = (v << 8) | (b[i] & 0xFF);
            }
            return v;
        }
        int i = off;
        while (i < off + len && (b[i] == ' ' || b[i] == 0)) {
            i++;
        }
        long v = 0;
        for (; i < off + len && b[i] >= '0' && b[i] <= '7'; i++) {
            v = v * 8 + (b[i] - '0');
        }
        return v;
    }

    /** Formats Java cannot read: the system's tar (bsdtar reads 7z and rar too), else 7-Zip. */
    private static void extractExternal(Path archive, Path dest) throws IOException {
        List<List<String>> commands = Arrays.asList(
                Arrays.asList("tar", "-xf", archive.toString(), "-C", dest.toString()),
                Arrays.asList("7z", "x", "-y", "-o" + dest, archive.toString()),
                Arrays.asList("7zz", "x", "-y", "-o" + dest, archive.toString()));
        StringBuilder errors = new StringBuilder();
        for (List<String> command : commands) {
            try {
                Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
                String output = new String(readAll(p.getInputStream()), StandardCharsets.UTF_8);
                if (p.waitFor() == 0) {
                    return;
                }
                errors.append("\n  ").append(command.get(0)).append(": ").append(lastLines(output, 3));
            } catch (IOException e) {
                errors.append("\n  ").append(command.get(0)).append(": not available");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("extraction interrupted", e);
            }
            deleteContents(dest);
        }
        throw new IOException("could not extract " + archive.getFileName() + " (Java reads .zip, .tar and .tar.gz;"
                + " other formats need tar or 7-Zip):" + errors);
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String lastLines(String s, int n) {
        String[] lines = s.trim().split("\\r?\\n");
        return String.join(" | ", Arrays.asList(lines).subList(Math.max(0, lines.length - n), lines.length));
    }

    // ------------------------------------------------------------------------------
    // Worlds
    // ------------------------------------------------------------------------------

    /**
     * The world inside root: root/worldPath if given, else the shallowest directory holding
     * level.dat (an error if several are equally shallow).
     */
    static Path findWorld(Path root, String worldPath) throws IOException {
        if (worldPath != null) {
            Path w = root.resolve(worldPath).normalize();
            if (!Files.isRegularFile(w.resolve("level.dat"))) {
                throw new IOException("no level.dat in " + worldPath + " inside " + root);
            }
            return w;
        }
        List<Path> level = Collections.singletonList(root);
        for (int depth = 0; depth < 8 && !level.isEmpty(); depth++) {
            List<Path> found = new ArrayList<>();
            List<Path> next = new ArrayList<>();
            for (Path dir : level) {
                if (Files.isRegularFile(dir.resolve("level.dat"))) {
                    found.add(dir);
                    continue;
                }
                try (java.util.stream.Stream<Path> children = Files.list(dir)) {
                    children.filter(Files::isDirectory).sorted().forEach(next::add);
                }
            }
            if (found.size() == 1) {
                return found.get(0);
            }
            if (found.size() > 1) {
                StringBuilder names = new StringBuilder();
                for (Path f : found) {
                    names.append("\n  ").append(SourceScan.relative(root, f));
                }
                throw new IOException("several worlds in " + root + "; choose one with --world:" + names);
            }
            level = next;
        }
        throw new IOException("no world (level.dat) found in " + root);
    }

    /** level.dat's LastPlayed (milliseconds), or null. */
    static Long lastPlayed(byte[] levelDat) {
        try {
            Map<String, Object> root = Nbt.parse(Compression.decompressNbtContainer(levelDat).raw).value;
            Object data = root.containsKey("Data") ? root.get("Data") : root;
            Object v = data instanceof Map ? ((Map<?, ?>) data).get("LastPlayed") : null;
            return v instanceof Number && ((Number) v).longValue() > 0 ? ((Number) v).longValue() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** When the world was last saved: LastPlayed, else level.dat's modification time. */
    static long savedAt(Path world) throws IOException {
        Path levelDat = world.resolve("level.dat");
        Long played = lastPlayed(Files.readAllBytes(levelDat));
        return played != null ? played : Files.getLastModifiedTime(levelDat).toMillis();
    }

    /** For sorting local sources before importing: the world's save time, read in place. */
    static long savedAtWithoutExtracting(Path source, String worldPath) throws IOException {
        if (Files.isDirectory(source)) {
            return savedAt(findWorld(source, worldPath));
        }
        if (!".zip".equals(archiveSuffix(source.getFileName().toString()))) {
            throw new IOException("cannot read the save time inside " + source.getFileName()
                    + " without extracting it (sorting reads directories and .zip files); list the sources oldest first");
        }
        try (ZipFile zip = new ZipFile(source.toFile())) {
            ZipEntry best = zipLevelDat(zip, source, worldPath);
            try (InputStream in = zip.getInputStream(best)) {
                Long played = lastPlayed(readAll(in));
                return played != null ? played : best.getTime();
            }
        }
    }

    /** The world's level.dat in a zip: under worldPath if given, else the shallowest one. */
    private static ZipEntry zipLevelDat(ZipFile zip, Path source, String worldPath) throws IOException {
        ZipEntry best = null;
        int bestDepth = Integer.MAX_VALUE;
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry e = entries.nextElement();
            String name = e.getName().replace('\\', '/');
            boolean match = worldPath != null
                    ? name.equals(worldPath.replace('\\', '/').replaceAll("/+$", "") + "/level.dat")
                    : name.equals("level.dat") || name.endsWith("/level.dat");
            int depth = name.split("/").length;
            if (match && depth < bestDepth) {
                best = e;
                bestDepth = depth;
            }
        }
        if (best == null) {
            throw new IOException("no level.dat in " + source);
        }
        return best;
    }

    /**
     * "Forge VERSION" from level.dat's FML mod list, for worlds whose level.dat names no
     * Minecraft version (before 1.9); null if there is none.
     */
    static String forgeVersion(Path world) {
        try {
            Map<String, Object> root = Nbt.parse(Compression.decompressNbtContainer(
                    Files.readAllBytes(world.resolve("level.dat"))).raw).value;
            Object fml = root.get("FML");
            Object mods = fml instanceof Map ? ((Map<?, ?>) fml).get("ModList") : null;
            if (mods instanceof List) {
                for (Object m : (List<?>) mods) {
                    if (m instanceof Map && "Forge".equals(((Map<?, ?>) m).get("ModId"))) {
                        return "Forge " + ((Map<?, ?>) m).get("ModVersion");
                    }
                }
            }
        } catch (Exception e) {
            // informational only
        }
        return null;
    }

    /**
     * For ordering sources saved at the same time (same LastPlayed): the newest chunk save
     * time in the world's region files (their timestamp tables, written by Minecraft) and
     * the newest file modification time, in milliseconds. Region files can change without
     * level.dat being saved, for example when chunks are unloaded between autosaves or a
     * server stops without saving. Reads directories and .zip files in place.
     */
    static long[] contentTimes(Path source, String worldPath) throws IOException {
        long[] t = {0, 0};
        if (Files.isDirectory(source)) {
            Path world = findWorld(source, worldPath);
            Files.walkFileTree(world, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (!SourceScan.EXCLUDED_NAMES.contains(file.getFileName().toString())) {
                        t[1] = Math.max(t[1], attrs.lastModifiedTime().toMillis());
                        if (SourceScan.isRegionFile(file) && attrs.size() >= 2 * RegionFile.SECTOR) {
                            try (InputStream in = Files.newInputStream(file)) {
                                t[0] = Math.max(t[0], newestTimestamp(in));
                            }
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
            return t;
        }
        try (ZipFile zip = new ZipFile(source.toFile())) {
            String prefix = zipLevelDat(zip, source, worldPath).getName().replace('\\', '/');
            prefix = prefix.substring(0, prefix.length() - "level.dat".length());
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName().replace('\\', '/');
                String base = name.substring(name.lastIndexOf('/') + 1);
                if (e.isDirectory() || !name.startsWith(prefix) || SourceScan.EXCLUDED_NAMES.contains(base)) {
                    continue;
                }
                t[1] = Math.max(t[1], e.getTime());
                if ((base.endsWith(".mca") || base.endsWith(".mcr")) && e.getSize() >= 2 * RegionFile.SECTOR) {
                    try (InputStream in = zip.getInputStream(e)) {
                        t[0] = Math.max(t[0], newestTimestamp(in));
                    }
                }
            }
        }
        return t;
    }

    /** The largest entry of a region file's timestamp table (seconds), in milliseconds. */
    static long newestTimestamp(InputStream in) throws IOException {
        byte[] head = new byte[2 * RegionFile.SECTOR];
        int n = 0;
        while (n < head.length) {
            int r = in.read(head, n, head.length - n);
            if (r < 0) {
                return 0;
            }
            n += r;
        }
        long newest = 0;
        for (int i = RegionFile.SECTOR; i < head.length; i += 4) {
            long ts = ((head[i] & 0xFFL) << 24) | ((head[i + 1] & 0xFFL) << 16) | ((head[i + 2] & 0xFFL) << 8) | (head[i + 3] & 0xFFL);
            newest = Math.max(newest, ts);
        }
        return newest * 1000;
    }

    /**
     * Paths the ignore rules leave out of a snapshot (directories once, with a trailing
     * '/'). Lock and desktop files that are never backed up are not listed.
     */
    static List<String> ignored(Path world, ScanPolicy.Compiled policy) throws IOException {
        List<String> out = new ArrayList<>();
        Files.walkFileTree(world, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(world) && policy.excludes(SourceScan.relative(world, dir) + "/")) {
                    out.add(SourceScan.relative(world, dir) + "/");
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (policy.excludes(SourceScan.relative(world, file))) {
                    out.add(SourceScan.relative(world, file));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                return FileVisitResult.CONTINUE;
            }
        });
        return out;
    }

    /**
     * Restores a snapshot in memory and compares it with the world it was taken from,
     * considering the files the snapshot includes: region files chunk by chunk (compressed
     * bytes and timestamps), other files byte for byte. Nothing is written to disk. Entries
     * equal to those of skipLike (an earlier snapshot that passed this check, may be null)
     * are not restored again: validation has already matched their files to the same
     * hashes. Empty if the restore is exact.
     */
    static List<String> restoreCheck(BackupStore store, int threads, int version, Map<String, Object> skipLike,
                                     Path world, ScanPolicy policy, boolean regions, int max) throws IOException {
        List<String> problems = Collections.synchronizedList(new ArrayList<>());
        SourceScan scan = SourceScan.scan(world, regions, policy);
        Set<String> regionKeys = new HashSet<>();
        for (Path p : scan.regionFiles) {
            regionKeys.add(SourceScan.relative(world, p));
        }
        Set<String> expected = new HashSet<>(regionKeys);
        for (Path p : scan.otherFiles) {
            expected.add(SourceScan.relative(world, p));
        }
        Set<String> seen = Collections.newSetFromMap(new ConcurrentHashMap<>());
        Restorer.Result r = new Restorer(store, threads, Log::info).restoreTo(version, (key, data) -> {
            seen.add(key);
            Path source = world.resolve(key);
            if (!expected.contains(key)) {
                problems.add(key + ": restored but not in the world");
            } else if (regionKeys.contains(key)) {
                compareRegion(new RegionFile(source), new RegionFile(source, data), key, problems);
            } else if (!Arrays.equals(Files.readAllBytes(source), data)) {
                problems.add(key + ": restored bytes differ");
            }
        }, skipLike);
        List<String> out = new ArrayList<>(r.errors);
        out.addAll(problems);
        Set<String> skipped = new HashSet<>(r.skipped);
        List<String> missing = new ArrayList<>();
        for (String key : expected) {
            if (!seen.contains(key) && !skipped.contains(key)) {
                missing.add(key + ": not restored");
            }
        }
        Collections.sort(missing);
        out.addAll(missing);
        return out.subList(0, Math.min(max, out.size()));
    }

    private static void compareRegion(RegionFile ra, RegionFile rb, String rel, List<String> problems) throws IOException {
        if (ra.isEmpty || rb.isEmpty || ra.damage() != null) {  // a damaged file is restored as it was
            if (!Arrays.equals(ra.data, rb.data)) {
                problems.add(rel + ": restored bytes differ");
            }
            return;
        }
        if (!Arrays.equals(ra.timestampTable(), rb.timestampTable())) {
            problems.add(rel + ": timestamp table differs");
        }
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                byte[] ca = ra.chunkBlob(x, z);
                byte[] cb = rb.chunkBlob(x, z);
                if (!Arrays.equals(ca, cb)) {
                    problems.add(rel + ":" + x + "," + z + ": " + (cb == null ? "chunk not restored"
                            : ca == null ? "chunk restored but not in the world" : "restored chunk bytes differ"));
                    return;
                }
            }
        }
    }


    static void deleteContents(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (java.util.stream.Stream<Path> children = Files.list(dir)) {
            for (Path p : (Iterable<Path>) children::iterator) {
                deleteTree(p);
            }
        }
    }

    static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(p, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
