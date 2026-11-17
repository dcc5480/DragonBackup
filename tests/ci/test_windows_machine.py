"""Windows behavior the hosted runners cannot show, since they run as an administrator with
every right: symbolic links where the user may not make them (no developer mode),
junctions that ">" rules back up through or that point inside the folder, alternate data
streams, paths over 260 characters, and (as an administrator only) drives mounted in a
folder and FAT32 drives. Skipped elsewhere; tools/long_run.py's windows step runs them on a
real machine."""
import ctypes
import json
import os
import subprocess

import pytest

from conftest import cli, payload
from test_chunk_restore import VERSION
from test_end_to_end import write_world
from test_symlinks import _can_link, _private_snapshot

pytestmark = pytest.mark.skipif(os.name != 'nt', reason='Windows only')


def _junction(link, target):
    # mklink /J needs no special rights, unlike symbolic links.
    subprocess.run(['cmd', '/c', 'mklink', '/J', str(link), str(target)], check=True, capture_output=True)


def _world(tmp_path):
    world = tmp_path / 'world'
    write_world(world, VERSION, 'a')
    (world / 'data').mkdir(exist_ok=True)
    (world / 'data' / 'notes.txt').write_text('kept')
    return world


def test_links_this_user_cannot_make_are_named_and_the_rest_restored(tmp_path):
    """A store with links (from another system, or made with developer mode on) restored
    where links cannot be made: the files come back and each link is named."""
    world = _world(tmp_path)
    store = tmp_path / 'store'
    assert cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    private = sorted((store / 'private' / 'snapshots').glob('*.json'))[-1]
    data = json.loads(private.read_text())
    data['symlinks'] = {'data-link': 'data', 'data/notes-link.txt': 'notes.txt'}
    private.write_text(json.dumps(data))

    out = tmp_path / 'out' / 'world'
    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (out / 'data' / 'notes.txt').read_text() == 'kept'
    if _can_link(tmp_path):
        assert os.path.islink(out / 'data-link') and os.path.islink(out / 'data' / 'notes-link.txt')
    else:
        text = proc.stdout + proc.stderr
        assert '2 symbolic link(s) could not be made again' in text, text
        assert 'data-link' in text and 'data/notes-link.txt' in text, text


def test_a_file_link_pointing_at_a_folder_is_kept_and_restored_as_a_folder_link(tmp_path):
    """os.symlink makes a file link unless told the target is a folder; Windows cannot open
    a folder through such a link. The backup keeps it as a link, and the restore makes it
    again as the kind of link its target needs (Java picks it), so it opens."""
    if not _can_link(tmp_path):
        pytest.skip('this user makes no symbolic links (no developer mode)')
    world = _world(tmp_path)
    os.symlink('data', world / 'data-file-link')  # a file link to a folder
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'data-file-link' not in payload(store, 0)['other_files']
    out = tmp_path / 'out' / 'world'
    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert os.path.islink(out / 'data-file-link')
    assert (out / 'data-file-link' / 'notes.txt').read_text() == 'kept'


def test_a_junction_a_rule_names_is_backed_up_through_and_restored_as_a_folder(tmp_path):
    world = _world(tmp_path)
    outside = tmp_path / 'elsewhere'
    outside.mkdir()
    (outside / 'big.dat').write_bytes(b'x' * 1000)
    _junction(world / 'linked', outside)
    shared = tmp_path / 'world-backup.txt'
    shared.write_text('>linked\n')
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment', '--policy-file', str(shared))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert 'linked/big.dat' in payload(store, 0)['other_files'], proc.stdout + proc.stderr
    assert cli('--store', str(store), 'validate', '0', str(world)).returncode == 0

    out = tmp_path / 'out' / 'world'
    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not os.path.islink(out / 'linked') and (out / 'linked' / 'big.dat').read_bytes() == b'x' * 1000
    assert (outside / 'big.dat').read_bytes() == b'x' * 1000


def test_a_junction_inside_the_folder_counts_as_pointing_outside(tmp_path):
    """A junction's target is a full path: one to a folder in the world leads, after a
    restore elsewhere, back to the original world, so it is refused unless the restore is
    told to leave such links out or make them."""
    world = _world(tmp_path)
    _junction(world / 'data-junction', world / 'data')
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert '1 symbolic link(s) kept as links' in proc.stdout + proc.stderr
    assert set(_private_snapshot(store)['symlinks']) == {'data-junction'}

    out = tmp_path / 'out' / 'world'
    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode != 0 and 'Nothing was restored' in proc.stderr, proc.stdout + proc.stderr
    proc = cli('--store', str(store), 'restore', '0', str(out), '--outside-links', 'ignore')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not os.path.lexists(out / 'data-junction')
    assert (out / 'data' / 'notes.txt').read_text() == 'kept'


def test_alternate_data_streams_are_not_backed_up(tmp_path):
    """Zone.Identifier, which browsers add to downloaded files, stays behind; the file
    itself is backed up and restored exactly."""
    world = _world(tmp_path)
    jar = world / 'data' / 'downloaded.jar'
    jar.write_bytes(b'PK\x03\x04 jar')
    with open(str(jar) + ':Zone.Identifier', 'w') as f:
        f.write('[ZoneTransfer]\nZoneId=3\n')
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert cli('--store', str(store), 'validate', '0', str(world)).returncode == 0
    out = tmp_path / 'out' / 'world'
    assert cli('--store', str(store), 'restore', '0', str(out)).returncode == 0
    assert (out / 'data' / 'downloaded.jar').read_bytes() == b'PK\x03\x04 jar'
    assert not os.path.exists(str(out / 'data' / 'downloaded.jar') + ':Zone.Identifier')


