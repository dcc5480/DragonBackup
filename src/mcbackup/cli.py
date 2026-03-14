"""
Command-line interface for Minecraft world backup system.

Commands:
- backup: Create a snapshot of a world
- restore: Restore a world from a snapshot
- list: List all snapshots
- compare: Compare two snapshots
- verify: Verify snapshot integrity
- stats: Show store statistics
"""

import argparse
import json
import sys
from pathlib import Path

from .store import BackupStore
from .store_v2 import BackupStoreV2
from .snapshot import create_snapshot, list_snapshots, compare_snapshots, load_snapshot, get_latest_snapshot
from .snapshot_v2 import create_snapshot_v2, list_snapshots_v2, load_snapshot_v2
from .restore import restore_snapshot, verify_snapshot
from .restore_v2 import restore_snapshot_v2, verify_snapshot_v2
from .validate import validate_snapshot_v2
from .normalize import NormalizeProfile, parse_compression_choice, COMPRESSION_CHOICES, normalize_chunk_blob


def cmd_backup(args):
    """Create a snapshot of a Minecraft world."""
    normalize = NormalizeProfile(args.normalize)
    
    if args.v1:
        # V1 hash-based storage
        store = BackupStore(args.store)
        
        # Determine base snapshot
        if args.no_base:
            base_snapshot = None
        elif args.base:
            base_snapshot = args.base
        else:
            base_snapshot = get_latest_snapshot(store)
        
        snapshot_id = create_snapshot(
            args.world,
            store,
            name=args.name,
            normalize=normalize,
            base_snapshot=base_snapshot,
            enable_diffs=not args.disable_diffs,
            diff_normalize=args.diff_normalize,
            diff_threshold=args.diff_threshold,
            verbose=not args.quiet
        )
        if not args.quiet:
            print(f"\nSnapshot ID: {snapshot_id}")
    else:
        # V2 version-based storage (default)
        store = BackupStoreV2(args.store, store_uncompressed=args.store_uncompressed)
        
        version = create_snapshot_v2(
            args.world,
            store,
            name=args.name,
            normalize=normalize,
            enable_diffs=not args.disable_diffs,
            diff_normalize=args.diff_normalize,
            diff_threshold=args.diff_threshold,
            verbose=not args.quiet
        )
        if not args.quiet:
            print(f"\nSnapshot version: {version}")
        
        # Run validation if requested
        if args.validate:
            if not args.quiet:
                print(f"\nValidating snapshot {version}...")
            
            # Initialize tag tracker if requested
            tag_tracker = None
            if getattr(args, 'track_tags', None):
                from .tag_tracker import TagTracker
                tag_depth = getattr(args, 'tag_depth', 1)
                tag_tracker = TagTracker(name_depth=tag_depth)
                if not args.quiet:
                    print(f"Tag tracking enabled (depth={tag_depth}), output: {args.track_tags}")
            
            result = validate_snapshot_v2(
                store, version, args.world,
                verbose=not args.quiet,
                max_errors=10,
                tag_tracker=tag_tracker
            )
            
            # Write tag tracking report if enabled
            if tag_tracker and args.track_tags:
                tag_tracker.write_report(args.track_tags)
                if not args.quiet:
                    print(f"Tag tracking report written to: {args.track_tags}")
            
            if not args.quiet:
                print(f"\nValidation {'PASSED' if result['valid'] else 'FAILED'}")
                print(f"  Chunks: {result['chunks_valid']}/{result['chunks_total']} valid")
                if result['chunks_invalid'] > 0:
                    for err in result['chunk_errors'][:5]:
                        print(f"    - {err}")
                    if len(result['chunk_errors']) > 5:
                        print(f"    ... and {len(result['chunk_errors']) - 5} more")
                
                # Show file validation results
                print(f"  Files: {result['files_valid']}/{result['files_total']} valid")
                nbt_total = result.get('nbt_files_total', 0)
                nbt_valid = result.get('nbt_files_valid', 0)
                if nbt_total > 0:
                    print(f"    NBT files: {nbt_valid}/{nbt_total} valid")
                    for err in result.get('nbt_file_errors', [])[:3]:
                        print(f"      - {err}")
                bin_total = result.get('binary_files_total', 0)
                bin_valid = result.get('binary_files_valid', 0)
                if bin_total > 0:
                    print(f"    Binary files: {bin_valid}/{bin_total} valid")
                    for err in result.get('binary_file_errors', [])[:3]:
                        print(f"      - {err}")
                
                # Show files missing in original (in manifest but not in world)
                missing_in_orig = result.get('files_missing_in_original', [])
                if missing_in_orig:
                    print(f"  Files in backup but not in original world: {len(missing_in_orig)}")
                    for f in missing_in_orig[:10]:
                        print(f"    - {f}")
                    if len(missing_in_orig) > 10:
                        print(f"    ... and {len(missing_in_orig) - 10} more")
            
            if not result['valid']:
                store.close()
                return 1
        
        store.close()
    return 0


def cmd_restore(args):
    """Restore a world from a snapshot."""
    if args.v1:
        store = BackupStore(args.store)
        success = restore_snapshot(
            store,
            args.snapshot,
            args.output,
            regions=args.region,
            verbose=not args.quiet
        )
    else:
        # V2 (default) uses integer version numbers
        store = BackupStoreV2(args.store)
        try:
            version = int(args.snapshot)
        except ValueError:
            print(f"Error: V2 requires integer version number, got: {args.snapshot}", file=sys.stderr)
            return 1
        success = restore_snapshot_v2(
            store,
            version,
            args.output,
            regions=args.region,
            verbose=not args.quiet
        )
        store.close()
    return 0 if success else 1


