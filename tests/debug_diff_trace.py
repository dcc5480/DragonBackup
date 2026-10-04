#!/usr/bin/env python3
"""Trace the diff computation for problematic sections."""
import os
import sys
import copy

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.region import RegionFile
from dragonbackup.nbt import parse_nbt
from dragonbackup.hashing import decompress_chunk_blob
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2,
    compute_nbt_diff,
    apply_nbt_diff,
    DiffOperation
)

BASE_PATH = os.path.join(os.path.dirname(__file__), '..', 'Sample Worlds/Tests/vanilla-1.14.1')
WORLD_0 = os.path.join(BASE_PATH, 'Test-1_14_1-0')
WORLD_1 = os.path.join(BASE_PATH, 'Test-1_14_1-1')


def get_chunk_nbt(region_path, x, z):
    rf = RegionFile(region_path)
    result = rf.get_chunk_raw(x, z)
    if not result:
        return None
    blob, _ = result
    raw = decompress_chunk_blob(blob)
    _, nbt = parse_nbt(raw, compressed=False)
    return nbt


def main():
    region_0 = os.path.join(WORLD_0, 'DIM-1/region', 'r.-1.-1.mca')
    region_1 = os.path.join(WORLD_1, 'DIM-1/region', 'r.-1.-1.mca')
    
    chunk_x, chunk_z = 21, 16
    
    print(f"Loading chunk ({chunk_x}, {chunk_z})")
    nbt_0 = get_chunk_nbt(region_0, chunk_x, chunk_z)
    nbt_1 = get_chunk_nbt(region_1, chunk_x, chunk_z)
    
    print("Canonicalizing...")
    canon_0 = canonicalize_chunk_level2(copy.deepcopy(nbt_0))
    canon_1 = canonicalize_chunk_level2(copy.deepcopy(nbt_1))
    
    # Check _hash_to_block for section Y=0
    level_0 = canon_0.get('Level', canon_0)
    level_1 = canon_1.get('Level', canon_1)
    
    sects_0 = {s.get('Y', s.get('y')): s for s in level_0.get('Sections', [])}
    sects_1 = {s.get('Y', s.get('y')): s for s in level_1.get('Sections', [])}
    
    for y in [0, 1, 7]:
        s0 = sects_0.get(y)
        s1 = sects_1.get(y)
        
        if not s0 or not s1:
            print(f"Y={y}: missing in one chunk")
            continue
        
        h2b_0 = s0.get('_hash_to_block', {})
        h2b_1 = s1.get('_hash_to_block', {})
        
        print(f"\nY={y}:")
        print(f"  World 0 _hash_to_block: {len(h2b_0)} keys: {set(h2b_0.keys())}")
        print(f"  World 1 _hash_to_block: {len(h2b_1)} keys: {set(h2b_1.keys())}")
        
        # Check block_hashes
        bh_0 = s0.get('block_hashes')
        bh_1 = s1.get('block_hashes')
        
        if bh_0 and bh_1:
            data_0 = list(bh_0.data) if hasattr(bh_0, 'data') else list(bh_0)
            data_1 = list(bh_1.data) if hasattr(bh_1, 'data') else list(bh_1)
            
            if data_0 == data_1:
                print(f"  block_hashes: IDENTICAL")
            else:
                diffs = sum(1 for a, b in zip(data_0, data_1) if a != b)
                print(f"  block_hashes: {diffs} differences")
    
    # Compute diff
    print("\n\nComputing diff...")
    diff = compute_nbt_diff(canon_0, canon_1)
    
    # Find BLOCK_CHANGES ops for sections Y=0, 1, 7
    print(f"\nTotal diff operations: {len(diff)}")
    for path, op, value in diff:
        if 'Sections[Y=0]' in path or 'Sections[Y=1]' in path or 'Sections[Y=7]' in path:
            if 'block_hashes' in path:
                if op == DiffOperation.BLOCK_CHANGES:
                    changes = value.get('changes', {})
                    h2b = value.get('hash_to_block', {})
                    print(f"  {path}: BLOCK_CHANGES with {len(changes)} changes, {len(h2b)} mappings")
                else:
                    print(f"  {path}: {op}")
    
    # Apply diff
    print("\n\nApplying diff...")
    restored = apply_nbt_diff(copy.deepcopy(canon_0), diff)
    
    # Check restored _hash_to_block
    level_r = restored.get('Level', restored)
    sects_r = {s.get('Y', s.get('y')): s for s in level_r.get('Sections', [])}
    
    for y in [0, 1, 7]:
        sr = sects_r.get(y)
        s1 = sects_1.get(y)
        
        if not sr:
            print(f"Y={y}: missing in restored")
            continue
        
        h2b_r = sr.get('_hash_to_block', {})
        h2b_1 = s1.get('_hash_to_block', {}) if s1 else {}
        
        print(f"\nY={y} after apply:")
        print(f"  Restored _hash_to_block: {len(h2b_r)} keys")
        print(f"  Expected (World 1): {len(h2b_1)} keys")
        
        missing = set(h2b_1.keys()) - set(h2b_r.keys())
        if missing:
            print(f"  MISSING: {missing}")


