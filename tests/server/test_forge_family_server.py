"""End-to-end tests of the NeoForge mod and the Forge 1.16.5-1.20.1 mod (forge-modern, forge-1165) on real
headless servers. Both use Mojang's names and share most of their code and test flow.

    DRAGONBACKUP_SERVER_TESTS=1 python -m pytest tests/server/test_forge_family_server.py -v

Versions (and loader builds) come from the CI matrix in .github/workflows/build.yml.
"""
import json
import os

import pytest

from harness.server import (TestServer, built_forge_modern_mod_jar, built_neoforge_mod_jar,
                            forge_modern_runtime_versions, neoforge_runtime_versions, version_key)
from harness.world import block_at, day_time, entities_in_chunk
from test_fabric_server import wait_for_restore_state
from java_cli import cli

LEVEL = 'survival'
MARKER = (3, 100, 3)


def dragonbackup_cli(*args):
    return cli(*args)


def start_backup(server):
    mark = server.line_count()
    response = server.command('dragonbackup start')
    assert 'nknown' not in response and 'ncorrect' not in response, f'/dragonbackup not available: {response!r}'
    return server.wait_for_log(r'Backup (succeeded|failed)|Backup task failed', timeout=900, start=mark)


TARGETS = ([('neoforge', v) for v in sorted(neoforge_runtime_versions(), key=version_key)]
           + [('forge', v) for v in sorted(forge_modern_runtime_versions(), key=version_key)])
IDS = [f'{loader}-{version}' for loader, version in TARGETS]


def make_server(path, loader, mc_version, **kwargs):
    mod = built_neoforge_mod_jar(mc_version) if loader == 'neoforge' else built_forge_modern_mod_jar(mc_version)
    return TestServer(path, mc_version, loader=loader, mods=[mod], **kwargs)


def plant_notify_files(folder):
    """Old status files from earlier runs: 30 successes and one failure older than all of them."""
    folder.mkdir(parents=True)
    for i in range(31):
        status = 'backup_failed' if i == 0 else 'success'
        path = folder / f'dragonbackup_notify_{1000 + i}.json'
        path.write_text(json.dumps({'status': status}))
        os.utime(path, (1_000_000 + i, 1_000_000 + i))
    return folder


def check_notify_files(folder):
    """Pruning keeps the newest 20 successful runs (plus the one written after pruning);
    a failure's status file never goes."""
    # Only the status files: the progress file of the run just finished may be going away meanwhile.
    statuses = [json.loads(p.read_text()).get('status') for p in folder.glob('dragonbackup_notify_*.json')]
    assert statuses.count('backup_failed') == 1, statuses
    assert 20 <= statuses.count('success') <= 21, statuses
    assert (folder / 'dragonbackup_notify_1000.json').exists()


def unforced_save(loader, mc_version):
    """Whether the save before a backup leaves out the disk flush (UnforcedSave's mixin):
    every NeoForge version, Forge from 1.16 on (1.15 has no Mixin)."""
    return loader == 'neoforge' or version_key(mc_version) >= version_key('1.16')


