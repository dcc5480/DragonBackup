"""The client harness notes jars that changed under a running game (tools/harness/client.py):
a game that suddenly cannot find its own classes is then checked for a rewritten jar."""
import os
import time

from harness import client
from harness.client import jar_changes, jar_states


def test_changed_added_and_deleted_jars_are_listed(tmp_path):
    libraries, mods = tmp_path / 'libraries' / 'net' / 'forge', tmp_path / 'mods'
    libraries.mkdir(parents=True)
    mods.mkdir()
    (libraries / 'forge-client.jar').write_bytes(b'a' * 100)
    (libraries / 'notes.txt').write_text('not a jar')
    (mods / 'gone.jar').write_bytes(b'b')
    # A second back: Linux stamps files from a clock that ticks every few milliseconds, so a
    # file written just after time.time() may still read as written a moment before it.
    launched = time.time() - 1
    before = jar_states([tmp_path / 'libraries', mods, tmp_path / 'missing'])
    assert set(map(os.path.basename, before)) == {'forge-client.jar', 'gone.jar'}
    assert jar_changes(before, jar_states([tmp_path / 'libraries', mods]), launched) == []

    (libraries / 'forge-client.jar').write_bytes(b'a' * 50)
    (mods / 'gone.jar').unlink()
    (mods / 'new.jar').write_bytes(b'c' * 7)
    changes = jar_changes(before, jar_states([tmp_path / 'libraries', mods]), launched)
    assert len(changes) == 3
    assert any(c.startswith('changed +') and c.endswith('forge-client.jar (100 -> 50 bytes)') for c in changes)
    assert any(c.startswith('deleted: ') and c.endswith('gone.jar') for c in changes)
    assert any(c.startswith('added +') and c.endswith('new.jar (7 bytes)') for c in changes)


def test_portablemc_lines_are_told_from_the_game_s_first_line():
    """The jars are noted again at the game's first line: what portablemc installs before it
    (after long_run --lean cleared its cache) is no change under the game."""
    for line in ('[  OK  ] Loaded version 1.12.2 (fetched)', '[  ..  ] Download: 0/2  65.5 kB @ 0 B/s',
                 '[ WARN ] Unused library filter org.lwjgl.lwjgl:lwjgl-platform', '[FAILED] Something'):
        assert client.PORTABLEMC_STATUS.match(line), line
    for line in ('[21:57:11] [main] [INFO] Calling tweak class x', 'Dec 04, 2026 10:35:08 PM net.minecraft.launchwrapper.LogWrapper log',
                 '[Autopilot] event title_screen'):
        assert not client.PORTABLEMC_STATUS.match(line), line
