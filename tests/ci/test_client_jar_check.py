"""The client harness notes jars that changed under a running game (tools/harness/client.py):
a game that suddenly cannot find its own classes is then checked for a rewritten jar."""
import os
import time

from harness.client import jar_changes, jar_states


def test_changed_added_and_deleted_jars_are_listed(tmp_path):
    libraries, mods = tmp_path / 'libraries' / 'net' / 'forge', tmp_path / 'mods'
    libraries.mkdir(parents=True)
    mods.mkdir()
    (libraries / 'forge-client.jar').write_bytes(b'a' * 100)
    (libraries / 'notes.txt').write_text('not a jar')
    (mods / 'gone.jar').write_bytes(b'b')
    launched = time.time()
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