def _long_paths_on():
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r'SYSTEM\CurrentControlSet\Control\FileSystem') as key:
            return winreg.QueryValueEx(key, 'LongPathsEnabled')[0] == 1
    except (ImportError, OSError):
        return False


def _extended(path):
    """A path Windows takes past 260 characters whether or not long paths are on."""
    return '\\\\?\\' + str(path.resolve())


@pytest.mark.parametrize('long_paths', [_long_paths_on()], ids=lambda on: 'long-paths-on' if on else 'long-paths-off')
def test_paths_over_260_characters(tmp_path, long_paths):
    """Java reaches such paths itself, so backups and restores need no Windows setting: run
    once with long paths on and once off (the test's name says which; turning them off and on
    takes an administrator, see docs/testing.md)."""
    world = _world(tmp_path)
    deep = world / 'data' / '/'.join(['a-folder-name-of-forty-characters-123456'] * 8)
    os.makedirs(_extended(deep))
    with open(_extended(deep / 'deep.txt'), 'w') as f:
        f.write('deep')
    assert len(str(deep / 'deep.txt')) > 300
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert cli('--store', str(store), 'validate', '0', str(world)).returncode == 0
    out = tmp_path / 'out' / 'world'
    proc = cli('--store', str(store), 'restore', '0', str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    with open(_extended(out / deep.relative_to(world) / 'deep.txt')) as f:
        assert f.read() == 'deep'
    assert cli('--store', str(store), 'validate', '0', str(out)).returncode == 0


def _administrator():
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except Exception:
        return False


@pytest.mark.skipif(os.name != 'nt' or not _administrator(), reason='mounting a drive in a folder needs an administrator')
def test_a_drive_mounted_in_the_folder_is_kept_as_a_link(tmp_path):
    """A volume mount point is the same kind of reparse point as a junction: it must not be
    walked into (the drive's data is not the world's)."""
    world = _world(tmp_path)
    mount = world / 'mounted'
    mount.mkdir()
    disk = tmp_path / 'small.vhdx'
    script = tmp_path / 'diskpart.txt'
    script.write_text(f'create vdisk file="{disk}" maximum=64 type=expandable\nselect vdisk file="{disk}"\n'
                      f'attach vdisk\ncreate partition primary\nformat fs=ntfs quick\nassign mount="{mount}"\n')
    subprocess.run(['diskpart', '/s', str(script)], check=True, capture_output=True)
    try:
        (mount / 'on-the-drive.dat').write_bytes(b'd' * 1000)
        store = tmp_path / 'store'
        proc = cli('--store', str(store), 'backup', str(world), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        files = payload(store, 0)['other_files']
        assert not any(f.startswith('mounted/') for f in files), proc.stdout + proc.stderr
        assert '1 symbolic link(s) kept as links' in proc.stdout + proc.stderr
    finally:
        script.write_text(f'select vdisk file="{disk}"\ndetach vdisk\n')
        subprocess.run(['diskpart', '/s', str(script)], capture_output=True)


@pytest.mark.skipif(os.name != 'nt' or not _administrator(), reason='making a FAT32 or exFAT drive needs an administrator')
@pytest.mark.parametrize('fs', ['fat32', 'exfat'])
def test_a_fat32_drive_names_the_links_and_files_it_cannot_hold(tmp_path, fs):
    """Restores onto a FAT32 drive (a USB stick, as Windows formats them) or an exFAT one (larger
    sticks and SD cards), which hold no links: the links are named and the rest restored. FAT32
    holds no file over 4 GB either: such a file fails the restore by name, with what FAT32
    cannot do (Windows' own words for it may differ from macOS's, which tools/filesystems.py
    checks). Writes about 8 GB in the temporary folder for FAT32."""
    mount = tmp_path / fs
    mount.mkdir()
    disk = tmp_path / f'{fs}.vhdx'
    script = tmp_path / 'diskpart.txt'
    script.write_text(f'create vdisk file="{disk}" maximum=4400 type=expandable\nselect vdisk file="{disk}"\n'
                      f'attach vdisk\ncreate partition primary\nformat fs={fs} quick\nassign mount="{mount}"\n')
    subprocess.run(['diskpart', '/s', str(script)], check=True, capture_output=True)
    try:
        world = _world(tmp_path)
        store = tmp_path / 'store'
        assert cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
        private = sorted((store / 'private' / 'snapshots').glob('*.json'))[-1]
        data = json.loads(private.read_text())
        data['symlinks'] = {'data-link': 'data'}
        private.write_text(json.dumps(data))
        proc = cli('--store', str(store), 'restore', '0', str(mount / 'world'), '--keep-free', '0')
        text = proc.stdout + proc.stderr
        assert proc.returncode == 0, text
        assert (mount / 'world' / 'data' / 'notes.txt').read_text() == 'kept'
        assert '1 symbolic link(s) could not be made again' in text and 'data-link' in text, text
        if fs != 'fat32':
            return

        big = tmp_path / 'big'
        write_world(big, VERSION, 'a')
        with open(big / 'huge.dat', 'wb') as f:
            f.truncate((4 << 30) + (64 << 20))  # 4.06 GiB of zeros
        bigstore = tmp_path / 'bigstore'
        proc = cli('--store', str(bigstore), 'backup', str(big), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
        (big / 'huge.dat').unlink()
        proc = cli('--store', str(bigstore), 'restore', '0', str(mount / 'big'), '--keep-free', '0')
        text = proc.stdout + proc.stderr
        assert proc.returncode != 0 and 'huge.dat' in text, text
        assert 'FAT32 drives hold files up to 4 GB' in text, text
    finally:
        script.write_text(f'select vdisk file="{disk}"\ndetach vdisk\n')
        subprocess.run(['diskpart', '/s', str(script)], capture_output=True)
