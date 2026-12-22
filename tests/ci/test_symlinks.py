"""Symbolic links in a world (store format 11): backed up as links, not followed, in the
snapshot's private data; a restore makes again only those that cannot lead outside the
restored folder, whatever a store from someone else says. A snapshot with links that do is
refused unless --outside-links says to leave them out (ignore) or make them too (on)."""
import json
import os

import pytest

from conftest import cli, payload
from test_chunk_restore import VERSION
from test_end_to_end import write_world


# A relative target in the system's own separator: Windows does not take "/" as one inside
# a link, so "../elsewhere" made there leads nowhere.
UP = os.path.join('..', 'elsewhere')


def _can_link(tmp_path):
    try:
        os.symlink('x', tmp_path / 'probe')
        os.remove(tmp_path / 'probe')
        return True
    except (OSError, NotImplementedError):
        return False


@pytest.fixture
def linked_world(tmp_path):
    if not _can_link(tmp_path):
        pytest.skip('this system makes no symbolic links (Windows without developer mode)')
    world = tmp_path / 'world'
    write_world(world, VERSION, 'a')
    (world / 'data').mkdir(exist_ok=True)
    (world / 'data' / 'notes.txt').write_text('kept')
    outside = tmp_path / 'elsewhere'
    outside.mkdir()
    (outside / 'big.dat').write_bytes(b'x' * 1000)
    os.symlink('notes.txt', world / 'data' / 'notes-link.txt')          # inside, a file
    # (Windows makes a file link unless told the target is a folder.)
    os.symlink('data', world / 'data-link', target_is_directory=True)   # inside, a folder
    os.symlink(str(outside / 'big.dat'), world / 'absolute-link.dat')   # outside, absolute
    os.symlink(UP, world / 'up-link', target_is_directory=True)        # outside, relative
    return world


def _private_snapshot(store):
    files = sorted((store / 'private' / 'snapshots').glob('*.json'))
    return json.loads(files[-1].read_text())


