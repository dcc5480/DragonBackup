package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.store.BackupStore;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A rectangle of chunks in one region folder (and, for a "region" folder, the entities/ and
 * poi/ folders beside it): what a chunk range backup holds. Its manifest records the range
 * as "chunk_range"; the snapshot lists every chunk of the world, those outside the range as
 * they were in the snapshot before it ("base_snapshot").
 */
public final class ChunkRange {
    public final String regionDir;
    public final int minX;
    public final int minZ;
    public final int maxX;
    public final int maxZ;

    private static final Pattern REGION_NAME = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mc[ar]");

    public ChunkRange(String regionDir, int x1, int z1, int x2, int z2) {
        this.regionDir = BackupStore.normalizeKey(regionDir).replaceAll("/+$", "");
        this.minX = Math.min(x1, x2);
        this.minZ = Math.min(z1, z2);
        this.maxX = Math.max(x1, x2);
        this.maxZ = Math.max(z1, z2);
    }

    /** The region folder and, beside a "region" folder, entities/ and poi/ (Minecraft 1.17+). */
    public List<String> folders() {
        List<String> folders = new ArrayList<>();
        folders.add(regionDir);
        if (regionDir.equals("region") || regionDir.endsWith("/region")) {
            String parent = regionDir.substring(0, regionDir.length() - "region".length());
            for (String f : ChunkRestorer.RELATED_FOLDERS) {
                folders.add(parent + f);
            }
        }
        return folders;
    }

    /** {regionX, regionZ} of a region file key in one of the range's folders, or null. */
    public int[] region(String key) {
        String k = BackupStore.normalizeKey(key);
        int slash = k.lastIndexOf('/');
        String folder = slash < 0 ? "" : k.substring(0, slash);
        if (!folders().contains(folder)) {
            return null;
        }
        Matcher m = REGION_NAME.matcher(k.substring(slash + 1));
        return m.matches() ? new int[] {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))} : null;
    }

    /** Whether some chunk of the region file is in the range. */
    public boolean touches(String key) {
        int[] r = region(key);
        return r != null && r[0] * 32 <= maxX && r[0] * 32 + 31 >= minX && r[1] * 32 <= maxZ && r[1] * 32 + 31 >= minZ;
    }

    /** Whether local chunk "x,z" of region file key (in a range folder) is in the range. */
    public boolean contains(String key, int localX, int localZ) {
        int[] r = region(key);
        if (r == null) {
            return false;
        }
        int x = r[0] * 32 + localX;
        int z = r[1] * 32 + localZ;
        return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
    }

    public boolean contains(String key, String coord) {
        int comma = coord.indexOf(',');
        return comma > 0 && contains(key, Integer.parseInt(coord.substring(0, comma).trim()),
                Integer.parseInt(coord.substring(comma + 1).trim()));
    }

    public long chunkCount() {
        return (long) (maxX - minX + 1) * (maxZ - minZ + 1);
    }

    public Map<String, Object> toManifest(Integer baseSnapshot) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("region_dir", regionDir);
        m.put("from", new ArrayList<Object>(Arrays.asList((long) minX, (long) minZ)));
        m.put("to", new ArrayList<Object>(Arrays.asList((long) maxX, (long) maxZ)));
        m.put("base_snapshot", baseSnapshot == null ? null : (long) (int) baseSnapshot);
        return m;
    }

    /** The manifest's "chunk_range", or null for an ordinary snapshot. */
    public static ChunkRange fromManifest(Map<String, Object> manifest) {
        Object raw = manifest.get("chunk_range");
        if (!(raw instanceof Map)) {
            return null;
        }
        Map<?, ?> m = (Map<?, ?>) raw;
        List<?> from = (List<?>) m.get("from");
        List<?> to = (List<?>) m.get("to");
        return new ChunkRange((String) m.get("region_dir"), ((Number) from.get(0)).intValue(), ((Number) from.get(1)).intValue(),
                ((Number) to.get(0)).intValue(), ((Number) to.get(1)).intValue());
    }

    /** The snapshot the chunks outside the range come from, or null. */
    public static Integer baseSnapshot(Map<String, Object> manifest) {
        Object raw = manifest.get("chunk_range");
        Object base = raw instanceof Map ? ((Map<?, ?>) raw).get("base_snapshot") : null;
        return base instanceof Number ? ((Number) base).intValue() : null;
    }

    public String describe() {
        return "chunks " + minX + "," + minZ + " to " + maxX + "," + maxZ + " of " + regionDir;
    }
}
