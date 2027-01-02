"""The command-line tool's help, usage errors, its refusal to create stores when reading, and
the licenses its jar carries."""
import json
import os
import re
import shutil
import zipfile
from pathlib import Path

import pytest


from conftest import cli
from java_cli import CLI_JAR

REPO = Path(__file__).resolve().parents[2]
MAIN = REPO / 'core' / 'src' / 'main' / 'java' / 'io' / 'github' / 'dcc5480' / 'dragonbackup' / 'core' / 'cli' / 'Main.java'


COMMANDS = re.findall(r'case "([a-z-]+)":', MAIN.read_text())


def test_the_jar_carries_the_licenses():
    # sqlite-jdbc's own license comes with its files; ours and the notices for the code the
    # engine derives from (lz4-java, LZ4, xxHash) are added by the build.
    with zipfile.ZipFile(CLI_JAR) as jar:
        names = set(jar.namelist())
        assert {'LICENSE', 'THIRD-PARTY-NOTICES.txt', 'META-INF/maven/org.xerial/sqlite-jdbc/LICENSE'} <= names
        assert jar.read('THIRD-PARTY-NOTICES.txt') == (REPO / 'THIRD-PARTY-NOTICES.txt').read_bytes()


def test_the_version_comes_from_the_build():
    version = re.search(r"^version = '([^']+)'", (REPO / 'core' / 'build.gradle').read_text(), re.M).group(1)
    format_ = re.search(r'STORE_FORMAT_VERSION = (\d+);', (REPO / 'core' / 'src' / 'main' / 'java' / 'io' / 'github' / 'dcc5480'
                        / 'dragonbackup' / 'core' / 'store' / 'BackupStore.java').read_text()).group(1)
    proc = cli('--version')
    assert proc.returncode == 0 and proc.stdout.strip() == f'Dragon Backup {version} (store format {format_})', proc.stdout
    with zipfile.ZipFile(CLI_JAR) as jar:
        assert f'Implementation-Version: {version}' in jar.read('META-INF/MANIFEST.MF').decode()


def test_every_snapshot_records_what_wrote_it(tmp_path):
    from conftest import manifest
    version = re.search(r"^version = '([^']+)'", (REPO / 'core' / 'build.gradle').read_text(), re.M).group(1)
    world = tmp_path / 'world'
    world.mkdir()
    (world / 'notes.txt').write_text('a')
    assert cli('--store', str(tmp_path / 'store'), 'backup', str(world), '--no-game-folder').returncode == 0
    m = manifest(tmp_path / 'store', 0)
    assert m['dragonbackup_version'] == version and m['store_format'] >= 11, m


def test_every_command_has_help():
    assert 'backup' in COMMANDS and 'restore-files' in COMMANDS
    overview = cli('help')
    assert overview.returncode == 0, overview.stderr
    for command in COMMANDS:
        for args in (('help', command), (command, '--help'), (command, '-h')):
            proc = cli(*args)
            assert proc.returncode == 0, (args, proc.stderr)
            assert proc.stdout.startswith('Usage: ') and command in proc.stdout, (args, proc.stdout[:200])
    # The commands for general use are each listed in the overview.
    for command in ('list', 'info', 'stats', 'verify', 'restore', 'restore-files', 'restore-chunks', 'backup',
                    'import', 'validate'):
        assert re.search(rf'^  {command} ', overview.stdout, re.M), command


def test_usage_errors():
    proc = cli('frobnicate')
    assert proc.returncode == 2
    assert 'unknown command frobnicate' in proc.stderr and 'Look at a store:' in proc.stderr
    proc = cli('help', 'frobnicate')
    assert proc.returncode == 2 and 'unknown command frobnicate' in proc.stderr
    proc = cli()
    assert proc.returncode == 2 and 'no command given' in proc.stderr


def test_a_mistyped_option_is_refused(tmp_path):
    """Not taken as a flag nothing reads: --keepfree 5GB would otherwise back up without
    keeping 5 GB free."""
    world = tmp_path / 'world'
    world.mkdir()
    proc = cli('--store', str(tmp_path / 'store'), 'backup', str(world), '--no-game-folder', '--keepfree', '5GB')
    assert proc.returncode == 2 and 'unknown option --keepfree' in proc.stderr, proc.stderr
    assert not (tmp_path / 'store').exists()


