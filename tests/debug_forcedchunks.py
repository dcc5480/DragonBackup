#!/usr/bin/env python3
"""Debug DIM6/forcedchunks.dat value mismatch."""

import sys
sys.path.insert(0, 'src')

from dragonbackup.store_v2 import BackupStoreV2
from dragonbackup.snapshot_v2 import load_snapshot_v2, _resolve_file_diff
from dragonbackup.nbt import parse_nbt
from dragonbackup.hashing import hash_bytes
import gzip
import copy

STORE_PATH = 'tmp/test_1710_strict'
FILE_PATH = 'DIM6/forcedchunks.dat'

# World paths
WORLD_OLDEST = 'Sample Worlds/Tests/the-1710-pack/world-monthly.21'
WORLD_SECOND = 'Sample Worlds/Tests/the-1710-pack/world-monthly.11'

def parse_nbt_file(data):
    if data[:2] == b'\x1f\x8b':
        data = gzip.decompress(data)
    _, nbt = parse_nbt(data, compressed=False)
    return nbt

def get_portal_values(nbt):
    """Extract portal values from TicketList[1].Tickets[7].ModData"""
    try:
        ticket_list = nbt.get('TicketList', [])
        if len(ticket_list) > 1:
            tickets = ticket_list[1].get('Tickets', [])
            if len(tickets) > 7:
                mod_data = tickets[7].get('ModData', {})
                return {
                    'portalX': mod_data.get('portalX'),
                    'portalY': mod_data.get('portalY'),
                    'portalZ': mod_data.get('portalZ'),
                }
    except Exception as e:
        return {'error': str(e)}
    return None

# Check original files
print("=== Original files ===")
for world_name, world_path in [('OLDEST (snap 0)', WORLD_OLDEST), ('SECOND (snap 1)', WORLD_SECOND)]:
    path = f'{world_path}/{FILE_PATH}'
    try:
        with open(path, 'rb') as f:
            data = f.read()
        nbt = parse_nbt_file(data)
        portal = get_portal_values(nbt)
        print(f"{world_name}: {portal}")
    except FileNotFoundError:
        print(f"{world_name}: FILE NOT FOUND")

# Check stored/restored data
print("\n=== Stored data ===")
store = BackupStoreV2(STORE_PATH)

for snap_ver in [0, 1]:
    manifest = load_snapshot_v2(store, snap_ver)
    ver_info = manifest.get('other_files', {}).get(FILE_PATH)
    print(f"\nSnapshot {snap_ver}: ver_info={ver_info}")
    
    if ver_info is None:
        continue
    
    if isinstance(ver_info, str) and ver_info.startswith('D:'):
        file_version = int(ver_info[2:])
        is_diff = True
    else:
        file_version = ver_info
        is_diff = False
    
    print(f"  Version: {file_version}, is_diff: {is_diff}")
    
    if is_diff:
        # Get raw diff first
        raw_diff = store.files.get(FILE_PATH, file_version)
        print(f"  Raw diff size: {len(raw_diff)} bytes")
        
        # Resolve diff
        resolved = _resolve_file_diff(store, FILE_PATH, file_version)
        if resolved:
            print(f"  Resolved size: {len(resolved)} bytes")
            nbt = parse_nbt_file(resolved)
            portal = get_portal_values(nbt)
            print(f"  Portal values: {portal}")
    else:
        stored = store.files.get(FILE_PATH, file_version)
        if stored:
            print(f"  Stored size: {len(stored)} bytes")
            nbt = parse_nbt_file(stored)
            portal = get_portal_values(nbt)
            print(f"  Portal values: {portal}")

store.close()

# Check actual diff operations
print("\n=== Checking diff operations ===")
store = BackupStoreV2(STORE_PATH)
raw_diff = store.files.get(FILE_PATH, 1)
from dragonbackup.chunk_diff import deserialize_diff

diff = deserialize_diff(raw_diff)
print(f"Diff has {len(diff.operations)} operations")
print(f"Base: {diff.base_hash}")

# Find operations related to Tickets
for path, op, value in diff.operations:
    if 'Tickets' in path and 'ModData' in path:
        if 'portal' in path.lower():
            print(f"  {path}: {op.name} = {value}")

# Also check for list-level operations (REMOVE, INSERT, etc)
print("\nList-level operations:")
for path, op, value in diff.operations:
    if 'REMOVE' in op.name or 'INSERT' in op.name or 'DELETE' in op.name:
        # Show what value is being removed
        if value and isinstance(value, dict):
            mod_data = value.get('ModData', {})
            portal_x = mod_data.get('portalX', 'N/A')
            print(f"  {path}: {op.name} (portalX={portal_x})")
        else:
            print(f"  {path}: {op.name}")
    elif path.endswith('Tickets') or path.endswith('Tickets]'):
        print(f"  {path}: {op.name}")

store.close()

# Check what identities the Tickets items have
print("\n=== Checking Ticket identities ===")
from dragonbackup.chunk_diff import _get_item_identity

for world_name, world_path in [('OLDEST', WORLD_OLDEST), ('SECOND', WORLD_SECOND)]:
    path = f'{world_path}/{FILE_PATH}'
    try:
        with open(path, 'rb') as f:
            data = f.read()
        nbt = parse_nbt_file(data)
        ticket_list = nbt.get('TicketList', [])
        if len(ticket_list) > 1:
            tickets = ticket_list[1].get('Tickets', [])
            print(f"\n{world_name} Tickets (count={len(tickets)}):")
            for i, ticket in enumerate(tickets[:10]):  # First 10
                identity = _get_item_identity(ticket)
                mod_data = ticket.get('ModData', {})
                portal_x = mod_data.get('portalX', 'N/A')
                print(f"  [{i}] identity={identity}, portalX={portal_x}")
    except Exception as e:
        print(f"{world_name}: {e}")
