package io.github.dcc5480.dragonbackup.core.util;

/** The version of Dragon Backup this engine was built as. */
public final class Version {
    private Version() {
    }

    /** From the jar's manifest (Implementation-Version); null when not run from a built jar. */
    public static String current() {
        Package p = Version.class.getPackage();
        return p == null ? null : p.getImplementationVersion();
    }
}