def test_the_help_and_the_docs_name_only_options_the_tool_knows():
    source = MAIN.read_text()
    known = set(re.findall(r'"(-[-a-z]+)"', source[source.index('VALUE_OPTIONS = '):source.index('RULE_PATTERN_OPTIONS =')]))
    known |= set(re.findall(r'"(-[-a-z]+)"', source[source.index('LIST_OPTIONS = '):source.index('private static Args parse')]))
    help_text = (REPO / 'core' / 'src' / 'main' / 'resources' / 'dragonbackup' / 'cli-help.txt').read_text()
    docs = (REPO / 'docs' / 'command-line.md').read_text()
    for name, text in (('cli-help.txt', help_text), ('command-line.md', docs)):
        named = set(re.findall(r'(?<![\w-])(--[a-z][a-z-]*[a-z])', text))
        assert named and not named - known, (name, sorted(named - known))


def test_reading_commands_create_no_store(tmp_path):
    folder = tmp_path / 'dragon_backups'
    world = tmp_path / 'world'
    world.mkdir()
    (world / 'notes.txt').write_text('hello')
    assert cli('--store', str(folder / 'MyWorld'), 'backup', str(world), '--no-game-folder').returncode == 0
    for args in (('list',), ('stats',), ('info', 'latest'), ('verify',), ('restore', 'latest', str(tmp_path / 'out'))):
        proc = cli('--store', str(folder), *args)
        assert proc.returncode == 2, (args, proc.stderr)
        assert f'no backup store in {folder}' in proc.stderr and str(folder / 'MyWorld') in proc.stderr, proc.stderr
        assert not (folder / 'store.db').exists() and not (folder / 'snapshots').exists()
    proc = cli('--store', str(tmp_path / 'missing'), 'list')
    assert proc.returncode == 2 and not (tmp_path / 'missing').exists()


def test_list_shows_chosen_snapshots(tmp_path):
    """list --snapshots reads only those (the mods ask for the page they show), each with its
    game folder snapshot's sizes; one whose manifest is damaged is listed with the error."""
    game, world = tmp_path / 'game', tmp_path / 'game' / 'saves' / 'World'
    world.mkdir(parents=True)
    store, env = tmp_path / 'backups' / 'World', tmp_path / 'backups' / '_gamefolders' / 'pack'
    for i in range(5):
        (world / 'notes.txt').write_text(f'version {i}')
        (game / 'options.txt').write_text(f'fov:{i}')
        proc = cli('--store', str(store), 'backup', str(world), '--game-folder', str(game), '--game-folder-name', 'pack')
        assert proc.returncode == 0, proc.stderr
    assert (env / 'store.db').is_file()

    def listed(*args):
        proc = cli('--store', str(store), 'list', '--json', *args)
        assert proc.returncode == 0, proc.stderr
        return json.loads(proc.stdout)

    everything = listed()
    assert [s['version'] for s in everything] == [0, 1, 2, 3, 4]
    assert all(s['environment_files'] == 1 and s['environment_total_new_size'] > 0 for s in everything), everything
    assert listed('--snapshots', '4,1-2') == [everything[1], everything[2], everything[4]]
    assert listed('--snapshots', 'latest') == [everything[4]]
    text = cli('--store', str(store), 'list', '--snapshots', '3').stdout.split('\n')
    assert len(text) == 2 and text[0].split()[0] == '3', text
    assert cli('--store', str(store), 'list', '--snapshots', '9').returncode == 2
    [damaged] = (store / 'snapshots').glob('*_2.json')
    damaged.write_text('{"version": 2,')
    after = listed()
    assert 'damaged' in after[2]['error'] and after[:2] + after[3:] == everything[:2] + everything[3:]


def test_added_size_counts_the_private_section(tmp_path):
    """What a backup added includes its private files (screenshots, logs), in the message after
    it, in list and in info: a game folder backup that only gained a screenshot adds its size."""
    game, store = tmp_path / 'game', tmp_path / 'store'
    (game / 'config').mkdir(parents=True)
    (game / 'config' / 'mod.cfg').write_text('as backed up')
    shot = 300_000

    def back_up():
        notify = tmp_path / 'notify.json'
        proc = cli('mod-backup-game-folder', '--game-folder-path', str(game), '--store-path', str(store), '--game-folder-name', 'g',
                   '--validate', '--notify-failure-path', str(notify))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        return json.loads(notify.read_text())['environment_snapshot_added_size']

    first = back_up()
    (game / 'screenshots').mkdir()
    (game / 'screenshots' / 'one.png').write_bytes(os.urandom(shot))
    second = back_up()
    third = back_up()
    assert first < 50_000 and shot <= second < shot + 50_000 and third < 50_000, (first, second, third)
    proc = cli('--store', str(store), 'list', '--json')
    assert proc.returncode == 0, proc.stderr
    listed = json.loads(proc.stdout)
    assert [s['total_new_size'] for s in listed] == [first, second, third]
    assert listed[1]['private_new_size'] >= shot
    lines = cli('--store', str(store), 'list').stdout.splitlines()
    assert '+29' in lines[1] or '+30' in lines[1], lines  # KiB
    # A copy to share has no private section: list shows what is there.
    shutil.rmtree(store / 'private')
    proc = cli('--store', str(store), 'list', '--json')
    assert proc.returncode == 0 and json.loads(proc.stdout)[1]['total_new_size'] < 50_000, proc.stderr


