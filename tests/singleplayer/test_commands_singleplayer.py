"""In-game command edge cases in singleplayer, on real clients (Fabric, and Forge for the old position code).

    DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer/test_commands_singleplayer.py -v -s

The first world opened says once that backups inside the game folder go with it if a
launcher deletes the pack; a world without backups says so (list, info, restore); help comes a page at a time, and
help <command> (or <command> help) explains one; /dragonbackup cancel stops a running
backup (no snapshot), and drops a start all waiting for confirmation; restore cancel stops
a restore waiting for confirmation or being prepared (the world stays open; on Forge 1.12.2
and older, where the restore screen covers the chat, its Cancel button does); a restore
waiting for confirmation is forgotten when the world closes; /dragonbackup mark takes a
chunk range's corners from where the player stands (tp moves the player between them);
and what a restore replaced is kept until the second backup after it. After a restore whose
swap failed, chat does not suggest using its prepared copy, which is not a whole world. On Fabric the
closed chat is saved as a screenshot (tmp/screenshots/commands-<version>/) for a person to
look at.
"""
import json
import os
import re
import time

import pytest

from harness.client import (TestClient, built_autopilot_jar, built_forge_1122_autopilot_jar, built_forge_1710_autopilot_jar,
                            install_world)
from harness.server import (REPO, TestServer, built_fabric_mod_jar, built_forge_1122_mod_jar, built_forge_1710_mod_jar,
                            fabric_api_jar_for, fabric_runtime_versions, held_lock, restore_state_file)

