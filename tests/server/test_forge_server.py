"""End-to-end test of the Forge 1.7.10 mod on a real headless Forge server.

    MCBACKUP_SERVER_TESTS=1 python -m pytest tests/server/test_forge_server.py -v
"""
import os
import subprocess
import sys
import time

from harness.server import REPO, TestServer, built_forge_1710_mod_jar
from harness.world import block_at, level_data, read_chunk

FORGE_VERSION = '1.7.10-10.13.4.1614-1.7.10'
GOLD_BLOCK, DIAMOND_BLOCK = '#41', '#57'


def mcbackup_cli(*args):
    env = dict(os.environ, PYTHONPATH=str(REPO / 'src'))
    return subprocess.run([sys.executable, '-m', 'mcbackup', *args], env=env, capture_output=True, text=True)


def test_forge_1710_backup_captures_unsaved_changes(tmp_path):
    server = TestServer(tmp_path / 'server', '1.7.10', loader='forge', forge_version=FORGE_VERSION,
                        mods=[built_forge_1710_mod_jar()], mcbackup_config=TestServer.engine_config())
    with server:
        server.command('save-all')  # 1.7.10 writes level.dat on first save
        time.sleep(3)
        spawn = level_data(server.world)
        # Spawn chunks are always loaded; 1.7.10 has no /forceload or armor stands.
        x, y, z = int(spawn['SpawnX']) + 3, int(spawn['SpawnY']) + 20, int(spawn['SpawnZ']) + 3
        server.command(f'setblock {x} {y} {z} minecraft:gold_block')
        server.command(f'summon Pig {x + 0.5} {y + 1} {z + 0.5} '
                       '{CustomName:"mcbackup_test",NoAI:1b,PersistenceRequired:1b,Rotation:[33.0f,0.0f]}')
        server.command('time set 1234')
        # No save-all: the mod itself must flush this state before copying the world.
        mark = server.line_count()
        server.command('mcbackup start')
        result = server.wait_for_log(r'Backup #\d+ complete|Backup complete \(|Backup failed|Validation FAILED|crashed',
                                     timeout=900, start=mark)
        assert 'complete' in result, result
        server.command(f'setblock {x} {y} {z} minecraft:diamond_block')

    store = next((server.root / 'mc_backups').glob('*/store.db')).parent
    restored = tmp_path / 'restored'
    proc = mcbackup_cli('--store', str(store), 'restore', '0', str(restored))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert block_at(restored, x, y, z) == GOLD_BLOCK
    chunk = read_chunk(restored, x >> 4, z >> 4)
    pigs = [e for e in chunk['Level'].get('Entities', []) if e.get('CustomName') == 'mcbackup_test']
    assert len(pigs) == 1 and type(pigs[0]['Rotation'][0]).__name__ == 'Float'
    assert 1234 <= int(level_data(restored)['DayTime']) < 1234 + 20 * 120
    assert mcbackup_cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
