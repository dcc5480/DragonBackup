package io.github.dcc5480.dragonbackup.core.snapshot;

import io.github.dcc5480.dragonbackup.core.store.BackupStore;
import io.github.dcc5480.dragonbackup.core.store.JarLayout;
import io.github.dcc5480.dragonbackup.core.util.Json;
import io.github.dcc5480.dragonbackup.core.util.Log;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * The stored versions known to be damaged (java-engine.md, "Damage in the store"): each section
 * of a store keeps its own list in its meta table, written by the rolling check of the store
 * (cli.StoreCheck) and shortened by the backup that repairs what it can. A backup neither
 * takes a listed version over as unchanged nor stores a change against it.
 */
public final class StoreDamage {
    public static final String KEY = "damaged_versions";
    private static final StoreDamage NONE = new StoreDamage(Collections.<String>emptySet());

    /** References as RollingCheck gives them, joined: kind, path, then a chunk's x and z, then the version. */
    public final Set<String> versions;
    private final Set<String> regions = new HashSet<>();
    /** A jar's version is damaged, so a group of jar entries may be. */
    final boolean jars;

    private StoreDamage(Set<String> versions) {
        this.versions = versions;
        boolean jar = false;
        for (String v : versions) {
            String[] parts = parts(v);
            if (parts[0].equals("chunk")) {
                regions.add(parts[1]);
            }
            jar |= parts[0].equals("file") && JarLayout.isJarName(parts[1]);
        }
        this.jars = jar;
    }

    public static StoreDamage of(Set<String> versions) {
        return new StoreDamage(versions);
    }

    public static String join(String[] ref) {
        return String.join("\n", ref);
    }

    public static String[] parts(String joined) {
        return joined.split("\n", -1);
    }

    /** A section's list; one that cannot be read is taken as none (the check finds its damage again). */
    public static StoreDamage read(BackupStore section) {
        String json = section.meta(KEY);
        if (json == null) {
            return NONE;
        }
        try {
            Set<String> out = new HashSet<>();
            for (Object v : (List<?>) Json.parseObject(json).get("versions")) {
                out.add((String) v);
            }
            return new StoreDamage(out);
        } catch (IOException | RuntimeException e) {
            Log.warning("The list of damaged versions cannot be read: " + e.getMessage());
            return NONE;
        }
    }

    public static void write(BackupStore section, Collection<String> versions) {
        String json = versions.isEmpty() ? null
                : Json.write(Collections.<String, Object>singletonMap("versions", new ArrayList<Object>(new TreeSet<>(versions))), false);
        section.setMeta(KEY, json);
        section.flush();
    }

    public boolean isEmpty() {
        return versions.isEmpty();
    }

    boolean chunk(String rows, int x, int z, int version) {
        return !versions.isEmpty() && versions.contains(join(new String[]{"chunk", rows, String.valueOf(x), String.valueOf(z), String.valueOf(version)}));
    }

    boolean file(String path, int version) {
        return !versions.isEmpty() && versions.contains(join(new String[]{"file", path, String.valueOf(version)}));
    }

    /** Whether a region has a damaged chunk version (rows: the region its chunks are stored under). */
    boolean region(String rows) {
        return regions.contains(rows);
    }

    /** Those of the list still damaged: a repaired row mends every version built on it. */
    public Set<String> remaining(BackupStore section) {
        Set<String> out = new HashSet<>();
        for (String v : versions) {
            String problem = RollingCheck.problemIn(section, parts(v));
            if (problem != null && !problem.equals("missing")) {  // (missing: deleted since)
                out.add(v);
            }
        }
        return out;
    }
}
