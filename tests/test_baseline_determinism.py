#!/usr/bin/env python3
"""
Test baseline chunk generation determinism.

Generates the same world twice with identical settings and compares
the resulting chunks to identify non-deterministic fields.

Usage:
    python tests/test_baseline_determinism.py [environment_dir] [--version VERSION]

Examples:
    # Test with vanilla 1.14.1 (auto-detects settings)
    python tests/test_baseline_determinism.py "Sample Environments/vanilla-1141"
    
    # Test with 1.7.10 Forge server environment
    python tests/test_baseline_determinism.py "Sample Environments/Test_1_7_10"
"""

import sys
import os
import shutil
import time
import argparse
from pathlib import Path

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..', 'src'))

from dragonbackup.baseline_gen import (
    detect_environment, generate_baseline, ServerConfig,
    setup_baseline_server, HeadlessServer, _count_region_files
)
from dragonbackup.chunk_ordering import spiral_chunk_order
from dragonbackup.region import RegionFile
from dragonbackup.hashing import hash_bytes, decompress_chunk_blob
from dragonbackup.nbt import parse_nbt


def compare_worlds(world1_dir: str, world2_dir: str, verbose: bool = False):
    """
    Compare two generated worlds chunk by chunk.
    
    Reports:
    - Identical chunks
    - Chunks present in only one world
    - Chunks that differ, with details on what fields differ
    """
    print("\n" + "=" * 60)
    print("Comparing generated worlds")
    print("=" * 60)
    print(f"  World 1: {world1_dir}")
    print(f"  World 2: {world2_dir}")
    
    # Find all region files in both worlds
    regions1 = _find_region_files(world1_dir)
    regions2 = _find_region_files(world2_dir)
    
    all_region_keys = set(regions1.keys()) | set(regions2.keys())
    
    print(f"\n  Region files in World 1: {len(regions1)}")
    print(f"  Region files in World 2: {len(regions2)}")
    print(f"  Total unique regions: {len(all_region_keys)}")
    
    # Compare each region
    total_chunks = 0
    identical_chunks = 0
    different_chunks = 0
    only_in_1 = 0
    only_in_2 = 0
    
    diff_details = []
    
    for region_key in sorted(all_region_keys):
        path1 = regions1.get(region_key)
        path2 = regions2.get(region_key)
        
        if path1 and not path2:
            print(f"  Region {region_key}: only in World 1")
            continue
        elif path2 and not path1:
            print(f"  Region {region_key}: only in World 2")
            continue
        
        # Both exist - compare chunks
        r1 = RegionFile(path1)
        r2 = RegionFile(path2)
        
        # Build chunk maps
        chunks1 = {}
        for x, z, chunk in r1.iter_chunks():
            chunks1[(x, z)] = chunk.get_raw_blob()
        
        chunks2 = {}
        for x, z, chunk in r2.iter_chunks():
            chunks2[(x, z)] = chunk.get_raw_blob()
        
        all_chunk_keys = set(chunks1.keys()) | set(chunks2.keys())
        
        for cx, cz in sorted(all_chunk_keys):
            total_chunks += 1
            blob1 = chunks1.get((cx, cz))
            blob2 = chunks2.get((cx, cz))
            
            if blob1 and not blob2:
                only_in_1 += 1
                if verbose:
                    print(f"    Chunk ({cx}, {cz}): only in World 1")
                continue
            elif blob2 and not blob1:
                only_in_2 += 1
                if verbose:
                    print(f"    Chunk ({cx}, {cz}): only in World 2")
                continue
            
            # Both exist - compare
            hash1 = hash_bytes(blob1)
            hash2 = hash_bytes(blob2)
            
            if hash1 == hash2:
                identical_chunks += 1
            else:
                different_chunks += 1
                
                # Analyze what's different
                if verbose or different_chunks <= 20:
                    diffs = _analyze_chunk_differences(blob1, blob2, cx, cz)
                    diff_details.append(((cx, cz), region_key, diffs))
    
    # Print summary
    print(f"\n{'=' * 60}")
    print(f"Comparison Results:")
    print(f"{'=' * 60}")
    print(f"  Total chunks compared: {total_chunks}")
    print(f"  Identical: {identical_chunks} ({100*identical_chunks/max(total_chunks,1):.1f}%)")
    print(f"  Different: {different_chunks} ({100*different_chunks/max(total_chunks,1):.1f}%)")
    print(f"  Only in World 1: {only_in_1}")
    print(f"  Only in World 2: {only_in_2}")
    
    if diff_details:
        print(f"\nDifference Details (first {min(len(diff_details), 20)}):")
        print("-" * 60)
        
        # Aggregate field differences
        field_diff_counts = {}
        
        for (cx, cz), region_key, diffs in diff_details:
            if verbose:
                print(f"\n  Chunk ({cx}, {cz}) in {region_key}:")
            for field, detail in diffs:
                if verbose:
                    print(f"    {field}: {detail}")
                field_diff_counts[field] = field_diff_counts.get(field, 0) + 1
        
        print(f"\nMost common differing fields:")
        for field, count in sorted(field_diff_counts.items(), key=lambda x: -x[1]):
            pct = 100 * count / different_chunks if different_chunks > 0 else 0
            print(f"  {field}: {count} chunks ({pct:.0f}%)")
    
    return {
        'total': total_chunks,
        'identical': identical_chunks,
        'different': different_chunks,
        'only_in_1': only_in_1,
        'only_in_2': only_in_2,
        'diff_details': diff_details
    }