@pytest.mark.parametrize('loader,mc_version', TARGETS, ids=IDS)
def test_backup_and_in_game_restore(tmp_path, loader, mc_version):
    server = make_server(tmp_path / 'server', loader, mc_version,
                         properties={'level-name': LEVEL}, dragonbackup_config=TestServer.engine_config())
    x, y, z = MARKER
    server.prepare()
    notify = plant_notify_files(server.root / 'dragon_backups' / LEVEL / 'private' / 'logs' / 'notify')
    server.start()
    try:
        server.command('forceload add 0 0')
        server.command(f'setblock {x} {y} {z} minecraft:gold_block')
        server.command(f'summon minecraft:armor_stand {x + 0.5} {y + 1} {z + 0.5} '
                       '{NoGravity:1b,Tags:["dragonbackup_test"],Rotation:[33.0f,0.0f]}')
        server.command('time set 1234')
        # No save-all: the mod itself must flush this state before copying the world.
        mark = server.line_count()
        result = start_backup(server)
        assert 'succeeded' in result, result
        unforced = server.lines_since(mark, r'storage waits, without the disk flush')
        assert bool(unforced) == unforced_save(loader, mc_version), unforced
        check_notify_files(notify)

        store = server.root / 'dragon_backups' / LEVEL
        restored = tmp_path / 'restored'
        proc = dragonbackup_cli('--store', str(store), 'restore', '0', str(restored))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert block_at(restored, x, y, z) == 'minecraft:gold_block'
        stands = [e for e in entities_in_chunk(restored, 0, 0) if 'dragonbackup_test' in e.get('Tags', [])]
        assert len(stands) == 1 and float(stands[0]['Rotation'][0]) == 33.0
        assert 1234 <= day_time(restored) < 1234 + 20 * 120

        # Restore snapshot 0 in game: the server stops, and the world is swapped once
        # the loader reports the server stopped (worlds saved and closed).
        server.command(f'setblock {x} {y} {z} minecraft:diamond_block')
        # Over RCON a command answered later replies at once (Forge 1.20.6 sends no reply otherwise).
        assert 'Checking the snapshot' in server.command('dragonbackup restore 0')
        server.command('dragonbackup restore confirm')
        server.wait_for_exit(900)
        state = wait_for_restore_state(server.root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        assert state['status'] == 'swapped', state
    finally:
        server.stop()

    assert block_at(server.world, x, y, z) == 'minecraft:gold_block'
    proc = dragonbackup_cli('--store', str(store), 'verify', 'all', '--deep')
    assert proc.returncode == 0, proc.stdout + proc.stderr

    # The server starts again on the restored world.
    restarted = TestServer(server.root, mc_version, loader=loader, properties=dict(server.properties))
    restarted.start()
    try:
        assert 'nknown' not in restarted.command('dragonbackup list')
        assert 'nknown' not in restarted.command('dbackup list'), 'the /dbackup alias is missing'
    finally:
        restarted.stop()
    assert block_at(server.world, x, y, z) == 'minecraft:gold_block'


@pytest.mark.parametrize('loader,mc_version', TARGETS, ids=IDS)
def test_environment_restore(tmp_path, loader, mc_version):
    server = make_server(tmp_path / 'server', loader, mc_version,
                         properties={'level-name': LEVEL}, dragonbackup_config=TestServer.engine_config())
    server.prepare()
    root = server.root
    (root / 'config' / 'marker_a.txt').write_text('v1\n')
    (root / 'mods' / 'extra-notes.txt').write_text('kept in snapshot 0\n')
    x, y, z = MARKER
    server.start()
    try:
        server.command('forceload add 0 0')
        server.command(f'setblock {x} {y} {z} minecraft:gold_block')
        mark = server.line_count()
        server.command('dragonbackup start gamefolder')
        result = server.wait_for_log(r'Game folder backup #\d+ complete|failed', timeout=900, start=mark)
        assert 'fail' not in result.lower(), result
        env_store = next((root / 'dragon_backups' / '_gamefolders').iterdir())
        contents = tmp_path / 'env-snapshot-0'
        proc = dragonbackup_cli('--store', str(env_store), 'restore', '0', str(contents), '--confirm')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert (contents / 'config' / 'marker_a.txt').exists()
        assert not (contents / LEVEL).exists(), 'the world folder leaked into the game folder snapshot'
        # The installed libraries are part of the server directory, so they are too.
        assert (contents / 'libraries').is_dir()

        (root / 'config' / 'marker_a.txt').write_text('v2\n')
        (root / 'config' / 'marker_b.txt').write_text('new after snapshot\n')
        (root / 'mods' / 'extra-notes.txt').unlink()
        server.command('dragonbackup restore gamefolder 0')
        server.command('dragonbackup restore confirm')
        server.wait_for_exit(900)
        state = wait_for_restore_state(root, {'swapped', 'swapped_preserve_failed', 'swap_failed'})
        assert state['status'] == 'swapped', state
    finally:
        server.stop()

    assert (root / 'config' / 'marker_a.txt').read_text() == 'v1\n'
    assert not (root / 'config' / 'marker_b.txt').exists()
    assert (root / 'mods' / 'extra-notes.txt').read_text() == 'kept in snapshot 0\n'
    assert block_at(server.world, x, y, z) == 'minecraft:gold_block'
    for store in (root / 'dragon_backups' / LEVEL, env_store):
        proc = dragonbackup_cli('--store', str(store), 'verify', 'all', '--deep')
        assert proc.returncode == 0, (store, proc.stdout + proc.stderr)

    restarted = TestServer(root, mc_version, loader=loader, properties=dict(server.properties))
    restarted.start()
    try:
        assert 'nknown' not in restarted.command('dragonbackup list gamefolder')
    finally:
        restarted.stop()
