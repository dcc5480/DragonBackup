"""The Java command-line tool's help, usage errors, and its refusal to create stores when reading."""
import re
from pathlib import Path

import pytest

from test_chunk_hashes import _java_cli

REPO = Path(__file__).resolve().parents[2]
MAIN = REPO / 'core' / 'src' / 'main' / 'java' / 'io' / 'github' / 'dcc5480' / 'dragonbackup' / 'core' / 'cli' / 'Main.java'


def _java_available():
    from java_parity import CLI_JAR
    return CLI_JAR.exists()


pytestmark = pytest.mark.skipif(not _java_available(), reason='Java CLI not built')

COMMANDS = re.findall(r'case "([a-z-]+)":', MAIN.read_text())


def test_every_command_has_help():
    assert 'backup' in COMMANDS and 'restore-files' in COMMANDS
    overview = _java_cli('help')
    assert overview.returncode == 0, overview.stderr
    for command in COMMANDS:
        for args in (('help', command), (command, '--help'), (command, '-h')):
            proc = _java_cli(*args)
            assert proc.returncode == 0, (args, proc.stderr)
            assert proc.stdout.startswith('Usage: ') and command in proc.stdout, (args, proc.stdout[:200])
    # The commands for general use are each listed in the overview.
    for command in ('list', 'info', 'stats', 'verify', 'restore', 'restore-files', 'restore-chunks', 'backup',
                    'import', 'validate'):
        assert re.search(rf'^  {command} ', overview.stdout, re.M), command


def test_usage_errors():
    proc = _java_cli('frobnicate')
    assert proc.returncode == 2
    assert 'unknown command frobnicate' in proc.stderr and 'Look at a store:' in proc.stderr
    proc = _java_cli('help', 'frobnicate')
    assert proc.returncode == 2 and 'unknown command frobnicate' in proc.stderr
    proc = _java_cli()
    assert proc.returncode == 2 and 'no command given' in proc.stderr


def test_reading_commands_create_no_store(tmp_path):
    folder = tmp_path / 'dragon_backups'
    world = tmp_path / 'world'
    world.mkdir()
    (world / 'notes.txt').write_text('hello')
    assert _java_cli('--store', str(folder / 'MyWorld'), 'backup', str(world), '--no-environment').returncode == 0
    for args in (('list',), ('stats',), ('info', 'latest'), ('verify',), ('restore', 'latest', str(tmp_path / 'out'))):
        proc = _java_cli('--store', str(folder), *args)
        assert proc.returncode == 2, (args, proc.stderr)
        assert f'no backup store in {folder}' in proc.stderr and str(folder / 'MyWorld') in proc.stderr, proc.stderr
        assert not (folder / 'store.db').exists() and not (folder / 'snapshots').exists()
    proc = _java_cli('--store', str(tmp_path / 'missing'), 'list')
    assert proc.returncode == 2 and not (tmp_path / 'missing').exists()


def test_restore_accepts_latest(tmp_path):
    world = tmp_path / 'world'
    world.mkdir()
    store = tmp_path / 'store'
    for text in ('one', 'two'):
        (world / 'notes.txt').write_text(text)
        assert _java_cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    proc = _java_cli('--store', str(store), 'restore', 'latest', str(tmp_path / 'out'))
    assert proc.returncode == 0, proc.stderr
    assert (tmp_path / 'out' / 'notes.txt').read_text() == 'two'
    proc = _java_cli('--store', str(store), 'restore-files', 'latest', str(tmp_path / 'files'), '--path', 'notes.txt')
    assert proc.returncode == 0, proc.stderr
    assert (tmp_path / 'files' / 'notes.txt').read_text() == 'two'
    proc = _java_cli('--store', str(store), 'restore', 'newest', str(tmp_path / 'x'))
    assert proc.returncode == 2 and 'invalid snapshot newest' in proc.stderr
