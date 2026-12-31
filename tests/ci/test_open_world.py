"""Commands run while Minecraft has the world open, or while another command runs: restores into an
open world are refused, backups of one say so, and commands that would write to the same place
do not run at the same time. A process that holds a file lock stands for the game."""
import contextlib
import json
import subprocess
import sys
import time

import pytest

from conftest import cli
from java_cli import java_command, java_env
from test_chunk_restore import backed_up_worlds

# Locks one byte of a file as Java does (Minecraft and the mod hold a FileChannel lock), until its input ends.
HOLDER = r'''
import os, sys
path, at = sys.argv[1], int(sys.argv[2])
f = open(path, 'r+b')
if os.name == 'nt':
    import ctypes, msvcrt
    from ctypes import wintypes
    class Overlapped(ctypes.Structure):
        _fields_ = [('a', ctypes.c_void_p), ('b', ctypes.c_void_p), ('low', wintypes.DWORD), ('high', wintypes.DWORD), ('e', wintypes.HANDLE)]
    o = Overlapped(None, None, at & 0xffffffff, at >> 32, None)
    assert ctypes.windll.kernel32.LockFileEx(wintypes.HANDLE(msvcrt.get_osfhandle(f.fileno())), 3, 0, 1, 0, ctypes.byref(o))
else:
    import fcntl
    fcntl.lockf(f, fcntl.LOCK_EX | fcntl.LOCK_NB, 1, at)
print('held', flush=True)
sys.stdin.read()
'''


def loud(*args):
    """The command without -q, which leaves out its notes."""
    return subprocess.run([*java_command(), *map(str, args)], capture_output=True, text=True, env=java_env())