def trace_store_retrieval():
    """Trace what happens when we retrieve from the store."""
    from dragonbackup.store_v2 import BackupStoreV2
    from dragonbackup.snapshot_v2 import load_snapshot_v2, _get_chunk_blob_v2
    
    STORE_PATH = os.path.join(os.path.dirname(__file__), '..', 'tmp/test_validation_fix')
    
    store = BackupStoreV2(STORE_PATH)
    
    # Get base chunk (version 0)
    region_key = 'DIM-1/region/r.-1.-1.mca'
    chunk_x, chunk_z = 21, 16
    
    # Get raw base chunk blob from store
    base_blob = store.chunks.get(region_key, chunk_x, chunk_z, 0)
    print(f"Base blob from store: {len(base_blob) if base_blob else 'None'} bytes")
    
    if base_blob:
        raw = decompress_chunk_blob(base_blob)
        _, base_nbt = parse_nbt(raw, compressed=False)
        
        # Check if _hash_to_block is present
        level = base_nbt.get('Level', base_nbt)
        sections = level.get('Sections', [])
        sects = {s.get('Y', s.get('y')): s for s in sections}
        
        print(f"\nBase chunk from store (raw NBT):")
        for y in [0, 1, 7]:
            s = sects.get(y)
            if s:
                palette = s.get('Palette', s.get('palette', []))
                print(f"  Y={y}: Palette has {len(palette)} entries")
                for p in palette:
                    print(f"    - {p.get('Name')}")
        
        # Now canonicalize it and check _hash_to_block
        base_canon = canonicalize_chunk_level2(copy.deepcopy(base_nbt))
        level_c = base_canon.get('Level', base_canon)
        sects_c = {s.get('Y', s.get('y')): s for s in level_c.get('Sections', [])}
        
        print(f"\nBase chunk after canonicalize:")
        for y in [0, 1, 7]:
            s = sects_c.get(y)
            if s:
                h2b = s.get('_hash_to_block', {})
                print(f"  Y={y}: _hash_to_block has {len(h2b)} keys")
                if '-6340158507561754786' in h2b:
                    print(f"    -> HAS hash -6340158507561754786: {h2b['-6340158507561754786'].get('Name')}")
                else:
                    print(f"    -> MISSING hash -6340158507561754786")
    
    store.close()


