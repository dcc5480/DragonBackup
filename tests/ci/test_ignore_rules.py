"""What backups leave out (the defaults, rule files, a world's or game folder's own rules in
dragonbackup/rules/backup.txt, the store), and what a restore carries over from the folder
it replaces."""
import gzip

from conftest import cli, payload


def write(root, files):
    for name, data in files.items():
        (root / name).parent.mkdir(parents=True, exist_ok=True)
        (root / name).write_bytes(data if isinstance(data, bytes) else data.encode())


def world(root):
    write(root, {'level.dat': gzip.compress(b'\x0a\x00\x00\x00'), 'region/.keep': ''})
    return root


def backed_up_files(store, version=0):
    return set(payload(store, version)['other_files'])


def test_environment_rules_choose_what_is_backed_up(tmp_path):
    env = tmp_path / 'server'
    write(env, {
        'server.properties': 'level-name=test\n',
        'logs/latest.log': 'log\n',
        'crash-reports/crash-1.txt': 'crash\n',
        'saves/Other/level.dat': 'not nbt',
        'config/mod.cfg': 'a=1\n',
    })
    rules = tmp_path / 'rules'
    rules.write_text('logs/\ncrash-reports/\n!crash-reports/crash-1.txt\n')
    store = tmp_path / 'dragon_backups' / 'world'
    proc = cli('--store', str(store), 'backup', str(world(tmp_path / 'world')), '--environment', str(env),
               '--environment-name', 'server', '--environment-policy-file', str(rules))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    files = backed_up_files(tmp_path / 'dragon_backups' / '_environments' / 'server')
    assert {'server.properties', 'config/mod.cfg'} <= files
    assert not any(f.startswith(('logs/', 'saves/', 'crash-reports/')) for f in files), files
    # Crash reports are private by default: the one taken back goes to the private section.
    private = backed_up_files(tmp_path / 'dragon_backups' / '_environments' / 'server' / 'private' / 'store')
    assert private == {'crash-reports/crash-1.txt'}


def test_a_store_inside_the_folder_is_never_backed_up(tmp_path):
    root = world(tmp_path / 'world')
    store = root / 'my-store'
    for _ in range(2):
        proc = cli('--store', str(store), 'backup', str(root), '--no-environment')
        assert proc.returncode == 0, proc.stdout + proc.stderr
    assert not any(f.startswith('my-store/') for f in backed_up_files(store, 1))


def test_world_rules_and_defaults(tmp_path):
    root = world(tmp_path / 'world')
    write(root, {
        'dragonbackup/rules/backup.txt': 'keep.tmp\n',
        'cache/chunk-cache.bin': 'cache',
        'backups/other-mod.zip': 'zip',
        'keep.tmp': 'ignore me\n',
        'data/raids.dat': 'raids',
    })
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(root), '--no-environment')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    files = backed_up_files(store)
    assert {'level.dat', 'data/raids.dat', 'dragonbackup/rules/backup.txt'} <= files, 'the rules travel with the world'
    assert 'cache/chunk-cache.bin' in files, 'a folder named cache can hold what cannot be rebuilt'
    assert not {'backups/other-mod.zip', 'keep.tmp'} & files


def test_cache_folders_are_backed_up_except_those_made_again(tmp_path):
    env = tmp_path / 'game'
    write(env, {
        'cache/somepack-1.0.zip': 'a copy of the pack',              # a launcher's download cache
        'coretweaks/cache/classTransformerLite.cache': 'rebuilt',
        'config/somemod/cache/settings.bin': 'kept',
        'config/dragonbackup/cli/dragonbackup-cli-0123abcd-42.jar': 'the engine, unpacked from the mod again',
        'config/dragonbackup/dragonbackup.json': '{}',
        # A world map mod's rendered map: drawn again from the world (singleplayer) or from its
        # region zips (servers, private by the server's name); its settings and waypoints stay.
        'xaero/world-map/My World/null/cache_1/0_0.xwmc': 'drawn again',
        'xaero/world-map/My World/null/cache_1/0_1.xwmc.outdated': 'drawn again',
        'xaero/world-map/My World/null/cache/3/0_0.xwmc': 'drawn again',
        'xaero/world-map/My World/null/caves/4/cache_1/0_0.xwmc': 'drawn again',
        'xaero/world-map/My World/null/dimension_config.txt': 'kept',
        'xaero/world-map/Multiplayer_example.org/null/cache_1/0_0.xwmc': 'drawn again',
        'xaero/world-map/Multiplayer_example.org/null/mw$default/0_0.zip': 'the map itself',
        'xaero/minimap/My World/dim%0/waypoints.txt': 'kept',
        'mods/VoxelMods/voxelMap/cache/10.0.0.1~colon~25565/Overworld/0,0.zip': 'explored map',
        'mods/VoxelMods/voxelMap/cache/My World/Overworld/0,0.zip': 'explored map',
    })
    stores = tmp_path / 'dragon_backups'
    proc = cli('--store', str(stores / 'world'), 'backup', str(world(tmp_path / 'world')), '--environment', str(env),
               '--environment-name', 'game')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert backed_up_files(stores / '_environments' / 'game') == {
        'config/somemod/cache/settings.bin', 'xaero/world-map/My World/null/dimension_config.txt',
        'xaero/minimap/My World/dim%0/waypoints.txt'}
    # VoxelMap's explored map names servers by address: all of it in the private section.
    assert backed_up_files(stores / '_environments' / 'game' / 'private' / 'store') == {
        'config/dragonbackup/dragonbackup.json',
        'xaero/world-map/Multiplayer_example.org/null/mw$default/0_0.zip',
        'mods/VoxelMods/voxelMap/cache/10.0.0.1~colon~25565/Overworld/0,0.zip',
        'mods/VoxelMods/voxelMap/cache/My World/Overworld/0,0.zip'}


