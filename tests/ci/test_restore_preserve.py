"""What a restore leaves as it is, with either engine (restore-preserve-ignored, which the
mods run after swapping a restored world or game folder into place): paths the restore
rules match keep their current version, even where backups keep them (Dragon Backup's own
settings and dragonbackup-ops.json by default), and paths backups leave out are carried
over unless a negated restore rule ("!cache/") drops them. Saved logins are left out of
backups by default, so a restore carries the current ones over."""
import pytest

from test_chunk_restore import _engines, java_cli
from test_end_to_end import dragonbackup as python_cli


def tree(root):
    return {p.relative_to(root).as_posix(): p.read_text() for p in sorted(root.rglob('*')) if p.is_file()}


def write(root, files):
    for name, text in files.items():
        (root / name).parent.mkdir(parents=True, exist_ok=True)
        (root / name).write_text(text)


@pytest.mark.parametrize('engine', _engines())
def test_environment_restore_keeps_dragon_backup_settings(tmp_path, engine):
    old, restored = tmp_path / 'old', tmp_path / 'restored'
    write(old, {
        'config/dragonbackup/dragonbackup.json': 'current settings',
        'config/dragonbackup/dragonbackup-ops.json': 'current levels',
        'config/othermod.json': 'current other',
        'plugins/DragonBackup/config.yml': 'current plugin settings',
        'dragon_backups/store.db': 'store',
        'cache/index.bin': 'cache',
        'logs/latest.log': 'current log',
        '_SOMEMOD_ACCOUNTS_DO_NOT_SEND_TO_ANYONE/accounts.dat': 'logins',
        'config/somemod/token_do_not_share.txt': 'token',
        'launcher_accounts.json': 'launcher logins',
        'launcher_msa_credentials.bin': 'launcher tokens',
    })
    write(restored, {
        'config/dragonbackup/dragonbackup.json': 'old settings',
        'config/dragonbackup/cli/engine.jar': 'old engine',
        'config/othermod.json': 'old other',
        'logs/latest.log': 'old log',
    })
    cli = java_cli if engine == 'java' else python_cli
    proc = cli('restore-preserve-ignored', '--source-path', str(old), '--dest-path', str(restored),
               '--snapshot-kind', 'environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert tree(restored) == {
        'config/dragonbackup/dragonbackup.json': 'current settings',
        'config/dragonbackup/dragonbackup-ops.json': 'current levels',
        'config/othermod.json': 'old other',          # backed up: from the snapshot
        'plugins/DragonBackup/config.yml': 'current plugin settings',
        'dragon_backups/store.db': 'store',           # left out of backups: carried over
        'logs/latest.log': 'old log',
        '_SOMEMOD_ACCOUNTS_DO_NOT_SEND_TO_ANYONE/accounts.dat': 'logins',  # left out of backups
        'config/somemod/token_do_not_share.txt': 'token',
        'launcher_accounts.json': 'launcher logins',
        'launcher_msa_credentials.bin': 'launcher tokens',
    }, 'cache/ is left out of backups but dropped on restore (!cache/)'


@pytest.mark.parametrize('engine', _engines())
def test_world_restore_keeps_the_worlds_levels(tmp_path, engine):
    old, restored = tmp_path / 'old', tmp_path / 'restored'
    write(old, {'level.dat': 'new', 'dragonbackup/dragonbackup-ops.json': 'current levels'})
    write(restored, {'level.dat': 'old', 'dragonbackup/dragonbackup-ops.json': 'old levels', 'kept.txt': 'old'})
    (old / '.dragonbackupignore.restore').write_text('kept.txt\n')
    cli = java_cli if engine == 'java' else python_cli
    proc = cli('restore-preserve-ignored', '--source-path', str(old), '--dest-path', str(restored))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    # kept.txt is kept as it is, and it did not exist: the restore leaves it absent.
    assert tree(restored) == {'level.dat': 'old', 'dragonbackup/dragonbackup-ops.json': 'current levels'}


def swap(engine, tmp_path, state):
    import json
    path = tmp_path / 'restore-state.json'
    path.write_text(json.dumps(dict(state, status='prepared_external_swap')))
    cli = java_cli if engine == 'java' else python_cli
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


