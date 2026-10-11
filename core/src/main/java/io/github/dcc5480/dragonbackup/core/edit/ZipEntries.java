package io.github.dcc5480.dragonbackup.core.edit;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** The entries of zip files (and jars) for find and rewrite: searched, and rewritten. */
final class ZipEntries {
    private ZipEntries() {
    }

    interface EntryVisitor {
        void visit(String name, byte[] data) throws IOException;
    }

    interface EntryRewriter {
        byte[] rewrite(String name, byte[] data) throws IOException;
    }

    static boolean isZip(byte[] data) {
        return data.length >= 4 && data[0] == 'P' && data[1] == 'K' && data[2] == 3 && data[3] == 4;
    }

    /**
     * Whether find and rewrite look inside a file as a zip: any zip but a jar (a mod's code,
     * of which a game folder holds gigabytes, and no one's data).
     */
    static boolean searched(String path, byte[] data) {
        return isZip(data) && !path.toLowerCase(java.util.Locale.ROOT).endsWith(".jar");
    }

    static void forEach(byte[] zip, EntryVisitor visitor) throws IOException {
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                if (!e.isDirectory()) {
                    visitor.visit(e.getName(), readAll(in));
                } else {
                    visitor.visit(e.getName(), null);
                }
            }
        }
    }

    /**
     * The zip with each entry's name passed through rename and its bytes through rewriter
     * (entry order, times, comments, extra fields and methods kept), or zip itself if
     * nothing changed.
     */
    static byte[] rewrite(byte[] zip, java.util.function.UnaryOperator<String> rename, EntryRewriter rewriter) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(zip.length);
        boolean changed = false;
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip));
             ZipOutputStream zos = new ZipOutputStream(out)) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                byte[] data = e.isDirectory() ? new byte[0] : readAll(in);
                String name = rename.apply(e.getName());
                byte[] replaced = e.isDirectory() ? data : rewriter.rewrite(e.getName(), data);
                changed |= !name.equals(e.getName()) || replaced != data && !Arrays.equals(replaced, data);
                ZipEntry n = new ZipEntry(name);
                n.setTime(e.getTime());
                if (e.getComment() != null) {
                    n.setComment(e.getComment());
                }
                if (e.getExtra() != null) {
                    n.setExtra(e.getExtra());
                }
                n.setMethod(e.getMethod() == ZipEntry.STORED ? ZipEntry.STORED : ZipEntry.DEFLATED);
                if (n.getMethod() == ZipEntry.STORED) {
                    CRC32 crc = new CRC32();
                    crc.update(replaced);
                    n.setSize(replaced.length);
                    n.setCompressedSize(replaced.length);
                    n.setCrc(crc.getValue());
                }
                zos.putNextEntry(n);
                zos.write(replaced);
                zos.closeEntry();
            }
        }
        return changed ? out.toByteArray() : zip;
    }

    /** Entries larger than this are streamed rather than held in memory. */
    static final int IN_MEMORY = 64 << 20;

    interface LargeEntryVisitor {
        /** An entry too large to hold: rest streams its bytes (head first). */
        void visit(String name, java.io.InputStream rest) throws IOException;
    }

    interface StreamRewriter {
        void copy(java.io.InputStream in, java.io.OutputStream out) throws IOException;
    }

    /**
     * Visits a zip read as a stream (a large file): entries up to IN_MEMORY whole, larger
     * ones as streams.
     */
    static void forEach(java.io.InputStream zip, EntryVisitor small, LargeEntryVisitor large) throws IOException {
        ZipInputStream in = new ZipInputStream(zip);
        ZipEntry e;
        while ((e = in.getNextEntry()) != null) {
            if (e.isDirectory()) {
                small.visit(e.getName(), null);
                continue;
            }
            byte[] head = readUpTo(in, IN_MEMORY);
            int next = head.length < IN_MEMORY ? -1 : in.read();
            if (next < 0) {
                small.visit(e.getName(), head);
            } else {
                large.visit(e.getName(), new java.io.SequenceInputStream(new ByteArrayInputStream(head),
                        new java.io.SequenceInputStream(new ByteArrayInputStream(new byte[]{(byte) next}), keepOpen(in))));
            }
        }
    }

    /**
     * Rewrites a zip read as a stream into out (a large file's parts): entries up to
     * IN_MEMORY through rewriter, larger ones through streamed (stored as deflated, since a
     * stored entry needs its checksum before its bytes).
     */
    static void rewrite(java.io.InputStream zip, java.io.OutputStream out, java.util.function.UnaryOperator<String> rename,
                        EntryRewriter rewriter, StreamRewriter streamed) throws IOException {
        ZipInputStream in = new ZipInputStream(zip);
        ZipOutputStream zos = new ZipOutputStream(new java.io.FilterOutputStream(out) {
            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);
            }

            @Override
            public void close() throws IOException {
                flush();  // the parts stream is closed by its owner
            }
        });
        ZipEntry e;
        while ((e = in.getNextEntry()) != null) {
            ZipEntry n = new ZipEntry(rename.apply(e.getName()));
            n.setTime(e.getTime());
            if (e.getComment() != null) {
                n.setComment(e.getComment());
            }
            if (e.getExtra() != null) {
                n.setExtra(e.getExtra());
            }
            byte[] head = e.isDirectory() ? new byte[0] : readUpTo(in, IN_MEMORY);
            int next = head.length < IN_MEMORY ? -1 : in.read();
            if (next < 0) {
                byte[] replaced = e.isDirectory() ? head : rewriter.rewrite(e.getName(), head);
                n.setMethod(e.getMethod() == ZipEntry.STORED ? ZipEntry.STORED : ZipEntry.DEFLATED);
                if (n.getMethod() == ZipEntry.STORED) {
                    CRC32 crc = new CRC32();
                    crc.update(replaced);
                    n.setSize(replaced.length);
                    n.setCompressedSize(replaced.length);
                    n.setCrc(crc.getValue());
                }
                zos.putNextEntry(n);
                zos.write(replaced);
            } else {
                n.setMethod(ZipEntry.DEFLATED);
                zos.putNextEntry(n);
                streamed.copy(new java.io.SequenceInputStream(new ByteArrayInputStream(head),
                        new java.io.SequenceInputStream(new ByteArrayInputStream(new byte[]{(byte) next}), keepOpen(in))), zos);
            }
            zos.closeEntry();
        }
        zos.finish();
    }

    private static java.io.InputStream keepOpen(java.io.InputStream in) {
        return new java.io.FilterInputStream(in) {
            @Override
            public void close() {
                // the zip stream goes on with its next entry
            }
        };
    }

    private static byte[] readUpTo(java.io.InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1 << 16];
        int n;
        while (out.size() < limit && (n = in.read(buf, 0, Math.min(buf.length, limit - out.size()))) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static byte[] readAll(ZipInputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