def _find_region_files(world_dir: str) -> dict:
    """Find all region files in a world directory, keyed by relative path."""
    region_files = {}
    world_path = Path(world_dir)
    
    for mca in world_path.rglob("*.mca"):
        rel_path = str(mca.relative_to(world_path))
        region_files[rel_path] = str(mca)
    
    return region_files


def _analyze_chunk_differences(blob1: bytes, blob2: bytes, cx: int, cz: int) -> list:
    """
    Analyze the differences between two chunk blobs at the NBT level.
    
    Returns a list of (field_path, detail) tuples describing the differences.
    """
    diffs = []
    
    try:
        raw1 = decompress_chunk_blob(blob1)
        raw2 = decompress_chunk_blob(blob2)
        
        if not raw1 or not raw2:
            diffs.append(("(decompress)", "failed to decompress one or both blobs"))
            return diffs
        
        _, nbt1 = parse_nbt(raw1, compressed=False)
        _, nbt2 = parse_nbt(raw2, compressed=False)
        
        # Compare top-level and nested fields
        _compare_nbt(nbt1, nbt2, "", diffs, max_depth=4)
        
    except Exception as e:
        diffs.append(("(parse)", f"error: {e}"))
    
    return diffs


def _compare_nbt(nbt1, nbt2, path: str, diffs: list, max_depth: int = 4, depth: int = 0):
    """Recursively compare two NBT structures and record differences."""
    if depth > max_depth:
        if nbt1 != nbt2:
            diffs.append((path or "(root)", "differs (depth limit reached)"))
        return
    
    if type(nbt1) != type(nbt2):
        diffs.append((path or "(root)", f"type mismatch: {type(nbt1).__name__} vs {type(nbt2).__name__}"))
        return
    
    if isinstance(nbt1, dict):
        keys1 = set(nbt1.keys())
        keys2 = set(nbt2.keys())
        
        for key in keys1 - keys2:
            diffs.append((f"{path}.{key}" if path else key, "only in World 1"))
        for key in keys2 - keys1:
            diffs.append((f"{path}.{key}" if path else key, "only in World 2"))
        
        for key in keys1 & keys2:
            child_path = f"{path}.{key}" if path else key
            _compare_nbt(nbt1[key], nbt2[key], child_path, diffs, max_depth, depth + 1)
    
    elif isinstance(nbt1, list):
        if len(nbt1) != len(nbt2):
            diffs.append((path, f"list length: {len(nbt1)} vs {len(nbt2)}"))
        else:
            for i in range(len(nbt1)):
                _compare_nbt(nbt1[i], nbt2[i], f"{path}[{i}]", diffs, max_depth, depth + 1)
    
    elif hasattr(nbt1, 'data') and hasattr(nbt2, 'data'):
        # Array types (ByteArray, IntArray, LongArray)
        if nbt1.data != nbt2.data:
            diffs.append((path, f"array data differs (len={len(nbt1.data)})"))
    
    else:
        if nbt1 != nbt2:
            val1_str = str(nbt1)[:50]
            val2_str = str(nbt2)[:50]
            diffs.append((path, f"{val1_str} vs {val2_str}"))


