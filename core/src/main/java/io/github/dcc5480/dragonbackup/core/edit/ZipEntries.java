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
