#!/usr/bin/env python3
"""Debug hash mismatches after diff apply + reencode cycle."""
import os
import sys
import copy

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.region import RegionFile
from dragonbackup.nbt import parse_nbt, serialize_nbt
from dragonbackup.hashing import hash_chunk_canonical, decompress_chunk_blob
from dragonbackup.chunk_diff import (
    canonicalize_chunk_level2,
    canonicalize_chunk_level2_for_hash,
    compute_nbt_diff,
    apply_nbt_diff,
    _reencode_blocks,
    serialize_diff,
    deserialize_diff,
    ChunkDiff
)
import zlib
import struct

BASE_PATH = os.path.join(os.path.dirname(__file__), '..', 'Sample Worlds/Tests/vanilla-1.14.1')
WORLD_0 = os.path.join(BASE_PATH, 'Test-1_14_1-0')
WORLD_1 = os.path.join(BASE_PATH, 'Test-1_14_1-1')
WORLD_2 = os.path.join(BASE_PATH, 'Test-1_14_1-2')


def make_blob(nbt_data):
    """Serialize NBT to a chunk blob format."""
    raw = serialize_nbt('', nbt_data, compress=False)
    compressed = zlib.compress(raw)
    return struct.pack('>I', len(compressed) + 1) + bytes([2]) + compressed


def test_diff_apply_hash_consistency():
    """Test if applying diff and reencoding produces consistent hashes."""
    print("=" * 60)
    print("Diff Apply + Reencode Hash Consistency Test")
    print("=" * 60)
    
    region_0 = os.path.join(WORLD_0, 'region', 'r.0.0.mca')
    region_1 = os.path.join(WORLD_1, 'region', 'r.0.0.mca')
    
    rf_0 = RegionFile(region_0)
    rf_1 = RegionFile(region_1)
    
    consistent = 0
    inconsistent = 0
    
    for x in range(32):
        for z in range(32):
            result_0 = rf_0.get_chunk_raw(x, z)
            result_1 = rf_1.get_chunk_raw(x, z)
            
            if not result_0 or not result_1:
                continue
            
            blob_0, _ = result_0
            blob_1, _ = result_1
            
            # Get hash of original world 1 chunk
            hash_original = hash_chunk_canonical(blob_1, 'aggressive', use_level2=True)
            
            # Simulate diff application: 
            # 1. Canonicalize both
            raw_0 = decompress_chunk_blob(blob_0)
            raw_1 = decompress_chunk_blob(blob_1)
            _, nbt_0 = parse_nbt(raw_0, compressed=False)
            _, nbt_1 = parse_nbt(raw_1, compressed=False)
            
            canon_0 = canonicalize_chunk_level2(copy.deepcopy(nbt_0))
            canon_1 = canonicalize_chunk_level2(copy.deepcopy(nbt_1))
            
            # 2. Compute diff
            diff_ops = compute_nbt_diff(canon_0, canon_1)
            
            # 3. Apply diff to get restored chunk
            restored = apply_nbt_diff(copy.deepcopy(canon_0), diff_ops)
            
            # 4. Reencode
            reencoded = _reencode_blocks(restored)
            
            # 5. Make blob and hash
            restored_blob = make_blob(reencoded)
            hash_restored = hash_chunk_canonical(restored_blob, 'aggressive', use_level2=True)
            
            if hash_original == hash_restored:
                consistent += 1
            else:
                inconsistent += 1
                if inconsistent <= 3:
                    print(f"\nChunk ({x},{z}): Hash mismatch!")
                    print(f"  Original:  {hash_original[:16]}...")
                    print(f"  Restored:  {hash_restored[:16]}...")
                    
                    # Debug: compare canonicalized forms
                    _, nbt_orig = parse_nbt(decompress_chunk_blob(blob_1), compressed=False)
                    _, nbt_rest = parse_nbt(decompress_chunk_blob(restored_blob), compressed=False)
                    
                    canon_orig = canonicalize_chunk_level2_for_hash(nbt_orig)
                    canon_rest = canonicalize_chunk_level2_for_hash(nbt_rest)
                    
                    # Compare sections
                    level_orig = canon_orig.get('Level', canon_orig)
                    level_rest = canon_rest.get('Level', canon_rest)
                    
                    sects_orig = level_orig.get('Sections', level_orig.get('sections', []))
                    sects_rest = level_rest.get('Sections', level_rest.get('sections', []))
                    
                    print(f"  Section counts: orig={len(sects_orig)}, rest={len(sects_rest)}")
                    
                    for so in sects_orig:
                        y = so.get('Y', so.get('y'))
                        db_orig = so.get('decoded_blocks')
                        
                        sr = next((s for s in sects_rest if s.get('Y', s.get('y')) == y), None)
                        db_rest = sr.get('decoded_blocks') if sr else None
                        
                        if db_orig is not None and db_rest is not None:
                            do = list(db_orig.data) if hasattr(db_orig, 'data') else list(db_orig)
                            dr = list(db_rest.data) if hasattr(db_rest, 'data') else list(db_rest)
                            
                            if do != dr:
                                diffs = sum(1 for a, b in zip(do, dr) if a != b)
                                print(f"    Section Y={y}: {diffs} block hash differences")
                        
                        # Check other keys
                        keys_orig = set(so.keys())
                        keys_rest = set(sr.keys()) if sr else set()
                        if keys_orig != keys_rest:
                            print(f"    Section Y={y}: Key diff - orig has {keys_orig - keys_rest}, rest has {keys_rest - keys_orig}")
                    
                    # Check for sections only in restored
                    ys_orig = {s.get('Y', s.get('y')) for s in sects_orig}
                    ys_rest = {s.get('Y', s.get('y')) for s in sects_rest}
                    if ys_orig != ys_rest:
                        print(f"  Section Y diff: orig has {ys_orig - ys_rest}, rest has {ys_rest - ys_orig}")
                    
                    # Compare Level keys
                    level_keys_orig = set(level_orig.keys())
                    level_keys_rest = set(level_rest.keys())
                    if level_keys_orig != level_keys_rest:
                        print(f"  Level key diff: orig has {level_keys_orig - level_keys_rest}, rest has {level_keys_rest - level_keys_orig}")
    
    print(f"\n\nResults: {consistent} consistent, {inconsistent} inconsistent")
    return consistent, inconsistent


