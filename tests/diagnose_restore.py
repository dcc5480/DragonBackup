#!/usr/bin/env python
"""Diagnostic script to identify restore issues."""

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent / 'src'))

from dragonbackup.store import BackupStore
from dragonbackup.snapshot import load_snapshot, resolve_snapshot_hashes
from dragonbackup.hashing import hash_bytes, hash_chunk_content
from dragonbackup.region import RegionFile
import struct

def diagnose_backup(store_path: Path, snapshot_id: str):
    """Diagnose issues with a backup."""
    store = BackupStore(store_path)
    
    print(f"Loading snapshot: {snapshot_id}")
    raw_manifest = load_snapshot(store, snapshot_id)
    manifest = resolve_snapshot_hashes(store, raw_manifest)
    
    print(f"  Regions: {len(manifest.get('regions', {}))}")
    print(f"  Files: {len(manifest.get('other_files', {}))}")
    print(f"  Base: {raw_manifest.get('base_snapshot', 'none')}")
    print()
    
    # Check some chunks
    issues = []
    checked = 0
    
    for region_key, chunks in manifest.get('regions', {}).items():
        if not isinstance(chunks, dict):
            continue
            
        for coord, chunk_hash in chunks.items():
            if checked >= 10:
                break
                
            if chunk_hash == "=":
                print(f"  Unresolved '=' marker at {region_key} {coord}")
                issues.append(f"Unresolved marker: {region_key} {coord}")
                continue
            
            # Try to retrieve the chunk
            blob = store.chunks.get(chunk_hash)
            if blob is None:
                print(f"  MISSING chunk: {region_key} {coord} hash={chunk_hash[:16]}...")
                issues.append(f"Missing chunk: {region_key} {coord}")
                continue
            
            # Verify the blob
            if len(blob) < 5:
                print(f"  TOO SHORT: {region_key} {coord} len={len(blob)}")
                issues.append(f"Too short: {region_key} {coord}")
                continue
            
            length = struct.unpack('>I', blob[:4])[0]
            compression_type = blob[4]
            
            print(f"  OK: {region_key} {coord} len={len(blob)} header_len={length} compression={compression_type}")
            
            # Verify content hash matches
            computed_hash = hash_chunk_content(blob)
            if computed_hash != chunk_hash:
                print(f"    HASH MISMATCH! manifest={chunk_hash[:16]}... computed={computed_hash[:16]}...")
                issues.append(f"Hash mismatch: {region_key} {coord}")
            
            # Try to decompress
            try:
                import zlib
                import gzip
                compressed_data = blob[5:4 + length]
                if compression_type == 1:
                    decompressed = gzip.decompress(compressed_data)
                elif compression_type == 2:
                    decompressed = zlib.decompress(compressed_data)
                elif compression_type == 3:
                    decompressed = compressed_data
                else:
                    print(f"    Unknown compression type: {compression_type}")
                    continue
                print(f"    Decompressed: {len(decompressed)} bytes")
                
                # Try to parse NBT
                from dragonbackup.nbt import parse_nbt
                name, nbt = parse_nbt(decompressed)
                print(f"    NBT root: '{name}', keys: {list(nbt.keys())[:5]}")
                
            except Exception as e:
                print(f"    DECOMPRESSION ERROR: {e}")
                issues.append(f"Decompression error: {region_key} {coord}: {e}")
            
            checked += 1
        
        if checked >= 10:
            break
    
    print()
    if issues:
        print(f"Found {len(issues)} issues:")
        for issue in issues:
            print(f"  - {issue}")
    else:
        print("No issues found in checked chunks.")
    
    return len(issues) == 0


def compare_original_to_stored(world_path: Path, store_path: Path, snapshot_id: str):
    """Compare original chunks to stored chunks."""
    store = BackupStore(store_path)
    raw_manifest = load_snapshot(store, snapshot_id)
    manifest = resolve_snapshot_hashes(store, raw_manifest)
    
    world_path = Path(world_path)
    
    print("Comparing original chunks to stored...")
    
    mismatches = 0
    matches = 0
    
    for region_key, chunks in manifest.get('regions', {}).items():
        if not isinstance(chunks, dict):
            continue
        
        region_path = world_path / region_key
        if not region_path.exists():
            print(f"  Region file not found: {region_path}")
            continue
        
        try:
            region = RegionFile(region_path)
            
            for x, z, chunk in region.iter_chunks():
                coord = f"{x},{z}"
                if coord not in chunks:
                    continue
                
                original_blob = chunk.get_raw_blob()
                stored_hash = chunks[coord]
                
                if stored_hash == "=":
                    continue
                
                stored_blob = store.chunks.get(stored_hash)
                
                if stored_blob is None:
                    print(f"  {region_key} {coord}: stored blob MISSING")
                    mismatches += 1
                    continue
                
                if original_blob != stored_blob:
                    print(f"  {region_key} {coord}: MISMATCH")
                    print(f"    Original: {len(original_blob)} bytes, hash={hash_bytes(original_blob)[:16]}...")
                    print(f"    Stored:   {len(stored_blob)} bytes, hash={hash_bytes(stored_blob)[:16]}...")
                    print(f"    Content hash orig: {hash_chunk_content(original_blob)[:16]}...")
                    print(f"    Content hash stor: {hash_chunk_content(stored_blob)[:16]}...")
                    mismatches += 1
                else:
                    matches += 1
                
                if matches + mismatches >= 20:
                    break
            
        except Exception as e:
            print(f"  Error reading {region_path}: {e}")
        
        if matches + mismatches >= 20:
            break
    
    print(f"\nResults: {matches} matches, {mismatches} mismatches")
    return mismatches == 0


if __name__ == '__main__':
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument('store', type=Path, help='Backup store path')
    parser.add_argument('snapshot', help='Snapshot ID')
    parser.add_argument('--world', type=Path, help='Original world path for comparison')
    args = parser.parse_args()
    
    diagnose_backup(args.store, args.snapshot)
    
    if args.world:
        print("\n" + "="*60 + "\n")
        compare_original_to_stored(args.world, args.store, args.snapshot)
