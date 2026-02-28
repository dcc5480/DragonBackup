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
from .snapshot import create_snapshot, list_snapshots, compare_snapshots, load_snapshot
from .restore import restore_snapshot, verify_snapshot


def cmd_backup(args):
    """Create a snapshot of a Minecraft world."""
    store = BackupStore(args.store)
    snapshot_id = create_snapshot(
        args.world,
        store,
        name=args.name,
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
        
        print(f"{'ID':<24} {'Name':<20} {'World':<20} {'Chunks':>8} {'Files':>6}")
        print("-" * 84)
        for s in snapshots:
            name = (s.get('name') or '')[:20]
            world = (s.get('world_name') or '')[:20]
            print(f"{s['snapshot_id']:<24} {name:<20} {world:<20} {s.get('chunks', 0):>8} {s.get('files', 0):>6}")
    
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
    
    if args.json:
        print(json.dumps(stats, indent=2))
    else:
        print(f"Backup Store: {args.store}")
        print(f"  Snapshots: {stats['snapshots']}")
        print(f"  Unique chunks: {stats['chunks']}")
        print(f"  Chunks size: {stats['chunks_size'] / 1024 / 1024:.2f} MB")
        print(f"  Unique files: {stats['files']}")
    
    return 0


def cmd_info(args):
    """Show detailed snapshot information."""
    store = BackupStore(args.store)
    manifest = load_snapshot(store, args.snapshot)
    
    if args.json:
        print(json.dumps(manifest, indent=2))
    else:
        print(f"Snapshot: {manifest['snapshot_id']}")
        print(f"  Name: {manifest.get('name') or '(none)'}")
        print(f"  World: {manifest.get('world_name')}")
        print(f"  Minecraft: {manifest.get('minecraft_version')}")
        print(f"  Created: {manifest.get('created_at')}")
        print(f"  Regions: {len(manifest.get('regions', {}))}")
        print(f"  Files: {len(manifest.get('other_files', {}))}")
        print(f"  Stats: {manifest.get('stats')}")
    
    return 0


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
    
    args = parser.parse_args()
    
    if not args.command:
        parser.print_help()
        return 1
    
    return args.func(args)


if __name__ == '__main__':
    sys.exit(main())