def test_what_map_mods_draw_again_from_the_world_is_left_out(tmp_path):
    """Distant terrain and web maps, made again from the chunks; so is the terrain kept of servers. Map mods' own maps of servers are kept, privately."""
    root = world(tmp_path / 'world')
    write(root, {
        'data/DistantHorizons.sqlite': 'drawn again', 'data/DistantHorizons.sqlite-wal': 'drawn again',
        'data/DistantHorizons.sqlite-shm': 'drawn again', 'DIM-1/data/DistantHorizons.sqlite': 'drawn again',
        'dimensions/minecraft/the_end/data/DistantHorizons.sqlite': 'drawn again',
        'voxy/0123/storage/LOCK': 'drawn again', 'voxyserver/0123/storage/000004.log': 'drawn again',
        'data/raids.dat': 'kept', 'data/voxy/notes.txt': 'kept', 'ledger.sqlite': 'kept',
    })
    env = tmp_path / 'game'
    drawn = ['dynmap/web/tiles/world/flat/0_0/0_0.jpg', 'plugins/dynmap/web/tiles/world/flat/0_0/0_0.jpg',
             'bluemap/web/maps/world/tiles/0/x0/z0.prbm.gz', 'bluemap/web/maps/world/rstate/x0/z0.dat',
             'squaremap/web/tiles/minecraft_overworld/3/0_0.png', 'plugins/squaremap/web/tiles/minecraft_overworld/3/0_0.png',
             'config/pl3xmap/web/tiles/world/0/basic/0_0.png', 'plugins/Pl3xMap/web/tiles/world/0/basic/0_0.png',
             '.fabric/remappedJars/x/a.jar', '.fabric/processedMods/b.jar', '.mixin.out/class/C.class',
             'Distant_Horizons_server_data/example.org/overworld/DistantHorizons.sqlite', '.voxy/saves/example.org/config.json',
             '.bobby/example.org/0/minecraft/overworld/r.0.0.mca']
    kept = ['dynmap/markers.yml', 'dynmap/configuration.txt', 'plugins/dynmap/markers.yml', 'bluemap/web/settings.json',
            'config/bluemap/core.conf', 'squaremap/config.yml', 'config/pl3xmap/config.yml']
    private = ['xaero/world-map/Multiplayer_example.org/null/mw$default/0_0.zip', 'journeymap/data/mp/example/overworld/day/0,0.png']
    write(env, {n: 'x' for n in drawn + kept + private})
    stores = tmp_path / 'dragon_backups'
    proc = cli('--store', str(stores / 'world'), 'backup', str(root), '--environment', str(env), '--environment-name', 'game')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert backed_up_files(stores / 'world') == {'level.dat', 'region/.keep', 'data/raids.dat', 'data/voxy/notes.txt', 'ledger.sqlite'}
    game = stores / '_environments' / 'game'
    assert backed_up_files(game) == set(kept)
    assert backed_up_files(game / 'private' / 'store') == set(private)


def test_a_negated_rule_overrides_a_default(tmp_path):
    root = world(tmp_path / 'world')
    write(root, {'dragonbackup/rules/backup.txt': '!backups/\n', 'backups/old.zip': 'keep me'})
    store = tmp_path / 'store'
    assert cli('--store', str(store), 'backup', str(root), '--no-environment').returncode == 0
    assert 'backups/old.zip' in backed_up_files(store)