@contextlib.contextmanager
def held(path, at=0):
    p = subprocess.Popen([sys.executable, '-c', HOLDER, str(path), str(at)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
    try:
        assert p.stdout.readline().strip() == 'held'
        yield
    finally:
        p.stdin.close()
        p.wait(30)


def contents(folder):
    return {p.relative_to(folder).as_posix(): p.read_bytes() for p in folder.rglob('*') if p.is_file() and p.name != 'session.lock'}


@contextlib.contextmanager
def minecraft(world):
    """Minecraft 1.16 or later: it locks the world itself."""
    (world / 'session.lock').write_text('\u2603', encoding='utf-8')
    with held(world / 'session.lock'):
        yield


@contextlib.contextmanager
def older_minecraft(world):
    """Minecraft before 1.16 with the mod, which holds a lock in its settings folder (mod-common WorldOpenLock)."""
    (world / 'session.lock').write_bytes(b'\0' * 8)
    settings = world.parent / 'config' / 'dragonbackup'
    settings.mkdir(parents=True, exist_ok=True)
    (settings / 'session.lock').write_text(json.dumps({'worlds': [str(world)]}), encoding='utf-8')
    with held(settings / 'session.lock', 1 << 40):
        yield


@pytest.mark.parametrize('game', [minecraft, older_minecraft])
def test_restores_into_an_open_world_are_refused(tmp_path, game):
    store, world, _ = backed_up_worlds(tmp_path)
    before = contents(world)
    chunks = ('--store', str(store), 'restore-chunks', '0', str(world), '--from', '0,0', '--to', '3,0')
    whole = ('--store', str(store), 'restore', '0', str(world))
    files = ('--store', str(store), 'restore-files', '0', str(world), '--path', '/level.dat')
    with game(world):
        for command in (chunks, chunks + ('--force',), whole, files):
            proc = cli(*command)
            assert proc.returncode == 1 and 'Minecraft has the world' in proc.stderr and 'Nothing was restored' in proc.stderr, proc.stderr
        assert contents(world) == before
        assert not list(tmp_path.glob('world.*')), 'nothing set aside'
        assert cli(*chunks, '--dry-run').returncode == 0  # writes nothing; the mods run it while the game goes on
        assert cli('--store', str(store), 'restore', '0', str(tmp_path / 'elsewhere')).returncode == 0
    for command in (chunks, whole, files):
        proc = cli(*command)
        assert proc.returncode == 0, proc.stderr


def test_the_mods_lock_is_for_the_world_it_names(tmp_path):
    """Before 1.16: the game has another world open, or has ended and left its file behind."""
    store, world, _ = backed_up_worlds(tmp_path)
    chunks = ('--store', str(store), 'restore-chunks', '0', str(world), '--from', '0,0', '--to', '3,0')
    with older_minecraft(world):
        (tmp_path / 'config' / 'dragonbackup' / 'session.lock').write_text(json.dumps({'worlds': [str(tmp_path / 'other')]}))
        assert cli(*chunks).returncode == 0
    with older_minecraft(world):
        pass
    assert cli(*chunks).returncode == 0


def test_restoring_over_the_folder_around_an_open_world_is_refused(tmp_path):
    """A game folder restore, into the folder of a game that runs."""
    game = tmp_path / 'game'
    (game / 'config').mkdir(parents=True)
    (game / 'config' / 'a.toml').write_text('a = 1')
    world = game / 'saves' / 'World'
    world.mkdir(parents=True)
    (world / 'level.dat').write_bytes(b'x')
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(world), '--game-folder', str(game), '--game-folder-store', str(tmp_path / 'gf'))
    assert proc.returncode == 0, proc.stderr
    (game / 'config' / 'a.toml').write_text('a = 2')
    with minecraft(world):
        for command in (('--store', str(tmp_path / 'gf'), 'restore', '0', str(game), '--confirm'),
                        ('--store', str(store), 'restore', '0', str(tmp_path / 'out'), '--restore-game-folder',
                         '--game-folder-output', str(game), '--confirm')):
            proc = cli(*command)
            assert proc.returncode == 1 and 'Minecraft has the world' in proc.stderr, proc.stderr
        assert (game / 'config' / 'a.toml').read_text() == 'a = 2' and not (tmp_path / 'out').exists()
    assert cli('--store', str(tmp_path / 'gf'), 'restore', '0', str(game), '--confirm').returncode == 0
    assert (game / 'config' / 'a.toml').read_text() == 'a = 1'


@pytest.mark.parametrize('game', [minecraft, older_minecraft])
def test_a_backup_of_an_open_world_says_so(tmp_path, game):
    store, world, _ = backed_up_worlds(tmp_path)
    backup = ('--store', str(store), 'backup', str(world), '--no-game-folder')
    assert 'has this world open' not in loud(*backup).stderr
    with game(world):
        proc = loud(*backup)
        assert proc.returncode == 0 and 'Minecraft has this world open' in proc.stderr and 'save-off' in proc.stderr, proc.stderr
        assert 'has this world open' not in cli(*backup).stderr  # a script that turns saving off


def test_restores_into_one_folder_do_not_mix(tmp_path):
    """Several restores of different snapshots into one new folder, started together: what is there
    at the end is one snapshot, whole."""
    store, _, _ = backed_up_worlds(tmp_path)
    for n in '01':
        assert cli('--store', str(store), 'restore', n, str(tmp_path / f'expected{n}')).returncode == 0
    expected = [contents(tmp_path / 'expected0'), contents(tmp_path / 'expected1')]
    from concurrent.futures import ThreadPoolExecutor
    refused = 0
    for i in range(4):
        out = tmp_path / f'out{i}'
        with ThreadPoolExecutor(4) as pool:
            procs = list(pool.map(lambda n: cli('--store', str(store), 'restore', str(n % 2), str(out)), range(4)))
        for proc in procs:
            assert proc.returncode == 0 or 'Another restore is writing to' in proc.stderr, proc.stderr
            refused += proc.returncode != 0
        assert contents(out) in expected
        assert not list(tmp_path.glob(f'out{i}.*')), 'a refused restore moved the other one\'s folder aside'
    assert refused, 'the restores never ran at the same time'


def test_backups_into_one_store_take_turns(tmp_path):
    store, world, _ = backed_up_worlds(tmp_path)
    backup = ('--store', str(store), 'backup', str(world), '--no-game-folder')
    from concurrent.futures import ThreadPoolExecutor
    with ThreadPoolExecutor(1) as pool:
        with held(store / 'write.lock'):
            waiting = pool.submit(loud, *backup)
            time.sleep(4)
            assert not waiting.done()
            for edit in (('delete', '0'), ('note', '0', 'x'), ('remove', '--path', 'level.dat')):
                proc = cli('--store', str(store), *edit)
                assert proc.returncode == 1, (edit, proc.stdout + proc.stderr)
        proc = waiting.result(120)
    assert proc.returncode == 0 and 'waiting until it is done' in proc.stderr, proc.stderr
    with ThreadPoolExecutor(4) as pool:
        procs = list(pool.map(lambda _: cli(*backup), range(4)))
    assert all(p.returncode == 0 for p in procs), [p.stderr for p in procs]
    listing = json.loads(cli('--store', str(store), 'list', '--json').stdout)
    assert [s['version'] for s in listing] == list(range(7))
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