def main():
    parser = argparse.ArgumentParser(description="Test baseline chunk generation determinism")
    parser.add_argument("environment", help="Path to environment directory")
    parser.add_argument("--seed", default="12345", help="World seed to use (default: 12345)")
    parser.add_argument("--radius", type=int, default=8, help="Chunk radius to generate (default: 8)")
    parser.add_argument("--java", default="java", help="Path to Java executable")
    parser.add_argument("--timeout", type=float, default=180.0, help="Server startup timeout in seconds (default: 180)")
    parser.add_argument("--verbose", "-v", action="store_true", help="Verbose output")
    parser.add_argument("--keep", action="store_true", help="Keep generated worlds (don't clean up)")
    parser.add_argument("--work-dir", default=None, help="Working directory for server instances")
    args = parser.parse_args()
    
    env_dir = os.path.abspath(args.environment)
    if not os.path.isdir(env_dir):
        print(f"ERROR: Environment directory not found: {env_dir}")
        sys.exit(1)
    
    # Detect environment
    print("Detecting environment...")
    config = detect_environment(env_dir)
    config.seed = args.seed
    config.java_path = args.java
    config.startup_timeout = args.timeout
    print(f"  Version: {config.minecraft_version}")
    print(f"  Forge: {config.is_forge}")
    print(f"  Level type: {config.level_type}")
    print(f"  Using seed: {config.seed}")
    
    # Set up working directories
    work_base = args.work_dir or os.path.join(os.path.dirname(__file__), '..', 'tmp', 'determinism_test')
    work_base = os.path.abspath(work_base)
    
    run1_dir = os.path.join(work_base, "run1")
    run2_dir = os.path.join(work_base, "run2")
    
    # Clean up previous runs
    for d in [run1_dir, run2_dir]:
        if os.path.exists(d):
            print(f"Cleaning up previous run: {d}")
            shutil.rmtree(d)
    
    # Generate chunk order
    chunk_coords = spiral_chunk_order(0, 0, args.radius)
    print(f"\nWill generate {len(chunk_coords)} chunks in spiral order (radius={args.radius})")
    
    # Run 1
    print("\n" + "=" * 60)
    print("RUN 1")
    print("=" * 60)
    
    # Use different ports for run 1 and run 2 to avoid conflicts
    config.server_port = 25599
    config.rcon_port = 25575
    
    result1 = generate_baseline(config, run1_dir, chunk_coords, world_name="baseline_world")
    
    if not result1.success:
        print(f"\nERROR: Run 1 failed: {result1.error}")
        # Check the log file
        log_path = os.path.join(run1_dir, "baseline_gen.log")
        if os.path.exists(log_path):
            print(f"\nLast 30 lines of server log:")
            with open(log_path) as f:
                lines = f.readlines()
                for line in lines[-30:]:
                    print(f"  {line.rstrip()}")
        sys.exit(1)
    
    print(f"\nRun 1 complete: {result1.generation_time:.1f}s")
    
    # Brief pause between runs
    print("\nWaiting 5 seconds before Run 2...")
    time.sleep(5)
    
    # Run 2
    print("\n" + "=" * 60)
    print("RUN 2")
    print("=" * 60)
    
    result2 = generate_baseline(config, run2_dir, chunk_coords, world_name="baseline_world")
    
    if not result2.success:
        print(f"\nERROR: Run 2 failed: {result2.error}")
        log_path = os.path.join(run2_dir, "baseline_gen.log")
        if os.path.exists(log_path):
            print(f"\nLast 30 lines of server log:")
            with open(log_path) as f:
                lines = f.readlines()
                for line in lines[-30:]:
                    print(f"  {line.rstrip()}")
        sys.exit(1)
    
    print(f"\nRun 2 complete: {result2.generation_time:.1f}s")
    
    # Compare results
    comparison = compare_worlds(result1.world_dir, result2.world_dir, verbose=args.verbose)
    
    # Clean up unless --keep was specified
    if not args.keep:
        print(f"\nCleaning up working directories...")
        shutil.rmtree(work_base, ignore_errors=True)
    else:
        print(f"\nKeeping generated worlds in: {work_base}")
    
    # Final verdict
    print(f"\n{'=' * 60}")
    if comparison['different'] == 0 and comparison['only_in_1'] == 0 and comparison['only_in_2'] == 0:
        print("RESULT: FULLY DETERMINISTIC")
        print("All chunks are identical between the two runs!")
    else:
        print("RESULT: NON-DETERMINISTIC FIELDS DETECTED")
        print(f"  {comparison['different']} chunks differ")
        print(f"  {comparison['only_in_1']} chunks only in Run 1")
        print(f"  {comparison['only_in_2']} chunks only in Run 2")
    print("=" * 60)


if __name__ == "__main__":
    main()
