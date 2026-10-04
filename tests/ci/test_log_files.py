"""Store logs: one file per month, earlier months compressed (both engines)."""
import gzip
import os
from datetime import datetime

import pytest

from dragonbackup.logging_config import archive_logs, close_logging, log_info, log_month, setup_logging


def test_log_months():
    assert log_month('dragonbackup-2026-09.log') == '2026-09'
    assert log_month('mod-backup_20260329_014109.log') == '2026-03'
    assert log_month('dragonbackup-2026-09.log.gz') is None
    assert log_month('notes.log') is None


def test_earlier_months_are_compressed_into_one_file_each(tmp_path):
    (tmp_path / 'backup_20260829_010000.log').write_bytes(b'old backup\n')
    (tmp_path / 'dragonbackup-2026-08.log').write_bytes(b'august\n')
    (tmp_path / 'dragonbackup-2026-09.log').write_bytes(b'september\n')
    (tmp_path / 'dragonbackup-2026-10.log').write_bytes(b'october\n')

    archive_logs(tmp_path, '2026-10')
    assert sorted(p.name for p in tmp_path.iterdir()) == [
        'dragonbackup-2026-08.log.gz', 'dragonbackup-2026-09.log.gz', 'dragonbackup-2026-10.log']
    assert gzip.decompress((tmp_path / 'dragonbackup-2026-08.log.gz').read_bytes()) == (
        f'### backup_20260829_010000.log{os.linesep}'.encode() + b'old backup\naugust\n')

    # A log written late for September is added to its archive.
    (tmp_path / 'dragonbackup-2026-09.log').write_bytes(b'late\n')
    archive_logs(tmp_path, '2026-10')
    assert gzip.decompress((tmp_path / 'dragonbackup-2026-09.log.gz').read_bytes()) == b'september\nlate\n'


def test_commands_share_this_months_log(tmp_path):
    for command in ('backup', 'validate'):
        setup_logging(tmp_path, command)
        log_info(f'hello from {command}')
    close_logging()
    month = datetime.now().strftime('%Y-%m')
    assert [p.name for p in (tmp_path / 'logs').iterdir()] == [f'dragonbackup-{month}.log']
    text = (tmp_path / 'logs' / f'dragonbackup-{month}.log').read_text()
    assert f'[backup {os.getpid()}] hello from backup' in text
    assert f'[validate {os.getpid()}] hello from validate' in text


@pytest.mark.parametrize('engine', ['python', 'java'])
def test_engines_write_and_compress_logs_alike(tmp_path, engine):
    from test_chunk_hashes import _cli
    if engine == 'java':
        from java_parity import CLI_JAR
        if not CLI_JAR.exists():
            pytest.skip('Java CLI not built')
    world = tmp_path / 'world'
    (world / 'region').mkdir(parents=True)
    (world / 'level.dat').write_bytes(gzip.compress(b'\x0a\x00\x00\x00'))
    (tmp_path / 'logs').mkdir()
    (tmp_path / 'logs' / 'backup_20200105_010000.log').write_bytes(b'old\n')
    proc = _cli(engine)('--store', str(tmp_path), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    month = datetime.now().strftime('%Y-%m')
    assert sorted(p.name for p in (tmp_path / 'logs').iterdir()) == ['dragonbackup-2020-01.log.gz', f'dragonbackup-{month}.log']
