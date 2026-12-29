"""What a restore leaves as it is (restore-preserve-ignored, which the
mods run after swapping a restored world or game folder into place): paths the restore
rules match keep their current version, even where backups keep them (Dragon Backup's own
settings and dragonbackup-ops.json by default), and paths backups leave out are carried
over unless a negated restore rule ("!/coretweaks/cache/", a world map's cache) drops them. Saved logins are left out of
backups by default, so a restore carries the current ones over."""
import pytest

from conftest import cli


def tree(root):
    return {p.relative_to(root).as_posix(): p.read_text() for p in sorted(root.rglob('*')) if p.is_file()}


def write(root, files):
    for name, text in files.items():
        (root / name).parent.mkdir(parents=True, exist_ok=True)
        (root / name).write_text(text)


def test_environment_restore_keeps_dragon_backup_settings(tmp_path):
    old, restored = tmp_path / 'old', tmp_path / 'restored'
    write(old, {
        'config/dragonbackup/dragonbackup.json': 'current settings',
        'config/dragonbackup/dragonbackup-ops.json': 'current levels',
        'config/othermod.json': 'current other',
        'plugins/DragonBackup/config.yml': 'current plugin settings',
        'dragon_backups/store.db': 'store',
        'cache/index.bin': 'cache',
        'coretweaks/cache/classes.cache': 'stale',
        'xaero/world-map/My World/null/cache_1/0_0.xwmc': 'the map as the world is now',
        'xaero/world-map/My World/null/caves/4/cache_1/0_0.xwmc': 'the caves as they are now',
        'logs/latest.log': 'current log',
        '_SOMEMOD_ACCOUNTS_DO_NOT_SEND_TO_ANYONE/accounts.dat': 'logins',
        'config/somemod/token_do_not_share.txt': 'token',
        'launcher_accounts.json': 'launcher logins',
        'launcher_msa_credentials.bin': 'launcher tokens',
        'webcache2/Default/Cookies': 'cookies',
        'assets/objects/ab/abcd': 'a sound',
    })
    write(restored, {
        'config/dragonbackup/dragonbackup.json': 'old settings',
        'config/dragonbackup/cli/engine.jar': 'old engine',
        'config/othermod.json': 'old other',
        'logs/latest.log': 'old log',
    })
    proc = cli('restore-preserve-ignored', '--source-path', str(old), '--dest-path', str(restored),
               '--snapshot-kind', 'environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert tree(restored) == {
        'config/dragonbackup/dragonbackup.json': 'current settings',
        'config/dragonbackup/dragonbackup-ops.json': 'current levels',
        'config/othermod.json': 'old other',          # backed up: from the snapshot
        'plugins/DragonBackup/config.yml': 'current plugin settings',
        'dragon_backups/store.db': 'store',           # left out of backups: carried over
        'cache/index.bin': 'cache',                   # a launcher's download cache, carried over
        'logs/latest.log': 'old log',
        '_SOMEMOD_ACCOUNTS_DO_NOT_SEND_TO_ANYONE/accounts.dat': 'logins',  # left out of backups
        'config/somemod/token_do_not_share.txt': 'token',
        'launcher_accounts.json': 'launcher logins',
        'launcher_msa_credentials.bin': 'launcher tokens',
        'webcache2/Default/Cookies': 'cookies',
        'assets/objects/ab/abcd': 'a sound',
    }, 'coretweaks/cache/ and the rendered map are left out of backups but dropped on restore'


def test_world_restore_keeps_the_worlds_levels(tmp_path):
    old, restored = tmp_path / 'old', tmp_path / 'restored'
    write(old, {'level.dat': 'new', 'dragonbackup/dragonbackup-ops.json': 'current levels'})
    write(restored, {'level.dat': 'old', 'dragonbackup/dragonbackup-ops.json': 'old levels', 'kept.txt': 'old'})
    write(old, {'dragonbackup/rules/restore.txt': 'kept.txt\n'})
    proc = cli('restore-preserve-ignored', '--source-path', str(old), '--dest-path', str(restored))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    # kept.txt is kept as it is, and it did not exist: the restore leaves it absent. The
    # world's dragonbackup/ folder (its levels and rules) is the current one.
    assert tree(restored) == {'level.dat': 'old', 'dragonbackup/dragonbackup-ops.json': 'current levels',
                              'dragonbackup/rules/restore.txt': 'kept.txt\n'}


def swap(tmp_path, state):
    import json
    path = tmp_path / 'restore-state.json'
    path.write_text(json.dumps(dict(state, status='prepared_external_swap')))
    proc = cli('complete-restore-swap', '--state-file', str(path))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert json.loads(path.read_text())['status'] == 'swapped'


