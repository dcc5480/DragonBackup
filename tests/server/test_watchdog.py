"""The save before a backup is not taken for a hung server by the server's watchdog.

    DRAGONBACKUP_SERVER_TESTS=1 python -m pytest tests/server/test_watchdog.py -v

Where the server thread waits for the save's chunk writes (Forge 1.8.9-1.12.2, Fabric and
Forge 1.14-1.15, Fabric 1.17.0, Spigot 1.16-1.17), a large save on a slow disk can take longer
than the watchdog allows (vanilla's max-tick-time, Spigot's and Paper's timeout-time; 60 s by
default), and the watchdog would stop the server in the middle of it. Here the watchdog allows
3 s (Spigot: 10 s, its own whole seconds; Forge before 1.13: 30 s) and the save is made 12 s
(Spigot: 25 s; Forge before 1.13: 45 s) longer (dragonbackup.testSaveDelayMs): the server must
live through it and the backup succeed. Before 1.13 the watchdog counts from the start of a pass
of ticks, which goes on catching up (up to 2 s) after the save, and 1.8.9's watchdog thread ends
at its first look if the server took longer than the limit to start (about 20 s here).
"""
import pytest

from harness.server import (TestServer, built_bukkit_plugin_jar, built_fabric_mod_jar, built_forge_1102_mod_jar,
                            built_forge_1122_mod_jar, built_forge_modern_mod_jar, fabric_api_jar_for)

TARGETS = [('fabric', '1.15.2'), ('fabric', '1.17'), ('forge', '1.8.9'), ('forge', '1.12.2'), ('forge', '1.15.2'),
           ('spigot', '1.16.5')]
# Forge before 1.13: the loader build and the mod jar (as in test_forge_server.py).
OLD_FORGE = {'1.8.9': ('1.8.9-11.15.1.2318-1.8.9', lambda: built_forge_1102_mod_jar('1.8.9')),
             '1.12.2': ('1.12.2-14.23.5.2860', built_forge_1122_mod_jar)}


@pytest.mark.parametrize('loader,mc_version', TARGETS, ids=[f'{l}-{v}' for l, v in TARGETS])
def test_a_long_save_before_a_backup_does_not_stop_the_server(tmp_path, loader, mc_version):
    spigot = loader == 'spigot'
    old_forge = loader == 'forge' and mc_version in OLD_FORGE
    delay = 25_000 if spigot else 45_000 if old_forge else 12_000
    extra = {}
    if loader == 'fabric':
        mods = [built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)]
    elif old_forge:
        extra['forge_version'], build = OLD_FORGE[mc_version]
        mods = [build()]
    elif loader == 'forge':
        mods = [built_forge_modern_mod_jar(mc_version)]
    else:
        mods = [built_bukkit_plugin_jar()]
    server = TestServer(tmp_path / 'server', mc_version, loader=loader, mods=mods,
                        properties={} if spigot else {'max-tick-time': '30000' if old_forge else '3000'},
                        dragonbackup_config=TestServer.engine_config(),
                        jvm_args=[f'-Ddragonbackup.testSaveDelayMs={delay}'], **extra)
    server.prepare()
    if spigot:
        (server.root / 'spigot.yml').write_text('settings:\n  timeout-time: 10\n  restart-on-crash: false\n')
    server.start()
    try:
        mark = server.line_count()
        response = server.command('dragonbackup start')
        assert 'nknown' not in response, response
        result = server.wait_for_log(r'Backup (succeeded|failed)|Backup task failed|Backup #\d+ complete', timeout=900, start=mark)
        assert 'fail' not in result.lower(), result
        assert server.lines_since(mark, r'Test: the save before a backup takes \d+ ms longer'), 'the save was not made longer'
        assert not server.lines_since(mark, r'(?i)consider\w* (it )?to be crashed|stopped responding|watchdog'), \
            server.lines_since(mark, r'(?i)watchdog')
        assert 'nknown' not in server.command('list'), 'the server still answers'
    finally:
        server.stop()