def format_size(size_bytes: int) -> str:
    """Format size in human-readable units."""
    if size_bytes < 1024:
        return f"{size_bytes}B"
    elif size_bytes < 1024 * 1024:
        return f"{size_bytes / 1024:.1f}KB"
    else:
        return f"{size_bytes / 1024 / 1024:.2f}MB"


def cmd_list(args):
    """List all snapshots in the store."""
    if args.v1:
        store = BackupStore(args.store)
        snapshots = list_snapshots(store, verbose=args.verbose)
        
        if args.json:
            print(json.dumps(snapshots, indent=2))
        else:
            if not snapshots:
                print("No snapshots found.")
                return 0
            
            print(f"{'ID':<24} {'Name':<15} {'Profile':<10} {'Chunks':>8} {'Added':>6} {'Upd':>5} {'Diff':>5} {'Size':>10}")
            print("-" * 95)
            for s in snapshots:
                name = (s.get('name') or '')[:15]
                profile = s.get('normalize_profile', 'strict')[:10]
                total_size = s.get('total_new_size', 0)
                added = s.get('added_chunks', 0)
                updated = s.get('updated_chunks', 0)
                diff_chunks = s.get('diff_chunks', 0)
                print(f"{s['snapshot_id']:<24} {name:<15} {profile:<10} {s.get('chunks', 0):>8} {added:>6} {updated:>5} {diff_chunks:>5} {format_size(total_size):>10}")
            
            total_all = sum(s.get('total_new_size', 0) for s in snapshots)
            print("-" * 95)
            print(f"{'Total':<24} {'':<15} {'':<10} {'':<8} {'':<6} {'':<5} {'':<5} {format_size(total_all):>10}")
    else:
        # V2 (default)
        store = BackupStoreV2(args.store)
        snapshots = list_snapshots_v2(store, verbose=args.verbose)
        store.close()
        
        if args.json:
            print(json.dumps(snapshots, indent=2))
        else:
            if not snapshots:
                print("No snapshots found.")
                return 0
            
            print(f"{'Ver':<5} {'Name':<15} {'Profile':<12} {'Chunks':>7} {'Added':>6} {'Upd':>4} {'Diff':>5}   {'Files':>5} {'Add':>4} {'Upd':>4} {'Diff':>4} {'Size':>10}")
            print("-" * 100)
            for s in snapshots:
                name = (s.get('name') or '')[:15]
                profile = s.get('normalize_profile', 'strict')[:12]
                total_size = s.get('total_new_size', 0)
                added = s.get('added_chunks', 0)
                updated = s.get('updated_chunks', 0)
                diff_chunks = s.get('diff_chunks', 0)
                files = s.get('files', 0)
                added_files = s.get('added_files', 0)
                updated_files = s.get('updated_files', 0)
                diff_files = s.get('diff_files', 0)
                print(f"{s['version']:<5} {name:<15} {profile:<12} {s.get('chunks', 0):>7} {added:>6} {updated:>4} {diff_chunks:>5}   {files:>5} {added_files:>4} {updated_files:>4} {diff_files:>4} {format_size(total_size):>10}")
            
            total_all = sum(s.get('total_new_size', 0) for s in snapshots)
            print("-" * 100)
            print(f"{'Total':<5} {'':<15} {'':<12} {'':<7} {'':<6} {'':<4} {'':<5}   {'':<5} {'':<4} {'':<4} {'':<4} {format_size(total_all):>10}")
    
    return 0


def cmd_compare(args):
    """Compare two snapshots."""
    store = BackupStore(args.store)
    result = compare_snapshots(store, args.snapshot1, args.snapshot2)
    
    if args.json:
        print(json.dumps(result, indent=2))
    else:
        print(f"Comparing {args.snapshot1} -> {args.snapshot2}")
        print()
        print("Regions:")
        print(f"  Added: {len(result['regions']['added'])}")
        print(f"  Removed: {len(result['regions']['removed'])}")
        print(f"  Modified: {len(result['regions']['modified'])}")
        print(f"  Unchanged: {len(result['regions']['unchanged'])}")
        print()
        print("Chunks:")
        print(f"  Added: {result['chunks']['added']}")
        print(f"  Removed: {result['chunks']['removed']}")
        print(f"  Modified: {result['chunks']['modified']}")
        print(f"  Unchanged: {result['chunks']['unchanged']}")
        print()
        print("Files:")
        print(f"  Added: {len(result['files']['added'])}")
        print(f"  Removed: {len(result['files']['removed'])}")
        print(f"  Modified: {len(result['files']['modified'])}")
        print(f"  Unchanged: {len(result['files']['unchanged'])}")
    
    return 0


def cmd_verify(args):
    """Verify snapshot integrity."""
    if args.v1:
        store = BackupStore(args.store)
        result = verify_snapshot(store, args.snapshot, verbose=not args.quiet)
    else:
        # V2 (default)
        store = BackupStoreV2(args.store)
        try:
            version = int(args.snapshot)
        except ValueError:
            print(f"Error: V2 requires integer version number, got: {args.snapshot}", file=sys.stderr)
            return 1
        result = verify_snapshot_v2(store, version, verbose=not args.quiet)
        store.close()
    
    if args.json:
        print(json.dumps(result, indent=2))
    
    return 0 if result['valid'] else 1


