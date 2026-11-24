"""Store format 9: manifests hold no absolute paths. The folders a snapshot came from, the
stores it links to, the rule files it used, who asked for it and where an import came from
are in <store>/private/ with the logs, so a store can be shared or moved without it and
still restores, linked environment included."""
import json
import shutil
import sqlite3

from conftest import cli, manifest
from test_end_to_end import write_world
from conftest import corpus_versions

UUID = '0f3b9c2e-1111-2222-3333-444455556666'


def game(tmp_path):
    root = tmp_path / 'game'
    (root / 'config').mkdir(parents=True)
    (root / 'config' / 'mod.cfg').write_text('a=1\n')
    write_world(root / 'saves' / 'World', corpus_versions()[0], 'a')
    return root


def mod_backup(root, backups):
    """A backup as the mods make it: the world and its game folder, asked for by a player."""
    proc = cli('mod-backup', '--world-path', str(root / 'saves' / 'World'), '--store-path', str(backups / 'World'),
               '--environment-path', str(root), '--environment-store-path', str(backups / '_environments' / 'game'),
               '--environment-name', 'game', '--note=before the raid', '--initiated-by=player', '--initiated-by-name=Alex',
               f'--initiated-by-uuid={UUID}')
    assert proc.returncode == 0, proc.stdout + proc.stderr


def listing(store):
    proc = cli('--store', str(store), 'list', '--json')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return json.loads(proc.stdout)


def shared_text(store):
    """Everything someone would get from the store without its private folder."""
    return '\n'.join(p.read_bytes().decode('latin-1') for p in store.rglob('*')
                     if p.is_file() and 'private' not in p.relative_to(store).parts and p.suffix in ('.json', '.log'))


def test_manifests_hold_no_absolute_paths_or_initiator(tmp_path):
    root = game(tmp_path)
    backups = tmp_path / 'dragon_backups'
    mod_backup(root, backups)
    for store in (backups / 'World', backups / '_environments' / 'game'):
        text = shared_text(store)
        escaped = json.dumps(str(tmp_path))[1:-1]  # as JSON writes it (Windows' backslashes doubled)
        assert escaped not in text and 'Alex' not in text and UUID not in text, store
        private = json.loads(next((store / 'private' / 'snapshots').glob('*_0.json')).read_text())
        assert escaped in json.dumps(private)
        assert not (store / 'logs').exists()
    assert (backups / 'World' / 'private' / 'logs').is_dir()
    world_metadata = json.loads(next((backups / 'World' / 'snapshots').glob('*_0.json')).read_text())['metadata']
    assert world_metadata['linked_environment_store'] == '_environments/game'
    assert world_metadata['note'] == 'before the raid'
    entry = listing(backups / 'World')[0]
    assert entry['initiated_by'] == {'kind': 'player', 'name': 'Alex', 'uuid': UUID}, 'shown to the owner'


def test_a_store_without_its_private_folder_restores_with_its_environment(tmp_path):
    root = game(tmp_path)
    backups = tmp_path / 'dragon_backups'
    mod_backup(root, backups)
    shared = tmp_path / 'elsewhere' / 'dragon_backups'
    shutil.copytree(backups, shared, ignore=shutil.ignore_patterns('private'))
    shutil.rmtree(backups)  # the recorded paths lead nowhere now
    out = tmp_path / 'out' / 'World'
    proc = cli('--store', str(shared / 'World'), 'restore', '0', str(out), '--restore-environment', '--confirm')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (out.parent / 'game' / 'config' / 'mod.cfg').read_text() == 'a=1\n'
    entry = listing(shared / 'World')[0]
    assert entry['note'] == 'before the raid' and entry.get('initiated_by') is None


def test_a_moved_store_follows_its_links(tmp_path):
    """Moved with its private folder, the recorded paths are stale: the relative link wins."""
    root = game(tmp_path)
    backups = tmp_path / 'dragon_backups'
    mod_backup(root, backups)
    moved = tmp_path / 'moved' / 'dragon_backups'
    shutil.move(str(backups), str(moved))
    out = tmp_path / 'out' / 'World'
    proc = cli('--store', str(moved / 'World'), 'restore', '0', str(out), '--restore-environment', '--confirm')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (out.parent / 'game' / 'config' / 'mod.cfg').exists()
    # Writing the manifest again (a note) records where the environment store is now.
    assert cli('--store', str(moved / 'World'), 'note', '0', 'moved').returncode == 0
    private = json.loads(next((moved / 'World' / 'private' / 'snapshots').glob('*_0.json')).read_text())
    assert private['linked_environment_store'] == str(moved / '_environments' / 'game')


