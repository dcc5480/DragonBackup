# Installing Dragon Backup

Dragon Backup is a mod for Fabric, NeoForge and Forge, and a plugin for Bukkit servers
(Spigot, Paper). It needs nothing else: the backup engine is inside the jar and runs on
the game's own Java. It works in singleplayer and on dedicated servers; on a server,
players do not need it on their clients.

Once it is installed, see [using Dragon Backup](guide.md).

## Which jar

| Loader | Minecraft versions | Jar |
|---|---|---|
| Fabric (with Fabric API) | every release from 1.14.1 to 26.3 | `dragonbackup-0.1.0-mc.<version>-fabric.jar` |
| NeoForge | 1.20.3-26.3 | `dragonbackup-0.1.0-mc.<version>-neoforge.jar` |
| Forge | 1.14.4-1.15.2, 1.16.1-1.16.5, 1.17.1, 1.18-26.3 | `dragonbackup-0.1.0-mc.<version>-forge.jar` |
| Forge | 1.12.2, 1.10.2, 1.8.9, 1.7.10, 1.6.4, 1.5.2 | `dragonbackup-forge-<version>-0.1.0.jar` |
| Bukkit: Spigot, Paper and forks (not Folia yet) | 1.8.8 and later | `dragonbackup-bukkit-0.1.0.jar` |

Most jars cover several Minecraft versions: [version coverage](versions.md) lists the
jar for each version and the oldest loader build it needs.

## Installing

### Fabric

