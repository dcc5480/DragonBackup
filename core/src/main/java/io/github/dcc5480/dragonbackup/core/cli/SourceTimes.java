package io.github.dcc5480.dragonbackup.core.cli;

import io.github.dcc5480.dragonbackup.core.io.RegionFile;
import io.github.dcc5480.dragonbackup.core.snapshot.ScanPolicy;
import io.github.dcc5480.dragonbackup.core.snapshot.SourceScan;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * What ordering an import needs from a source, read without extracting it: the world's
 * LastPlayed (null for an environment), and for breaking ties the newest chunk save time
 * in its region files' timestamp tables and its newest file time (milliseconds; 0 when
 * unknown). Reads folders, .zip files, .tar and .tar.gz files, and .zip URLs from servers
 * that send byte ranges (only the zip's directory and level.dat are fetched).
 */
final class SourceTimes {
    final Long lastPlayed;
    final long newestChunk;
    final long newestFile;

    private SourceTimes(Long lastPlayed, long newestChunk, long newestFile) {
        this.lastPlayed = lastPlayed;
        this.newestChunk = newestChunk;
        this.newestFile = newestFile;
    }

    /** The time a source sorts by: LastPlayed for a world, the newest file time for an environment. */
    long sortTime() {
        return lastPlayed != null ? lastPlayed : newestFile;
    }

    /** A member of the source: '/'-separated name, size, modification time. */
    private static final class Entry {
        final String name;
        final long size;
        final long time;
        /** Read while listing (tar streams): level.dat whole, region files' first 8 KiB. */
        byte[] head;

        Entry(String name, long size, long time) {
            this.name = name;
            this.size = size;
            this.time = time;
        }
    }

    private interface Listing {
        List<Entry> entries() throws IOException;

        /** The member's bytes, at most max of them; null if reading it is not worth it. */
        byte[] read(Entry e, int max) throws IOException;
    }

    /** A zip cut off before its end is read member by member, the whole ones only (import, unless --no-partial). */
    static volatile boolean cutOffZips;
    /** Passes over cut-off zips, for the test that each is read once however many region files it holds. */
    static final java.util.concurrent.atomic.AtomicLong cutOffPasses = new java.util.concurrent.atomic.AtomicLong();

    /**
     * Reads source. world: whether it holds a world (else an environment); worldPath: the
     * world folder inside it, if given; content: also read chunk save times (for ties).
     */
    static SourceTimes read(String source, boolean world, String worldPath, boolean content) throws IOException {
        Listing listing = listing(source);
        List<Entry> entries = listing.entries();
        String prefix = "";
        Long lastPlayed = null;
        if (world) {
            Entry level = null;
            int depth = Integer.MAX_VALUE;
            String wanted = worldPath == null ? null : worldPath.replace('\\', '/').replaceAll("^/+|/+$", "") + "/level.dat";
            // level.dat, or else level.dat_old (a copy made while the game wrote level.dat again).
            for (String name : new String[]{"level.dat", "level.dat_old"}) {
                String want = wanted == null ? null : wanted.substring(0, wanted.length() - "level.dat".length()) + name;
                for (Entry e : entries) {
                    boolean match = want != null ? e.name.equals(want) : e.name.equals(name) || e.name.endsWith("/" + name);
                    int d = e.name.split("/").length;
                    if (match && d < depth) {
                        level = e;
                        depth = d;
                    }
                }
            }
            if (level == null) {
                throw new IOException("no level.dat in " + source + (worldPath != null ? " under " + worldPath : ""));
            }
            prefix = level.name.substring(0, level.name.lastIndexOf('/') + 1);
            byte[] bytes = listing.read(level, Integer.MAX_VALUE);
            lastPlayed = bytes == null ? null : ImportSources.lastPlayed(bytes);
            if (lastPlayed == null) {
                lastPlayed = level.time;
            }
        }
        long newestChunk = 0;
        long newestFile = 0;
        for (Entry e : entries) {
            String base = e.name.substring(e.name.lastIndexOf('/') + 1);
            if (!e.name.startsWith(prefix) || SourceScan.excluded(base)) {
                continue;
            }
            newestFile = Math.max(newestFile, e.time);
            if (world && content && (base.endsWith(".mca") || base.endsWith(".mcr")) && e.size >= 2 * RegionFile.SECTOR) {
                byte[] head = listing.read(e, 2 * RegionFile.SECTOR);
                if (head != null) {
                    newestChunk = Math.max(newestChunk, ImportSources.newestTimestamp(new ByteArrayInputStream(head)));
                }
            }
        }
        return new SourceTimes(lastPlayed, newestChunk, newestFile);
    }

    private static Listing listing(String source) throws IOException {
        String suffix = ImportSources.archiveSuffix(ImportSources.isUrl(source) ? source.replaceAll("[?#].*$", "") : source);
        if (ImportSources.isUrl(source)) {
            if (".zip".equals(suffix)) {
                return new RemoteZip(source);
            }
            throw new IOException("cannot read the save time of " + source + " without downloading it (only .zip"
                    + " links can be read in place); list the sources oldest first and use --sort given");
        }
        Path path = Paths.get(source);
        if (Files.isDirectory(path)) {
            return new Folder(path);
        }
        if (".zip".equals(suffix)) {
            return new LocalZip(path);
        }
        if (".tar".equals(suffix) || ".tar.gz".equals(suffix) || ".tgz".equals(suffix)) {
            return new Tar(path, !".tar".equals(suffix));
        }
        throw new IOException("cannot read the save time inside " + path.getFileName() + " without extracting it"
                + " (folders, .zip, .tar and .tar.gz can be read in place); list the sources oldest first and use --sort given");
    }

    private static byte[] head(InputStream in, int max) throws IOException {
        byte[] buf = new byte[(int) Math.min(max, 1 << 20)];
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int n;
        while (out.size() < max && (n = in.read(buf, 0, Math.min(buf.length, max - out.size()))) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static final class Folder implements Listing {
        private final Path root;

        Folder(Path root) {
            this.root = root;
        }

        @Override
        public List<Entry> entries() throws IOException {
            List<Entry> out = new ArrayList<>();
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return ScanPolicy.warnsAgainstSharing(dir) && !dir.equals(root) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    out.add(new Entry(SourceScan.relative(root, file), attrs.size(), attrs.lastModifiedTime().toMillis()));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
            return out;
        }

        @Override
        public byte[] read(Entry e, int max) throws IOException {
            try (InputStream in = Files.newInputStream(root.resolve(e.name))) {
                return head(in, max);
            }
        }
    }

    private static final class LocalZip implements Listing {
        private final Path path;
        private final Map<String, ZipEntry> byName = new HashMap<>();
        private Charset names = StandardCharsets.UTF_8;
        /** Cut off before its end (no directory): read member by member, the whole ones only (as the import will). */
        private boolean cutOff;

        LocalZip(Path path) {
            this.path = path;
        }

        @Override
        public List<Entry> entries() throws IOException {
            List<Entry> out = new ArrayList<>();
            if (!cutOff && cutOffZips && ImportSources.cutOff(path)) {
                cutOff = true;
            }
            if (cutOff) {
                try {
                    streamed(null, 0, out);
                } catch (IllegalArgumentException e) {
                    if (!names.equals(StandardCharsets.UTF_8)) {
                        throw new IOException(path + ": unreadable file names", e);
                    }
                    names = Charset.forName("IBM437");
                    out.clear();
                    streamed(null, 0, out);
                }
                return out;
            }
            try (ZipFile zip = ImportSources.openZip(path, names)) {
                Enumeration<? extends ZipEntry> all = zip.entries();
                while (all.hasMoreElements()) {
                    ZipEntry z = all.nextElement();
                    if (!z.isDirectory()) {
                        String name = z.getName().replace('\\', '/');
                        byName.put(name, z);
                        out.add(new Entry(name, z.getSize(), z.getTime()));
                    }
                }
            } catch (IllegalArgumentException e) {  // names that are not UTF-8: old zip tools wrote CP437
                if (names.equals(StandardCharsets.UTF_8)) {
                    names = Charset.forName("IBM437");
                    byName.clear();
                    return entries();
                }
                throw new IOException(path + ": unreadable file names", e);
            }
            return out;
        }

        @Override
        public byte[] read(Entry e, int max) throws IOException {
            if (cutOff) {
                if (e.head != null && (e.head.length >= max || e.head.length == e.size)) {
                    return e.head.length > max ? java.util.Arrays.copyOf(e.head, max) : e.head;
                }
                byte[] found = streamed(e.name, max, null);
                if (found == null) {
                    throw new IOException(path + ": " + e.name + " is not in it whole");
                }
                return found;
            }
            try (ZipFile zip = ImportSources.openZip(path, names); InputStream in = zip.getInputStream(byName.get(e.name))) {
                return head(in, max);
            }
        }

        /**
         * One pass over the members of a zip cut off before its end, up to the cut: lists the
         * whole ones in out, or returns the first max bytes of the one named (null if not there whole).
         * Listing keeps level.dat whole and the first 8 KiB of region files, as the tar listing
         * does, so reading them after is not a pass each (a pass per region file made the save
         * times of a large cut-off zip take hours).
         */
        private byte[] streamed(String wanted, int max, List<Entry> out) throws IOException {
            cutOffPasses.incrementAndGet();
            byte[] buf = new byte[1 << 16];
            try (java.util.zip.ZipInputStream zin = new java.util.zip.ZipInputStream(
                    new BufferedInputStream(Files.newInputStream(path), 1 << 16), names)) {
                while (true) {
                    ZipEntry z;
                    try {
                        z = zin.getNextEntry();
                    } catch (java.util.zip.ZipException | java.io.EOFException cut) {
                        if (names.equals(StandardCharsets.UTF_8) && cut instanceof java.util.zip.ZipException
                                && ImportSources.badName((java.util.zip.ZipException) cut)) {
                            throw new IllegalArgumentException("names that are not UTF-8", cut);
                        }
                        return null;
                    }
                    if (z == null) {
                        return null;
                    }
                    String name = z.getName().replace('\\', '/');
                    if (z.isDirectory()) {
                        continue;
                    }
                    String base = name.substring(name.lastIndexOf('/') + 1);
                    int keep = out == null ? (name.equals(wanted) ? max : -1)
                            : base.equals("level.dat") || base.equals("level.dat_old") ? Integer.MAX_VALUE
                            : base.endsWith(".mca") || base.endsWith(".mcr") ? 2 * RegionFile.SECTOR : -1;
                    java.io.ByteArrayOutputStream kept = keep >= 0 ? new java.io.ByteArrayOutputStream() : null;
                    long size = 0;
                    try {
                        int n;
                        while ((n = zin.read(buf)) > 0) {
                            if (kept != null && kept.size() < keep) {
                                kept.write(buf, 0, Math.min(n, keep - kept.size()));
                            }
                            size += n;
                        }
                    } catch (IOException cut) {
                        return null;  // the member the zip was cut in, and nothing after it
                    }
                    if (out == null) {
                        if (kept != null) {
                            return kept.toByteArray();
                        }
                        continue;
                    }
                    Entry e = new Entry(name, size, z.getTime());
                    e.head = kept == null ? null : kept.toByteArray();
                    out.add(e);
                }
            }
        }
    }

    /** One pass over the stream, keeping level.dat files and the start of region files. */
    private static final class Tar implements Listing {
        private final Path path;
        private final boolean gzip;

        Tar(Path path, boolean gzip) {
            this.path = path;
            this.gzip = gzip;
        }

        @Override
        public List<Entry> entries() throws IOException {
            List<Entry> out = new ArrayList<>();
            InputStream raw = new BufferedInputStream(Files.newInputStream(path), 1 << 16);
            try (InputStream in = gzip ? new GZIPInputStream(raw, 1 << 16) : raw) {
                ImportSources.readTar(in, (name, type, size, mtime, link, data) -> {
                    if (type != '0' && type != '\0' && type != '7') {
                        return;
                    }
                    Entry e = new Entry(name.replace('\\', '/').replaceAll("^\\./", ""), size, mtime * 1000);
                    String base = e.name.substring(e.name.lastIndexOf('/') + 1);
                    if (base.equals("level.dat") || base.equals("level.dat_old")) {
                        e.head = head(data, Integer.MAX_VALUE);
                    } else if ((base.endsWith(".mca") || base.endsWith(".mcr")) && size >= 2 * RegionFile.SECTOR) {
                        e.head = head(data, 2 * RegionFile.SECTOR);
                    }
                    out.add(e);
                });
            }
            return out;
        }

        @Override
        public byte[] read(Entry e, int max) {
            return e.head;
        }
    }

    /**
     * A zip on a web server, read with byte ranges: the end of the file (to find the
     * central directory, ZIP64 included), the directory, and single members.
     */
    private static final class RemoteZip implements Listing {
        private static final Charset CP437 = Charset.isSupported("IBM437") ? Charset.forName("IBM437") : StandardCharsets.ISO_8859_1;
        private final String url;
        private final Map<String, long[]> members = new HashMap<>();  // name -> {local header offset, compressed size, method}

        RemoteZip(String url) {
            this.url = url;
        }

        private byte[] range(long start, long end, long[] total) throws IOException {
            byte[] b = ImportSources.fetchRange(url, start, end, total);
            if (b == null) {
                throw new IOException("the server of " + url + " does not send byte ranges, so its save time cannot be read"
                        + " without downloading it; list the sources oldest first and use --sort given");
            }
            return b;
        }

        @Override
        public List<Entry> entries() throws IOException {
            long[] total = {-1};
            byte[] tail = range(-65_557, -1, total);
            long tailStart = total[0] - tail.length;
            int eocd = -1;
            for (int i = tail.length - 22; i >= 0; i--) {
                if (le32(tail, i) == 0x06054b50L) {
                    eocd = i;
                    break;
                }
            }
            if (eocd < 0) {
                throw new IOException(url + " is not a zip file");
            }
            long cdSize = le32(tail, eocd + 12);
            long cdOffset = le32(tail, eocd + 16);
            if ((cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) && eocd >= 20 && le32(tail, eocd - 20) == 0x07064b50L) {
                long z64 = le64(tail, eocd - 20 + 8);
                byte[] rec = z64 >= tailStart ? java.util.Arrays.copyOfRange(tail, (int) (z64 - tailStart), (int) (z64 - tailStart) + 56)
                        : range(z64, z64 + 55, null);
                cdSize = le64(rec, 40);
                cdOffset = le64(rec, 48);
            }
            byte[] cd = cdOffset >= tailStart ? java.util.Arrays.copyOfRange(tail, (int) (cdOffset - tailStart), (int) (cdOffset - tailStart + cdSize))
                    : range(cdOffset, cdOffset + cdSize - 1, null);
            List<Entry> out = new ArrayList<>();
            int p = 0;
            while (p + 46 <= cd.length && le32(cd, p) == 0x02014b50L) {
                int flags = le16(cd, p + 8);
                int method = le16(cd, p + 10);
                long dos = (le16(cd, p + 14) << 16) | le16(cd, p + 12);
                long csize = le32(cd, p + 20);
                long usize = le32(cd, p + 24);
                int nameLen = le16(cd, p + 28);
                int extraLen = le16(cd, p + 30);
                int commentLen = le16(cd, p + 32);
                long offset = le32(cd, p + 42);
                String name = new String(cd, p + 46, nameLen, (flags & 0x800) != 0 ? StandardCharsets.UTF_8 : CP437).replace('\\', '/');
                int x = p + 46 + nameLen;
                int xEnd = x + extraLen;
                while (x + 4 <= xEnd) {
                    int id = le16(cd, x);
                    int len = le16(cd, x + 2);
                    if (id == 0x0001) {  // ZIP64 sizes and offset, in this order, when the 32-bit field is full
                        int q = x + 4;
                        if (usize == 0xFFFFFFFFL) {
                            usize = le64(cd, q);
                            q += 8;
                        }
                        if (csize == 0xFFFFFFFFL) {
                            csize = le64(cd, q);
                            q += 8;
                        }
                        if (offset == 0xFFFFFFFFL) {
                            offset = le64(cd, q);
                        }
                    }
                    x += 4 + len;
                }
                if (!name.endsWith("/")) {
                    members.put(name, new long[]{offset, csize, method});
                    out.add(new Entry(name, usize, dosTime(dos)));
                }
                p += 46 + nameLen + extraLen + commentLen;
            }
            return out;
        }

        @Override
        public byte[] read(Entry e, int max) throws IOException {
            if (max < Integer.MAX_VALUE) {
                return null;  // region file heads: one request each is not worth it for ordering
            }
            long[] m = members.get(e.name);
            byte[] local = range(m[0], m[0] + 29, null);
            long dataStart = m[0] + 30 + le16(local, 26) + le16(local, 28);
            if (m[1] == 0) {
                return new byte[0];
            }
            byte[] data = range(dataStart, dataStart + m[1] - 1, null);
            if (m[2] == 0) {
                return data;
            }
            Inflater inflater = new Inflater(true);
            try {
                inflater.setInput(data);
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[1 << 16];
                while (!inflater.finished()) {
                    int n = inflater.inflate(buf);
                    if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                        break;
                    }
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            } catch (java.util.zip.DataFormatException ex) {
                throw new IOException("damaged member " + e.name + " in " + url, ex);
            } finally {
                inflater.end();
            }
        }

        private static long dosTime(long dos) {
            Calendar c = Calendar.getInstance();
            c.clear();
            c.set((int) ((dos >> 25) & 0x7f) + 1980, (int) ((dos >> 21) & 0x0f) - 1, (int) ((dos >> 16) & 0x1f),
                    (int) ((dos >> 11) & 0x1f), (int) ((dos >> 5) & 0x3f), (int) ((dos << 1) & 0x3e));
            return c.getTimeInMillis();
        }

        private static int le16(byte[] b, int i) {
            return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8);
        }

        private static long le32(byte[] b, int i) {
            return (le16(b, i) & 0xFFFFL) | ((long) le16(b, i + 2) << 16);
        }

        private static long le64(byte[] b, int i) {
            return le32(b, i) | (le32(b, i + 4) << 32);
        }
    }
}