def test_links_are_kept_as_links_and_made_again_when_they_stay_inside(tmp_path, linked_world):
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(linked_world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert '4 symbolic link(s) kept as links' in proc.stdout + proc.stderr
    # In the private data only: the targets name folders on this machine.
    manifest = json.loads(sorted((store / 'snapshots').glob('*.json'))[-1].read_text())
    assert 'symlinks' not in manifest['metadata']
    assert _private_snapshot(store)['symlinks'] == {
        'absolute-link.dat': str(tmp_path / 'elsewhere' / 'big.dat'), 'data-link': 'data',
        'data/notes-link.txt': 'notes.txt', 'up-link': UP}
    # Not followed: what an outside link points to is not stored.
    assert 'absolute-link.dat' not in json.dumps(manifest)
    assert cli('--store', str(store), 'validate', '0', str(linked_world)).returncode == 0

    # Refused by default, before anything is written, naming the links.
    out = tmp_path / 'out' / 'world'
    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode != 0
    assert 'Nothing was restored' in proc.stderr and 'up-link -> ' + UP in proc.stderr
    assert not any(out.iterdir())
    proc = cli('--store', str(store), 'restore', '0', str(out), '--outside-links', 'ignore')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert os.readlink(out / 'data' / 'notes-link.txt') == 'notes.txt'
    assert os.readlink(out / 'data-link') == 'data'
    assert (out / 'data-link' / 'notes.txt').read_text() == 'kept'
    assert not os.path.lexists(out / 'absolute-link.dat') and not os.path.lexists(out / 'up-link')
    assert '2 symbolic link(s) pointing outside the folder were not made again' in proc.stdout + proc.stderr

    # A link changed in the source fails validation.
    os.remove(linked_world / 'data-link')
    os.symlink('region', linked_world / 'data-link', target_is_directory=True)
    proc = cli('--store', str(store), 'validate', '0', str(linked_world))
    assert proc.returncode != 0 and 'data-link' in proc.stdout + proc.stderr


@pytest.mark.parametrize('links', [
    {'a': '../../outside'},                       # climbs out
    {'a': 'region/../../outside'},               # ".." after a name
    {'a': '/etc'},                                # absolute
    {'up': '.', 'up/x': '../../outside'},         # through another link
    {'../escaped': 'region'},                     # the link itself outside
])
def test_a_crafted_store_makes_no_link_that_leads_outside(tmp_path, linked_world, links):
    store = tmp_path / 'store'
    assert cli('--store', str(store), 'backup', str(linked_world), '--no-environment').returncode == 0
    private = sorted((store / 'private' / 'snapshots').glob('*.json'))[-1]
    data = json.loads(private.read_text())
    data['symlinks'] = links
    private.write_text(json.dumps(data))
    out = tmp_path / 'out' / 'world'
    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode != 0 and 'Nothing was restored' in proc.stderr
    proc = cli('--store', str(store), 'restore', '0', str(out), '--outside-links', 'ignore')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    for key in links:
        assert key == 'up' or not os.path.lexists(out / key), key
    assert not os.path.lexists(tmp_path / 'out' / 'escaped')
    assert 'made again' in proc.stdout + proc.stderr  # 'were not made again' or 'could not be made again'


def test_a_store_copied_without_private_restores_without_its_links(tmp_path, linked_world):
    import shutil
    store = tmp_path / 'store'
    assert cli('--store', str(store), 'backup', str(linked_world), '--no-environment').returncode == 0
    shutil.rmtree(store / 'private')
    out = tmp_path / 'out' / 'world'
    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (out / 'data' / 'notes.txt').read_text() == 'kept'
    assert not any(os.path.islink(p) for p in out.rglob('*'))


@pytest.mark.skipif(os.name == 'nt' or (hasattr(os, 'geteuid') and os.geteuid() == 0), reason='needs permissions that bind')
def test_a_folder_that_cannot_be_read_is_named(tmp_path):
    world = tmp_path / 'world'
    write_world(world, VERSION, 'a')
    locked = world / 'data' / 'locked'
    locked.mkdir(parents=True)
    (locked / 'secret.dat').write_bytes(b'1')
    locked.chmod(0)
    try:
        proc = cli('--store', str(tmp_path / 'store'), 'backup', str(world), '--no-environment')
    finally:
        locked.chmod(0o755)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert '1 path(s) could not be read and are not in this backup: data/locked' in proc.stdout + proc.stderr


@pytest.mark.skipif(os.name == 'nt' or (hasattr(os, 'geteuid') and os.geteuid() == 0), reason='needs permissions that bind')
def test_a_file_that_cannot_be_read_is_named(tmp_path):
    """Listed, but its bytes unreadable (as an online-only file whose download fails)."""
    world = tmp_path / 'world'
    write_world(world, VERSION, 'a')
    locked = world / 'data' / 'secret.dat'
    locked.parent.mkdir(parents=True, exist_ok=True)
    locked.write_bytes(b'1')
    locked.chmod(0)
    try:
        proc = cli('--store', str(tmp_path / 'store'), 'backup', str(world), '--no-environment')
    finally:
        locked.chmod(0o644)
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert '1 file(s) could not be read and are not in this backup: data/secret.dat (' in proc.stdout + proc.stderr
    # The payload is not private: why it was not read, without the folder's absolute path.
    error = payload(tmp_path / 'store', 0)['other_files']['data/secret.dat']['_error']
    assert error == 'permission denied: this account may not read it', error


def test_outside_links_are_made_again_only_when_allowed(tmp_path, linked_world):
    store = tmp_path / 'store'
    assert cli('--store', str(store), 'backup', str(linked_world), '--no-environment').returncode == 0
    out = tmp_path / 'out' / 'world'
    proc = cli('--store', str(store), 'restore', '0', str(out), '--outside-links', 'on')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    target = os.readlink(out / 'absolute-link.dat')
    target = target[4:] if target.startswith('\\\\?\\') else target  # Windows reports '\\?\C:\...'
    assert target == str(tmp_path / 'elsewhere' / 'big.dat')
    assert os.readlink(out / 'up-link').replace('\\', '/') == '../elsewhere'
    assert '2 symbolic link(s) pointing outside the folder were made again' in proc.stdout + proc.stderr

    # Still never in a place outside the folder, or inside another link.
    private = sorted((store / 'private' / 'snapshots').glob('*.json'))[-1]
    data = json.loads(private.read_text())
    data['symlinks'] = {'../escaped': '/etc', 'up': '.', 'up/x': '/etc'}
    private.write_text(json.dumps(data))
    out = tmp_path / 'out2' / 'world'
    proc = cli('--store', str(store), 'restore', '0', str(out), '--outside-links', 'on')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not os.path.lexists(tmp_path / 'out2' / 'escaped') and not os.path.lexists(out / 'x')


@pytest.mark.skipif(os.name != 'nt', reason='junctions are a Windows feature')
def test_a_windows_junction_is_kept_as_a_link_and_never_followed(tmp_path):
    import subprocess
    world = tmp_path / 'world'
    write_world(world, VERSION, 'a')
    outside = tmp_path / 'elsewhere'
    outside.mkdir()
    (outside / 'big.dat').write_bytes(b'x' * 1000)
    # mklink /J needs no special rights, unlike symbolic links.
    subprocess.run(['cmd', '/c', 'mklink', '/J', str(world / 'linked'), str(outside)], check=True, capture_output=True)
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert '1 symbolic link(s) kept as links' in proc.stdout + proc.stderr
    assert 'big.dat' not in json.dumps(json.loads(sorted((store / 'snapshots').glob('*.json'))[-1].read_text()))
    assert os.path.samefile(_private_snapshot(store)['symlinks']['linked'], outside)
    assert cli('--store', str(store), 'validate', '0', str(world)).returncode == 0
    # Its target, as where it leads, is a full path: a link pointing outside.
    out = tmp_path / 'out' / 'world'
    proc = cli('--store', str(store), 'restore', '0', str(out), '--outside-links', 'ignore')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not os.path.lexists(out / 'linked')
    assert (outside / 'big.dat').read_bytes() == b'x' * 1000


def test_an_unknown_outside_links_mode_is_a_usage_error(tmp_path, linked_world):
    store = tmp_path / 'store'
    assert cli('--store', str(store), 'backup', str(linked_world), '--no-environment').returncode == 0
    proc = cli('--store', str(store), 'restore', '0', str(tmp_path / 'out'), '--outside-links', 'yes')
    assert proc.returncode != 0 and 'not off, ignore or on' in proc.stderr


def test_the_mods_hear_of_a_link_when_it_first_appears(tmp_path, linked_world):
    """mod-backup prints "Warning: world: " lines, which the mods show to operators in chat."""
    store = tmp_path / 'store'

    def backup():
        proc = cli('mod-backup', '--world-path', str(linked_world), '--store-path', str(store))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        return [line for line in (proc.stdout + proc.stderr).splitlines() if line.startswith('Warning: world: ')]

    first = backup()
    assert len(first) == 1 and '4 new symbolic link(s)' in first[0] and 'up-link -> ' + UP in first[0]
    assert 'add a rule such as ">/absolute-link.dat" to world-backup.txt' in first[0]
    assert backup() == []  # the same links: in the log, not in chat again
    os.remove(linked_world / 'up-link')
    os.symlink('../somewhere-else', linked_world / 'up-link')
    changed = backup()
    assert len(changed) == 1 and '1 new symbolic link(s)' in changed[0] and 'somewhere-else' in changed[0]


def test_a_worlds_own_rules_never_go_through_links(tmp_path, linked_world):
    """A world from someone else brings its own rule files: a ">" rule there is ignored, with a
    warning, so its links stay links and what they lead to is not read."""
    (linked_world / 'dragonbackup' / 'rules').mkdir(parents=True)
    (linked_world / 'dragonbackup' / 'rules' / 'backup.txt').write_text('>up-link\n')
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(linked_world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not any(f.startswith('up-link/') for f in payload(store, 0)['other_files'])
    assert 'up-link' in _private_snapshot(store)['symlinks']
    assert '1 ">" rule(s) in the folder\'s own rule file were ignored' in proc.stdout + proc.stderr


def test_links_a_rule_names_are_backed_up_through_and_restored_as_folders(tmp_path, linked_world):
    """">" rules in a shared rule file: what the link leads to is backed up in its place; a
    loop stays a link."""
    os.symlink('.', linked_world / 'loop', target_is_directory=True)
    shared = tmp_path / 'world-backup.txt'
    shared.write_text('>up-link\n>absolute-link.dat\n>loop\n')
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(linked_world), '--no-environment', '--policy-file', str(shared))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    files = set(payload(store, 0)['other_files'])
    assert {'up-link/big.dat', 'absolute-link.dat'} <= files, proc.stdout + proc.stderr
    assert '1 symbolic link(s) a rule says to back up through were kept as links: loop: leads to a folder holding it' \
        in proc.stdout + proc.stderr
    assert set(_private_snapshot(store)['symlinks']) == {'data-link', 'data/notes-link.txt', 'loop'}
    assert cli('--store', str(store), 'validate', '0', str(linked_world)).returncode == 0

    # No link left pointing outside: restored without --outside-links, as folders and files.
    out = tmp_path / 'out' / 'world'
    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not os.path.islink(out / 'up-link') and (out / 'up-link' / 'big.dat').read_bytes() == b'x' * 1000
    assert not os.path.islink(out / 'absolute-link.dat') and (out / 'absolute-link.dat').read_bytes() == b'x' * 1000
    assert os.readlink(out / 'loop') == '.'
    assert (tmp_path / 'elsewhere' / 'big.dat').read_bytes() == b'x' * 1000


def _tree(root):
    return {p.relative_to(root).as_posix(): p.read_bytes() for p in root.rglob('*') if p.is_file()}


def _copy_with(link, source, dest):
    """A copy as Prism Launcher makes one: real folders, each file a link to the original's."""
    for p in sorted(source.rglob('*')):
        target = dest / p.relative_to(source)
        target.parent.mkdir(parents=True, exist_ok=True)
        if p.is_dir():
            target.mkdir(exist_ok=True)
        else:
            link(p, target)


def test_a_world_of_linked_files_is_backed_up_through_a_rule(tmp_path):
    """An instance a launcher copied with symbolic links, its worlds too: every file is a link,
    so a backup holds none of them, says so and names the rule that takes them all."""
    if not _can_link(tmp_path):
        pytest.skip('this system makes no symbolic links (Windows without developer mode)')
    original = tmp_path / 'original'
    write_world(original, VERSION, 'a')
    (original / 'data').mkdir(exist_ok=True)
    (original / 'data' / 'x.dat').write_bytes(b'x')
    before = _tree(original)
    world = tmp_path / 'copy' / 'world'
    _copy_with(os.symlink, original, world)
    proc = cli('mod-backup', '--world-path', str(world), '--store-path', str(tmp_path / 'links'))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not payload(tmp_path / 'links', 0)['regions']
    assert 'add a rule such as ">*" to world-backup.txt' in proc.stdout + proc.stderr

    rules = tmp_path / 'world-backup.txt'
    rules.write_text('>*\n')
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment', '--policy-file', str(rules))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    out = tmp_path / 'out' / 'world'
    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert _tree(out) == before == _tree(original)
    assert not any(p.is_symlink() for p in out.rglob('*'))


def test_a_restore_into_hard_linked_files_leaves_the_original_alone(tmp_path):
    """An instance a launcher copied with hard links: both have the same files. A chunk restore
    writes new ones, so the other instance's world stays as it was."""
    original = tmp_path / 'original'
    write_world(original, VERSION, 'a')
    world = tmp_path / 'copy' / 'world'
    _copy_with(os.link, original, world)
    store = tmp_path / 'store'
    assert cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    write_world(tmp_path / 'later', VERSION, 'b')
    region = world / 'region' / 'r.0.0.mca'
    region.write_bytes((tmp_path / 'later' / 'region' / 'r.0.0.mca').read_bytes())  # in place, as the game writes
    before = _tree(original)
    proc = cli('--store', str(store), 'restore-chunks', '0', str(world), '--from', '0,0', '--to', '3,0')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert region.read_bytes() != before['region/r.0.0.mca']
    assert _tree(original) == before


@pytest.mark.parametrize('command', ['mod-backup', 'mod-backup-environment'])
def test_a_game_folder_that_is_a_link_is_backed_up(tmp_path, command):
    """An instance whose whole game folder is a link to another's: the folder asked for is backed
    up, not the link."""
    if not _can_link(tmp_path):
        pytest.skip('this system makes no symbolic links (Windows without developer mode)')
    game = tmp_path / 'original' / '.minecraft'
    (game / 'mods').mkdir(parents=True)
    (game / 'mods' / 'a.jar').write_bytes(b'jar')
    (game / 'options.txt').write_text('fov:70')
    write_world(game / 'saves' / 'w', VERSION, 'a')
    linked = tmp_path / 'copy' / '.minecraft'
    linked.parent.mkdir()
    os.symlink(game, linked, target_is_directory=True)
    environment = linked / 'dragon_backups' / '_environments' / 'g'
    args = ['--environment-path', str(linked), '--environment-name', 'g']
    if command == 'mod-backup':
        args += ['--world-path', str(linked / 'saves' / 'w'), '--store-path', str(linked / 'dragon_backups' / 'w')]
    else:
        args += ['--store-path', str(environment)]
    for n in range(2):
        proc = cli(command, *args)
        assert proc.returncode == 0, proc.stdout + proc.stderr
        assert set(payload(environment, n)['other_files']) == {'mods/a.jar', 'options.txt'}, proc.stdout + proc.stderr
