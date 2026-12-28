"""tools/files_doc.py, which the game tests use to check that docs/files.md names every file
Dragon Backup leaves in and beside a game folder: every tree of the page reads, and a game
folder's files are found named or not."""
import files_doc
import pytest


@pytest.mark.parametrize('layout', ['singleplayer', 'server', 'bukkit', 'store', 'outside', 'mirror'])
def test_every_tree_of_the_page_reads(layout):
    assert files_doc.rules(layout)


def test_a_folder_with_nothing_listed_must_be_named():
    text = files_doc.DOC.read_text(encoding='utf-8')
    assert '    ├── .temp-copies/  ' in text  # Bukkit's, "as for singleplayer"
    with pytest.raises(ValueError, match=r'dragon_backups/\.scratch/ lists nothing in it'):
        files_doc.rules('bukkit', text.replace('    ├── .temp-copies/  ', '    ├── .scratch/      ', 1))


def write(root, *paths):
    for rel in paths:
        path = root / rel
        if rel.endswith('/'):
            path.mkdir(parents=True, exist_ok=True)
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text('x')


def test_a_game_folder_is_checked_against_the_page(tmp_path):
    game = tmp_path / 'server'
    store = 'dragon_backups/survival/'
    write(game, 'config/dragonbackup/dragonbackup.json', 'config/dragonbackup/rules/world-backup.txt',
          'config/dragonbackup/cli/dragonbackup-cli-1a2b.jar', 'config/dragonbackup/dragonbackup-ops.json',
          'config/dragonbackup/note.txt', 'survival/level.dat', 'survival/dragonbackup/rules/backup.txt',
          store + 'store.db', store + 'write.lock', store + 'snapshots/2026-01-01T00-00-00Z_0.json',
          store + 'snapshots/payloads/2026-01-01T00-00-00Z_0.payload.json.gz', store + 'private/copy-index.json',
          store + 'private/store/store.db', store + 'private/logs/notify/dragonbackup_progress_1.json',
          store + 'private/logs/notify/other.json', store + 'stray.txt', 'dragon_backups/_environments/server/store.db',
          'dragon_backups/.temp-copies/restore-sessions/dragonbackup_restore_1/survival/level.dat',
          'dragon_backups/.temp-copies/restore-sessions/dragonbackup_restore_1/other/level.dat',
          'dragon_backups/.temp-copies/dragonbackup_1_2/carried.json', 'dragon_backups/other/store.db',
          'dragon_backups/orphaned-data.json', 'dragonbackup-unknown.txt')
    write(game, *('.dragonbackup-restore-sessions/' + name for name in (
        'dragonbackup_restore_state_server.json', 'server__dragonbackup_old_123/', 'dragonbackup_other.txt')))
    write(tmp_path, 'dragonbackup_restore_state_server.json', 'unrelated.txt')
    missing = files_doc.undocumented(game, 'server', worlds=[game / 'survival'], allow=['config/dragonbackup/note.txt'])
    session = 'dragon_backups/.temp-copies/restore-sessions/dragonbackup_restore_1/'
    # A placeholder stands for the names the test gives: the world, the game folder.
    assert missing == [session + 'other/', session + 'other/level.dat', 'dragon_backups/other/',
                       'dragon_backups/other/store.db', store + 'private/logs/notify/other.json', store + 'stray.txt',
                       'dragonbackup-unknown.txt', '.dragonbackup-restore-sessions/dragonbackup_other.txt',
                       '../dragonbackup_restore_state_server.json']


def test_a_store_outside_the_game_folder_is_checked_against_the_page(tmp_path):
    game, outside = tmp_path / 'server', tmp_path / 'elsewhere' / 'server'
    write(game, 'config/dragonbackup/dragonbackup.json', 'survival/level.dat')
    write(outside, 'survival/store.db', '_environments/server/store.db', '_environments/server/private/logs/x.txt',
          'dragonbackup-game-folder.txt', 'orphaned-data.json')
    missing = files_doc.undocumented(game, 'server', worlds=[game / 'survival'], backup_root=outside)
    assert missing == ['_environments/server/private/logs/x.txt']


def test_mirrors_outside_the_game_folder_are_checked_against_the_page(tmp_path):
    game, mirror = tmp_path / 'game', tmp_path / 'mirrors' / 'game'
    write(game, 'saves/World/level.dat')
    write(mirror, 'World/store.db', 'World/private/store/store.db', '_environments/game/snapshots/payloads/',
          'dragonbackup-game-folder.txt', 'World/.temp-copies/x')
    missing = files_doc.undocumented(game, 'singleplayer', worlds=[game / 'saves' / 'World'], mirror_root=mirror)
    assert missing == ['World/.temp-copies/', 'World/.temp-copies/x']
