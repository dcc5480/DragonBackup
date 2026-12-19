"""Store format 10: paths the rules mark private ("?pattern", --private) are backed up in the
store's private section, <store>/private/store, a store of its own under the same snapshot
numbers. The game folder's logs/ and crash-reports/ are private by default. Restores,
verify, delete, find, remove and rewrite cover both; a copy of the store without private/
restores everything else and says so."""
import json
import shutil

from conftest import cli, unhold

NAME = 'Alexandria'


def write(root, files):
    for name, text in files.items():
        (root / name).parent.mkdir(parents=True, exist_ok=True)
        (root / name).write_text(text)


def tree(root):
    return {p.relative_to(root).as_posix(): p.read_text() for p in sorted(root.rglob('*')) if p.is_file()}


def backed_up(tmp_path, steps=2, rules=None):
    """A world and its game folder, backed up after each step: logs grow, a config changes."""
    world, game = tmp_path / 'world', tmp_path / 'game'
    write(world, {'level.dat': 'level', 'data/names.txt': f'owner {NAME}\n'})
    stores = tmp_path / 'dragon_backups'
    copies = []
    for step in range(steps):
        lines = ''.join(f'[12:00:0{i}] {NAME}[/10.0.0.{i}:5000] logged in\n' + f'[12:00:0{i}] tick {i}\n' * 200
                        for i in range(step + 1))
        write(game, {'logs/latest.log': lines, 'crash-reports/crash-1.txt': f'crash {step}\n',
                     'config/mod.cfg': f'step={step}\n', 'mods/m/logs/debug.log': f'debug {step}\n',
                     'keep/a.txt': 'a', 'keep/x.txt': 'x'})
        args = ['--store', str(stores / 'world'), 'backup', str(world), '--environment', str(game), '--environment-name', 'game']
        if rules:
            args += ['--environment-policy-file', str(rules)]
        proc = cli(*args)
        assert proc.returncode == 0, proc.stdout + proc.stderr
        copies.append(tmp_path / f'game-{step}')
        shutil.copytree(game, copies[-1])
    return stores / '_environments' / 'game', copies


def restored(store, tmp_path, version, name):
    out = tmp_path / name
    proc = cli('--store', str(store), 'restore', str(version), str(out), '--confirm')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return out, proc


def test_logs_and_crash_reports_go_to_the_private_section(tmp_path):
    env, copies = backed_up(tmp_path)
    assert (env / 'private' / 'store' / 'store.db').is_file()
    found = json.loads(cli('--store', str(env), 'find', NAME, '--json').stdout)['matches']
    assert found and all(m.get('private') for m in found), found
    assert {m['path'] for m in found} == {'logs/latest.log'}
    # Nothing private in what the store holds outside private/.
    shared = b''.join(p.read_bytes() for p in env.rglob('*') if p.is_file() and 'private' not in p.relative_to(env).parts)
    assert NAME.encode() not in shared and b'10.0.0.' not in shared
    for index in (0, 1):
        out, _ = restored(env, tmp_path, index, f'out-{index}')
        assert tree(out) == tree(copies[index])
    assert cli('--store', str(env), 'verify', 'all', '--deep').returncode == 0


def test_the_private_section_takes_the_snapshot_numbers_and_diffs_its_own_versions(tmp_path):
    import sqlite3
    env, _ = backed_up(tmp_path, steps=3)
    private = env / 'private' / 'store'
    assert sorted(int(p.stem.rsplit('_', 1)[1]) for p in (private / 'snapshots').glob('*_*.json')) == [0, 1, 2]
    conn = sqlite3.connect(private / 'store.db')
    rows = conn.execute("SELECT version, is_diff FROM files WHERE path = 'logs/latest.log' ORDER BY version").fetchall()
    conn.close()
    assert rows[0] == (0, 0) and all(d == 1 for _, d in rows[1:]), 'the log only grew: append diffs after the first'


def test_a_copy_without_the_private_section_restores_the_rest(tmp_path):
    env, copies = backed_up(tmp_path)
    copy = tmp_path / 'shared-store'
    shutil.copytree(env, copy, ignore=shutil.ignore_patterns('private'))
    out, proc = restored(copy, tmp_path, 1, 'out')
    assert 'private files were not restored' in proc.stderr
    expected = {k: v for k, v in tree(copies[1]).items() if not k.startswith(('logs/', 'crash-reports/', 'mods/m/logs/'))}
    assert tree(out) == expected
    verify = cli('--store', str(copy), 'verify', 'all')
    assert verify.returncode == 0 and 'private files not checked' in verify.stdout