def test_folder_views_and_appledouble_files_are_left_out_whatever_the_rules(tmp_path):
    """Seen on a Mac's SMB share: ._.DS_Store beside .DS_Store, and ._level.dat holding
    level.dat's extended attributes."""
    root = world(tmp_path / 'world')
    names = ['session.lock', '.DS_Store', '._.DS_Store', '._level.dat', 'data/Thumbs.db', 'data/desktop.ini',
             'data/._notes.txt']
    write(root, {**{n: 'x' for n in names}, 'data/notes.txt': 'notes', 'data/a._b.txt': 'kept',
                 'dragonbackup/rules/backup.txt': ''.join(f'!{n}\n' for n in names)})
    store = tmp_path / 'store'
    assert cli('--store', str(store), 'backup', str(root), '--no-environment').returncode == 0
    files = backed_up_files(store)
    assert {'level.dat', 'data/notes.txt', 'data/a._b.txt'} <= files and not files & set(names), files


def test_a_worlds_own_rules_override_the_shared_ones(tmp_path):
    root = world(tmp_path / 'world')
    write(root, {'dragonbackup/rules/backup.txt': '!maps/keep.png\n', 'maps/keep.png': 'x', 'maps/other.png': 'y'})
    shared = tmp_path / 'world-backup.txt'
    shared.write_text('maps/\n')
    store = tmp_path / 'store'
    proc = cli('--store', str(store), 'backup', str(root), '--no-environment', '--policy-file', str(shared))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    files = backed_up_files(store)
    assert 'maps/keep.png' in files and 'maps/other.png' not in files


def test_saved_logins_are_left_out_of_environment_backups(tmp_path):
    env = tmp_path / 'game'
    write(env, {name: 'x' for name in (
        '_SOMEMOD_ACCOUNTS_DO_NOT_SEND_TO_ANYONE/accounts.dat', 'config/x/do_not_share.json', 'launcher_accounts.json',
        'launcher_accounts_microsoft_store.json', 'launcher_msa_credentials.bin', 'launcher_profiles.json',
        'launcher_ui_state.json', 'launcher_log.txt', '.ReAuth.cfg', 'config/oauth.cfg', 'config/launcher_x.json',
        'webcache2/Default/Cookies', 'webcache/Cookies', 'clientId.txt', 'clientId_v2.txt', 'treatment_tags.json', 'assets/objects/ab/abcd',
        'launcher/launcher.so', 'feather/cef_cache/Cookies', 'feather/cache/x.bin', 'feather/mods.json', 'config/launcher/a.cfg',
        'config/x/webcache/map.bin', 'options.txt')})
    store = tmp_path / 'dragon_backups' / 'world'
    proc = cli('--store', str(store), 'backup', str(world(tmp_path / 'world')), '--environment', str(env),
               '--environment-name', 'game')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert backed_up_files(tmp_path / 'dragon_backups' / '_environments' / 'game') == {
        'config/launcher_x.json', 'config/x/webcache/map.bin', 'config/launcher/a.cfg', 'feather/mods.json', 'options.txt'}


def test_launchers_records_of_the_instance_are_private(tmp_path):
    env = tmp_path / 'game'
    records = {'instance.json', 'instance.json.bak', 'minecraftinstance.json', '.curseclient', 'allowed_symlinks.txt'}
    write(env, {name: 'x' for name in records | {'config/instance.json', 'options.txt'}})
    store = tmp_path / 'dragon_backups' / 'world'
    proc = cli('--store', str(store), 'backup', str(world(tmp_path / 'world')), '--environment', str(env),
               '--environment-name', 'game')
    assert proc.returncode == 0, proc.stdout + proc.stderr
    game = tmp_path / 'dragon_backups' / '_environments' / 'game'
    assert backed_up_files(game) == {'config/instance.json', 'options.txt'}
    assert backed_up_files(game / 'private' / 'store') == records


def test_estimated_size_follows_the_rules(tmp_path):
    root = tmp_path / 'world'
    write(root, {'level.dat': 'abc', 'backups/old.zip': 'ignored-data'})
    proc = cli('estimate-size', '--source-path', str(root), '--snapshot-kind', 'world', '--store-path', str(tmp_path / 'store'))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert proc.stdout.strip() == '3'