def game_folders(tmp_path, world='survival'):
    """A server whose world is not called "world", with a plugin world, before and after:
    the restored game folder comes from an environment snapshot made while a rule let the
    worlds in, so it holds old copies of them."""
    live, restored = tmp_path / 'server', tmp_path / 'session' / 'server'
    write(live, {
        f'{world}/level.dat': 'current', f'{world}/region/r.0.0.mca': 'current',
        f'{world}/region/r.5.5.mca': 'explored since',
        'plugin_world/level.dat': 'current plugin world',
        'saves/Other/level.dat': 'current other',
        'config/mod.cfg': 'current config',
    })
    write(restored, {
        f'{world}/level.dat': 'old', f'{world}/region/r.0.0.mca': 'old', f'{world}/region/r.9.9.mca': 'old only',
        'plugin_world/level.dat': 'old plugin world', 'plugin_world/old.dat': 'old only',
        'saves/Other/level.dat': 'old other', 'saves/Gone/level.dat': 'deleted since',
        'config/mod.cfg': 'old config',
    })
    state = {
        'live_environment_path': str(live), 'restored_environment_path': str(restored),
        'rollback_environment_path': str(tmp_path / 'server__old'),
        'live_world_path': str(live / world), 'rollback_world_path': str(tmp_path / 'server__old' / world),
        'world_relative_path': world,
        'environment_preserve_exclude_relpaths': [world, 'plugin_world'],
    }
    return live, restored, state


def test_environment_restore_keeps_every_world_whole(tmp_path):
    """An environment restore leaves every world as it is, however it is named: the old
    copies in the snapshot are not merged into them (a mix of old and new region files)."""
    live, _, state = game_folders(tmp_path)
    swap(tmp_path, dict(state, environment_only_restore=True))
    assert tree(live) == {
        'survival/level.dat': 'current', 'survival/region/r.0.0.mca': 'current',
        'survival/region/r.5.5.mca': 'explored since',
        'plugin_world/level.dat': 'current plugin world',
        'saves/Other/level.dat': 'current other',
        'config/mod.cfg': 'old config',
    }


def test_restores_leave_their_own_files_in_the_game_folder_whatever_the_rules_say(tmp_path):
    """A game folder restore is prepared inside the game folder, and what it replaced is kept
    there: the swap leaves that folder in place, also with rules that say otherwise and a
    snapshot that holds one."""
    live, prepared, state = game_folders(tmp_path)
    sessions = live / '.dragonbackup-restore-sessions'
    restored = sessions / 'dragonbackup_env_restore_1' / 'server'
    write(prepared, {'.dragonbackup-restore-sessions/old.txt': 'from the snapshot'})
    restored.parent.mkdir(parents=True)
    prepared.rename(restored)
    write(sessions, {'server__dragonbackup_old_0/config/mod.cfg': 'replaced by an earlier restore'})
    write(live, {'dragonbackup/rules/restore.txt': '!/.dragonbackup-restore-sessions/\n',
                 'dragonbackup/rules/backup.txt': '!/.dragonbackup-restore-sessions/\n'})
    replaced = sessions / 'server__dragonbackup_old_1'
    swap(tmp_path, dict(state, environment_only_restore=True, restored_environment_path=str(restored),
                        rollback_environment_path=str(replaced), rollback_world_path=str(replaced / 'survival')))
    assert (live / 'config' / 'mod.cfg').read_text() == 'old config'
    assert (live / 'survival' / 'level.dat').read_text() == 'current'
    assert (replaced / 'config' / 'mod.cfg').read_text() == 'current config'
    assert (sessions / 'server__dragonbackup_old_0' / 'config' / 'mod.cfg').exists()
    assert not (sessions / 'old.txt').exists() and not (replaced / sessions.name).exists()


def test_world_and_environment_restore_does_not_leak_current_files_into_the_world(tmp_path):
    """Restoring a world with its environment: the world is the restored one alone (no
    region file explored since then), and the other worlds are kept whole."""
    live, restored, state = game_folders(tmp_path)
    # The mods restore the world into the restored game folder after taking the old world
    # copies out of it.
    import shutil
    shutil.rmtree(restored / 'survival')
    write(restored, {'survival/level.dat': 'restored', 'survival/region/r.0.0.mca': 'restored'})
    swap(tmp_path, dict(state, environment_only_restore=False))
    assert tree(live) == {
        'survival/level.dat': 'restored', 'survival/region/r.0.0.mca': 'restored',
        'plugin_world/level.dat': 'current plugin world',
        'saves/Other/level.dat': 'current other',
        'config/mod.cfg': 'old config',
    }