def cmd_validate(args):
    """Validate snapshot against original world for semantic equivalence."""
    if args.v1:
        print("Error: Validate command only supports V2 stores", file=sys.stderr)
        return 1
    
    store = BackupStoreV2(args.store)
    try:
        version = int(args.snapshot)
    except ValueError:
        print(f"Error: V2 requires integer version number, got: {args.snapshot}", file=sys.stderr)
        return 1
    
    original_world = Path(args.world)
    if not original_world.exists():
        print(f"Error: Original world not found: {original_world}", file=sys.stderr)
        return 1
    
    # Initialize tag tracker if requested
    tag_tracker = None
    if args.track_tags:
        from .tag_tracker import TagTracker
        tag_tracker = TagTracker(name_depth=args.tag_depth)
        if not args.quiet:
            print(f"Tag tracking enabled (depth={args.tag_depth}), output: {args.track_tags}")
    
    if not args.quiet:
        print(f"Validating snapshot {version} against {original_world}...")
    
    result = validate_snapshot_v2(
        store, version, original_world,
        verbose=not args.quiet,
        max_errors=args.max_errors,
        tag_tracker=tag_tracker
    )
    store.close()
    
    # Write tag tracking report if enabled
    if tag_tracker and args.track_tags:
        tag_tracker.write_report(args.track_tags)
        if not args.quiet:
            print(f"\nTag tracking report written to: {args.track_tags}")
    
    if args.json:
        print(json.dumps(result, indent=2))
    else:
        print(f"\nValidation {'PASSED' if result['valid'] else 'FAILED'}")
        print(f"  Normalization profile: {result.get('normalize_profile', 'unknown')}")
        print(f"  Chunks: {result['chunks_valid']}/{result['chunks_total']} valid")
        if result['chunks_invalid'] > 0:
            print(f"  Invalid chunks: {result['chunks_invalid']}")
            for err in result['chunk_errors'][:5]:
                print(f"    - {err}")
            if len(result['chunk_errors']) > 5:
                print(f"    ... and {len(result['chunk_errors']) - 5} more")
        
        print(f"  Files: {result['files_valid']}/{result['files_total']} valid")
        
        # Show NBT file details
        nbt_total = result.get('nbt_files_total', 0)
        nbt_valid = result.get('nbt_files_valid', 0)
        nbt_invalid = result.get('nbt_files_invalid', 0)
        if nbt_total > 0:
            print(f"    NBT files: {nbt_valid}/{nbt_total} valid")
            if nbt_invalid > 0:
                for err in result.get('nbt_file_errors', [])[:3]:
                    print(f"      - {err}")
                if len(result.get('nbt_file_errors', [])) > 3:
                    print(f"      ... and {len(result['nbt_file_errors']) - 3} more")
        
        # Show binary file details
        bin_total = result.get('binary_files_total', 0)
        bin_valid = result.get('binary_files_valid', 0)
        bin_invalid = result.get('binary_files_invalid', 0)
        if bin_total > 0:
            print(f"    Binary files: {bin_valid}/{bin_total} valid")
            if bin_invalid > 0:
                for err in result.get('binary_file_errors', [])[:3]:
                    print(f"      - {err}")
                if len(result.get('binary_file_errors', [])) > 3:
                    print(f"      ... and {len(result['binary_file_errors']) - 3} more")
        
        # Show files missing in original (in manifest but not in world)
        missing_in_orig = result.get('files_missing_in_original', [])
        if missing_in_orig:
            print(f"  Files in backup but not in original world: {len(missing_in_orig)}")
            for f in missing_in_orig[:20]:
                print(f"    - {f}")
            if len(missing_in_orig) > 20:
                print(f"    ... and {len(missing_in_orig) - 20} more")
    
    return 0 if result['valid'] else 1


def cmd_stats(args):
    """Show store statistics."""
    if args.v1:
        store = BackupStore(args.store)
        stats = store.stats()
        
        # Calculate manifest sizes
        snapshots = list_snapshots(store)
        total_manifest_size = sum(s.get('manifest_size', 0) for s in snapshots)
        total_new_files_size = sum(s.get('new_files_size', 0) for s in snapshots)
        
        stats['manifests_size'] = total_manifest_size
        stats['files_size'] = store.files.total_size() if hasattr(store.files, 'total_size') else 0
        
        if args.json:
            print(json.dumps(stats, indent=2))
        else:
            total_size = stats['chunks_size'] + stats.get('diffs_size', 0) + stats.get('files_size', 0) + total_manifest_size
            print(f"Backup Store (V1): {args.store}")
            print(f"  Snapshots: {stats['snapshots']}")
            print(f"  Unique chunks: {stats['chunks']} ({format_size(stats['chunks_size'])})")
            print(f"  Stored diffs: {stats.get('diffs', 0)} ({format_size(stats.get('diffs_size', 0))})")
            print(f"  Unique files: {stats['files']} ({format_size(stats.get('files_size', 0))})")
            print(f"  Manifests: {format_size(total_manifest_size)}")
            print(f"  Total store size: {format_size(total_size)}")
    else:
        # V2 (default)
        store = BackupStoreV2(args.store)
        stats = store.stats()
        
        # Calculate manifest sizes
        snapshots = list_snapshots_v2(store)
        total_manifest_size = sum(s.get('manifest_size', 0) for s in snapshots)
        stats['manifests_size'] = total_manifest_size
        store.close()
        
        if args.json:
            print(json.dumps(stats, indent=2))
        else:
            total_size = stats['chunks_size'] + stats.get('files_size', 0) + total_manifest_size
            print(f"Backup Store (V2): {args.store}")
            print(f"  Snapshots: {stats['snapshots']}")
            print(f"  Regions: {stats['regions']}")
            print(f"  Chunk versions: {stats['chunk_versions']} ({format_size(stats['chunks_size'])})")
            print(f"  File versions: {stats['file_versions']} ({format_size(stats['files_size'])})")
            print(f"  Manifests: {format_size(total_manifest_size)}")
            print(f"  Total store size: {format_size(total_size)}")
    
    return 0