def test_restore_accepts_latest(tmp_path):
    world = tmp_path / 'world'
    world.mkdir()
    store = tmp_path / 'store'
    for text in ('one', 'two'):
        (world / 'notes.txt').write_text(text)
        assert cli('--store', str(store), 'backup', str(world), '--no-game-folder').returncode == 0
    proc = cli('--store', str(store), 'restore', 'latest', str(tmp_path / 'out'))
    assert proc.returncode == 0, proc.stderr
    assert (tmp_path / 'out' / 'notes.txt').read_text() == 'two'
    proc = cli('--store', str(store), 'restore-files', 'latest', str(tmp_path / 'files'), '--path', 'notes.txt')
    assert proc.returncode == 0, proc.stderr
    assert (tmp_path / 'files' / 'notes.txt').read_text() == 'two'
    proc = cli('--store', str(store), 'restore', 'newest', str(tmp_path / 'x'))
    assert proc.returncode == 2 and 'invalid snapshot newest' in proc.stderr


def _all_bytes(store):
    """Every file's bytes, but SQLite's write-ahead log and its index, which a reader opens
    (empty, holding nothing of the store) so it can read while a backup writes."""
    return {p.relative_to(store): p.read_bytes() for p in store.rglob('*')
            if p.is_file() and not p.name.endswith(('-wal', '-shm'))}


def _read_commands(store, tmp_path):
    out = tmp_path / 'out'
    for args in (['list'], ['list', '--json'], ['info', '0'], ['stats'], ['verify', 'all', '--deep'],
                 ['find', 'level'], ['snapshot-counts', '0'], ['restore', '0', str(out / 'r')],
                 ['restore-files', '0', str(out / 'f'), '--path', 'level.dat']):
        proc = cli('--store', str(store), *args)
        assert proc.returncode == 0, (args, proc.stdout + proc.stderr)
    assert (out / 'r' / 'level.dat').exists() and (out / 'f' / 'level.dat').exists()


def _small_store(tmp_path):
    import gzip
    world = tmp_path / 'world'
    world.mkdir()
    (world / 'level.dat').write_bytes(gzip.compress(b'\x0a\x00\x00\x00', mtime=0))
    store = tmp_path / 'store'
    assert cli('--store', str(store), 'backup', str(world), '--no-game-folder').returncode == 0
    return store


def test_reading_an_older_store_changes_nothing(tmp_path):
    """Looking at or restoring from a store from an older format neither upgrades it nor
    writes logs into it."""
    import shutil
    import sqlite3
    store = _small_store(tmp_path)
    shutil.rmtree(store / 'private')  # a copy without its private section
    conn = sqlite3.connect(store / 'store.db')
    conn.execute('DROP TABLE jar_groups')  # as format 12 had it
    conn.execute("UPDATE store_meta SET value = '12' WHERE key = 'format_version'")
    conn.commit()
    conn.execute('PRAGMA wal_checkpoint(TRUNCATE)')
    conn.close()
    before = _all_bytes(store)
    _read_commands(store, tmp_path)
    assert _all_bytes(store) == before


@pytest.mark.skipif(os.name == 'nt' or hasattr(os, 'geteuid') and os.geteuid() == 0, reason='POSIX permissions')
def test_a_store_on_read_only_media_can_be_read(tmp_path):
    import sqlite3
    store = _small_store(tmp_path)
    conn = sqlite3.connect(store / 'store.db')
    conn.execute('PRAGMA wal_checkpoint(TRUNCATE)')
    conn.close()
    paths = [store, *store.rglob('*')]
    for p in paths:
        p.chmod(0o555 if p.is_dir() else 0o444)
    try:
        _read_commands(store, tmp_path)
    finally:
        for p in paths:
            p.chmod(0o755 if p.is_dir() else 0o644)
