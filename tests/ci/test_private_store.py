"""Store format 10: paths the rules mark private ("?pattern", --private) are backed up in the
store's private part, <store>/private/store, a store of its own under the same snapshot
numbers. The game folder's logs/ and crash-reports/ are private by default. Restores,
verify, delete, find, remove and rewrite cover both; a copy of the store without private/
restores everything else and says so."""
import json
import shutil

from conftest import cli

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
    proc = cli('--store', str(store), 'restore', str(version), str(out))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    return out, proc


def test_logs_and_crash_reports_go_to_the_private_part(tmp_path):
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


def test_the_private_part_takes_the_snapshot_numbers_and_diffs_its_own_versions(tmp_path):
    import sqlite3
    env, _ = backed_up(tmp_path, steps=3)
    private = env / 'private' / 'store'
    assert sorted(int(p.stem.rsplit('_', 1)[1]) for p in (private / 'snapshots').glob('*_*.json')) == [0, 1, 2]
    conn = sqlite3.connect(private / 'store.db')
    rows = conn.execute("SELECT version, is_diff FROM files WHERE path = 'logs/latest.log' ORDER BY version").fetchall()
    conn.close()
    assert rows[0] == (0, 0) and all(d == 1 for _, d in rows[1:]), 'the log only grew: append diffs after the first'


def test_a_copy_without_the_private_part_restores_the_rest(tmp_path):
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


def test_deleting_a_snapshot_deletes_its_private_part(tmp_path):
    env, copies = backed_up(tmp_path, steps=3)
    assert cli('--store', str(tmp_path / 'dragon_backups' / 'world'), 'delete', '1').returncode == 0
    result = json.loads(cli('--store', str(env), 'delete', '1', '--json').stdout)
    assert result['deleted'] == [1]
    private = env / 'private' / 'store'
    assert sorted(int(p.stem.rsplit('_', 1)[1]) for p in (private / 'snapshots').glob('*_*.json')) == [0, 2]
    assert cli('--store', str(env), 'verify', 'all', '--deep').returncode == 0
    for index in (0, 2):
        out, _ = restored(env, tmp_path, index, f'out-{index}')
        assert tree(out) == tree(copies[index])


def test_remove_and_rewrite_reach_the_private_part(tmp_path):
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
    assert f'{new}[/10.0.0.0:5000]' in out.joinpath('logs', 'latest.log').read_text(), 'the same replacement in both parts'

    result = json.loads(cli('--store', str(env), 'remove', '--path', 'crash-reports/', '--json').stdout)
    assert result['removed'], result
    out, _ = restored(env, tmp_path, 1, 'out-removed')
    assert not (out / 'crash-reports').exists() and (out / 'logs' / 'latest.log').exists()
    assert cli('--store', str(env), 'verify', 'all', '--deep').returncode == 0