def test_rule_order_for_private_paths(tmp_path):
    """"?keep/" then "keep/" then "!keep/": private (an ignore rule leaves privacy as it is);
    "!?keep/x.txt": back in the store itself; "?!" is no rule."""
    rules = tmp_path / 'rules.txt'
    rules.write_text('?keep/\nkeep/\n!keep/\n!?keep/x.txt\n?!config/\n')
    env, copies = backed_up(tmp_path, steps=1, rules=rules)
    private_keys = set(tree(restored(env / 'private' / 'store', tmp_path, 0, 'private-only')[0]))
    assert 'keep/a.txt' in private_keys and 'keep/x.txt' not in private_keys
    assert 'config/mod.cfg' not in private_keys
    out, _ = restored(env, tmp_path, 0, 'out')
    assert tree(out) == tree(copies[0])


def test_deleting_a_snapshot_deletes_its_private_section(tmp_path):
    """Also when the delete was cut short right after the snapshot's manifest and private
    file went: deleting it again deletes its private section as a delete that ran through."""
    env, copies = backed_up(tmp_path, steps=3)
    assert cli('--store', str(tmp_path / 'dragon_backups' / 'world'), 'delete', '1').returncode == 0
    whole = tmp_path / 'whole'
    shutil.copytree(env, whole)
    result = json.loads(cli('--store', str(whole), 'delete', '1', '--json').stdout)
    assert result['deleted'] == [1]
    unhold(env, 1)  # a delete lets its snapshots go before their manifests
    for p in [*(env / 'snapshots').glob('*_1.json'), *(env / 'private' / 'snapshots').glob('*_1.json')]:
        p.unlink()
    result = json.loads(cli('--store', str(env), 'delete', '1', '--json').stdout)
    assert result['deleted'] == [] and result['already_deleted'] == [1], result
    private = env / 'private' / 'store'
    assert sorted(int(p.stem.rsplit('_', 1)[1]) for p in (private / 'snapshots').glob('*_*.json')) == [0, 2]
    for part in ('store.db', 'private/store/store.db'):
        assert rows(env / part) == rows(whole / part), part
    assert cli('--store', str(env), 'verify', 'all', '--deep').returncode == 0
    for index in (0, 2):
        out, _ = restored(env, tmp_path, index, f'out-{index}')
        assert tree(out) == tree(copies[index])


def rows(db):
    import sqlite3
    conn = sqlite3.connect(db)
    try:
        return {t: conn.execute(f'SELECT count(*) FROM {t}').fetchone()[0] for t in ('files', 'chunks', 'file_parts')}
    finally:
        conn.close()


def test_remove_and_rewrite_reach_the_private_section(tmp_path):
    env, copies = backed_up(tmp_path)
    write(tmp_path / 'game', {'config/names.cfg': f'admin={NAME}\n'})
    proc = cli('--store', str(tmp_path / 'dragon_backups' / 'world'), 'backup', str(tmp_path / 'world'),
               '--environment', str(tmp_path / 'game'), '--environment-name', 'game')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    result = json.loads(cli('--store', str(env), 'rewrite', NAME, '--random', '--json').stdout)
    assert result['file_versions_rewritten'] >= 3, result
    assert json.loads(cli('--store', str(env), 'find', NAME, '--json').stdout)['matches'] == []
    out, _ = restored(env, tmp_path, 2, 'out')
    new = out.joinpath('config', 'names.cfg').read_text().split('=')[1].strip()
    assert new != NAME and len(new) == len(NAME)
    assert f'{new}[/10.0.0.0:5000]' in out.joinpath('logs', 'latest.log').read_text(), 'the same replacement in both sections'

    result = json.loads(cli('--store', str(env), 'remove', '--path', 'crash-reports/', '--json').stdout)
    assert result['removed'], result
    out, _ = restored(env, tmp_path, 1, 'out-removed')
    assert not (out / 'crash-reports').exists() and (out / 'logs' / 'latest.log').exists()
    assert cli('--store', str(env), 'verify', 'all', '--deep').returncode == 0


UUID = '6a1f53a2-5b0e-4c7e-9a43-2f0d2c1e9b11'


def bytes_tree(root):
    return {p.relative_to(root).as_posix(): p.read_bytes() for p in sorted(root.rglob('*')) if p.is_file()}


def private_keys(store):
    """The paths the private section's latest snapshot lists."""
    import sqlite3
    conn = sqlite3.connect(store / 'private' / 'store' / 'store.db')
    keys = {row[0] for row in conn.execute('SELECT DISTINCT path FROM files')}
    keys |= {row[0] for row in conn.execute('SELECT path FROM regions')}
    conn.close()
    return keys


