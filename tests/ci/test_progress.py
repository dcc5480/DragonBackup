"""The progress file the mods read (--progress-file): each phase's files and work (lengths plus
a cost per file) done and in total. Every phase ends with its work done equal to its
total, so the mods' estimate reaches the end, and a restore's totals include the store's
private section, which the restore writes too."""
import json

from conftest import cli

ITEM_COST = 64 * 1024


def write(root, files):
    for name, data in files.items():
        (root / name).parent.mkdir(parents=True, exist_ok=True)
        (root / name).write_bytes(data)


def progress(path):
    return json.loads(path.read_text())


def assert_complete(state, phase, files, length):
    assert state[f'{phase}_non_region_completed'] == state[f'{phase}_non_region_total'] == files, state
    assert state[f'{phase}_work_completed'] == state[f'{phase}_work_total'] == length + ITEM_COST * files, state


WORLD = {'level.dat': b'level' * 100, 'data/map_0.dat': b'm' * 5000, 'playerdata/p.dat': b'p' * 300}
GAME = {'logs/latest.log': b'line\n' * 4000, 'config/a.cfg': b'a=1\n', 'server.properties': b'motd=x\n'}


def test_a_backup_and_its_check_end_with_all_their_work_done(tmp_path):
    world, game, store, file = tmp_path / 'world', tmp_path / 'game', tmp_path / 'store', tmp_path / 'progress.json'
    write(world, WORLD)
    write(game, GAME)
    proc = cli('mod-backup', '--world-path', str(world), '--store-path', str(store), '--game-folder-path', str(game),
               '--game-folder-name', 'game', '--validate', '--progress-file', str(file))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    state = progress(file)
    # The world's and the game folder's apart (their speeds differ). Private files (player
    # data, logs) count too: the backup reads them into the private section.
    for phase, written in (('', WORLD), ('environment_', GAME)):
        assert_complete(state, phase + 'backup', len(written), sum(map(len, written.values())))
        assert_complete(state, phase + 'validation', len(written), sum(map(len, written.values())))
    assert state['restore_work_total'] == -1


def test_a_restore_counts_its_private_section(tmp_path):
    world, store = tmp_path / 'world', tmp_path / 'store'
    write(world, WORLD)
    assert cli('--store', str(store), 'backup', str(world), '--no-game-folder').returncode == 0
    assert (store / 'private' / 'store').is_dir()
    counts = json.loads(cli('--store', str(store), 'snapshot-counts', '0', '--json').stdout)
    length = sum(map(len, WORLD.values()))
    assert counts['other_file_count'] == len(WORLD)
    assert counts['total_bytes'] == length
    assert counts['work'] == length + ITEM_COST * len(WORLD)
    file = tmp_path / 'progress.json'
    proc = cli('--store', str(store), 'restore', '0', str(tmp_path / 'out'), '--progress-file', str(file))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert_complete(progress(file), 'restore', len(WORLD), length)


def test_restore_totals_already_in_the_file_are_kept(tmp_path):
    """The mod writes the restore's totals before its pre-restore backup runs."""
    world, store, file = tmp_path / 'world', tmp_path / 'store', tmp_path / 'progress.json'
    write(world, WORLD)
    assert cli('--store', str(store), 'backup', str(world), '--no-game-folder').returncode == 0
    file.write_text(json.dumps({'restore_region_total': 0, 'restore_non_region_total': 10,
                                'restore_work_total': 10 ** 9, 'backup_work_total': 5, 'backup_work_completed': 5}))
    assert cli('--store', str(store), 'restore', '0', str(tmp_path / 'out'), '--progress-file', str(file)).returncode == 0
    state = progress(file)
    assert state['restore_work_total'] == 10 ** 9
    assert state['restore_work_completed'] == sum(map(len, WORLD.values())) + ITEM_COST * len(WORLD)
    assert state['backup_work_completed'] == 5


def test_no_progress_line_when_the_output_is_not_a_terminal(tmp_path):
    world, store = tmp_path / 'world', tmp_path / 'store'
    write(world, WORLD)
    proc = cli('--store', str(store), 'backup', str(world), '--no-game-folder')
    assert proc.returncode == 0
    assert '\r' not in proc.stderr and 'Backing up' not in proc.stderr
