"""Chunk range backups, notes, /dragonbackup info and chunk restores in singleplayer, on a
real Fabric client: a chunk restore backs up only its chunks, closes the world, puts them
back while it is closed and opens it again, keeping every other change made until then;
a chunk backup also restores whole, as the snapshot before it with its chunks.

    DRAGONBACKUP_CLIENT_TESTS=1 python -m pytest tests/singleplayer/test_chunk_range_singleplayer.py -v -s
"""
import time

import pytest

from harness.client import TestClient, built_autopilot_jar, install_world
from harness.server import TestServer, built_fabric_mod_jar, fabric_api_jar_for
from harness.world import block_at
from test_fabric_singleplayer import WORLD, chat_after, fresh_world

RESTORED = (3, 100, 3)   # chunk 0,0
KEPT = (35, 100, 3)      # chunk 2,0


def chat_reply(client, command, pattern, timeout=60):
    """Runs a command whose answer arrives later (info and note ask the engine) and returns
    the chat lines once one matches."""
    mark = client.command(command)
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if chat_after(client, mark, pattern):
            time.sleep(1)
            return chat_after(client, mark, '.')
        time.sleep(1)
    raise TimeoutError(f'no answer to {command}: {chat_after(client, mark, ".")}')


@pytest.mark.parametrize('mc_version', ['1.21.11'])
def test_chunk_backup_info_note_and_chunk_restore(tmp_path, mc_version):
    mods = [built_fabric_mod_jar(mc_version), fabric_api_jar_for(mc_version), built_autopilot_jar(mc_version)]
    client = TestClient(tmp_path / 'client', mc_version, mods, dragonbackup_config=TestServer.engine_config())
    client.prepare()
    install_world(fresh_world(tmp_path, mc_version), client.saves, WORLD, cheats=True)
    world = client.saves / WORLD
    client.start()
    try:
        client.open_world(WORLD)
        for x, y, z in (RESTORED, KEPT):
            client.command(f'forceload add {x} {z}')
            client.command(f'setblock {x} {y} {z} minecraft:gold_block')
        time.sleep(1)
        mark = client.command('dragonbackup start')
        assert 'succeeded' in client.wait_log(r'Backup (succeeded|failed)|Backup task failed', timeout=900, start=mark)

        x, z = RESTORED[0], RESTORED[2]
        mark = client.command(f'dragonbackup start chunks {x} {z} {x} {z} "gold, before"')
        assert 'succeeded' in client.wait_log(r'Backup (succeeded|failed)|Backup task failed', timeout=900, start=mark)
        lines = chat_reply(client, 'dragonbackup info 1', r'Chunk range backup')
        text = '\n'.join(lines)
        assert 'Chunk backup' in text and 'gold, before' in text and client.username in text, text
        assert 'the rest of the world is snapshot #0' in text, text
        chat_reply(client, 'dragonbackup note 1 the gold block', r'Set the note')
        assert 'the gold block' in '\n'.join(chat_reply(client, 'dragonbackup info latest', r'Note:'))

        # Changes after the pre-restore backup, outside the range, are kept.
        client.command(f'setblock {x} {RESTORED[1]} {z} minecraft:diamond_block')
        client.command(f'setblock {KEPT[0]} {KEPT[1]} {KEPT[2]} minecraft:emerald_block')
        client.command(f'dragonbackup restore chunks 0 {x} {z} {x} {z} undo the diamond')
        deadline = time.monotonic() + 300
        while True:
            mark = client.command('dragonbackup restore confirm')
            time.sleep(2)
            if chat_after(client, mark, r'Starting restore'):
                break
            assert time.monotonic() < deadline, 'the chunk restore never became confirmable'
        client.wait_log(r'\[Autopilot\] event left', timeout=900, start=mark)
        client.wait_log(r'Chunk restore:', timeout=300, start=mark)
        client.wait_log(r'\[Autopilot\] event joined', timeout=300, start=mark)
        assert block_at(world, *RESTORED) == 'minecraft:gold_block'
        assert block_at(world, *KEPT) == 'minecraft:emerald_block', 'a change outside the range was lost'
        lines = chat_reply(client, 'dragonbackup info latest', r'Chunk range backup')
        text = '\n'.join(lines)
        assert 'Pre-restore chunks 0' in text and 'undo the diamond' in text, text

        # A chunk backup restores whole too: snapshot 0's world with its chunk (gold) from it.
        client.command('dragonbackup restore 1')
        mark = client.command('dragonbackup restore confirm')
        client.wait_log(r'\[Autopilot\] event left', timeout=900, start=mark)
        client.wait_log(r'Deferred restore swap completed', timeout=300, start=mark)
        client.wait_log(r'\[Autopilot\] event joined', timeout=300, start=mark)
        assert block_at(world, *RESTORED) == 'minecraft:gold_block'
        assert block_at(world, *KEPT) == 'minecraft:gold_block', 'outside its chunk, snapshot 1 is snapshot 0'
        client.leave_world()
    finally:
        client.quit()