def test_player_files_and_server_lists_are_private_by_default(tmp_path):
    """Worlds: each player's file, advancements and statistics. Game folders: the JVM's crash
    logs and other logs anywhere, the lists of players, the client's server list and
    screenshots. The rest stays in the store itself."""
    from test_chunk_restore import VERSION
    from test_end_to_end import write_world
    world, game, stores = tmp_path / 'world', tmp_path / 'game', tmp_path / 'dragon_backups'
    write_world(world, VERSION, 'a')
    write(world, {f'playerdata/{UUID}.dat': 'inventory', f'advancements/{UUID}.json': '{}', f'stats/{UUID}.json': '{}',
                  'data/raids.dat': 'raids', 'mods-own.log': 'log'})
    write(game, {'hs_err_pid4242.log': 'PATH=/Users/someone', 'config/mod/debug.log': 'debug', 'usercache.json': f'[{UUID}]',
                 'servers.dat': 'play.example.net', 'screenshots/a.png': 'png', 'options.txt': 'fov:70', 'mods/a.jar': 'jar'})
    proc = cli('--store', str(stores / 'world'), 'backup', str(world), '--environment', str(game), '--environment-name', 'game')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    world_store, env = stores / 'world', stores / '_environments' / 'game'
    assert private_keys(world_store) == {f'playerdata/{UUID}.dat', f'advancements/{UUID}.json', f'stats/{UUID}.json', 'mods-own.log'}
    assert private_keys(env) == {'hs_err_pid4242.log', 'config/mod/debug.log', 'usercache.json', 'servers.dat', 'screenshots/a.png'}
    found = json.loads(cli('--store', str(env), 'find', UUID, '--json').stdout)['matches']
    assert found and all(m.get('private') for m in found)
    for store, source in ((world_store, world), (env, game)):
        out = tmp_path / ('out-' + source.name)
        assert cli('--store', str(store), 'restore', '0', str(out), '--confirm').returncode == 0
        assert bytes_tree(out) == bytes_tree(source)
        copy = tmp_path / ('shared-' + source.name)
        shutil.copytree(store, copy, ignore=shutil.ignore_patterns('private'))
        out = tmp_path / ('shared-out-' + source.name)
        assert cli('--store', str(copy), 'restore', '0', str(out), '--confirm').returncode == 0
        expected = {k: v for k, v in bytes_tree(source).items() if k not in private_keys(store)}
        assert bytes_tree(out) == expected


def test_a_rule_can_take_back_a_path_inside_a_left_out_folder(tmp_path):
    """"?" un-ignores as "!" does, also after the folder holding the path is left out: the
    scan then looks inside left-out folders. The mods' rule files repeat the defaults, which
    changes nothing. A folder whose name says not to send it is still never looked inside."""
    world = tmp_path / 'world'
    write(world, {'level.dat': 'level', 'cache/keep.txt': 'keep', 'cache/big.bin': 'big',
                  'accounts_DO_NOT_SEND/token.txt': 'secret'})
    rules = tmp_path / 'rules.txt'
    rules.write_text('\n'.join(['?*.log', '?/playerdata/', 'cache/', '?cache/keep.txt', '!accounts_DO_NOT_SEND/token.txt']) + '\n')
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment', '--policy-file', str(rules))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert private_keys(store) == {'cache/keep.txt'}
    out = tmp_path / 'out'
    assert cli('--store', str(store), 'restore', '0', str(out)).returncode == 0
    assert tree(out) == {'level.dat': 'level', 'cache/keep.txt': 'keep'}


def _dim1(world):
    """The world's overworld region files again as the End's (DIM1/region)."""
    (world / 'DIM1' / 'region').mkdir(parents=True)
    for name in ('r.0.0.mca', 'r.1.0.mca'):
        shutil.copy2(world / 'region' / name, world / 'DIM1' / 'region' / name)


