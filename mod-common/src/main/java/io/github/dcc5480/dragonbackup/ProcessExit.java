package io.github.dcc5480.dragonbackup;

/**
 * The mod's only calls that end the Java process, kept in a class of their own. Forge
 * (seen on 1.12.2) checks every mod class as it loads it, warns "MOD HAS DIRECT REFERENCE
 * System.exit() THIS IS NOT ALLOWED REROUTING TO FML!" for each such call, and reroutes it
 * through FML (which its security manager requires, or the call is refused). In a class
 * of their own, the game loads them only when one runs: never for {@link #exit} (the mod
 * jar run as the engine's command line, outside the game), and for {@link #halt} only when
 * a restore swap must be finished after the game has exited.
 */
final class ProcessExit {
    private ProcessExit() {
    }

    /** Ends the engine's command line (EmbeddedEngine.main) with its exit code. */
    static void exit(int code) {
        System.exit(code);
    }

    /** Stops the game at once, without its shutdown hooks (System.exit is trapped on some loaders). */
    static void halt(int code) {
        Runtime.getRuntime().halt(code);
    }
}