1. Install Fabric for your Minecraft version (https://fabricmc.net/use/installer/).
2. Put the Fabric API jar for the same Minecraft version (https://modrinth.com/mod/fabric-api)
   and the Dragon Backup jar in `mods/`.

### NeoForge and Forge

1. Install NeoForge (https://neoforged.net) or Forge (https://files.minecraftforge.net)
   for your Minecraft version, at least the build listed in [version coverage](versions.md).
2. Put the Dragon Backup jar in `mods/`.

Forge 1.12.2 and older run only on Java 8. For Forge 1.6.4 and 1.5.2, use the "legacy"
installers Forge re-released. A Forge 1.5.2 server still tries to download
`deobfuscation_data_1.5.2.zip` from a site that no longer exists; put a copy in the
server's `lib/` folder (the Internet Archive keeps one; Forge checks its SHA-1,
`446e55cd986582c70fcf12cb27bc00114c5adfd9`).

### Paper, Spigot and other Bukkit servers

1. Put `dragonbackup-bukkit-0.1.0.jar` in the server's `plugins/` folder.
2. Start the server.

Operators can use `/dragonbackup`; see [who can use it](guide.md#who-can-use-it) for the
permissions that give other players a level. The plugin
backs up every world the server has loaded (the main world, its nether and end, and
worlds added by plugins such as Multiverse) as one snapshot, and restores them together.
Its settings and ignore files are in `plugins/DragonBackup/`.

### Where `mods/` is

- Dedicated server: the server folder.
- Singleplayer: the game folder (`.minecraft`, or your launcher's instance folder):
  - Windows: `%APPDATA%\.minecraft\mods`
  - macOS: `~/Library/Application Support/minecraft/mods`
  - Linux: `~/.minecraft/mods`

## Configuration

The settings are in `config/dragonbackup/dragonbackup.json` (on Bukkit,
`plugins/DragonBackup/dragonbackup.json`), created on first start. Restart the game or
server after changing them. Relative paths are relative to the server folder, or in
singleplayer the game folder.

| Setting | Default | What it does |
|---|---|---|
| `backupEnabled` | `true` | Allow backups. |
| `backupStore` | `"./dragon_backups"` | Where backups are kept (one folder per world). |
| `tempCopyBase` | `null` (`<backupStore>/.temp-copies`) | Where the world is copied for each backup. On the world's drive, APFS (macOS), Btrfs and XFS make the copy instantly without using space; elsewhere it is a full copy, so it needs room for one copy of the world. |
| `validate` | `true` | Check each backup against the world before it counts as done (see [validation](validation.md)). |
| `backupThreads` | `0` | Threads the backup uses. `0`: half the CPU cores, at most 8, so the game keeps the rest. `1` puts the least load on the machine. |
| `reopenWorldAfterRestore` | `true` | Singleplayer: open the world again after a restore. |
| `notifyOpsOnly` | `true` | Send backup messages only to players with Dragon Backup level 0 or more ([who can use it](guide.md#who-can-use-it)); `false`: to everyone. |
| `minecraftOpLevels` | `[2, 3, 3, 4, 4]` | The lowest Minecraft op level for each Dragon Backup level, 0 to 4. `-1` or `5` means no op level reaches that level (nor those above it), so only `/dragonbackup op` gives it. Not used in singleplayer (see `lanGuestLevel`). |
| `lanGuestLevel` | `0` | The Dragon Backup level of players who join a singleplayer world opened to LAN with cheats allowed (`-1`: none). Without cheats they have none. |
| `chunkRangeBackupLimit`, `chunkRangeRestoreLimit` | `32`, `32` | The most chunks a side of a chunk range backup by a level 1 player, or a chunk range restore by a level 3 player, may cover (`-1`: no limit). |
| `recordInitiator` | `true` | Record the name and UUID of the player who asks for each backup or restore, for `/dragonbackup info`. `false`: only whether a player, the console or the schedule did. |
| `verbose` | `true` | Write the engine's output to the game log. |
| `autoPruneTempCopies` | `true` | Delete the copies kept from failed backups automatically, after later backups. |
| `backupAllWorldsBeforeEnvironmentRestore` | `true` | Back up every world in `saves/` before an environment restore. |
| `allowBackupsInHardcore` | `false` | Allow backups (and so restores) of hardcore worlds. |
| `schedulerEnabled`, `schedulerIntervalHours` | `false`, `6` | The schedule for worlds that have none of their own (`/dragonbackup schedule` sets a world's). |
| `diffThreshold` | `0.5` | Store a change as a diff only when it is smaller than this fraction of the whole chunk or file. |
| `backupEngine` | `"java"` | `"java"`: the engine in the jar. `"python"`: the Python engine (below). |

Ignore rules (what backups leave out) are separate files; see
[what is backed up](guide.md#what-is-backed-up).

### Optional: Python engine

With `"backupEngine": "python"` the mod runs `python -m dragonbackup` from a checkout of this
repository instead of the engine in the jar. Both engines write the same backups.
Settings used only by the Python engine:

| Setting | Default | What it does |
|---|---|---|
| `pythonExecutable` | `"python3"` | Python command or absolute path. |
| `pythonPath` | `null` | `PYTHONPATH` for the engine, e.g. `/path/to/Minecraft-Compression/src`. |
| `projectRoot` | `null` | Repository root (found automatically when `null`). |
| `autoSetupVenv`, `venvPath` | `false`, `null` | Create and use a virtual environment (default `<projectRoot>/.venv`) on first use; `/dragonbackup setup` runs this. |
| `autoCloneRepo`, `gitExecutable`, `repositoryUrl` | `false`, `"git"`, this repository | Clone the repository if `projectRoot` does not exist. |

On Apple Silicon Macs, see [Python architecture mismatches](python-venv-architecture.md).

## Troubleshooting

### `/dragonbackup` is missing

1. The jar must be the one for your Minecraft version ([version coverage](versions.md)),
   and on Fabric, Fabric API for that version must be installed.
2. Search `logs/latest.log` for `dragonbackup`.
3. Only players with Dragon Backup level 0 or more see the command: on a server, op level
   2 by default; on a world opened to LAN, its host, and the players who joined only if it
   was opened with cheats allowed (they get level 2) or the host gave them a level
   ([who can use it](guide.md#who-can-use-it)).

### Forge: `java.lang.UnsupportedClassVersionError`

Forge 1.12.2 and older must run on Java 8.

### The temporary copy fails

Set `tempCopyBase` to a folder with room for a copy of the world and write permission.

### A restore or cleanup fails with "access denied" or "directory not empty"

Another program had a file in the world or backup folder open: on Windows usually
antivirus, Windows Search or a sync tool such as OneDrive; on macOS a Finder window
writing `.DS_Store`. Deletes and folder renames are retried for about 5 seconds, which
covers brief interruptions. If it keeps happening, close windows showing those folders
and exclude `saves/` (or the server's world folder) and the backup folder from antivirus
scanning and cloud sync.

### Validation failed

A backup that does not reproduce the world exactly is reported to operators and not
counted as done. Its temporary copy is kept for inspection, and the details are written
to `<tempCopyBase>/dragonbackup_notify_<time>.json`; the engine's log is in
`<backupStore>/<world>/logs/`. Please report it: it means that snapshot would not restore
the world exactly.

### Logs

Each store keeps one log per month, `<backupStore>/<world>/logs/dragonbackup-YYYY-MM.log`;
earlier months are compressed (`.log.gz`, a few kilobytes each). `stats` in the
[command-line tool](command-line.md) shows how much space they take. They are never
deleted automatically.