@pytest.mark.parametrize('engine', _engines())
def test_environment_restore_keeps_every_world_whole(tmp_path, engine):
    """An environment restore leaves every world as it is, however it is named: the old
    copies in the snapshot are not merged into them (a mix of old and new region files)."""
    live, _, state = game_folders(tmp_path)
    swap(engine, tmp_path, dict(state, environment_only_restore=True))
    assert tree(live) == {
        'survival/level.dat': 'current', 'survival/region/r.0.0.mca': 'current',
        'survival/region/r.5.5.mca': 'explored since',
        'plugin_world/level.dat': 'current plugin world',
        'saves/Other/level.dat': 'current other',
        'config/mod.cfg': 'old config',
    }


@pytest.mark.parametrize('engine', _engines())
def test_world_and_environment_restore_does_not_leak_current_files_into_the_world(tmp_path, engine):
    """Restoring a world with its environment: the world is the restored one alone (no
    region file explored since then), and the other worlds are kept whole."""
    live, restored, state = game_folders(tmp_path)
    # The mods restore the world into the restored game folder after taking the old world
    # copies out of it.
    import shutil
    shutil.rmtree(restored / 'survival')
    write(restored, {'survival/level.dat': 'restored', 'survival/region/r.0.0.mca': 'restored'})
    swap(engine, tmp_path, dict(state, environment_only_restore=False))
    assert tree(live) == {
        'survival/level.dat': 'restored', 'survival/region/r.0.0.mca': 'restored',
        'plugin_world/level.dat': 'current plugin world',
        'saves/Other/level.dat': 'current other',
        'config/mod.cfg': 'old config',
    }


@pytest.mark.parametrize('engine', _engines())
def test_what_persists_replaces_the_snapshots_copy_whole(tmp_path, engine):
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
    cli = java_cli if engine == 'java' else python_cli
    proc = cli('restore-preserve-ignored', '--source-path', str(old), '--dest-path', str(restored),
               '--snapshot-kind', 'environment', '--backup-policy-file', str(rules))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert tree(restored) == {'bluemap/web/tile.png': 'current', 'saves/W/region/r.0.0.mca': 'current',
                              'backups/mod-backup.zip': 'current'}


@pytest.mark.parametrize('engine', _engines())
@pytest.mark.parametrize('rules_dir', ['config/dragonbackup', 'plugins/DragonBackup'])
def test_environment_swap_uses_the_rule_files_the_mod_names(tmp_path, engine, rules_dir):
    """The swap reads the environment rules the mod names in the state (Bukkit keeps them in
    plugins/DragonBackup), as they were before the restore, not the world rules: what a user
    leaves out of environment backups persists, and their restore rules apply."""
    live, restored, state = game_folders(tmp_path)
    write(live, {
        'bluemap/web/tile.png': 'current', 'logs/latest.log': 'current log',
        f'{rules_dir}/.dragonbackupignore': 'logs/\n',  # world rules: not for the game folder
        f'{rules_dir}/.dragonbackupignore.environment': 'bluemap/\n',
        f'{rules_dir}/.dragonbackupignore.environment.restore': 'config/mod.cfg\n',
    })
    write(restored, {'logs/latest.log': 'old log'})
    state.update({key: str(live / rules_dir / name) for key, name in (
        ('world_backup_policy_file', '.dragonbackupignore'),
        ('world_restore_policy_file', '.dragonbackupignore.restore'),
        ('environment_backup_policy_file', '.dragonbackupignore.environment'),
        ('environment_restore_policy_file', '.dragonbackupignore.environment.restore'),
    )})
    # A path that would leave the game folder is ignored.
    state['environment_preserve_exclude_relpaths'].append('../outside')
    (tmp_path / 'outside').mkdir()
    swap(engine, tmp_path, dict(state, environment_only_restore=True))
    result = tree(live)
    assert result['bluemap/web/tile.png'] == 'current'
    assert result['config/mod.cfg'] == 'current config'
    assert result['logs/latest.log'] == 'old log'
    assert result[f'{rules_dir}/.dragonbackupignore.environment'] == 'bluemap/\n'
    assert (tmp_path / 'outside').is_dir()