def test_canonicalization_equivalence():
    """Test if canonicalize_chunk_level2 and canonicalize_chunk_level2_for_hash produce equivalent decoded_blocks."""
    print("\n" + "=" * 60)
    print("Canonicalization Equivalence Test")
    print("=" * 60)
    
    region_0 = os.path.join(WORLD_0, 'region', 'r.0.0.mca')
    rf = RegionFile(region_0)
    
    equivalent = 0
    different = 0
    
    for x in range(10):
        for z in range(10):
            result = rf.get_chunk_raw(x, z)
            if not result:
                continue
            
            blob, _ = result
            raw = decompress_chunk_blob(blob)
            _, nbt = parse_nbt(raw, compressed=False)
            
            # canonicalize_chunk_level2 produces block_hashes
            canon_l2 = canonicalize_chunk_level2(copy.deepcopy(nbt))
            
            # canonicalize_chunk_level2_for_hash produces decoded_blocks
            canon_hash = canonicalize_chunk_level2_for_hash(copy.deepcopy(nbt))
            
            level_l2 = canon_l2.get('Level', canon_l2)
            level_hash = canon_hash.get('Level', canon_hash)
            
            sects_l2 = level_l2.get('Sections', level_l2.get('sections', []))
            sects_hash = level_hash.get('Sections', level_hash.get('sections', []))
            
            chunk_eq = True
            for s_l2 in sects_l2:
                y = s_l2.get('Y', s_l2.get('y'))
                bh = s_l2.get('block_hashes')
                
                s_hash = next((s for s in sects_hash if s.get('Y', s.get('y')) == y), None)
                db = s_hash.get('decoded_blocks') if s_hash else None
                
                if bh is not None and db is not None:
                    bh_list = list(bh.data) if hasattr(bh, 'data') else list(bh)
                    db_list = list(db.data) if hasattr(db, 'data') else list(db)
                    
                    if bh_list != db_list:
                        chunk_eq = False
                        if different < 3:
                            print(f"Chunk ({x},{z}) Section Y={y}: block_hashes != decoded_blocks")
            
            if chunk_eq:
                equivalent += 1
            else:
                different += 1
    
    print(f"\nResults: {equivalent} equivalent, {different} different")


if __name__ == '__main__':
    test_diff_apply_hash_consistency()
    test_canonicalization_equivalence()