FABRIC = sorted(fabric_runtime_versions(), key=lambda v: [int(p) for p in v.split('.')])
FABRIC_TARGETS = sorted({FABRIC[0], '1.20.1' if '1.20.1' in FABRIC else FABRIC[len(FABRIC) // 2], FABRIC[-1]},
                        key=lambda v: [int(p) for p in v.split('.')])
FORGE = {'1.7.10': ('1.7.10-10.13.4.1614', built_forge_1710_mod_jar, built_forge_1710_autopilot_jar),
         '1.12.2': ('1.12.2-14.23.5.2860', built_forge_1122_mod_jar, built_forge_1122_autopilot_jar)}
TARGETS = [('fabric', v) for v in FABRIC_TARGETS] + [('forge', v) for v in FORGE]
WORLD = 'CommandsTest'
DONE = r'Backup (succeeded|failed)|Backup task failed'


def chat_after(client, mark, pattern):
    with client._lock:
        lines = client.lines[mark:]
    return [l for l in lines if '[CHAT]' in l and re.search(pattern, l)]


def wait_chat(client, mark, pattern, timeout=60):
    deadline = time.time() + timeout
    while time.time() < deadline:
        found = chat_after(client, mark, pattern)
        if found:
            return found[0]
        time.sleep(0.2)
    raise AssertionError(f'no chat line matching {pattern!r}')


def holds_server(loader, mc_version):
    """Forge 1.5.2-1.12.2: the server thread runs only the restore's work while it is prepared (ServerHold)."""
    return loader == 'forge' and [int(p) for p in mc_version.split('.')] < [1, 13]


def make_client(tmp_path, loader, mc_version):
    if loader == 'fabric':
        mods = [built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version), built_autopilot_jar(mc_version)]
        return TestClient(tmp_path / 'client', mc_version, mods, dragonbackup_config=TestServer.engine_config())
    forge, mod, autopilot = FORGE[mc_version]
    return TestClient(tmp_path / 'client', mc_version, [mod(), autopilot()], dragonbackup_config=TestServer.engine_config(),
                      loader='forge', loader_version=forge)


@pytest.mark.parametrize('loader,mc_version', TARGETS, ids=[f'{l}-{v}' for l, v in TARGETS])
def test_command_edge_cases(tmp_path, loader, mc_version):
    gen = TestServer(tmp_path / 'gen', mc_version, loader='vanilla')
    with gen:
        gen.command('save-all')
        time.sleep(3)
    client = make_client(tmp_path, loader, mc_version)
    client.prepare()
    install_world(gen.world, client.saves, WORLD, cheats=True)
    shots = REPO / 'tmp' / 'screenshots' / f'commands-{mc_version}'
    # A restore that wrote only what differs, whose swap failed and was put back.
    session = tmp_path / 'failed-restore'
    (session / WORLD).mkdir(parents=True)
    (session / WORLD / 'level.dat').write_bytes(b'prepared')
    state = restore_state_file(client.root)
    state.parent.mkdir(exist_ok=True)
    state.write_text(json.dumps({
        'status': 'swap_failed', 'swap_failure_reason': 'a file is in use', 'snapshot_version': 0,
        'live_world_path': str(client.saves / WORLD), 'restored_world_path': str(session / WORLD),
        'rollback_world_path': str(session / 'rollback' / WORLD), 'restore_session_root': str(session),
        'kept_files': str(session / 'kept-files.json')}))

    client.start()
    try:
        client.open_world(WORLD)
        time.sleep(3)
        # Backups inside the game folder go with it if a launcher deletes the pack: said once.
        notice = r'Backups are kept in dragon_backups, inside this game folder: a launcher that deletes'
        wait_chat(client, 0, notice)
        # The prepared copy is not a whole world (what the restore would not have changed is only
        # in the world itself), so chat does not suggest putting it in place by hand.
        wait_chat(client, 0, r'could not finish the last restore, which failed: a file is in use')
        wait_chat(client, 0, r'Run the restore again to restore the world')
        assert not chat_after(client, 0, r'in place of the world yourself')

        # No backups yet: every command that needs one says so.
        for command in ('dragonbackup list', 'dragonbackup info latest', 'dragonbackup restore 0'):
            mark = client.command(command)
            wait_chat(client, mark, r'No backups of this world have been made yet')

        # Help a page at a time, each fitting the closed chat.
        mark = client.command('dragonbackup help')
        header = wait_chat(client, mark, r'Commands \(1/\d+; next: /dragonbackup help 2\)')
        time.sleep(1)
        client.screenshot(shots / 'help-1.png')
        pages = int(re.search(r'\(1/(\d+)', header).group(1))
        mark = client.command(f'dragonbackup help {pages}')
        wait_chat(client, mark, rf'Commands \({pages}/{pages}\)')
        mark = client.command('dragonbackup help mark')
        wait_chat(client, mark, r'/dragonbackup mark: marks the second corner where you stand')
        mark = client.command('dragonbackup cancel help')
        wait_chat(client, mark, r'/dragonbackup cancel: stops the running backup or restore')
        time.sleep(1)
        client.screenshot(shots / 'help-cancel.png')

        # A start all waiting for confirmation, dropped.
        mark = client.command('dragonbackup start all')
        wait_chat(client, mark, r'start all again within 60s')
        mark = client.command('dragonbackup cancel')
        wait_chat(client, mark, r'Cancelled the backup of every world')

        # A cancelled backup leaves no snapshot; the next one works.
        mark = client.command('dragonbackup start')
        client.command('dragonbackup cancel')
        client.wait_log(r'Backup cancelled by|' + DONE, timeout=300, start=mark)
        wait_chat(client, mark, r'Backup cancelled by Tester', timeout=10)
        time.sleep(2)
        mark = client.command('dragonbackup list')
        wait_chat(client, mark, r'No backups of this world have been made yet')
        mark = client.command('dragonbackup start')
        assert 'succeeded' in client.wait_log(DONE, timeout=900, start=mark)
        time.sleep(1)

        # A restore waiting for confirmation, dropped.
        mark = client.command('dragonbackup restore 0')
        wait_chat(client, mark, r'restore confirm within 10m')
        mark = client.command('dragonbackup restore cancel')
        wait_chat(client, mark, r'Cancelled the restore that was waiting for confirmation')
        mark = client.command('dragonbackup restore confirm')
        wait_chat(client, mark, r'No restore is waiting for confirmation')
        # The game folder snapshot after the world's, with or without the word before it.
        for words in ('0 0', '0 gf 0'):
            mark = client.command(f'dragonbackup restore {words}')
            wait_chat(client, mark, r'Game folder snapshot #0 will also be restored')
            mark = client.command('dragonbackup restore cancel')
            wait_chat(client, mark, r'Cancelled the restore that was waiting for confirmation')

        # A restore being prepared, cancelled: the world stays open. On Forge 1.12.2 and older
        # the server runs only the restore's work meanwhile (it would run a typed command only
        # after), and the restore screen covers the chat: its Cancel button, pressed while the
        # store is held (as by another program) so the restore is still waiting then.
        mark = client.command('dragonbackup restore 0')
        wait_chat(client, mark, r'restore confirm within 10m')
        if holds_server(loader, mc_version):
            with held_lock(next(client.root.glob('dragon_backups/**/write.lock'))):
                mark = client.command('dragonbackup restore confirm')
                client.wait_log(r'The world stands still while the restore is prepared', timeout=120, start=mark)
                client.request('press', 'Cancel')
                client.wait_log(r'Restore cancelled by|event left', timeout=300, start=mark)
        else:
            mark = client.command('dragonbackup restore confirm')
            client.command('dragonbackup restore cancel')
        client.wait_log(r'Restore cancelled by|event left', timeout=300, start=mark)
        time.sleep(3)
        with client._lock:
            assert not any('[Autopilot] event left' in l for l in client.lines[mark:]), 'the world closed'
        assert chat_after(client, mark, r'Restore cancelled by Tester; the world was not changed')
        mark = client.command('dragonbackup status')
        wait_chat(client, mark, r'No backup or restore is running')

        # A restore waiting for confirmation does not survive closing the world.
        mark = client.command('dragonbackup restore 0')
        wait_chat(client, mark, r'restore confirm within 10m')
        client.leave_world()
        client.open_world(WORLD)
        time.sleep(2)
        mark = client.command('dragonbackup restore confirm')
        wait_chat(client, mark, r'No restore is waiting for confirmation')

        # Corners marked where the player stands (40 blocks apart: 3 or 4 chunks a side). In
        # creative mode, and teleported from above, so the player neither suffocates in a
        # hill nor dies falling.
        client.command('gamemode creative')
        mark = client.command('dragonbackup mark')
        wait_chat(client, mark, r'No first corner is marked')
        mark = client.command('dragonbackup start chunks mark marked area')
        wait_chat(client, mark, r'First corner: -?\d+, -?\d+ in overworld')
        client.command('tp ~40 ~20 ~40' if loader == 'fabric' or mc_version != '1.7.10' else 'tp Tester ~40 ~20 ~40')
        time.sleep(1)
        mark = client.command('dragonbackup mark')
        wait_chat(client, mark, r'Second corner')
        wait_chat(client, mark, r'Backing up blocks -?\d+,-?\d+ to -?\d+,-?\d+ \((9|12|16) chunks\)')
        assert 'succeeded' in client.wait_log(DONE, timeout=900, start=mark)
        time.sleep(1)
        client.screenshot(shots / 'marked.png')

        # A restore: the world it replaced is kept, named in chat once the world is open
        # again; the next backup queues it, the one after deletes it.
        mark = client.command('dragonbackup restore 0')
        wait_chat(client, mark, r'restore confirm within 10m')
        mark = client.command('dragonbackup restore confirm')
        client.wait_log(r'\[Autopilot\] event left', timeout=900, start=mark)
        client.wait_log(r'\[Autopilot\] event joined', timeout=300, start=mark)
        kept = re.search(r'What the restore replaced in the world is kept at (.+?) until the second backup',
                         wait_chat(client, mark, r'What the restore replaced in the world is kept at', timeout=120)).group(1)
        # Chat shows paths relative to the game folder (a home folder's name stays out of it).
        assert not os.path.isabs(kept), kept
        kept = str(client.root / kept)
        assert os.path.isdir(kept), kept
        mark = client.command('dragonbackup start')
        assert 'succeeded' in client.wait_log(DONE, timeout=900, start=mark)
        wait_chat(client, mark, r'What a restore replaced, kept at .+, is deleted at the next backup start')
        assert os.path.isdir(kept), kept
        mark = client.command('dragonbackup start')
        assert 'succeeded' in client.wait_log(DONE, timeout=900, start=mark)
        wait_chat(client, mark, r'Deleted the copy of what a restore replaced')
        assert not os.path.exists(kept), kept
        assert len(chat_after(client, 0, notice)) == 1, 'the store notice was shown again'
        client.leave_world()
    finally:
        client.quit()