def cmd_info(args):
    """Show detailed snapshot information."""
    if args.v1:
        store = BackupStore(args.store)
        manifest = load_snapshot(store, args.snapshot)
        
        if args.json:
            print(json.dumps(manifest, indent=2))
        else:
            stats = manifest.get('stats', {})
            new_chunks_size = stats.get('new_chunks_size', 0)
            new_files_size = stats.get('new_files_size', 0)
            manifest_size = stats.get('manifest_size', 0)
            total_size = new_chunks_size + new_files_size + manifest_size
            
            print(f"Snapshot: {manifest['snapshot_id']}")
            print(f"  Name: {manifest.get('name') or '(none)'}")
            print(f"  World: {manifest.get('world_name')}")
            print(f"  Minecraft: {manifest.get('minecraft_version')}")
            print(f"  Created: {manifest.get('created_at')}")
            print(f"  Normalize: {manifest.get('normalize_profile', 'strict')}")
            if manifest.get('base_snapshot'):
                print(f"  Base: {manifest.get('base_snapshot')}")
            print(f"  Regions: {len(manifest.get('regions', {}))}")
            added_chunks = stats.get('added_chunks', 0)
            added_chunks_size = stats.get('added_chunks_size', 0)
            updated_chunks = stats.get('updated_chunks', 0)
            updated_chunks_size = stats.get('updated_chunks_size', 0)
            diff_chunks = stats.get('diff_chunks', 0)
            diff_chunks_size = stats.get('diff_chunks_size', 0)
            print(f"  Total chunks: {stats.get('total_chunks', 0)}")
            if added_chunks > 0:
                print(f"  Added chunks: {added_chunks} ({format_size(added_chunks_size)})")
            if updated_chunks > 0:
                print(f"  Updated chunks: {updated_chunks} ({format_size(updated_chunks_size)})")
            if diff_chunks > 0 or manifest.get('enable_diffs'):
                print(f"  Diff chunks: {diff_chunks} ({format_size(diff_chunks_size)})")
            print(f"  Total files: {stats.get('total_files', 0)}")
            print(f"  New files: {stats.get('new_files', 0)} ({format_size(new_files_size)})")
            print(f"  Manifest size: {format_size(manifest_size)}")
            total_size = added_chunks_size + updated_chunks_size + diff_chunks_size + new_files_size + manifest_size
            print(f"  Total new storage: {format_size(total_size)}")
    else:
        # V2 (default)
        store = BackupStoreV2(args.store)
        try:
            version = int(args.snapshot)
        except ValueError:
            print(f"Error: V2 requires integer version number, got: {args.snapshot}", file=sys.stderr)
            return 1
        manifest = load_snapshot_v2(store, version)
        store.close()
        
        if args.json:
            print(json.dumps(manifest, indent=2))
        else:
            stats = manifest.get('stats', {})
            added_chunks_size = stats.get('added_chunks_size', 0)
            updated_chunks_size = stats.get('updated_chunks_size', 0)
            diff_chunks_size = stats.get('diff_chunks_size', 0)
            new_files_size = stats.get('new_files_size', 0)
            manifest_size = stats.get('manifest_size', 0)
            
            print(f"Snapshot: version {manifest['version']}")
            print(f"  Name: {manifest.get('name') or '(none)'}")
            print(f"  World: {manifest.get('world_name')}")
            print(f"  Minecraft: {manifest.get('minecraft_version')}")
            print(f"  Created: {manifest.get('created_at')}")
            print(f"  Normalize: {manifest.get('normalize_profile', 'strict')}")
            print(f"  Diffs: {'enabled' if manifest.get('enable_diffs') else 'disabled'}")
            print(f"  Regions: {len(manifest.get('regions', {}))}")
            print(f"  Total chunks: {stats.get('total_chunks', 0)}")
            if stats.get('added_chunks', 0) > 0:
                print(f"  Added chunks: {stats['added_chunks']} ({format_size(added_chunks_size)})")
            if stats.get('updated_chunks', 0) > 0:
                print(f"  Updated chunks: {stats['updated_chunks']} ({format_size(updated_chunks_size)})")
            if stats.get('diff_chunks', 0) > 0:
                print(f"  Diff chunks: {stats['diff_chunks']} ({format_size(diff_chunks_size)})")
            if stats.get('unchanged_chunks', 0) > 0:
                print(f"  Unchanged chunks: {stats['unchanged_chunks']}")
            print(f"  Total files: {stats.get('total_files', 0)}")
            added_files = stats.get('added_files', stats.get('new_files', 0))
            added_files_size = stats.get('added_files_size', new_files_size)
            updated_files = stats.get('updated_files', 0)
            updated_files_size = stats.get('updated_files_size', 0)
            diff_files = stats.get('diff_files', 0)
            diff_files_size = stats.get('diff_files_size', 0)
            if added_files > 0:
                print(f"  Added files: {added_files} ({format_size(added_files_size)})")
            if updated_files > 0:
                print(f"  Updated files: {updated_files} ({format_size(updated_files_size)})")
            if diff_files > 0:
                print(f"  Diff files: {diff_files} ({format_size(diff_files_size)})")
            if stats.get('unchanged_files', 0) > 0:
                print(f"  Unchanged files: {stats['unchanged_files']}")
            print(f"  Manifest size: {format_size(manifest_size)}")
            total_files_size = added_files_size + updated_files_size + diff_files_size
            total_size = added_chunks_size + updated_chunks_size + diff_chunks_size + total_files_size + manifest_size
            print(f"  Total new storage: {format_size(total_size)}")
    
    return 0