def test_what_persists_replaces_the_snapshots_copy_whole(tmp_path):
    """What a user leaves out of backups persists through a restore without a rule of its
    own, and replaces whatever copy an older snapshot held instead of merging with it; the
    worlds persist even while a rule lets them into environment backups."""
    old, restored = tmp_path / 'old', tmp_path / 'restored'
    rules = tmp_path / 'rules'
    rules.write_text('bluemap/\n!/saves/\n')
    write(old, {'bluemap/web/tile.png': 'current', 'saves/W/region/r.0.0.mca': 'current',
                'backups/mod-backup.zip': 'current'})
    write(restored, {'bluemap/web/tile.png': 'old', 'bluemap/web/stale.png': 'old only',
                     'saves/W/region/r.0.0.mca': 'old', 'saves/W/region/r.9.9.mca': 'old only',
                     'backups/mod-backup.zip': 'old', 'backups/deleted-since.zip': 'old only'})
    proc = cli('restore-preserve-ignored', '--source-path', str(old), '--dest-path', str(restored),
               '--snapshot-kind', 'environment', '--backup-policy-file', str(rules))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert tree(restored) == {'bluemap/web/tile.png': 'current', 'saves/W/region/r.0.0.mca': 'current',
                              'backups/mod-backup.zip': 'current'}


@pytest.mark.parametrize('rules_dir', ['config/dragonbackup', 'plugins/DragonBackup'])
def test_environment_swap_uses_the_rule_files_the_mod_names(tmp_path, rules_dir):
    """The swap reads the environment rules the mod names in the state (Bukkit keeps them in
    plugins/DragonBackup), as they were before the restore, not the world rules: what a user
    leaves out of environment backups persists, and their restore rules apply."""
    live, restored, state = game_folders(tmp_path)
    write(live, {
        'bluemap/web/tile.png': 'current', 'logs/latest.log': 'current log',
        f'{rules_dir}/rules/world-backup.txt': 'logs/\n',  # world rules: not for the game folder
        f'{rules_dir}/rules/environment-backup.txt': 'bluemap/\n',
        f'{rules_dir}/rules/environment-restore.txt': 'config/mod.cfg\n',
    })
    write(restored, {'logs/latest.log': 'old log'})
    state.update({key: str(live / rules_dir / name) for key, name in (
        ('world_backup_policy_file', 'rules/world-backup.txt'),
        ('world_restore_policy_file', 'rules/world-restore.txt'),
        ('environment_backup_policy_file', 'rules/environment-backup.txt'),
        ('environment_restore_policy_file', 'rules/environment-restore.txt'),
    )})
    # A path that would leave the game folder is ignored.
    state['environment_preserve_exclude_relpaths'].append('../outside')
    (tmp_path / 'outside').mkdir()
    swap(tmp_path, dict(state, environment_only_restore=True))
    result = tree(live)
    assert result['bluemap/web/tile.png'] == 'current'
    assert result['config/mod.cfg'] == 'current config'
    assert result['logs/latest.log'] == 'old log'
    assert result[f'{rules_dir}/rules/environment-backup.txt'] == 'bluemap/\n'
    assert (tmp_path / 'outside').is_dir()


@pytest.mark.parametrize('kind', ['world', 'environment'])
def test_a_restore_leaves_out_what_the_swap_replaces(tmp_path, kind):
    """restore --swap-into does not write what persists (the swap replaces it with the
    current copy, or removes it if there is none), so the restored folder ends up exactly
    as without it, whatever the current folder holds by then."""
    import shutil
    live, store = tmp_path / 'live', tmp_path / 'store'
    rules = tmp_path / 'restore-rules.txt'
    rules.write_text('kept.txt\nkeepdir/\n!keepdir/dropped/\n')
    write(live, {'level.dat': 'level', 'data/a.dat': 'a0', 'kept.txt': 'kept0', 'keepdir/b.txt': 'b0',
                 'keepdir/gone.txt': 'gone0', 'keepdir/dropped/d.txt': 'd0', 'keepme/k.txt': 'k0', 'other.txt': 'o0'})
    if kind == 'world':
        proc = cli('--store', str(store), 'backup', str(live), '--no-environment')
    else:
        world = tmp_path / 'w'
        write(world, {'level.dat': 'w'})
        proc = cli('--store', str(tmp_path / 'wstore'), 'backup', str(world), '--environment', str(live),
                   '--environment-store', str(store))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    write(live, {'data/a.dat': 'a1', 'kept.txt': 'kept1', 'keepdir/new.txt': 'new1', 'keepme/k.txt': 'k1'})
    (live / 'keepdir' / 'gone.txt').unlink()

    swap_options = ['--swap-into', str(live), '--snapshot-kind', kind, '--restore-policy-file', str(rules)]
    if kind == 'environment':
        swap_options += ['--exclude-path', 'keepme']
    outs = {}
    for name, extra in (('plain', []), ('leaving', swap_options)):
        out = tmp_path / name
        proc = cli('--store', str(store), 'restore', '0', str(out), *extra, *(['--confirm'] if kind == 'environment' else []))
        assert proc.returncode == 0, proc.stdout + proc.stderr
        outs[name] = out
    left = tree(outs['leaving'])
    assert 'kept.txt' in tree(outs['plain']) and 'kept.txt' not in left
    assert not any(k.startswith('keepdir/') and not k.startswith('keepdir/dropped/') for k in left), left
    assert ('keepdir/dropped/d.txt' in left) == ('keepdir/dropped/d.txt' in tree(outs['plain'])), 'inside a dropped folder: written'
    if kind == 'environment':
        assert 'keepme/k.txt' not in left and 'keepme/k.txt' in tree(outs['plain'])

    for out in outs.values():
        source = tmp_path / ('live-for-' + out.name)
        shutil.copytree(live, source)
        args = ['restore-preserve-ignored', '--source-path', str(source), '--dest-path', str(out), '--snapshot-kind', kind,
                '--restore-policy-file', str(rules)]
        if kind == 'environment':
            args += ['--exclude-path', str(source / 'keepme')]
        proc = cli(*args)
        assert proc.returncode == 0, proc.stdout + proc.stderr
    assert tree(outs['plain']) == tree(outs['leaving'])
    assert tree(outs['leaving'])['kept.txt'] == 'kept1' and 'keepdir/gone.txt' not in tree(outs['leaving'])


