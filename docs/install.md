# DragonBackup — Installation Guide

## Overview

DragonBackup is a mod that backs up Minecraft worlds into a deduplicated store: each backup
stores only the chunks and files that changed, mostly as small NBT diffs, and every
restore is byte-exact.

The backup engine is built into the mod jar and runs with the game's own Java, so nothing
else needs to be installed. (An older Python implementation of the same engine can still
be selected; see [Python engine](#optional-python-engine).)

| Mod | Minecraft versions | Jar |
|-----|-------------|----------|
| Fabric mod | every release from 1.14.1 to 26.3 | `dragonbackup-0.1.0-mc.<version>-fabric.jar` |
| NeoForge mod | 1.20.3-26.3 | `dragonbackup-0.1.0-mc.<version>-neoforge.jar` |
| Forge mod | 1.14.4-1.15.2, 1.16.1-1.16.5, 1.17.1, 1.18-26.3 | `dragonbackup-0.1.0-mc.<version>-forge.jar` |
| Forge mod | 1.12.2, 1.10.2, 1.8.9, 1.7.10, 1.6.4, 1.5.2 | `dragonbackup-forge-<version>-0.1.0.jar` |
| Bukkit plugin | 1.8.8 and later (Spigot, Paper and forks; not Folia yet) | `dragonbackup-bukkit-0.1.0.jar` |

Each jar covers a range of versions: [version coverage](versions.md) lists which jar to
use for each Minecraft version, the loader builds it needs and the versions it is tested on.

The mod works on dedicated servers and in singleplayer (which runs an integrated server
inside the game). On a dedicated server, players do not need it on their clients.

---

## Installation

### Fabric

1. Set up Fabric for your Minecraft version (https://fabricmc.net/use/installer/).
2. Put the Fabric API jar for the same Minecraft version (https://modrinth.com/mod/fabric-api)
   and `dragonbackup-0.1.0-mc.<version>-fabric.jar` in `mods/`.

### NeoForge

1. Install NeoForge for your Minecraft version (https://neoforged.net).
2. Put `dragonbackup-0.1.0-mc.<version>-neoforge.jar` in `mods/`.

### Forge 1.20.1

1. Install Forge 1.20.1 (build 47.4.10 or newer, https://files.minecraftforge.net).
2. Put `dragonbackup-0.1.0-mc.1.20.1-forge.jar` in `mods/`.

### Forge 1.7.10

1. Install Forge 1.7.10 (https://files.minecraftforge.net/net/minecraftforge/forge/index_1.7.10.html,
   recommended build 10.13.4.1614).
2. Put `dragonbackup-forge-1710-0.1.0.jar` in `mods/`.

Forge 1.7.10 needs Java 8 to run.

### Forge 1.6.4 and 1.5.2

1. Install Forge 1.6.4 (build 9.11.1.1345) or 1.5.2 (build 7.8.1.738) with the installer
   from https://files.minecraftforge.net (the "legacy" installers re-released by Forge).
2. Put `dragonbackup-forge-164-0.1.0.jar` or `dragonbackup-forge-152-0.1.0.jar` in `mods/`.

Run these on Java 8 (the engine needs it). A Forge 1.5.2 server still tries to download
`deobfuscation_data_1.5.2.zip` from a site that no longer exists; put a copy in the
server's `lib/` folder (the Internet Archive keeps one; Forge checks its SHA-1,
`446e55cd986582c70fcf12cb27bc00114c5adfd9`).

### Paper, Spigot and other Bukkit servers

1. Put `dragonbackup-bukkit-0.1.0.jar` in the server's `plugins/` folder.
2. Start the server. The configuration is `plugins/DragonBackup/dragonbackup.json`.

`/dragonbackup` needs the `dragonbackup.use` permission (operators have it by default). The plugin
backs up every world the server has loaded (the main world, its nether and end folders,
and worlds added by plugins such as Multiverse) as one snapshot, and restores them
together. A world restore stops the server; the restored folders are put in place once
the server process has exited, so restart the server as usual afterwards.

### Where `mods/` is

- Dedicated server: the server directory.
- Singleplayer: the game directory (`.minecraft`, or the launcher's instance folder):
  - Linux: `~/.minecraft/mods`
  - macOS: `~/Library/Application Support/minecraft/mods`
  - Windows: `%APPDATA%\.minecraft\mods`

In singleplayer, `/dragonbackup` needs cheats enabled (or operator permission when the world
is opened to LAN).

---

## Use

```text
/dragonbackup start                      back up this world
/dragonbackup start environment          back up the game directory (mods, configs), not the world
/dragonbackup start all                  back up every world in saves/ (asks for confirmation)
/dragonbackup status
/dragonbackup list [page]
/dragonbackup list environment [page]
/dragonbackup restore help <page>        read this first
/dragonbackup restore <world snapshot> [environment snapshot]
/dragonbackup restore environment <environment snapshot>
/dragonbackup restore chunks <snapshot> <x1> <z1> <x2> <z2> [dimension] [force]
/dragonbackup restore confirm
/dragonbackup schedule ...               scheduled backups
```

A backup briefly pauses world saving, copies the world to a temporary folder, and backs up
that copy in a separate process while the game carries on. Progress and the result appear
in chat and in `logs/latest.log`.

### Restores

A restore first backs up the current world, then prepares the restored world next to it
and swaps it into place once the world is closed:

- **Singleplayer, world restore**: the game returns to the title screen, swaps the world
  in, and opens it again (`reopenWorldAfterRestore`). The game stays open.
- **Dedicated server**: the server stops; the swap happens during shutdown. Start the
  server again afterwards.
- **Environment restores** (mods, configs): these replace files the running game has
  loaded, so the game or server closes completely and the swap happens after it exits.

The old copy is kept until the world starts successfully after the swap.

### Restoring part of a world

`/dragonbackup restore chunks <snapshot> <x1> <z1> <x2> <z2> [dimension]` puts back the chunks
between two corners (block coordinates, as on the F3 screen) from a snapshot and keeps the
rest of the world as it is now. The dimension is `overworld` (the default), `the_nether`,
`the_end`, or a modded dimension id such as `mymod:mining`. The request is checked first
and shows how many chunks would change; then `/dragonbackup restore confirm` runs it like a
world restore (a backup of the current world first, then the world closes while the chunks
go back).

The check refuses chunks saved by a newer Minecraft version than the world (the game
cannot read them), and on 1.7.10 Forge, chunks whose block ids mean different blocks in
the current world. Add `force` at the end to restore them anyway, for example across
versions; the backup taken first can undo it. Chunks from an older version need no
override: Minecraft upgrades them when it loads them.

---

## Configuration

The mod creates `config/dragonbackup/dragonbackup.json` on first start. Relative paths are
relative to the server directory, or in singleplayer to the game directory.

| Field | Default | Description |
|---|---|---|
| `backupEnabled` | `true` | Allow backups. |
| `backupStore` | `"./dragon_backups"` | Where backups are stored (one store per world). |
| `tempCopyBase` | `null` (`<backupStore>/.temp-copies`) | Where the temporary world copy is made. On the world's drive, APFS (macOS), Btrfs and XFS make it as an instant copy-on-write clone that takes no extra space; elsewhere it is a full copy. |
| `validate` | `true` | After each backup, check that the snapshot reproduces the copied world (see [validation](validation.md)). |
| `diffChain` | `"jump"` | How diffs chain across snapshots: `"jump"` keeps restore time bounded as snapshots accumulate; `"linear"` diffs against the previous snapshot. |
| `diffThreshold` | `0.5` | Store a diff only when it is smaller than this fraction of the full chunk. |
| `backupThreads` | `0` | Worker threads for the backup engine. `0` = half the CPU cores, at most 8, so the game keeps the rest. Use `1` to keep the load on the machine lowest, or more on machines with many cores. |
| `reopenWorldAfterRestore` | `true` | Singleplayer: open the world again after a world restore. |
| `notifyOpsOnly` | `true` | Send backup messages to operators only (dedicated servers). |
| `verbose` | `true` | Log the engine's output to the game log. |
| `autoPruneTempCopies` | `true` | Clean up temporary copies kept from failed backups automatically, after later backups. |
| `backupAllWorldsBeforeEnvironmentRestore` | `true` | Before an environment restore, back up every world in `saves/`. |
| `allowBackupsInHardcore` | `false` | Allow backups (and so restores) of hardcore worlds. |
| `schedulerEnabled`, `schedulerIntervalHours` | `false`, `6` | Scheduled backups (also set with `/dragonbackup schedule`). |
| `backupEngine` | `"java"` | `"java"`: the engine built into the mod. `"python"`: the Python engine (below). |

### Optional: Python engine

With `"backupEngine": "python"` the mod runs `python -m dragonbackup` from a checkout of this
repository instead of the built-in engine. Both engines write the same store format.
Settings used only by the Python engine:

| Field | Default | Description |
|---|---|---|
| `pythonExecutable` | `"python3"` | Python command or absolute path. |
| `pythonPath` | `null` | `PYTHONPATH` for the engine, e.g. `/path/to/Minecraft-Compression/src`. |
| `projectRoot` | `null` | Repository root (auto-detected when `null`). |
| `autoSetupVenv`, `venvPath` | `false`, `null` | Create and use a virtual environment (default `<projectRoot>/.venv`) on first use. |
| `autoCloneRepo`, `gitExecutable`, `repositoryUrl` | `false`, `"git"`, this repository | Clone the repository if `projectRoot` does not exist. |

---

## Command-line use

Each mod jar is also the backup engine's command-line tool, so stores can be listed,
verified and restored without Minecraft:

```bash
java -jar dragonbackup-0.1.0-mc.1.21.11-fabric.jar --store dragon_backups/<world> list
java -jar dragonbackup-0.1.0-mc.1.21.11-fabric.jar --store dragon_backups/<world> verify all --deep
java -jar dragonbackup-0.1.0-mc.1.21.11-fabric.jar --store dragon_backups/<world> restore 3 /path/to/output
```

Existing backups (folders, archives or download links) can be turned into a store, ordered
by when each world was saved. Each snapshot is validated against its source, and the import
stops at the first failure. `--environments` adds the server folders, paired with the
worlds in the order given:

```bash
java -jar dragonbackup-0.1.0-mc.1.21.11-fabric.jar --store imported/<world> import /backups/*/server/world --environments /backups/*/server
```

See [java-engine.md](java-engine.md#importing-existing-backups) for `import` and all other
commands.

---

## Building from source

The mod builds also build the engine (`core/`) and embed it.

### Fabric

JDK 21:

```bash
cd fabric-mod
./gradlew build      # Minecraft 1.20.1 (gradle.properties)
```

Other versions take the values from the CI matrix in `.github/workflows/build.yml`, for example:

```bash
python3 tools/build_fabric_matrix.py --task build 1.21.11
# fabric-mod/build/dist/dragonbackup-0.1.0-mc.1.21.11-fabric.jar
```

Version-specific API calls live in `fabric-mod/src/compat/<feature>-<variant>/`; the
build picks one variant per feature by Minecraft version (see `fabric-mod/build.gradle`).

### NeoForge

JDK 21 or newer (Gradle downloads JDK 25 for 26.x if it is missing):

```bash
cd neoforge-mod
./gradlew build -Pminecraft_version=1.21.1 -Pneo_version=21.1.252 -Pjava_release=21
# build/dist/dragonbackup-0.1.0-mc.1.21.1-neoforge.jar
```

### Forge 1.18.2, 1.19.2 and 1.20.1

JDK 21 or newer (Gradle downloads JDK 17 if it is missing):

```bash
cd forge-modern
./gradlew build -Pminecraft_version=1.20.1 -Pforge_version=47.4.10 -Pjava_release=17
# build/dist/dragonbackup-0.1.0-mc.1.20.1-forge.jar
```

### Forge 1.15.2 and 1.16.5

ForgeGradle 6 runs on Gradle 8, so JDK 17 to 24 (Gradle downloads a Java 8 toolchain for
compiling):

```bash
cd forge-1165
./gradlew build
# build/dist/dragonbackup-0.1.0-mc.1.16.5-forge.jar
./gradlew build -Pminecraft_version=1.15.2 -Pforge_version=31.2.57
# build/dist/dragonbackup-0.1.0-mc.1.15.2-forge.jar
```

### Forge 1.20.2 and later

ForgeGradle 6 (`forge-1202`, 1.20.2-1.21.10) runs on Gradle 8, so JDK 17 to 24; ForgeGradle 7
(`forge-12111`, 1.21.11 and 26.x) runs on Gradle 9, JDK 21 or 25. The versions per jar are
in the CI matrix:

```bash
cd forge-1202
./gradlew build -Pminecraft_version=1.21.1 -Pforge_version=52.1.0 -Pjava_release=21
# build/dist/dragonbackup-0.1.0-mc.1.21.1-forge.jar

cd forge-12111
./gradlew build -Pminecraft_version=26.3 -Pforge_version=66.0.9 -Pjava_release=25
# build/dist/dragonbackup-0.1.0-mc.26.3-forge.jar
```

### Forge 1.7.10 and 1.12.2

JDK 25 (RetroFuturaGradle runs only on 25 and downloads a Java 8 toolchain for compiling):

```bash
cd forge-mod      # 1.7.10
./gradlew build
# build/libs/dragonbackup-forge-1710-0.1.0.jar

cd forge-1122     # 1.12.2
./gradlew build
# build/libs/dragonbackup-forge-1122-0.1.0.jar
```

The first build downloads about 400 MB of Minecraft files.

### Forge 1.10.2 and 1.8.9

`forge-1102` builds `forge-1122`'s sources with Unimined, on Gradle 8 (JDK 17 to 24):

```bash
cd forge-1102
./gradlew build                      # build/libs/dragonbackup-forge-1102-0.1.0.jar
./gradlew build -Pmc_version=1.8.9   # build/libs/dragonbackup-forge-189-0.1.0.jar
```

---

## Troubleshooting

### `/dragonbackup` is missing

1. The jar must match your exact Minecraft version, and Fabric API for that version must be installed.
2. Search `logs/latest.log` for `dragonbackup`.
3. In singleplayer, enable cheats.

### The temporary copy fails

Set `tempCopyBase` to a directory with enough free space and write permission.

### A restore or cleanup fails with "access denied" or "directory not empty"

Another program had a file in the world or backup folder open: on Windows usually
antivirus, Windows Search or a sync tool such as OneDrive; on macOS a Finder window
writing `.DS_Store`. Deletes and folder renames are retried for about 5 seconds, which
covers brief interruptions. If it keeps happening, close windows showing those folders
and exclude `saves/` (or the server's world folder) and the backup store from antivirus
scanning and cloud sync.

### Validation failed

The temporary copy is kept for inspection, and the failure is written to
`<tempCopyBase>/dragonbackup_notify_<timestamp>.json`. The engine log is in
`<backupStore>/<world>/logs/`. Please report it: a failed validation means the snapshot
would not restore the world exactly.

### Logs

Each store keeps one log per month, `<backupStore>/<world>/logs/dragonbackup-YYYY-MM.log`;
earlier months are compressed (`.log.gz`, a few kilobytes each). `stats` shows how much
space they take. They are never deleted automatically.

### Forge: `java.lang.UnsupportedClassVersionError`

Forge 1.7.10 must run on Java 8.