def cmd_recompress(args):
    """Recompress all chunks in the store to a different compression format."""
    from .normalize import normalize_chunk_blob, NormalizeProfile
    
    store = BackupStore(args.store)
    target_compression = parse_compression_choice(args.target)
    
    if target_compression is None:
        print("Error: Cannot recompress to 'original' - specify zlib, gzip, none, or lz4", file=sys.stderr)
        return 1
    
    chunks = list(store.chunks.list_hashes())
    total = len(chunks)
    
    if not args.quiet:
        print(f"Recompressing {total} chunks to {args.target}...", file=sys.stderr)
    
    recompressed = 0
    skipped = 0
    errors = 0
    old_size = 0
    new_size = 0
    
    for i, chunk_hash in enumerate(chunks):
        if not args.quiet and (i + 1) % 1000 == 0:
            print(f"  Progress: {i + 1}/{total}", file=sys.stderr)
        
        try:
            # Get original chunk
            original_blob = store.chunks.get(chunk_hash)
            if original_blob is None:
                errors += 1
                continue
            
            old_size += len(original_blob)
            
            # Recompress (using strict profile to only change compression)
            new_blob = normalize_chunk_blob(original_blob, NormalizeProfile.STRICT, target_compression)
            new_size += len(new_blob)
            
            # Only update if actually changed
            if new_blob != original_blob:
                # Update in-place (content hash stays the same)
                store.chunks.update(chunk_hash, new_blob)
                recompressed += 1
            else:
                skipped += 1
                
        except Exception as e:
            if not args.quiet:
                print(f"  Error processing {chunk_hash}: {e}", file=sys.stderr)
            errors += 1
    
    if not args.quiet:
        print(f"\nRecompression complete:", file=sys.stderr)
        print(f"  Recompressed: {recompressed}", file=sys.stderr)
        print(f"  Skipped (unchanged): {skipped}", file=sys.stderr)
        print(f"  Errors: {errors}", file=sys.stderr)
        print(f"  Old total size: {format_size(old_size)}", file=sys.stderr)
        print(f"  New total size: {format_size(new_size)}", file=sys.stderr)
        if old_size > 0:
            ratio = new_size / old_size * 100
            print(f"  Ratio: {ratio:.1f}%", file=sys.stderr)
    
    if args.json:
        print(json.dumps({
            "recompressed": recompressed,
            "skipped": skipped,
            "errors": errors,
            "old_size": old_size,
            "new_size": new_size,
        }, indent=2))
    
    return 0 if errors == 0 else 1


def cmd_recompress_v2(args):
    """Recompress/decompress chunk data in a V2 database."""
    from .store_v2 import (
        BackupStoreV2, decompress_chunk_for_storage, recompress_chunk_from_storage
    )
    
    store = BackupStoreV2(args.store)
    
    # Get count first (lightweight)
    total = store.conn.execute("SELECT COUNT(*) FROM chunks").fetchone()[0]
    
    if not args.quiet:
        mode = "decompressing" if args.decompress else "recompressing"
        print(f"{mode.capitalize()} {total} chunks...", file=sys.stderr)
    
    processed = 0
    skipped = 0
    errors = 0
    old_size = 0
    new_size = 0
    
    # Process in batches to avoid loading entire DB into memory
    BATCH_SIZE = 1000
    offset = 0
    
    while True:
        # Fetch one batch at a time
        cursor = store.conn.execute(
            "SELECT region_id, cx, cz, version, is_diff, data FROM chunks LIMIT ? OFFSET ?",
            (BATCH_SIZE, offset)
        )
        batch = cursor.fetchall()
        
        if not batch:
            break
        
        for region_id, cx, cz, version, is_diff, data in batch:
            try:
                old_size += len(data)
                
                # Skip diffs - they're stored as-is
                if is_diff:
                    new_size += len(data)
                    skipped += 1
                    continue
                
                if args.decompress:
                    # Decompress: convert from region format to raw NBT
                    new_data = decompress_chunk_for_storage(data)
                else:
                    # Recompress: convert from raw NBT back to region format
                    new_data = recompress_chunk_from_storage(data)
                
                new_size += len(new_data)
                
                if new_data != data:
                    store.conn.execute(
                        "UPDATE chunks SET data = ? WHERE region_id = ? AND cx = ? AND cz = ? AND version = ?",
                        (new_data, region_id, cx, cz, version)
                    )
                    processed += 1
                else:
                    skipped += 1
                    
            except Exception as e:
                if not args.quiet:
                    print(f"  Error processing chunk: {e}", file=sys.stderr)
                errors += 1
        
        offset += BATCH_SIZE
        
        # Commit after each batch to avoid large transactions
        store.conn.commit()
        
        # Checkpoint WAL to keep it from growing too large
        # TRUNCATE mode resets WAL to zero size after checkpoint
        store.conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        
        if not args.quiet:
            print(f"  Progress: {min(offset, total)}/{total}", file=sys.stderr)
    
    store.vacuum()
    store.close()
    
    if not args.quiet:
        mode = "Decompression" if args.decompress else "Recompression"
        print(f"\n{mode} complete:", file=sys.stderr)
        print(f"  Processed: {processed}", file=sys.stderr)
        print(f"  Skipped: {skipped}", file=sys.stderr)
        print(f"  Errors: {errors}", file=sys.stderr)
        print(f"  Old total size: {format_size(old_size)}", file=sys.stderr)
        print(f"  New total size: {format_size(new_size)}", file=sys.stderr)
        if old_size > 0:
            ratio = new_size / old_size * 100
            print(f"  Ratio: {ratio:.1f}%", file=sys.stderr)
    
    if args.json:
        print(json.dumps({
            "processed": processed,
            "skipped": skipped,
            "errors": errors,
            "old_size": old_size,
            "new_size": new_size,
        }, indent=2))
    
    return 0 if errors == 0 else 1