def test_chunk_range_backups_and_chunk_restores_of_a_private_dimension(tmp_path):
    """A chunk range backup of a private dimension takes a chunk range backup in the private
    section too; one elsewhere names the previous private section. restore-chunks finds a private
    dimension, and refuses one when the store was copied without its private section."""
    from compare_worlds import _chunks
    from test_chunk_range_backup import in_range, listing
    from test_chunk_restore import VERSION
    from test_end_to_end import write_world
    from storeinfo import metadata
    store, world, old = tmp_path / 'store', tmp_path / 'world', tmp_path / 'old'
    for path, side in ((world, 'a'), (old, 'a')):
        write_world(path, side=side, version=VERSION)
        _dim1(path)
        write(path, {'dragonbackup/rules/backup.txt': '?DIM1/\n'})
    reference = tmp_path / 'reference'
    shutil.copytree(world, reference)
    assert cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    assert {'DIM1/region/r.0.0.mca', 'DIM1/region/r.1.0.mca'} <= private_keys(store)
    shutil.rmtree(world)
    write_world(world, VERSION, 'b')
    _dim1(world)
    write(world, {'dragonbackup/rules/backup.txt': '?DIM1/\n'})

    proc = cli('--store', str(store), 'backup', str(world), '--from', '30,0', '--to', '35,1', '--dimension', 'the_end')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert listing(store)[1]['chunk_range']['region_dir'] == 'DIM1/region'
    assert metadata(store, 1)['private_snapshot'] == 1
    proc = cli('--store', str(store), 'backup', str(world), '--from', '0,0', '--to', '1,1')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert metadata(store, 2)['private_snapshot'] == 1, 'the range touched no private region file'
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0

    out = tmp_path / 'out'
    assert cli('--store', str(store), 'restore', '2', str(out)).returncode == 0
    for name in ('r.0.0.mca', 'r.1.0.mca'):
        restored, new, a = (_chunks(w / 'DIM1' / 'region' / name) for w in (out, world, reference))
        for coord in set(restored) | set(new) | set(a):
            assert restored.get(coord) == (new if in_range(coord, name) else a).get(coord), (name, coord)
    assert (out / 'level.dat').read_bytes() == (reference / 'level.dat').read_bytes()

    proc = cli('--store', str(store), 'restore-chunks', '1', str(old), '--from', '30,0', '--to', '35,1', '--dimension', 'the_end')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    for name in ('r.0.0.mca', 'r.1.0.mca'):
        assert _chunks(old / 'DIM1' / 'region' / name) == _chunks(out / 'DIM1' / 'region' / name)

    # Deleting snapshot 1 keeps its private section, which snapshot 2 names.
    assert json.loads(cli('--store', str(store), 'delete', '1', '--json').stdout)['deleted'] == [1]
    assert cli('--store', str(store), 'verify', 'all', '--deep').returncode == 0
    again = tmp_path / 'again'
    assert cli('--store', str(store), 'restore', '2', str(again)).returncode == 0
    assert bytes_tree(again) == bytes_tree(out)

    copy = tmp_path / 'shared'
    shutil.copytree(store, copy, ignore=shutil.ignore_patterns('private'))
    proc = cli('--store', str(copy), 'restore-chunks', '2', str(old), '--from', '30,0', '--to', '35,1', '--dimension', 'DIM1/region')
    assert proc.returncode != 0 and 'private section' in proc.stdout + proc.stderr


def test_imports_back_up_private_files_in_the_private_section(tmp_path):
    from test_chunk_restore import VERSION
    from test_end_to_end import write_world
    copies = []
    for i, side in enumerate('ab'):
        world = tmp_path / f'daily.{i}' / 'world'
        write_world(world, VERSION, side)
        write(world, {f'playerdata/{UUID}.dat': f'inventory {i}', 'secret/notes.txt': f'notes {i}'})
        copies.append(world)
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'import', *map(str, copies), '--sort', 'given', '--private', 'secret/', '--restore-check')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert private_keys(store) == {f'playerdata/{UUID}.dat', 'secret/notes.txt'}
    for version, source in enumerate(copies):
        out = tmp_path / f'out-{version}'
        assert cli('--store', str(store), 'restore', str(version), str(out)).returncode == 0
        assert bytes_tree(out) == bytes_tree(source)


def test_several_world_folders_use_each_folders_private_rules(tmp_path):
    server, store = tmp_path / 'server', tmp_path / 'store'
    write(server, {'world/level.dat': 'level', f'world/playerdata/{UUID}.dat': 'p', 'world/data/a.dat': 'a',
                   'world_nether/level.dat': 'nether', 'world_nether/notes.txt': 'n',
                   'world_nether/dragonbackup/rules/backup.txt': '?notes.txt\n'})
    proc = cli('mod-backup', '--world-path', str(server / 'world'), '--additional-world-path', str(server / 'world_nether'),
               '--store-path', str(store))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert private_keys(store) == {f'world/playerdata/{UUID}.dat', 'world_nether/notes.txt'}
    out = tmp_path / 'out'
    assert cli('--store', str(store), 'restore', '0', str(out)).returncode == 0
    assert tree(out) == tree(server)
    # Each folder's rules are recorded under its name, and apply-private-rules uses them so:
    # moving world_nether's notes.txt out and back by them changes nothing.
    recorded = json.loads(next((store / 'private' / 'snapshots').glob('*_0.json')).read_text())['policy_rules']
    assert sorted(recorded) == ['world', 'world_nether'] and '?notes.txt' in recorded['world_nether']
    assert '?notes.txt' not in recorded['world']
    assert cli('--store', str(store), 'move-main', '--path', 'world_nether/notes.txt').returncode == 0
    assert 'world_nether/notes.txt' not in private_keys(store)
    result = json.loads(cli('--store', str(store), 'apply-private-rules', '--last-backup-rules', '--json').stdout)
    assert result['to_private']['moved'] == {'0': ['world_nether/notes.txt']} and result['to_main']['moved'] == {}
    again = tmp_path / 'again'
    assert cli('--store', str(store), 'restore', '0', str(again)).returncode == 0
    assert tree(again) == tree(server)


