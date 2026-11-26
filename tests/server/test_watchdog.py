"""The save before a backup is not taken for a hung server by the server's watchdog.

    DRAGONBACKUP_SERVER_TESTS=1 python -m pytest tests/server/test_watchdog.py -v

Where the server thread waits for the save's chunk writes (Fabric and Forge 1.14-1.15,
Fabric 1.17.0, Spigot 1.16-1.17), a large save on a slow disk can take longer than the
watchdog allows (vanilla's max-tick-time, Spigot's and Paper's timeout-time; 60 s by
default), and the watchdog would stop the server in the middle of it. Here the watchdog
allows 3 s (Spigot: 10 s, its own whole seconds) and the save is made 12 s (Spigot: 25 s)
longer (dragonbackup.testSaveDelayMs): the server must live through it and the backup succeed.
"""
import pytest

from harness.server import (TestServer, built_bukkit_plugin_jar, built_fabric_mod_jar, built_forge_modern_mod_jar,
                            fabric_api_jar_for)

TARGETS = [('fabric', '1.15.2'), ('fabric', '1.17'), ('forge', '1.15.2'), ('spigot', '1.16.5')]


@pytest.mark.parametrize('loader,mc_version', TARGETS, ids=[f'{l}-{v}' for l, v in TARGETS])
def test_a_long_save_before_a_backup_does_not_stop_the_server(tmp_path, loader, mc_version):
    spigot = loader == 'spigot'
    delay = 25_000 if spigot else 12_000
    if loader == 'fabric':
        mods = [built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)]
    elif loader == 'forge':
        mods = [built_forge_modern_mod_jar(mc_version)]
    else:
        mods = [built_bukkit_plugin_jar()]
    server = TestServer(tmp_path / 'server', mc_version, loader=loader, mods=mods,
                        properties={} if spigot else {'max-tick-time': '3000'},
                        dragonbackup_config=TestServer.engine_config(),
                        jvm_args=[f'-Ddragonbackup.testSaveDelayMs={delay}'])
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
        assert not server.lines_since(mark, r'(?i)considered to be crashed|stopped responding|watchdog'), \
            server.lines_since(mark, r'(?i)watchdog')
        assert 'nknown' not in server.command('list'), 'the server still answers'
    finally:
        server.stop()
