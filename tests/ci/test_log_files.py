"""Store logs (in the store's private folder): one file per month, earlier months
compressed. (Month names and archiving are tested in LogTest.java.)"""
import gzip
from datetime import datetime

from conftest import cli


def test_backups_write_this_months_log_and_compress_earlier_ones(tmp_path):
    world = tmp_path / 'world'
    (world / 'region').mkdir(parents=True)
    (world / 'level.dat').write_bytes(gzip.compress(b'\x0a\x00\x00\x00'))
    logs = tmp_path / 'private' / 'logs'
    logs.mkdir(parents=True)
    (logs / 'backup_20200105_010000.log').write_bytes(b'old\n')
    proc = cli('--store', str(tmp_path), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    month = datetime.now().strftime('%Y-%m')
    assert sorted(p.name for p in logs.iterdir()) == ['dragonbackup-2020-01.log.gz', f'dragonbackup-{month}.log']