def test_format_8_stores_are_upgraded(tmp_path):
    """Their manifests' private metadata moves to private/, and logs/ (with the mods' status
    files) to private/logs/, a log both have keeping the old lines first."""
    root = game(tmp_path)
    backups = tmp_path / 'dragon_backups'
    mod_backup(root, backups)
    store = backups / 'World'
    # Make it a format 8 store again: private data back in the manifest, logs in logs/.
    main_path = next((store / 'snapshots').glob('*_0.json'))
    main = json.loads(main_path.read_text())
    private_dir = store / 'private'
    main['metadata'].update(json.loads(next((private_dir / 'snapshots').glob('*_0.json')).read_text()))
    main_path.write_text(json.dumps(main))
    month_log = next((private_dir / 'logs').glob('dragonbackup-*.log'))
    (store / 'logs' / 'notify').mkdir(parents=True)
    (store / 'logs' / month_log.name).write_text('old line\n')
    (store / 'logs' / 'notify' / 'dragonbackup_notify_1.json').write_text('{"status": "success"}')
    shutil.rmtree(private_dir)
    with sqlite3.connect(store / 'store.db') as conn:
        conn.execute("UPDATE store_meta SET value = '8' WHERE key = 'format_version'")
    assert str(tmp_path) in manifest(store, 0)['metadata']['world_root']

    mod_backup(root, backups)  # opens the store for writing
    with sqlite3.connect(store / 'store.db') as conn:
        assert conn.execute("SELECT value FROM store_meta WHERE key = 'format_version'").fetchone()[0] == '13'
    assert str(tmp_path) not in shared_text(store) and 'Alex' not in shared_text(store)
    assert not (store / 'logs').exists()
    assert (private_dir / 'logs' / 'notify' / 'dragonbackup_notify_1.json').exists()
    assert (private_dir / 'logs' / month_log.name).read_text().startswith('old line\n')
    assert listing(store)[0]['initiated_by']['name'] == 'Alex'


def test_validation_leaves_out_what_edits_changed(tmp_path):
    """A snapshot's edits (store format 9, written by the store editing tools) list the files
    and chunks changed after it was taken; validating it against its world leaves them out."""
    import gzip
    from mcdata.region import RegionFile, RegionFileWriter
    world, store = tmp_path / 'world', tmp_path / 'store'
    write_world(world, corpus_versions()[0], 'a')
    (world / 'playerdata').mkdir()
    (world / 'playerdata' / f'{UUID}.dat').write_bytes(gzip.compress(b'\x0a\x00\x00\x00'))
    assert cli('--store', str(store), 'backup', str(world), '--no-environment').returncode == 0
    # The world now differs from the snapshot in one file and one chunk, as if the snapshot
    # had been edited (the player's file removed, a chunk rewritten).
    (world / 'playerdata' / f'{UUID}.dat').write_bytes(b'other')
    region = world / 'region' / 'r.1.0.mca'
    chunks = {(x, z): c.get_raw_blob() for x, z, c in RegionFile(region).iter_chunks()}
    writer = RegionFileWriter(region)
    for (x, z), blob in chunks.items():
        writer.add_chunk(x, z, chunks[(1, 0)] if (x, z) == (0, 0) else blob, timestamp=1700000000)
    writer.finalize()
    assert cli('--store', str(store), 'validate', '0', str(world)).returncode != 0

    # The player's file is in the private part (by default), which records its own edits.
    for part, edit in ((store, {'chunks': {'region/r.1.0.mca': ['0,0']}}),
                       (store / 'private' / 'store', {'files': [f'playerdata/{UUID}.dat']})):
        main_path = next((part / 'snapshots').glob('*_0.json'))
        main = json.loads(main_path.read_text())
        main['edits'] = [{'at': '2026-10-10T00:00:00Z', 'action': 'rewritten', **edit, 'note': 'a deletion request'}]
        main_path.write_text(json.dumps(main))
    proc = cli('--store', str(store), 'validate', '0', str(world))
    assert proc.returncode == 0, proc.stdout + proc.stderr
