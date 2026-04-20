# Minecraft World Backup Compression

A chunk-level deduplicated backup system for Minecraft Java Edition worlds.

## Overview

This tool creates efficient backups of Minecraft worlds by exploiting the fact that most chunks remain unchanged between play sessions. Instead of storing complete copies, we hash each chunk and store only unique content—achieving significant storage savings for worlds with multiple backups.

**Key features**:
- Works across Minecraft versions (1.7.10+)
- Supports modded worlds with custom dimensions
- Content-addressable storage for automatic deduplication
- Per-snapshot restoration
- Optional block palette parsing for advanced analysis

## Installation

```bash
# Clone the repository
git clone https://github.com/dcc5480/Minecraft-Compression.git
cd Minecraft-Compression

# Create virtual environment (recommended)
python -m venv .venv
source .venv/bin/activate  # On Windows: .venv\Scripts\activate

# Install dependencies
pip install -r requirements.txt
```

## Quick Start

```bash
# Create a backup
python -m mcbackup backup /path/to/world --name "Before exploring the nether"

# Create a world backup plus linked environment backup
python -m mcbackup --store ./world-store backup /path/to/world \
	--environment /path/to/minecraft-root

# Create a world-only backup when no environment should be recorded
python -m mcbackup --store ./world-store backup /path/to/world --no-environment

# List backups
python -m mcbackup list

# Restore a backup
python -m mcbackup restore <snapshot_id> /path/to/output
```

## How It Works

## Environment Backups

The CLI can now create a linked environment snapshot alongside a world snapshot. By default, `backup` requires `--environment`; use `--no-environment` only when you intentionally want a world-only backup.

World backups also honor gitignore-style filtering now. The CLI automatically loads `.mcbackupignore` from the world root, and environment backups automatically load `.mcbackupignore` from the environment root.

Environment snapshots use a separate store from the world store. If you do not pass `--environment-store`, the CLI creates a sibling store under `_environments/<environment-name>`.

When a world snapshot is linked to an environment snapshot, `backup --validate` validates them in separate passes by default, and `validate` will also follow that link unless you pass `--no-associated-environment`. `restore` remains world-only by default, but `--restore-environment` will restore the linked environment snapshot in a separate pass as well.

World and environment filtering both use gitignore-style rules. For world backups, place `.mcbackupignore` in the world root and optionally add more rules with `--exclude`, `--include`, and `--policy-file`. For environment backups, place `.mcbackupignore` in the environment root and optionally add more rules with `--environment-exclude`, `--environment-include`, and `--environment-policy-file`.

By default, both world and environment scans exclude internal backup directories plus common transient folders such as `cache/` and `backups/`. Environment scans also exclude common world-save directories such as `saves/`, `world/`, `world_nether/`, and `world_the_end/`.

Example `.mcbackupignore`:

```gitignore
# Exclude generated exports
exports/

# Skip local caches
cache/

# Keep one file even if its parent matches another rule
!important-config.json
```

The default environment policy is conservative about excluding data. It keeps logs and crash reports, and mainly excludes known backup directories, caches, and common world-save locations so the environment store stays separate from world stores.

## Mod Commands

Fabric and Forge both support the same basic command set:

```text
/mcbackup start
/mcbackup status
/mcbackup setup
/mcbackup schedule <hours>
/mcbackup schedule off
```

`/mcbackup schedule <hours>` uses real-world-equivalent gameplay hours, counted only while the world is actively ticking. One scheduled hour is `72000` ticks, so `schedule 6` means one backup every `432000` ticks of active play time. If the game is paused and the world stops ticking, the schedule pauses too. The schedule is persisted in `config/mcbackup.json`, and if you set a new schedule while one already exists, the mod warns and replaces the old one.

`/mcbackup status` reports both the current backup state and the scheduler state, including the next due run when one is configured.

After a mod-triggered backup finishes, the completion message now includes the backup number, the size of the live world or temp copy used as input, the amount of data added by that snapshot, and the total world-store size after the backup.

### Region Files & Chunks

Minecraft stores world data in **region files** (`.mca`), each containing up to 1024 chunks. A chunk is a 16×16 column of blocks. This tool:

1. Parses each region file
2. Extracts individual chunks
3. Computes a hash of each chunk's canonical representation
4. Stores unique chunks in a content-addressable store
5. Records chunk hashes in a snapshot manifest

When the same chunk exists in multiple backups (common for unexplored/unchanged areas), it's stored only once.

### Deduplication Example

```
Backup 1: 10,000 chunks → 10,000 unique chunks stored (first backup)
Backup 2: 10,000 chunks → 200 new chunks stored (only changes)
Backup 3: 10,000 chunks → 150 new chunks stored (only changes)

Traditional: 3 × 500MB = 1.5GB
Deduplicated: 500MB + 10MB + 7MB = ~517MB
```

## Project Structure

```
minecraft-compression/
├── src/
│   └── mcbackup/
│       ├── nbt.py          # NBT parser/serializer
│       ├── region.py       # Region file handling
│       ├── canonical.py    # Canonical representation
│       ├── store.py        # Content-addressable storage
│       └── ...
├── tests/
├── PROJECT_OUTLINE.md      # Detailed implementation plan
└── README.md
```

## Documentation

See [PROJECT_OUTLINE.md](PROJECT_OUTLINE.md) for detailed technical documentation including:
- Region file format specification
- NBT format details
- Canonical representation rules
- Storage architecture

## Requirements

- Python 3.10+
- See `requirements.txt` for dependencies

## License

MIT License

## Contributing

Contributions welcome! Please read the project outline before submitting PRs.