def test_a_private_section_belongs_to_its_store(tmp_path):
    """Both sections carry the store's identity. A store made again beside an old private/
    folder (or a private section from another store) is refused before anything is written,
    so its snapshots never number over the old private ones; a private section from before
    identities takes its store's."""
    import sqlite3

    def store_id(db):
        conn = sqlite3.connect(db)  # closed again: Windows cannot delete a file held open
        try:
            return conn.execute("SELECT value FROM store_meta WHERE key = 'store_id'").fetchone()
        finally:
            conn.close()

    env, copies = backed_up(tmp_path, steps=2)
    ids = [store_id(db) for db in (env / 'store.db', env / 'private' / 'store' / 'store.db')]
    assert ids[0] and ids[0] == ids[1]
    old_private = tmp_path / 'old-private'
    shutil.copytree(env / 'private' / 'store', old_private)

    # Made again beside the old private section: refused, and the old section is untouched.
    fresh = tmp_path / 'fresh'
    shutil.copytree(env, fresh)
    for name in ('store.db', 'store.db-wal', 'store.db-shm'):
        (fresh / name).unlink(missing_ok=True)
    shutil.rmtree(fresh / 'snapshots')
    before = bytes_tree(fresh / 'private' / 'store')
    proc = cli('--store', str(fresh), 'backup', str(tmp_path / 'game'), '--no-environment')
    assert proc.returncode != 0 and 'belongs to another store' in proc.stdout + proc.stderr
    assert not list((fresh / 'snapshots').glob('*.json'))
    after = bytes_tree(fresh / 'private' / 'store')
    assert {k: v for k, v in after.items() if not k.startswith('store.db')} == \
        {k: v for k, v in before.items() if not k.startswith('store.db')}

    # The other way round: this store with another store's private section.
    other, _ = backed_up(tmp_path / 'other', steps=1)
    shutil.rmtree(env / 'private' / 'store')
    shutil.copytree(other / 'private' / 'store', env / 'private' / 'store')
    for args in (('restore', '1', str(tmp_path / 'out'), '--confirm'), ('verify', 'all', '--deep'), ('find', NAME)):
        proc = cli('--store', str(env), *args)
        assert proc.returncode != 0 and 'belongs to another store' in proc.stdout + proc.stderr, args

    # A private section from before identities takes its store's.
    shutil.rmtree(env / 'private' / 'store')
    shutil.copytree(old_private, env / 'private' / 'store')
    conn = sqlite3.connect(env / 'private' / 'store' / 'store.db')
    conn.execute("DELETE FROM store_meta WHERE key = 'store_id'")
    conn.commit()
    conn.close()
    for index in (0, 1):
        out, _ = restored(env, tmp_path, index, f'adopted-{index}')
        assert tree(out) == tree(copies[index])
    proc = cli('--store', str(env), 'move-private', '--path', 'keep/a.txt')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert store_id(env / 'private' / 'store' / 'store.db') == ids[0]


def test_reading_a_store_leaves_no_database_log_files(tmp_path):
    """Verify, find and restore open the private section only to read it, and no writer keeps it
    open meanwhile: closing must still remove SQLite's store.db-wal and store.db-shm, as a
    copy of the store would otherwise carry them (empty, but looking like unsaved changes)."""
    env, copies = backed_up(tmp_path)
    for args in (['verify', 'all'], ['find', NAME], ['list']):
        proc = cli('--store', str(env), *args)
        assert proc.returncode == 0, proc.stdout + proc.stderr
    restored(env, tmp_path, 1, 'out')
    left = sorted(p.relative_to(env).as_posix() for p in env.rglob('store.db-*'))
    assert left == [], left
