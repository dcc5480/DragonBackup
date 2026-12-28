"""Restores on servers running in real Docker containers, where every program stops with the
server's process (it is the container's first), so nothing is left to finish a restore after it.

    DRAGONBACKUP_SERVER_TESTS=1 DRAGONBACKUP_CONTAINER_TESTS=1 python -m pytest tests/server/test_container_server.py -v

Optional: needs Docker running, which pulls the two Java images below (public ones, about 800 MB,
once); nothing else is to be set up. One is Alpine, as many hosts use: its ps
knows no -p, so a helper that asks it whether the server still runs learns nothing.
"""

import os
import subprocess
import uuid
from pathlib import Path

import pytest

from harness.server import (TestServer, built_bukkit_plugin_jar, built_fabric_mod_jar, fabric_api_jar_for, restore_state_file,
                            wait_for_restore_state, wait_until_gone)

pytestmark = pytest.mark.skipif(not os.environ.get('DRAGONBACKUP_CONTAINER_TESTS'),
                                reason='set DRAGONBACKUP_CONTAINER_TESTS=1 to run servers in Docker containers')
ENDED = {'swapped', 'swapped_preserve_failed', 'swap_failed'}


class ContainerServer(TestServer):
    """A server that is the first process of a container holding only its folder, at /server."""

    __test__ = False

    def __init__(self, *args, image: str, **kwargs):
        super().__init__(*args, **kwargs)
        self.image = image
        self.name = f'dragonbackup-test-{uuid.uuid4().hex[:12]}'

    def java(self) -> Path:
        return Path('java')  # the image's

    def start(self, timeout: float = 900) -> None:
        port = self.properties['rcon.port']
        self.launch_prefix = ['docker', 'run', '--rm', '-i', '--name', self.name, '-v', f'{self.root}:/server', '-w', '/server',
                              '-p', f'127.0.0.1:{port}:{port}', self.image]
        super().start(timeout)

    def remove(self) -> None:
        """The container goes even if the test failed (docker run's own process may be killed without it)."""
        subprocess.run(['docker', 'rm', '-f', self.name], capture_output=True)


@pytest.mark.parametrize('loader,mc_version,image', [('paper', '1.21.1', 'eclipse-temurin:21-jre-alpine'),
                                                     ('fabric', '1.21.11', 'eclipse-temurin:21-jre-alpine'),
                                                     ('paper', '1.21.1', 'eclipse-temurin:21-jre')])
def test_restores_in_a_container(tmp_path, loader, mc_version, image):
    """A world restore and a server folder restore are in place when the container ends, each
    start after them is an ordinary one, and all they keep is in the server's folder (what is
    above it goes with the container)."""
    mods = [built_bukkit_plugin_jar()] if loader == 'paper' else [built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version)]
    server = ContainerServer(tmp_path / 'server', mc_version, loader=loader, mods=mods, image=image,
                             dragonbackup_config=TestServer.engine_config())
    server.prepare()
    root = server.root
    note = root / ('plugins' if loader == 'paper' else 'config') / 'extra-notes.txt'
    note.parent.mkdir(exist_ok=True)
    note.write_text('v1\n')
    world_note = server.world / 'made-after-the-backup.txt'
    state_file = restore_state_file(root)

    def restore(what):
        server.command(f'dragonbackup restore {what}')
        server.command('dragonbackup restore confirm')
        server.wait_for_exit(900)
        assert wait_for_restore_state(root, ENDED, timeout=5)['status'] == 'swapped'
        assert state_file.exists()

    def start():
        mark = server.line_count()
        server.start()
        wait_until_gone(state_file)
        assert not server.lines_since(mark, r'it is cancelled|cut short|could not finish'), 'the restore was not whole'

    try:
        start()
        for command in ('start', 'start env'):
            mark = server.line_count()
            server.command(f'dragonbackup {command}')
            result = server.wait_for_log(r'Backup (succeeded|failed)|Backup task failed|Environment backup #\d+ complete|nvironment backup failed',
                                         timeout=900, start=mark)
            assert 'fail' not in result, result
        world_note.write_text('gone after the restore\n')
        note.write_text('v2\n')
        restore('0')
        assert not world_note.exists() and note.read_text() == 'v2\n'
        start()
        world_note.write_text('kept by a restore of the server folder\n')
        restore('env 0')
        assert note.read_text() == 'v1\n' and world_note.exists()
        start()
        assert 'nknown' not in server.command('dragonbackup list')
    finally:
        server.stop()
        server.remove()
