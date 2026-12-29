package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.io.Compression;
import io.github.dcc5480.dragonbackup.core.io.RegionFile;
import io.github.dcc5480.dragonbackup.core.nbt.Nbt;
import io.github.dcc5480.dragonbackup.core.snapshot.LargeFiles;
import io.github.dcc5480.dragonbackup.core.snapshot.Manifests;
import io.github.dcc5480.dragonbackup.core.snapshot.Restorer;
import io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy;
import io.github.dcc5480.dragonbackup.core.snapshot.SourceScan;
import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.util.FileOps;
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
import java.util.LinkedHashMap;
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
     * Snapshot names: each source's file or folder name without its archive suffix; sources
     * that share a name also get the folders where their paths differ, with the folders
     * they share after that shown as "..." (".../monthly.39/Minecraft/world" and
     * ".../monthly.40/Minecraft/world" become "monthly.39/.../world" and
     * "monthly.40/.../world").
     */
    static List<String> labels(List<String> sources) {
        List<String> out = new ArrayList<>();
        Map<String, List<Integer>> byName = new LinkedHashMap<>();
        for (int i = 0; i < sources.size(); i++) {
            out.add(label(sources.get(i)));
            byName.computeIfAbsent(out.get(i), k -> new ArrayList<>()).add(i);
        }
        for (List<Integer> same : byName.values()) {
            if (same.size() < 2) {
                continue;
            }
            List<String[]> dirs = new ArrayList<>();
            int shortest = Integer.MAX_VALUE;
            for (int i : same) {
                String[] p = folders(sources.get(i));
                dirs.add(p);
                shortest = Math.min(shortest, p.length);
            }
            int prefix = 0;
            while (prefix < shortest - 1 && sameComponent(dirs, prefix, false)) {
                prefix++;
            }
            int suffix = 0;
            while (prefix + suffix < shortest && sameComponent(dirs, suffix, true)) {
                suffix++;
            }
            for (int k = 0; k < same.size(); k++) {
                String[] p = dirs.get(k);
                String differing = String.join("/", Arrays.asList(p).subList(Math.min(prefix, p.length), p.length - suffix));
                int i = same.get(k);
                if (!differing.isEmpty()) {
                    out.set(i, differing + (suffix > 0 ? "/.../" : "/") + out.get(i));
                }
            }
        }
        return out;
    }

    /** The folders of a source's path (of a URL, its path), without the last component. */
    private static String[] folders(String source) {
        String path = source;
        if (isUrl(source)) {
            try {
                path = URLDecoder.decode(source.replaceAll("[?#].*$", ""), "UTF-8");
            } catch (IllegalArgumentException | java.io.UnsupportedEncodingException e) {
                path = source;
            }
        }
        String[] p = path.replace('\\', '/').replaceAll("/+$", "").split("/");
        return Arrays.copyOf(p, p.length - 1);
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
                room();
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

    /**
     * Extracts archive into the directory dest (created). Damaged members are errors. With
     * partial, a zip cut off before its end gives what it still holds (recoverZip), and what
     * that is; otherwise null. Links a tar holds to files that are not in it are added to leftOut.
     */
    static Partial extract(Path archive, Path dest, boolean partial, List<String> leftOut) throws IOException {
        Files.createDirectories(dest);
        String suffix = archiveSuffix(archive.getFileName().toString());
        if (".zip".equals(suffix)) {
            try {
                extractZip(archive, dest);
            } catch (IOException e) {
                if (!partial || !cutOff(archive)) {
                    throw e;
                }
                deleteContents(dest);
                try {
                    return recoverZip(archive, dest, StandardCharsets.UTF_8);
                } catch (IllegalArgumentException names) {  // names that are not UTF-8: old zip tools wrote CP437
                    deleteContents(dest);
                    return recoverZip(archive, dest, java.nio.charset.Charset.forName("IBM437"));
                }
            }
        } else if (".tar".equals(suffix)) {
            try (InputStream in = new BufferedInputStream(Files.newInputStream(archive), 1 << 16)) {
                extractTar(in, dest, leftOut);
            }
        } else if (".tar.gz".equals(suffix) || ".tgz".equals(suffix)) {
            try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(archive), 1 << 16), 1 << 16)) {
                extractTar(in, dest, leftOut);
            }
        } else {
            extractExternal(archive, dest);
        }
        return null;
    }

    /**
     * What a zip cut off before its end still held (store format 12, Manifests.PARTIAL_KEY):
     * its members are read one by one, each by its own header and checksum, without the
     * directory at the end the cut lost (ZipInputStream). Every member before the cut is
     * whole; the one it falls in is not (none if it falls between two, or in a header), and
     * those after it are gone, with their names.
     */
    static final class Partial {
        /** The members read whole, as the zip names them ('/' between folders). */
        final List<String> whole = new ArrayList<>();
        /** The member the zip was cut in, or null. */
        String cut;
        /** How many of its bytes were read (extracted where it goes, unless a region file's header was cut: then deleted). */
        long cutBytes;
        /** The member cut is a region file: the chunks it had that were cut off (x + 32 z, left out of the
         *  file as extracted), or null if its header was cut (nothing of it kept). */
        Set<Integer> lostChunks;
        boolean cutRegion;
        /** Where it was extracted (set by the import). */
        Path root;
    }

    private static final Pattern REGION_FILE_NAME = Pattern.compile("r\\.-?\\d+\\.-?\\d+\\.mc[ar]");

    private static Partial recoverZip(Path archive, Path dest, java.nio.charset.Charset names) throws IOException {
        Partial p = new Partial();
        byte[] buf = new byte[1 << 16];
        try (java.util.zip.ZipInputStream zin = new java.util.zip.ZipInputStream(
                new BufferedInputStream(Files.newInputStream(archive), 1 << 16), names)) {
            while (true) {
                ZipEntry e;
                try {
                    e = zin.getNextEntry();
                } catch (java.util.zip.ZipException | EOFException cut) {
                    if (names.equals(StandardCharsets.UTF_8) && cut instanceof java.util.zip.ZipException
                            && badName((java.util.zip.ZipException) cut)) {
                        throw new IllegalArgumentException("names that are not UTF-8", cut);
                    }
                    break;  // cut in a member's header
                }
                if (e == null) {
                    break;  // cut between two members (or at the directory, which is not there)
                }
                String name = e.getName();
                boolean windows = name.indexOf('/') < 0 && name.indexOf('\\') >= 0;
                Path out = member(dest, name, windows);
                if (e.isDirectory() || (windows && name.endsWith("\\"))) {
                    Files.createDirectories(out);
                    continue;
                }
                Files.createDirectories(out.getParent());
                long n = 0;
                boolean whole = false;
                try (OutputStream o = Files.newOutputStream(out)) {
                    while (true) {
                        int r;
                        try {
                            r = zin.read(buf);
                        } catch (IOException cut) {
                            break;  // the end of what is there, or a checksum the rest would have matched
                        }
                        if (r < 0) {
                            whole = true;
                            break;
                        }
                        o.write(buf, 0, r);
                        n += r;
                    }
                }
                String key = windows ? name.replace('\\', '/') : name;
                if (whole) {
                    if (e.getTime() != -1) {
                        Files.setLastModifiedTime(out, FileTime.fromMillis(e.getTime()));
                    }
                    p.whole.add(key);
                    continue;
                }
                p.cut = key;
                p.cutBytes = n;
                p.cutRegion = REGION_FILE_NAME.matcher(out.getFileName().toString()).matches();
                if (p.cutRegion) {
                    p.lostChunks = keepWholeChunks(out, n);
                }
                break;
            }
        }
        return p;
    }

    /**
     * A region file cut off after n bytes: keeps the chunks wholly there that decompress (each
     * zlib chunk has its own checksum), leaves the others out of its header (timestamps kept),
     * and pads it to whole sectors; returns the chunks left out. Its header cut: the file is
     * deleted and null returned.
     */
    static Set<Integer> keepWholeChunks(Path file, long n) throws IOException {
        if (n < 2L * RegionFile.SECTOR) {
            Files.delete(file);
            return null;
        }
        Set<Integer> lost = new java.util.TreeSet<>();
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(file,
                StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            java.nio.ByteBuffer header = java.nio.ByteBuffer.allocate(RegionFile.SECTOR);
            readFully(ch, header, 0);
            for (int i = 0; i < 1024; i++) {
                int loc = header.getInt(i * 4);
                if (loc == 0) {
                    continue;
                }
                long offset = (long) (loc >>> 8) * RegionFile.SECTOR;
                long sectors = loc & 0xFF;
                boolean kept = false;
                if (offset >= 2L * RegionFile.SECTOR && offset + 5 <= n) {
                    java.nio.ByteBuffer head = java.nio.ByteBuffer.allocate(5);
                    readFully(ch, head, offset);
                    long length = head.getInt(0) & 0xFFFFFFFFL;
                    long end = offset + 4 + length;
                    if (length >= 1 && end <= n && end <= offset + Math.max(1, sectors) * RegionFile.SECTOR) {
                        java.nio.ByteBuffer blob = java.nio.ByteBuffer.allocate((int) (4 + length));
                        readFully(ch, blob, offset);
                        // An oversized chunk's data is in its .mcc file, a member of its own.
                        kept = (head.get(4) & 0x80) != 0 || decompresses(blob.array());
                    }
                }
                if (!kept) {
                    lost.add(i);
                    header.putInt(i * 4, 0);
                }
            }
            header.rewind();
            ch.write(header, 0);
            long padded = (n + RegionFile.SECTOR - 1) / RegionFile.SECTOR * RegionFile.SECTOR;
            if (padded > n) {
                ch.write(java.nio.ByteBuffer.allocate((int) (padded - n)), n);
            }
        }
        return lost;
    }

    private static boolean decompresses(byte[] blob) {
        try {
            return Compression.decompressChunk(blob) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static void readFully(java.nio.channels.FileChannel ch, java.nio.ByteBuffer buf, long position) throws IOException {
        while (buf.hasRemaining()) {
            if (ch.read(buf, position + buf.position()) < 0) {
                throw new EOFException();
            }
        }
    }

    /**
     * Resolves an archive member's name inside dest, refusing names that leave it.
     * windowsNames: the archive separates folders with backslashes (see windowsNames).
     */
    private static Path member(Path dest, String name, boolean windowsNames) throws IOException {
        String n = windowsNames ? name.replace('\\', '/') : name;
        while (n.startsWith("/")) {
            n = n.substring(1);
        }
        Path p;
        try {
            p = dest.resolve(n).normalize();
        } catch (java.nio.file.InvalidPathException e) {
            throw new IOException("the archive holds a file whose name this system does not allow: " + name.replace('\0', '?'), e);
        }
        if (!p.startsWith(dest)) {
            throw new IOException("archive member outside the archive: " + name);
        }
        return p;
    }

    private static void extractZip(Path archive, Path dest) throws IOException {
        try (ZipFile zip = openZip(archive, StandardCharsets.UTF_8)) {
            extractZipEntries(zip, dest);
        } catch (IllegalArgumentException e) {  // names that are not UTF-8: old zip tools wrote CP437
            try (ZipFile zip = openZip(archive, java.nio.charset.Charset.forName("IBM437"))) {
                extractZipEntries(zip, dest);
            }
        }
    }

    /** Opens a zip file; when that fails, the error names the file and says why if it can tell. */
    static ZipFile openZip(Path archive, java.nio.charset.Charset names) throws IOException {
        try {
            return new ZipFile(archive.toFile(), names);
        } catch (java.util.zip.ZipException e) {  // Java 8 says only "error in opening zip file"
            if (names.equals(StandardCharsets.UTF_8) && badName(e)) {
                throw new IllegalArgumentException("names that are not UTF-8", e);
            }
            throw new IOException(archive + ": " + zipProblem(archive, e.getMessage()), e);
        }
    }

    /** Whether a zip's name is not in the charset tried: an IllegalArgumentException on older Java, this on newer. */
    static boolean badName(java.util.zip.ZipException e) {
        return String.valueOf(e.getMessage()).contains("entry name");
    }

    /** What an import keeps free where it downloads and extracts to (SpaceGuard), or null. */
    static volatile io.github.dcc5480.dragonbackup.core.util.SpaceGuard guard;

    private static void room() {
        io.github.dcc5480.dragonbackup.core.util.SpaceGuard g = guard;
        if (g != null) {
            synchronized (g) {
                g.check();
            }
        }
    }

    /** Whether a zip is cut off before its end (it starts as one, and has no end record). */
    static boolean cutOff(Path archive) {
        return CUT_OFF.equals(zipProblem(archive, ""));
    }

    static final String CUT_OFF = "the zip file is cut off (it has no end record), for example copied while it was still being written";

    private static String zipProblem(Path archive, String message) {
        try (java.nio.channels.SeekableByteChannel ch = Files.newByteChannel(archive)) {
            long size = ch.size();
            if (size == 0) {
                return "the file is empty";
            }
            java.nio.ByteBuffer head = java.nio.ByteBuffer.allocate((int) Math.min(4, size));
            ch.read(head);
            if (size < 4 || head.getInt(0) != 0x504b0304 && head.getInt(0) != 0x504b0506) {
                return "not a zip file";
            }
            int tail = (int) Math.min(size, 22 + 0xffff);  // the end record and the longest comment
            java.nio.ByteBuffer end = java.nio.ByteBuffer.allocate(tail);
            ch.position(size - tail);
            while (end.hasRemaining() && ch.read(end) > 0) {
                // fill
            }
            byte[] b = end.array();
            for (int i = tail - 22; i >= 0; i--) {
                if (b[i] == 'P' && b[i + 1] == 'K' && b[i + 2] == 5 && b[i + 3] == 6) {
                    return "not a readable zip file (" + message + ")";
                }
            }
            return CUT_OFF;
        } catch (IOException e) {
            return "not a readable zip file (" + message + ")";
        }
    }

    /**
     * True if a zip separates folders with backslashes, as some old Windows tools wrote them:
     * no name has a '/'. Otherwise a backslash is part of a name, as on Linux and macOS.
     */
    static boolean windowsNames(ZipFile zip) {
        boolean backslash = false;
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            String name = entries.nextElement().getName();
            if (name.indexOf('/') >= 0) {
                return false;
            }
            backslash |= name.indexOf('\\') >= 0;
        }
        return backslash;
    }

    private static void extractZipEntries(ZipFile zip, Path dest) throws IOException {
        byte[] buf = new byte[1 << 16];
        boolean windowsNames = windowsNames(zip);
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry e = entries.nextElement();
            Path out = member(dest, e.getName(), windowsNames);
            if (e.isDirectory() || (windowsNames && e.getName().endsWith("\\"))) {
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
                    room();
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
    static void extractTar(InputStream in, Path dest, List<String> left) throws IOException {
        byte[] buf = new byte[1 << 16];
        readTar(in, (name, type, size, mtime, link, data) -> {
            Path out = member(dest, name, false);
            if (type == '5') {
                Files.createDirectories(out);
            } else if (type == '0' || type == '\0' || type == '7') {
                Files.createDirectories(out.getParent());
                try (OutputStream o = Files.newOutputStream(out)) {
                    int n;
                    while ((n = data.read(buf)) > 0) {
                        o.write(buf, 0, n);
                        room();
                    }
                }
                Files.setLastModifiedTime(out, FileTime.fromMillis(mtime * 1000));
            }
            if (type == '1') {
                // A second name of a file before it (GNU tar stores hard links so): a copy.
                Path target = member(dest, link, false);
                if (Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectories(out.getParent());
                    Files.copy(target, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                    room();
                } else {
                    left.add(name);
                }
            } else if (type == '2') {
                left.add(name);
            }
            // devices: not part of a world
        });
    }

    /** One tar member: data holds exactly its bytes (what the visitor leaves unread is skipped). */
    interface TarVisitor {
        void member(String name, char type, long size, long mtimeSeconds, String linkName, InputStream data) throws IOException;
    }

    /** Reads a tar stream (ustar, GNU long names, pax paths), calling the visitor for each member. */
    static void readTar(InputStream in, TarVisitor visitor) throws IOException {
        byte[] header = new byte[512];
        String longName = null;
        String longLink = null;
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
            if (type == 'L' || type == 'K' || type == 'x') {
                byte[] data = readBytes(in, size);
                skipPadding(in, size);
                if (type == 'L') {
                    longName = cString(data, 0, data.length);
                } else if (type == 'K') {
                    longLink = cString(data, 0, data.length);
                } else {
                    String path = paxValue(data, "path");
                    longName = path != null ? path : longName;
                    String link = paxValue(data, "linkpath");
                    longLink = link != null ? link : longLink;
                }
                continue;
            }
            if (longName != null) {
                name = longName;
                longName = null;
            }
            String link = longLink != null ? longLink : cString(header, 157, 100);
            longLink = null;
            boolean hasData = type == '0' || type == '\0' || type == '7';
            Limited data = new Limited(in, hasData ? size : 0, name);
            visitor.member(name, type, size, mtime, link, data);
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

    private static String paxValue(byte[] data, String key) {
        String text = new String(data, StandardCharsets.UTF_8);
        for (String record : text.split("\n")) {
            int space = record.indexOf(' ');
            if (space > 0 && record.startsWith(key + "=", space + 1)) {
                return record.substring(space + 2 + key.length());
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
                p.getOutputStream().close();  // or 7-Zip waits for an encrypted archive's password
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
            if (levelDat(w) == null) {
                throw new IOException("no level.dat in " + worldPath + " inside " + root);
            }
            return w;
        }
        List<Path> level = Collections.singletonList(root);
        for (int depth = 0; depth < 8 && !level.isEmpty(); depth++) {
            List<Path> found = new ArrayList<>();
            List<Path> next = new ArrayList<>();
            for (Path dir : level) {
                if (levelDat(dir) != null) {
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

    /**
     * A world's level.dat, or else its level.dat_old (the game keeps the one before as that,
     * and is without level.dat for a moment while it writes it again, so a copy made then has
     * only the old one, which the game also loads); null if neither is there.
     */
    static Path levelDat(Path world) {
        for (String name : new String[]{"level.dat", "level.dat_old"}) {
            Path p = world.resolve(name);
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        return null;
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
        Path levelDat = levelDat(world);
        if (levelDat == null) {
            throw new IOException("no level.dat in " + world);
        }
        Long played = lastPlayed(Files.readAllBytes(levelDat));
        return played != null ? played : Files.getLastModifiedTime(levelDat).toMillis();
    }

    /**
     * "Forge VERSION" from level.dat's FML mod list, for worlds whose level.dat names no
     * Minecraft version (before 1.9); null if there is none.
     */
    static String forgeVersion(Path world) {
        try {
            Path levelDat = levelDat(world);
            if (levelDat == null) {
                return null;
            }
            Map<String, Object> root = Nbt.parse(Compression.decompressNbtContainer(
                    Files.readAllBytes(levelDat)).raw).value;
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
                                     Path world, ScanPolicy policy, int max) throws IOException {
        List<String> problems = Collections.synchronizedList(new ArrayList<>());
        SourceScan scan = SourceScan.scan(world, true, policy);
        Set<String> regionKeys = new HashSet<>();
        for (Path p : scan.regionFiles) {
            regionKeys.add(SourceScan.relative(world, p));
        }
        Set<String> expected = new HashSet<>(regionKeys);
        for (Path p : scan.otherFiles) {
            expected.add(SourceScan.relative(world, p));
        }
        // A partial snapshot: what its zip lost is listed as before, so only what the source has
        // is compared (and its kept start of the file cut, which restores leave out, is not).
        boolean partial = Manifests.isPartial(Manifests.loadMain(store, version));
        if (partial) {
            expected.removeIf(k -> k.startsWith(Manifests.PARTIAL_FOLDER));
        }
        Set<String> seen = Collections.newSetFromMap(new ConcurrentHashMap<>());
        Restorer.Result r = new Restorer(store, threads, Log::info).restoreTo(version, new Restorer.Sink() {
            @Override
            public void accept(String key, byte[] data) throws IOException {
                Path source = world.resolve(key);
                if (expected(key)) {
                    if (regionKeys.contains(key)) {
                        compareRegion(new RegionFile(source), new RegionFile(source, data), key, problems, partial);
                    } else if (!Arrays.equals(Files.readAllBytes(source), data)) {
                        problems.add(key + ": restored bytes differ");
                    }
                }
            }

            @Override
            public void accept(String key, InputStream data) throws IOException {
                if (expected(key)) {
                    try (InputStream source = Files.newInputStream(world.resolve(key))) {
                        if (!LargeFiles.sameBytes(source, data)) {
                            problems.add(key + ": restored bytes differ");
                        }
                    }
                }
            }

            private boolean expected(String key) {
                seen.add(key);
                if (!expected.contains(key)) {
                    if (!partial) {
                        problems.add(key + ": restored but not in the world");
                    }
                    return false;
                }
                return true;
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

    /** onlyThere: a partial snapshot's, whose cut-off chunks the world lacks (listed as before). */
    private static void compareRegion(RegionFile ra, RegionFile rb, String rel, List<String> problems, boolean onlyThere)
            throws IOException {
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
                if (onlyThere && ca == null) {
                    continue;
                }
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
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (FileOps.redirects(dir, attrs)) {
                    Files.delete(dir);  // a junction itself, never what it leads to
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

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
