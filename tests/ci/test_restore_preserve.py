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