def cmd_dump_chunk(args):
    """Dump a chunk's NBT structure as JSON for inspection."""
    from .nbt import parse_nbt
    from .region import RegionFile
    from .store_v2 import BackupStoreV2
    import gzip
    import zlib
    
    def get_type_suffix(obj, show_types):
        """Get type suffix for show_types mode."""
        if not show_types:
            return ""
        if isinstance(obj, dict):
            return " #compound"
        elif isinstance(obj, list):
            return f" #list[{len(obj)}]"
        elif hasattr(obj, 'data'):
            type_name = type(obj).__name__.lower()
            return f" #{type_name}[{len(obj.data)}]"
        elif isinstance(obj, bytes):
            return f" #bytes[{len(obj)}]"
        elif isinstance(obj, str):
            return " #string"
        elif isinstance(obj, bool):
            return " #byte"
        elif isinstance(obj, float):
            return " #double"
        elif isinstance(obj, int):
            if -128 <= obj <= 127:
                return " #byte"
            elif -32768 <= obj <= 32767:
                return " #short"
            elif -2147483648 <= obj <= 2147483647:
                return " #int"
            else:
                return " #long"
        return ""
    
    def nbt_to_json(obj, max_array_len=16, show_types=False):
        """Convert NBT data to JSON-serializable format."""
        suffix = get_type_suffix(obj, show_types)
        
        if isinstance(obj, dict):
            result = {k: nbt_to_json(v, max_array_len, show_types) for k, v in obj.items()}
            if show_types:
                result["__type__"] = "compound"
            return result
        elif isinstance(obj, list):
            if len(obj) > max_array_len:
                items = [nbt_to_json(x, max_array_len, show_types) for x in obj[:max_array_len]] + [f"... ({len(obj)} items total)"]
            else:
                items = [nbt_to_json(x, max_array_len, show_types) for x in obj]
            if show_types:
                return {"__type__": f"list[{len(obj)}]", "items": items}
            return items
        elif hasattr(obj, 'tolist'):  # numpy array
            arr = obj.tolist()
            if len(arr) > max_array_len:
                arr = arr[:max_array_len] + [f"... ({len(arr)} items total)"]
            if show_types:
                return {"__type__": f"array[{len(obj)}]", "data": arr}
            return arr
        elif hasattr(obj, 'data'):  # IntArray, LongArray, etc.
            arr = list(obj.data) if hasattr(obj.data, '__iter__') else [obj.data]
            full_len = len(arr)
            if len(arr) > max_array_len:
                arr = arr[:max_array_len] + [f"... ({full_len} items total)"]
            if show_types:
                return {"__type__": f"{type(obj).__name__}[{full_len}]", "data": arr}
            return arr
        elif isinstance(obj, bytes):
            if len(obj) > max_array_len:
                return f"<bytes: {len(obj)} bytes>"
            if show_types:
                return {"__type__": f"bytes[{len(obj)}]", "data": list(obj)}
            return list(obj)
        elif isinstance(obj, (int, float, str, bool, type(None))):
            if show_types and obj is not None:
                return f"{obj}{suffix}"
            return obj
        else:
            return str(obj)
    
    chunk_data = None
    
    if args.from_store:
        # Load from V2 store (uses global --store path)
        store = BackupStoreV2(args.store)
        region_key = str(args.region)  # Region key as string (e.g., "region/r.0.0.mca")
        chunk_data = store.chunks.get(region_key, args.x, args.z, args.version)
        store.close()
        
        if chunk_data is None:
            print(f"Error: Chunk not found in store at {region_key} ({args.x},{args.z}) version {args.version}", file=sys.stderr)
            return 1
    else:
        # Load from region file
        region_path = Path(args.region)
        if not region_path.exists():
            print(f"Error: Region file not found: {region_path}", file=sys.stderr)
            return 1
        region_file = RegionFile(region_path)
        for x, z, chunk in region_file.iter_chunks():
            if x == args.x and z == args.z:
                chunk_data = chunk.get_raw_blob()
                break
        
        if chunk_data is None:
            print(f"Error: Chunk {args.x},{args.z} not found in region file", file=sys.stderr)
            return 1
    
    # Parse the chunk data
    try:
        # Chunk blob format: 4-byte length + 1-byte compression + compressed data
        if len(chunk_data) >= 5:
            compression_type = chunk_data[4]
            compressed_data = chunk_data[5:]
            
            if compression_type == 1:  # GZip
                raw_nbt = gzip.decompress(compressed_data)
            elif compression_type == 2:  # Zlib
                raw_nbt = zlib.decompress(compressed_data)
            elif compression_type == 3:  # Uncompressed
                raw_nbt = compressed_data
            else:
                print(f"Unknown compression type: {compression_type}", file=sys.stderr)
                return 1
            
            _, nbt = parse_nbt(raw_nbt, compressed=False)
        else:
            _, nbt = parse_nbt(chunk_data)
        
        show_types = getattr(args, 'show_types', False)
        json_data = nbt_to_json(nbt, max_array_len=args.max_array if hasattr(args, 'max_array') else 16, show_types=show_types)
        json_output = json.dumps(json_data, indent=2)
        
        # Write to file or stdout
        if args.output:
            args.output.parent.mkdir(parents=True, exist_ok=True)
            with open(args.output, 'w') as f:
                f.write(json_output)
            print(f"Output written to {args.output}", file=sys.stderr)
        else:
            print(json_output)
        return 0
        
    except Exception as e:
        print(f"Error parsing chunk: {e}", file=sys.stderr)
        return 1


