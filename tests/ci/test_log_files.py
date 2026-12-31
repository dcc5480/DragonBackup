"""Store logs (in the store's private folder): one file per month, earlier months
compressed. (Month names and archiving are tested in LogTest.java.)"""
import gzip
from datetime import datetime

from conftest import cli, manifest


def test_backups_write_this_months_log_and_compress_earlier_ones(tmp_path):
    world = tmp_path / 'world'
    (world / 'region').mkdir(parents=True)
    (world / 'level.dat').write_bytes(gzip.compress(b'\x0a\x00\x00\x00'))
    logs = tmp_path / 'private' / 'logs'
    logs.mkdir(parents=True)
    (logs / 'backup_20200105_010000.log').write_bytes(b'old\n')
    proc = cli('--store', str(tmp_path), 'backup', str(world), '--no-game-folder')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    month = datetime.now().strftime('%Y-%m')
    assert sorted(p.name for p in logs.iterdir()) == ['dragonbackup-2020-01.log.gz', f'dragonbackup-{month}.log']


def test_the_log_records_each_command_as_it_was_given(tmp_path):
    """All that made, changed, checked or restored backups, but not what rewrite is to erase nor a link's key."""
    world, store = tmp_path / 'my world', tmp_path / 'store'
    (world / 'data').mkdir(parents=True)
    (world / 'level.dat').write_bytes(gzip.compress(b'\x0a\x00\x00\x00'))
    (world / 'data' / 'a.txt').write_text('secretname was here')
    at = ('--store', str(store))
    commands = [['backup', str(world), '--no-game-folder', '--note', 'one two'], ['verify', 'all'], ['list'], ['note', '0', 'changed'],
                ['restore', '0', str(tmp_path / 'out')], ['restore-files', '0', str(tmp_path / 'out'), '--path', 'data/'],
                ['rewrite', 'secretname', 'someone'], ['remove', '--path', 'data/a.txt']]
    for command in commands:
        proc = cli(*at, *command)
        assert proc.returncode == 0, proc.stdout + proc.stderr
    log = next((store / 'private' / 'logs').glob('dragonbackup-*.log')).read_text()
    lines = [line.split('): ', 1)[1] for line in log.splitlines() if ' Command (Dragon Backup ' in line]
    given = [' '.join(f'"{a}"' if ' ' in a else a for a in ('-q', *at, *c)).replace('\\', '\\') for c in commands if c[0] != 'list']
    given[-2] = given[-2].replace('secretname someone', '(not recorded) (not recorded)').replace('(not recorded)', '"(not recorded)"')
    assert lines == given
    assert 'secretname' not in log
    assert manifest(store, 0)

    proc = cli(*at, 'import', 'http://127.0.0.1:1/world.zip?key=hidden')
    assert proc.returncode != 0 and 'hidden' not in next((store / 'private' / 'logs').glob('dragonbackup-*.log')).read_text()