def check_stored_diff():
    """Check what's in the stored diff for this chunk."""
    from dragonbackup.store_v2 import BackupStoreV2
    from dragonbackup.chunk_diff import deserialize_diff
    
    STORE_PATH = os.path.join(os.path.dirname(__file__), '..', 'tmp/test_validation_fix')
    
    store = BackupStoreV2(STORE_PATH)
    
    region_key = 'DIM-1/region/r.-1.-1.mca'
    chunk_x, chunk_z = 21, 16
    
    # Get the diff data
    is_diff = store.chunks.is_diff(region_key, chunk_x, chunk_z, 1)
    print(f"\n\nChunk version 1 is_diff: {is_diff}")
    
    if is_diff:
        diff_data = store.chunks.get(region_key, chunk_x, chunk_z, 1)
        print(f"Diff data size: {len(diff_data)} bytes")
        
        diff = deserialize_diff(diff_data)
        print(f"Diff has {len(diff.operations)} operations")
        
        # Check BLOCK_CHANGES ops for sections Y=0, 1, 7
        for path, op, value in diff.operations:
            if 'block_hashes' in path and ('Y=0]' in path or 'Y=1]' in path or 'Y=7]' in path):
                if op == DiffOperation.BLOCK_CHANGES:
                    h2b = value.get('hash_to_block', {})
                    changes = value.get('changes', {})
                    print(f"\n{path}: BLOCK_CHANGES")
                    print(f"  changes: {len(changes)} hashes")
                    print(f"  hash_to_block: {len(h2b)} mappings")
                    if '-6340158507561754786' in h2b:
                        print(f"    -> HAS hash -6340158507561754786")
    
    store.close()


def check_original_hash():
    """Check what hash -6340158507561754786 maps to in original World 0."""
    region_0 = os.path.join(WORLD_0, 'DIM-1/region', 'r.-1.-1.mca')
    chunk_x, chunk_z = 21, 16
    
    nbt_0 = get_chunk_nbt(region_0, chunk_x, chunk_z)
    canon_0 = canonicalize_chunk_level2(copy.deepcopy(nbt_0))
    
    level = canon_0.get('Level', canon_0)
    sects = {s.get('Y', s.get('y')): s for s in level.get('Sections', [])}
    
    print("\n\nOriginal World 0 hash mappings:")
    for y in [0, 1, 7]:
        s = sects.get(y)
        if s:
            h2b = s.get('_hash_to_block', {})
            if '-6340158507561754786' in h2b:
                print(f"  Y={y}: hash -6340158507561754786 -> {h2b['-6340158507561754786']}")