def cmd_migrate(args):
    """Migrate a store from file-based to SQLite format."""
    from .store_sqlite import migrate_to_sqlite
    
    if not args.source.exists():
        print(f"Error: Source store not found: {args.source}", file=sys.stderr)
        return 1
    
    if args.dest.exists() and (args.dest / "store.db").exists():
        print(f"Error: Destination already has a database: {args.dest}", file=sys.stderr)
        return 1
    
    if not args.quiet:
        print(f"Migrating {args.source} to SQLite at {args.dest}...")
    
    try:
        stats = migrate_to_sqlite(args.source, args.dest, verbose=not args.quiet)
        
        if not args.quiet:
            print(f"\nMigration complete:")
            print(f"  Chunks: {stats['chunks']}")
            print(f"  Files: {stats['files']}")
            print(f"  Diffs: {stats['diffs']}")
            print(f"  Snapshots: {stats['snapshots']}")
            
            # Show size comparison
            import os
            source_size = sum(
                os.path.getsize(os.path.join(dirpath, filename))
                for dirpath, _, filenames in os.walk(args.source)
                for filename in filenames
            )
            dest_size = sum(
                os.path.getsize(os.path.join(dirpath, filename))
                for dirpath, _, filenames in os.walk(args.dest)
                for filename in filenames
            )
            print(f"\nStorage comparison:")
            print(f"  Source (file-based): {format_size(source_size)}")
            print(f"  Destination (SQLite): {format_size(dest_size)}")
            print(f"  Savings: {format_size(source_size - dest_size)} ({(1 - dest_size/source_size)*100:.1f}%)")
        
        if args.json:
            print(json.dumps(stats, indent=2))
        
        return 0
    except Exception as e:
        print(f"Error: {e}", file=sys.stderr)
        return 1


