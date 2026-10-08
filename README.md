# Dragon Backup

A deduplicated backup system for Minecraft Java Edition worlds and game environments.

## Overview

This project creates efficient backups by exploiting the fact that most chunks and many non-world files remain unchanged between sessions. Instead of storing complete copies every time, it stores unique content once and reuses prior data across snapshots.

**Key features**:
- Block- and field-level diffs of changed chunks and NBT files, with byte-exact restores
- Separate environment snapshots for mods, configs, logs, and other non-world files
- Fabric and Forge mods and a Bukkit (Spigot, Paper) plugin
- Pre-restore safety backups, including optional all-world pre-backups before environment restores
- Per-snapshot restore and validation
- Store integrity checks without the original world (`verify --deep`)

## Installation

The mods include the backup engine (Java, runs with the game's own Java) and need no
other software. For command-line use without Minecraft, either build the Java CLI:

```bash
cd core && ./gradlew cliJar      # then: core/dragonbackup --store STORE <command> ...
```

or use the Python engine, which has the same commands and store format
(see `docs/java-engine.md`):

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

The examples use the Python CLI; `core/dragonbackup` accepts the same arguments.

```bash
# Create a world snapshot
python -m dragonbackup backup /path/to/world --name "Before exploring the nether"

# Create a world snapshot plus a linked environment snapshot
python -m dragonbackup backup /path/to/world \
	--store ./world-store \
	--environment /path/to/minecraft-root \
	--environment-name "My Instance"

# List world snapshots
python -m dragonbackup --store ./world-store list

# List environment snapshots
python -m dragonbackup --store ./world-store/_environments/My\ Instance list

# Restore a snapshot to an output directory
python -m dragonbackup --store ./world-store restore 12 /path/to/output
```

## Restoring part of a world

`restore-chunks` puts a rectangle of chunks from a snapshot back into an existing world, leaving everything else untouched (close the world first):

```bash
python -m dragonbackup --store ./world-store restore-chunks 12 /path/to/world --from -4,-4 --to 3,3
python -m dragonbackup --store ./world-store restore-chunks 12 /path/to/world --blocks --from -64,-64 --to 63,63 --dimension DIM-1/region
```

Matching `entities/` and `poi/` chunks (1.17+) are restored along with the blocks, and the original region files are copied to `<world>.chunk-restore-backup-<time>/` first. It refuses chunks saved by a newer Minecraft version than the world, and (1.7.10-era Forge) snapshots whose block/item id map conflicts with the world's; `--force` overrides, `--dry-run` only reports.

## Supported world formats

The backup engine handles every Java Edition storage format from Alpha onward: Alpha and Beta 1.0-1.2 chunk files, McRegion (`.mcr`, Beta 1.3 - 1.1), Anvil (`.mca`, 1.2+) with numeric block ids, block palettes (1.13+), padded palettes (1.16+), the 1.18+ section layout, separate entity storage (1.17+), LZ4 chunk compression (1.20.5+), chunks too large for their region file (kept in `.mcc` files) and the 26.1+ layout (every dimension under `dimensions/`, compact block states). The mods currently exist for Forge 1.5.2, 1.6.4, 1.7.10, 1.8.9, 1.10.2, 1.12.2, 1.14.4-1.15.2, 1.16.1-1.16.5, 1.17.1 and 1.18-26.3, NeoForge 1.20.3-26.3, and Fabric 1.14.1-26.3 (every release), and a plugin for Bukkit servers (Spigot, Paper) 1.8.8 and later.

## Environment Backups

The CLI can create a linked environment snapshot alongside a world snapshot. Environment snapshots are stored separately from the world store and use environment-oriented filtering so world saves are not duplicated into the environment store.

World backups also honor gitignore-style filtering now. The CLI automatically loads `.dragonbackupignore` from the world root, and environment backups automatically load `.dragonbackupignore` from the environment root.

Environment snapshots use a separate store from the world store. If you do not pass `--environment-store`, the CLI creates a sibling store under `_environments/<environment-name>`.

When a world snapshot is linked to an environment snapshot, validation runs in separate passes for the world and the environment. Restores remain world-only by default; mod-triggered environment restores use a deferred external swap so the JVM never tries to replace the live game root in place.

World and environment filtering both use gitignore-style rules. For world backups, place `.dragonbackupignore` in the world root and optionally add more rules with `--exclude`, `--include`, and `--policy-file`. For environment backups, place `.dragonbackupignore` in the environment root and optionally add more rules with `--environment-exclude`, `--environment-include`, and `--environment-policy-file`.

By default, both world and environment scans exclude internal backup directories plus common transient folders such as `cache/` and `backups/`. Environment scans also exclude the common world-save directories at the top of the environment (`/saves/`, `/world/`, `/world_nether/` and `/world_the_end/`), the world being backed up wherever it is, and nothing else: a mod's own `world` folder inside `config/` is kept, and another world left in the folder is backed up with the environment (with chunk-level storage, like any world) and a warning, so it can be found and left out with an ignore rule if it need not be kept. Files of 64 MiB or more are stored in 8 MiB parts and never read into memory whole; each one backed up gets a warning, since such a file in an environment is usually an archive that need not be kept.

Example `.dragonbackupignore`:

```gitignore
# Exclude generated exports
exports/

# Skip local caches
cache/

# Keep one file even if its parent matches another rule
!important-config.json
```

The default environment policy is conservative about excluding data. It keeps logs and crash reports, and mainly excludes known backup directories, caches, and common world-save locations so the environment store stays separate from world stores.

## Restore Safety

Environment restores are treated differently from world-only restores because swapping the live game root inside a running client or server process is unsafe.

- The mod first creates a pre-restore backup of the current world.
- If an environment restore is requested and the config toggle is enabled, it also creates separate pre-restore world-only backups for every other valid world under `saves/`.
- The restored environment is prepared first, then a detached Python helper finishes the final swap after Minecraft exits.
- The restore help shown in game is paged through `/dragonbackup restore help <page>`.

The all-world pre-backup toggle is enabled by default in both mods. Disabling it reduces restore time but increases the risk of losing or corrupting other saved worlds if the environment restore changes shared files.

## Mod Commands

Fabric and Forge both support the same core command set:

```text
/dragonbackup start
/dragonbackup start environment
/dragonbackup start all
/dragonbackup status
/dragonbackup list [page]
/dragonbackup list environment [page]
/dragonbackup restore help <page>
/dragonbackup restore <world snapshot> [environment snapshot]
/dragonbackup restore environment <environment snapshot>
/dragonbackup restore confirm
/dragonbackup setup
/dragonbackup schedule <hours>
/dragonbackup schedule off
```

Command notes:

- `/dragonbackup start` backs up the current world, and can also create a linked environment snapshot when the mod path requests one.
- `/dragonbackup start environment` creates only a snapshot of the current environment store and does not create a world snapshot.
- `/dragonbackup start all` backs up every valid world under `saves/` after a 60-second warning/confirm cycle.
- `/dragonbackup restore confirm` now stays valid for 10 minutes.
- `/dragonbackup restore environment <n>` restores only the environment snapshot while keeping the current world selection.
- `/dragonbackup restore help <page>` is the canonical in-game explanation for restore behavior and safety warnings.

`/dragonbackup schedule <hours>` uses real-world-equivalent gameplay hours, counted only while the world is actively ticking. One scheduled hour is `72000` ticks, so `schedule 6` means one backup every `432000` ticks of active play time. If the game is paused and the world stops ticking, the schedule pauses too. The schedule is persisted in `config/dragonbackup.json`, and if you set a new schedule while one already exists, the mod warns and replaces the old one.

`/dragonbackup status` reports both the current backup state and the scheduler state, including the next due run when one is configured.

After a mod-triggered backup finishes, the completion message includes the snapshot number, the size of the backed-up source, the amount of data added by that snapshot, and the total store size. Environment-only backups report the same information for the environment store.

### How backups are stored

Minecraft stores world data in **region files** (`.mca`), each containing up to 1024 chunks, plus NBT files such as `level.dat` and `playerdata/*.dat`. For each snapshot the backup engine:

1. Skips region files whose bytes are unchanged since the last snapshot.
2. Compares each chunk of a changed region with its last stored version, byte for byte.
3. Stores changed chunks as **NBT-aware diffs**: palettes are decoded so block changes are recorded per block, and every other change per NBT field. A diff is only kept if it is small and if replaying it reproduces the new chunk exactly (verify-on-write); otherwise the full chunk is stored.
4. Diffs NBT files the same way, and stores other files whole when they change.
5. Uses power-of-two "jump" diffs so restoring any snapshot applies only O(log n) diffs per chunk.

Restores are byte-exact; see `docs/validation.md` for what that covers and how to check it (`validate` against a world, `verify --deep` for the store alone).

## Project Structure

```
minecraft-compression/
├── core/                   # Java engine and CLI (embedded in the mods)
├── fabric-mod/             # Fabric mod (1.14+)
├── neoforge-mod/           # NeoForge mod (1.21.1, 26.3)
├── forge-modern/           # Forge 1.17.1-1.20.1 mod
├── forge-1165/             # Forge 1.14.4-1.16.5 builds of forge-modern
├── forge-1202/             # Forge 1.20.2-1.21.10 builds of forge-modern
├── forge-12111/            # Forge 1.21.11 and 26.x builds of forge-modern
├── mojang-compat/          # version-specific calls in Mojang names (NeoForge, Forge 1.16.5+, Fabric 26.x)
├── forge-1122/             # Forge 1.12.2 mod
├── forge-1102/             # Forge 1.10.2 and 1.8.9 builds of forge-1122
├── forge-mod/              # Forge 1.7.10 mod
├── forge-legacy/           # Forge 1.6.4 and 1.5.2 mods
├── bukkit-plugin/          # Bukkit plugin (Spigot, Paper), 1.8.8+
├── src/dragonbackup/           # Python engine and CLI (reference implementation)
├── tests/                  # unit, end-to-end (real servers/clients) tests
├── tools/                  # test harness, benchmarks, parity checks
└── docs/
```

## Documentation

Additional documentation lives under `docs/`:

- `docs/install.md` for setup and mod installation
- `docs/versions.md` for which jar runs which Minecraft version
- `docs/java-engine.md` for the Java engine (used by the mods), its CLI and how it is kept identical to the Python engine
- `docs/mod-interface.md` for the engine subprocess contract used by the mods
- `docs/validation.md` for validation semantics and guarantees
- `docs/future-work.md` for planned work (Folia, versions between the build targets) and `docs/size-ideas.md` for ways to shrink backups further
- `docs/chunk_diff.md` for how chunks are diffed, `docs/mod-architecture.md` for how the mods are built, and `docs/testing.md` for the test suites

## Requirements

- Mods: nothing beyond Minecraft (the engine runs on the game's Java 8+)
- Java CLI: Java 8+ to run, JDK 17+ to build
- Python CLI: Python 3.10+ and `requirements.txt`
- Building the mods: JDK 21 (Fabric/Loom, Forge 1.7.10 and 1.12.2 via RetroFuturaGradle, Forge 1.6.4/1.5.2 via `forge-legacy`; Forge 1.16.5 needs JDK 17-24 for Gradle 8)

## License

MIT License

## Contributing

Contributions welcome! Please read the project outline before submitting PRs.