def compare_restored_blocks():
    """Compare actual block data between original and restored chunks."""
    from dragonbackup.store_v2 import BackupStoreV2
    from dragonbackup.snapshot_v2 import _get_chunk_blob_v2
    from dragonbackup.chunk_diff import canonicalize_chunk_level2_for_hash
    from dragonbackup.hashing import hash_chunk_canonical
    
    STORE_PATH = os.path.join(os.path.dirname(__file__), '..', 'tmp/test_validation_fix')
    
    # Get original World 1 chunk
    region_1 = os.path.join(WORLD_1, 'DIM-1/region', 'r.-1.-1.mca')
    chunk_x, chunk_z = 21, 16
    
    rf = RegionFile(region_1)
    orig_result = rf.get_chunk_raw(chunk_x, chunk_z)
    orig_blob, _ = orig_result
    
    # Get restored chunk from store
    store = BackupStoreV2(STORE_PATH)
    restored_blob = _get_chunk_blob_v2(store, 'DIM-1/region/r.-1.-1.mca', chunk_x, chunk_z, 1)
    store.close()
    
    if not restored_blob:
        print("Could not get restored chunk")
        return
    
    # Hash both using the validation method
    orig_hash = hash_chunk_canonical(orig_blob, 'aggressive', use_level2=True)
    rest_hash = hash_chunk_canonical(restored_blob, 'aggressive', use_level2=True)
    
    print(f"Original hash: {orig_hash[:16]}...")
    print(f"Restored hash: {rest_hash[:16]}...")
    print(f"Match: {orig_hash == rest_hash}")
    
    if orig_hash != rest_hash:
        # Parse and canonicalize to find differences
        orig_raw = decompress_chunk_blob(orig_blob)
        rest_raw = decompress_chunk_blob(restored_blob)
        
        _, orig_nbt = parse_nbt(orig_raw, compressed=False)
        _, rest_nbt = parse_nbt(rest_raw, compressed=False)
        
        orig_canon = canonicalize_chunk_level2_for_hash(copy.deepcopy(orig_nbt))
        rest_canon = canonicalize_chunk_level2_for_hash(copy.deepcopy(rest_nbt))
        
        orig_level = orig_canon.get('Level', orig_canon)
        rest_level = rest_canon.get('Level', rest_canon)
        
        # Check sections
        orig_sects = {s.get('Y', s.get('y')): s for s in orig_level.get('Sections', [])}
        rest_sects = {s.get('Y', s.get('y')): s for s in rest_level.get('Sections', [])}
        
        print(f"\nOrig sections: {sorted(orig_sects.keys())}")
        print(f"Rest sections: {sorted(rest_sects.keys())}")
        
        # Check all sections for block differences
        total_block_diffs = 0
        for y in sorted(set(orig_sects.keys()) | set(rest_sects.keys())):
            osect = orig_sects.get(y)
            rsect = rest_sects.get(y)
            
            if osect is None or rsect is None:
                print(f"Y={y}: MISSING in {'orig' if osect is None else 'rest'}")
                continue
            
            orig_blocks = osect.get('decoded_blocks', [])
            rest_blocks = rsect.get('decoded_blocks', [])
            
            if orig_blocks != rest_blocks:
                diffs = sum(1 for a, b in zip(orig_blocks, rest_blocks) if a != b)
                print(f"Y={y}: {diffs} block differences")
                total_block_diffs += diffs
        
        if total_block_diffs == 0:
            print("\nNo block differences! Checking other NBT data...")
            
            # Check Level-level keys
            orig_level_keys = set(orig_level.keys())
            rest_level_keys = set(rest_level.keys())
            if orig_level_keys != rest_level_keys:
                print(f"Level keys: +{rest_level_keys - orig_level_keys}, -{orig_level_keys - rest_level_keys}")
            
            # Check each Level key
            for key in sorted(orig_level_keys & rest_level_keys):
                if key in ('Sections', 'sections'):
                    continue  # Already checked
                ov = orig_level[key]
                rv = rest_level[key]
                if ov != rv:
                    print(f"Level.{key}: differs")
                    if isinstance(ov, list) and isinstance(rv, list):
                        print(f"  orig len={len(ov)}, rest len={len(rv)}")