def main():
    parser = argparse.ArgumentParser(
        description='Minecraft world backup system with chunk-level deduplication',
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="""
Examples:
  # Create a backup
  python -m mcbackup backup /path/to/world --store ./backups --name "Before boss fight"

  # List all snapshots
  python -m mcbackup list --store ./backups

  # Restore a snapshot
  python -m mcbackup restore 2024-01-15T10-30-00Z /path/to/output --store ./backups

  # Compare two snapshots
  python -m mcbackup compare snapshot1 snapshot2 --store ./backups

  # Show store statistics
  python -m mcbackup stats --store ./backups
"""
    )
    
    # Global options
    parser.add_argument('--store', type=Path, default=Path('./mc_backups'),
                        help='Backup store directory (default: ./mc_backups)')
    parser.add_argument('--v1', action='store_true',
                        help='Use V1 hash-based storage system (default is V2)')
    parser.add_argument('--json', action='store_true',
                        help='Output in JSON format')
    parser.add_argument('-q', '--quiet', action='store_true',
                        help='Minimal output')
    
    subparsers = parser.add_subparsers(dest='command', help='Command to run')
    
    # backup command
    p_backup = subparsers.add_parser('backup', help='Create a snapshot of a world')
    p_backup.add_argument('world', type=Path, help='Path to Minecraft world directory')
    p_backup.add_argument('--name', '-n', help='Human-readable name for the snapshot')
    p_backup.add_argument('--normalize', '-N', choices=['strict', 'standard', 'aggressive'],
                          default='aggressive',
                          help='Deduplication mode: strict (bit-perfect), standard (ignore InhabitedTime/LastUpdate), aggressive (+lighting/heightmaps). Chunks are always stored unmodified. (default: aggressive)')
    p_backup.add_argument('--base', '-b', help='Base snapshot ID for incremental manifest (default: most recent snapshot)')
    p_backup.add_argument('--no-base', action='store_true',
                          help='Disable incremental mode, store all hashes in manifest')
    p_backup.add_argument('--disable-diffs', action='store_true',
                          help='Disable chunk diff storage (store full chunks instead of diffs)')
    p_backup.add_argument('--diff-normalize', choices=['strict', 'standard', 'aggressive'],
                          default='aggressive',
                          help='Diff normalization: ignore volatile fields when computing diffs (default: aggressive)')
    p_backup.add_argument('--diff-threshold', type=float, default=0.5,
                          help='Only store diff if diff_size < full_size * threshold (default: 0.5)')
    p_backup.add_argument('--store-uncompressed', action='store_true',
                          help='(V2 only) Store chunks without internal compression for better whole-database compression')
    p_backup.add_argument('--validate', action='store_true',
                          help='(V2 only) Validate snapshot immediately after creation')
    p_backup.add_argument('--track-tags', type=Path, default=None,
                          help='(V2 only, with --validate) Output file for tag tracking statistics')
    p_backup.add_argument('--tag-depth', type=int, default=1,
                          help='(V2 only, with --validate) Parent tag depth for tag names (default: 1)')
    p_backup.set_defaults(func=cmd_backup)
    
    # restore command
    p_restore = subparsers.add_parser('restore', help='Restore a world from a snapshot')
    p_restore.add_argument('snapshot', help='Snapshot ID to restore')
    p_restore.add_argument('output', type=Path, help='Output directory')
    p_restore.add_argument('--region', '-r', action='append',
                           help='Specific region to restore (can be repeated)')
    p_restore.set_defaults(func=cmd_restore)
    
    # list command
    p_list = subparsers.add_parser('list', help='List all snapshots')
    p_list.add_argument('-v', '--verbose', action='store_true',
                        help='Include full manifest data')
    p_list.set_defaults(func=cmd_list)
    
    # compare command
    p_compare = subparsers.add_parser('compare', help='Compare two snapshots')
    p_compare.add_argument('snapshot1', help='First (older) snapshot ID')
    p_compare.add_argument('snapshot2', help='Second (newer) snapshot ID')
    p_compare.set_defaults(func=cmd_compare)
    
    # verify command
    p_verify = subparsers.add_parser('verify', help='Verify snapshot integrity')
    p_verify.add_argument('snapshot', help='Snapshot ID to verify')
    p_verify.set_defaults(func=cmd_verify)
    
    # validate command
    p_validate = subparsers.add_parser('validate', help='Validate snapshot against original world')
    p_validate.add_argument('snapshot', help='Snapshot version to validate')
    p_validate.add_argument('world', type=Path, help='Path to original world directory')
    p_validate.add_argument('--max-errors', type=int, default=10,
                            help='Maximum number of errors to report per category (default: 10)')
    p_validate.add_argument('--track-tags', type=Path, default=None,
                            help='Output file for tag tracking statistics')
    p_validate.add_argument('--tag-depth', type=int, default=1,
                            help='Parent tag depth for tag names (default: 1)')
    p_validate.set_defaults(func=cmd_validate)
    
    # stats command
    p_stats = subparsers.add_parser('stats', help='Show store statistics')
    p_stats.set_defaults(func=cmd_stats)
    
    # info command
    p_info = subparsers.add_parser('info', help='Show detailed snapshot information')
    p_info.add_argument('snapshot', help='Snapshot ID')
    p_info.set_defaults(func=cmd_info)
    
    # recompress command (V1)
    p_recompress = subparsers.add_parser('recompress', help='(V1) Recompress all chunks in the store')
    p_recompress.add_argument('target', choices=['zlib', 'gzip', 'none', 'lz4'],
                               help='Target compression format')
    p_recompress.set_defaults(func=cmd_recompress)
    
    # recompress-v2 command
    p_recompress_v2 = subparsers.add_parser('recompress-v2', 
                                             help='Toggle compression mode in V2 database')
    p_recompress_v2.add_argument('--decompress', '-d', action='store_true',
                                  help='Decompress chunks (remove internal compression for whole-DB compression)')
    p_recompress_v2.set_defaults(func=cmd_recompress_v2)
    
    # dump-chunk command
    p_dump = subparsers.add_parser('dump-chunk', help='Dump chunk NBT structure as JSON')
    p_dump.add_argument('region', help='Region file path or region key (with --from-store)')
    p_dump.add_argument('x', type=int, help='Chunk X coordinate within region (0-31)')
    p_dump.add_argument('z', type=int, help='Chunk Z coordinate within region (0-31)')
    p_dump.add_argument('--from-store', action='store_true',
                        help='Load from V2 store (uses global --store path) instead of region file')
    p_dump.add_argument('--version', type=int, default=0,
                        help='Snapshot version (for --from-store)')
    p_dump.add_argument('--max-array', type=int, default=16,
                        help='Max array elements to display (default: 16)')
    p_dump.add_argument('--output', '-o', type=Path,
                        help='Write output to file instead of stdout')
    p_dump.add_argument('--show-types', action='store_true',
                        help='Append data type indicators to values (e.g., #compound, #int)')
    p_dump.set_defaults(func=cmd_dump_chunk)
    
    # migrate command
    p_migrate = subparsers.add_parser('migrate', help='Migrate store between file-based and SQLite formats')
    p_migrate.add_argument('source', type=Path, help='Source store directory')
    p_migrate.add_argument('dest', type=Path, help='Destination store directory')
    p_migrate.add_argument('--to-sqlite', action='store_true', default=True,
                           help='Migrate to SQLite format (default)')
    p_migrate.set_defaults(func=cmd_migrate)
    
    args = parser.parse_args()
    
    if not args.command:
        parser.print_help()
        return 1
    
    return args.func(args)


if __name__ == '__main__':
    sys.exit(main())
