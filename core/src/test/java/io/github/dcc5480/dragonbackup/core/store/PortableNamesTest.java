package io.github.dcc5480.dragonbackup.core.store;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The same cases and messages as tests/ci/test_backslash_names.py, on the class itself. */
class PortableNamesTest {
    @Test
    void namesWindowsCanHold() {
        assertNull(PortableNames.windowsProblem("config/a.cfg"));
        assertNull(PortableNames.windowsProblem("Mod statistics\\/player 1234.dat"));
        assertNull(PortableNames.windowsProblem("console.txt"));
    }

    @Test
    void namesWindowsCannotHold() {
        assertEquals("the name \"minecraft:overworld.dat\" contains ':', which Windows does not allow",
                PortableNames.windowsProblem("data/minecraft:overworld.dat"));
        assertEquals("the name \"what?.png\" contains '?', which Windows does not allow",
                PortableNames.windowsProblem("maps/what?.png"));
        assertEquals("the name \"trailing.\" ends with a dot, which Windows does not allow",
                PortableNames.windowsProblem("notes/trailing."));
        assertEquals("the name \"trailing \" ends with a space, which Windows does not allow",
                PortableNames.windowsProblem("notes/trailing "));
        assertEquals("\"aux.txt\" is a reserved device name on Windows", PortableNames.windowsProblem("aux.txt"));
        assertEquals("\"COM1\" is a reserved device name on Windows", PortableNames.windowsProblem("stats/COM1"));
    }
}