def check_failing_chunk(region_key, cx, cz):
    """Check a specific failing chunk."""
    from dragonbackup.store_v2 import BackupStoreV2
    from dragonbackup.snapshot_v2 import _get_chunk_blob_v2
    from dragonbackup.chunk_diff import canonicalize_chunk_level2_for_hash
    from dragonbackup.hashing import hash_chunk_canonical
    
    STORE_PATH = os.path.join(os.path.dirname(__file__), '..', 'tmp/test_validation_fix')
    
    # Get original World 1 chunk
    dim = ''
    if region_key.startswith('DIM'):
        dim = region_key.split('/')[0] + '/'
    region_file = region_key.split('/')[-1]
    region_path = os.path.join(WORLD_1, dim + 'region', region_file)
    
    rf = RegionFile(region_path)
    orig_result = rf.get_chunk_raw(cx, cz)
    if not orig_result or not orig_result[0]:
        print(f"Could not get original chunk {region_key}:{cx},{cz}")
        return
    orig_blob, _ = orig_result
    
    # Get restored chunk from store
    store = BackupStoreV2(STORE_PATH)
    restored_blob = _get_chunk_blob_v2(store, region_key, cx, cz, 1)
    store.close()
    
    if not restored_blob:
        print(f"Could not get restored chunk {region_key}:{cx},{cz}")
        return
    
    # Hash both
    orig_hash = hash_chunk_canonical(orig_blob, 'aggressive', use_level2=True)
    rest_hash = hash_chunk_canonical(restored_blob, 'aggressive', use_level2=True)
    
    print(f"\n{region_key}:{cx},{cz}")
    print(f"  Match: {orig_hash == rest_hash}")
    
    if orig_hash != rest_hash:
        orig_raw = decompress_chunk_blob(orig_blob)
        rest_raw = decompress_chunk_blob(restored_blob)
        _, orig_nbt = parse_nbt(orig_raw, compressed=False)
        _, rest_nbt = parse_nbt(rest_raw, compressed=False)
        
        orig_canon = canonicalize_chunk_level2_for_hash(copy.deepcopy(orig_nbt))
        rest_canon = canonicalize_chunk_level2_for_hash(copy.deepcopy(rest_nbt))
        
        # Check top-level keys outside Level
        print(f"  Top keys orig: {sorted(orig_canon.keys())}")
        print(f"  Top keys rest: {sorted(rest_canon.keys())}")
        for tkey in set(orig_canon.keys()) | set(rest_canon.keys()):
            if tkey == 'Level':
                continue
            tov = orig_canon.get(tkey)
            trv = rest_canon.get(tkey)
            if tov != trv:
                print(f"  Top.{tkey}: differs")
        
        orig_level = orig_canon.get('Level', orig_canon)
        rest_level = rest_canon.get('Level', rest_canon)
        
        # Check keys
        ok = set(orig_level.keys())
        rk = set(rest_level.keys())
        if ok != rk:
            print(f"  Level keys: +{rk - ok}, -{ok - rk}")
        
        for key in sorted(ok & rk):
            if key in ('Sections', 'sections'):
                continue
            ov = orig_level[key]
            rv = rest_level[key]
            if ov != rv:
                print(f"  Level.{key}: differs")
        
        # Check sections
        orig_sects_list = orig_level.get('Sections', orig_level.get('sections', []))
        rest_sects_list = rest_level.get('Sections', rest_level.get('sections', []))
        print(f"  Orig sections: {len(orig_sects_list)}, Rest sections: {len(rest_sects_list)}")
        
        orig_sects = {s.get('Y', s.get('y')): s for s in orig_sects_list}
        rest_sects = {s.get('Y', s.get('y')): s for s in rest_sects_list}
        
        print(f"  Orig Y values: {sorted(orig_sects.keys())}")
        print(f"  Rest Y values: {sorted(rest_sects.keys())}")
        
        for y in sorted(set(orig_sects.keys()) | set(rest_sects.keys())):
            osect = orig_sects.get(y)
            rsect = rest_sects.get(y)
            if osect is None or rsect is None:
                print(f"  Y={y}: MISSING in {'orig' if osect is None else 'rest'}")
                continue
            for key in set(osect.keys()) | set(rsect.keys()):
                ov = osect.get(key)
                rv = rsect.get(key)
                if ov != rv:
                    print(f"  Y={y}.{key}: differs")
        
        # Serialize both and compare
        from dragonbackup.nbt import serialize_nbt_canonical
        orig_bytes = serialize_nbt_canonical('', orig_canon)
        rest_bytes = serialize_nbt_canonical('', rest_canon)
        print(f"  Serialized sizes: orig={len(orig_bytes)}, rest={len(rest_bytes)}")
        if orig_bytes != rest_bytes:
            # Find first difference
            for i, (a, b) in enumerate(zip(orig_bytes, rest_bytes)):
                if a != b:
                    print(f"  First diff at byte {i}: {a} vs {b}")
                    print(f"  Context: ...{orig_bytes[max(0,i-10):i+10]!r}...")
                    break


if __name__ == '__main__':
    compare_restored_blocks()
    
    # Check other failing chunks
    check_failing_chunk('DIM-1/region/r.-1.-1.mca', 31, 31)
    check_failing_chunk('DIM-1/region/r.-1.0.mca', 31, 4)
