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
from .snapshot import create_snapshot, list_snapshots, compare_snapshots, load_snapshot, get_latest_snapshot
from .restore import restore_snapshot, verify_snapshot
from .normalize import NormalizeProfile, parse_compression_choice, COMPRESSION_CHOICES, normalize_chunk_blob


def cmd_backup(args):
    """Create a snapshot of a Minecraft world."""
    store = BackupStore(args.store)
    
    # Parse normalize profile
    normalize = NormalizeProfile(args.normalize)
    
    # Determine base snapshot
    if args.no_base:
        base_snapshot = None
    elif args.base:
        base_snapshot = args.base
    else:
        # Default: use most recent snapshot as base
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
    return 0


def cmd_restore(args):
    """Restore a world from a snapshot."""
    store = BackupStore(args.store)
    success = restore_snapshot(
        store,
        args.snapshot,
        args.output,
        regions=args.region,
        verbose=not args.quiet
    )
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
        
        # Print totals
        total_all = sum(s.get('total_new_size', 0) for s in snapshots)
        print("-" * 95)
        print(f"{'Total':<24} {'':<15} {'':<10} {'':<8} {'':<6} {'':<5} {'':<5} {format_size(total_all):>10}")
    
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
    store = BackupStore(args.store)
    result = verify_snapshot(store, args.snapshot, verbose=not args.quiet)
    
    if args.json:
        print(json.dumps(result, indent=2))
    
    return 0 if result['valid'] else 1


def cmd_stats(args):
    """Show store statistics."""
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
        print(f"Backup Store: {args.store}")
        print(f"  Snapshots: {stats['snapshots']}")
        print(f"  Unique chunks: {stats['chunks']} ({format_size(stats['chunks_size'])})")
        print(f"  Stored diffs: {stats.get('diffs', 0)} ({format_size(stats.get('diffs_size', 0))})")
        print(f"  Unique files: {stats['files']} ({format_size(stats.get('files_size', 0))})")
        print(f"  Manifests: {format_size(total_manifest_size)}")
        print(f"  Total store size: {format_size(total_size)}")
    
    return 0


def cmd_info(args):
    """Show detailed snapshot information."""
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
                          default='strict',
                          help='Deduplication mode: strict (bit-perfect), standard (ignore InhabitedTime/LastUpdate), aggressive (+lighting/heightmaps). Chunks are always stored unmodified.')
    p_backup.add_argument('--base', '-b', help='Base snapshot ID for incremental manifest (default: most recent snapshot)')
    p_backup.add_argument('--no-base', action='store_true',
                          help='Disable incremental mode, store all hashes in manifest')
    p_backup.add_argument('--disable-diffs', action='store_true',
                          help='Disable chunk diff storage (store full chunks instead of diffs)')
    p_backup.add_argument('--diff-normalize', choices=['strict', 'standard', 'aggressive'],
                          default='strict',
                          help='Diff normalization: ignore volatile fields when computing diffs (default: strict)')
    p_backup.add_argument('--diff-threshold', type=float, default=0.5,
                          help='Only store diff if diff_size < full_size * threshold (default: 0.5)')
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
    
    # stats command
    p_stats = subparsers.add_parser('stats', help='Show store statistics')
    p_stats.set_defaults(func=cmd_stats)
    
    # info command
    p_info = subparsers.add_parser('info', help='Show detailed snapshot information')
    p_info.add_argument('snapshot', help='Snapshot ID')
    p_info.set_defaults(func=cmd_info)
    
    # recompress command
    p_recompress = subparsers.add_parser('recompress', help='Recompress all chunks in the store')
    p_recompress.add_argument('target', choices=['zlib', 'gzip', 'none', 'lz4'],
                               help='Target compression format')
    p_recompress.set_defaults(func=cmd_recompress)
    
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