def test_a_restore_carries_over_what_backups_leave_out_except_what_it_drops(tmp_path):
    old, restored = tmp_path / 'old', tmp_path / 'restored'
    write(old, {
        'cache/session.bin': 'cache',
        'backups/other-mod.zip': 'zip',
        'notes.txt': 'backed up, so the snapshot has its own',
        'dragonbackup/rules/backup.txt': 'current rules',
        'dragon_backups/store.db': 'sqlite',
        'dragon_backups/.temp-copies/old-temp/stale.tmp': 'stale',
    })
    restored.mkdir()
    proc = cli('restore-preserve-ignored', '--source-path', str(old), '--dest-path', str(restored))
    assert proc.returncode == 0, proc.stdout + proc.stderr
    assert (restored / 'backups' / 'other-mod.zip').exists() and not (old / 'backups').exists()
    assert (restored / 'dragon_backups' / 'store.db').exists()
    assert not (restored / 'dragon_backups' / '.temp-copies').exists(), 'dropped inside a folder that is kept'
    assert not (restored / 'cache').exists(), 'backed up, so the snapshot has its own'
    assert (old / 'cache' / 'session.bin').exists()
    assert not (restored / 'notes.txt').exists()
    assert (restored / 'dragonbackup' / 'rules' / 'backup.txt').read_text() == 'current rules', \
        "a world's own rules and levels stay current"



def test_the_rule_files_name_the_version_every_build_is():
    """The mods' rule files say which version wrote them (they are never updated): that
    version is every build's mod_version."""
    import re
    from pathlib import Path
    repo = Path(__file__).resolve().parents[2]
    config = (repo / 'mod-common' / 'src' / 'main' / 'java' / 'io' / 'github' / 'dcc5480' / 'dragonbackup'
              / 'DragonBackupConfig.java').read_text()
    written = re.search(r'RULES_VERSION = "([^"]+)"', config).group(1)
    builds = sorted(repo.glob('*/gradle.properties'))   # the test mods keep their own (tools/set_version.py)
    versions = {p.parent.name: re.search(r'^mod_version\s*=\s*(\S+)', p.read_text(), re.M) for p in builds}
    versions = {name: m.group(1) for name, m in versions.items() if m}
    assert len(versions) >= 11 and set(versions.values()) == {written}, versions
    assert re.search(r"^version = '" + re.escape(written) + "'", (repo / 'core' / 'build.gradle').read_text(), re.M)


def test_the_tools_never_go_into_folders_named_not_to_be_sent(tmp_path):
    """compare_worlds, run_series, ingest_series and bench list and copy folders through
    tools/sensitive.py, which skips DO_NOT_SEND and DO_NOT_SHARE names as backups do."""
    import sensitive
    (tmp_path / 'src' / 'config').mkdir(parents=True)
    (tmp_path / 'src' / 'config' / 'a.toml').write_text('a')
    (tmp_path / 'src' / '_LOGINS_DO_NOT_SEND_TO_ANYONE').mkdir()
    (tmp_path / 'src' / '_LOGINS_DO_NOT_SEND_TO_ANYONE' / 'token').write_text('secret')
    (tmp_path / 'src' / 'config' / 'keys_do_not_share.json').write_text('secret')
    assert [p.relative_to(tmp_path / 'src').as_posix() for p in sensitive.files(tmp_path / 'src')] == ['config/a.toml']
    sensitive.copy_tree(tmp_path / 'src', tmp_path / 'copy')
    assert sorted(p.relative_to(tmp_path / 'copy').as_posix() for p in (tmp_path / 'copy').rglob('*')) == ['config', 'config/a.toml']


def test_a_rule_that_is_not_a_pattern_is_ignored_with_a_warning(tmp_path):
    """A line ending in a backslash is no valid pattern: backups warn and go on with the
    other rules (a typo must not stop every backup); a command's pattern is refused."""
    world, store = tmp_path / 'world', tmp_path / 'store'
    world.mkdir()
    (world / 'a.toml').write_text('a')
    (world / 'b.txt').write_text('b')
    rules = tmp_path / 'rules.txt'
    rules.write_text('broken\\\n*.toml\n')
    proc = cli('--store', str(store), 'backup', str(world), '--no-environment', '--policy-file', str(rules))
    assert proc.returncode == 0 and 'not valid patterns' in proc.stderr and 'broken\\' in proc.stderr, proc.stderr
    assert sorted(payload(store, 0)['other_files']) == ['b.txt']
    for bad in ('broken\\', '#b.txt', '[!\\/]b.txt'):
        proc = cli('--store', str(store), 'remove', '--path', bad, '--dry-run')
        assert proc.returncode == 2 and '--path' in proc.stderr, (bad, proc.stderr)