def test_a_restore_of_several_world_folders_leaves_out_what_each_swap_replaces(tmp_path):
    """A snapshot of a world and its split dimension folder (as Bukkit saves them) is
    swapped folder by folder, each by its own rules: restore --swap-into leaves out what
    each folder keeps, and the folders end up as without it."""
    import shutil
    server, store = tmp_path / 'server', tmp_path / 'store'
    write(server, {'world/level.dat': 'level', 'world/kept.txt': 'k0', 'world/data/a.dat': 'a0',
                   'world_nether/level.dat': 'nether', 'world_nether/notes.txt': 'n0',
                   'world_nether/dragonbackup/rules/restore.txt': 'notes.txt\n'})
    proc = cli('mod-backup', '--world-path', str(server / 'world'), '--additional-world-path', str(server / 'world_nether'),
               '--store-path', str(store))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    rules = tmp_path / 'restore-rules.txt'
    rules.write_text('kept.txt\n')
    write(server, {'world/kept.txt': 'k1', 'world_nether/notes.txt': 'n1'})
    outs = {}
    for name, extra in (('plain', []), ('leaving', ['--swap-into', str(server / 'world'), '--restore-policy-file', str(rules)])):
        out = tmp_path / name
        proc = cli('--store', str(store), 'restore', '0', str(out), *extra)
        assert proc.returncode == 0, proc.stdout + proc.stderr
        outs[name] = out
    left = tree(outs['leaving'])
    assert {'world/kept.txt', 'world_nether/notes.txt'} <= set(tree(outs['plain'])), tree(outs['plain'])
    assert 'world/kept.txt' not in left and 'world_nether/notes.txt' not in left and 'world/data/a.dat' in left
    for out in outs.values():
        copy = tmp_path / ('server-for-' + out.name)
        shutil.copytree(server, copy)
        for folder in ('world', 'world_nether'):
            proc = cli('restore-preserve-ignored', '--source-path', str(copy / folder), '--dest-path', str(out / folder),
                       '--restore-policy-file', str(rules))
            assert proc.returncode == 0, proc.stdout + proc.stderr
    assert tree(outs['plain']) == tree(outs['leaving'])
    assert tree(outs['leaving'])['world_nether/notes.txt'] == 'n1'


def test_what_a_rule_takes_back_inside_an_ignored_folder_is_restored(tmp_path):
    """exports/ is ignored but exports/keep.txt taken back with "!": it is in the snapshot, so a
    restore puts the snapshot's in place, and only the rest of the folder stays as it is."""
    old, restored = tmp_path / 'old', tmp_path / 'restored'
    write(old, {'level.dat': 'new', 'exports/keep.txt': 'current', 'exports/huge.zip': 'left out',
                'dragonbackup/rules/backup.txt': 'exports/*\n!exports/keep.txt\n'})
    write(restored, {'level.dat': 'old', 'exports/keep.txt': 'as in the snapshot'})
    proc = cli('restore-preserve-ignored', '--source-path', str(old), '--dest-path', str(restored))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    after = tree(restored)
    assert after['exports/keep.txt'] == 'as in the snapshot' and after['exports/huge.zip'] == 'left out'
