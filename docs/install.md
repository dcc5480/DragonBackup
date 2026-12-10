# Installing Dragon Backup

Dragon Backup is a mod for Fabric, NeoForge and Forge, and a plugin for Bukkit servers
(Spigot, Paper). It needs nothing else: the backup engine is inside the jar and runs on
the game's own Java. It works in singleplayer and on dedicated servers; on a server,
players do not need it on their clients.

Once it is installed, see [using Dragon Backup](guide.md).

## Which jar

| Loader | Minecraft versions | Jar |
|---|---|---|
| Fabric (with Fabric API) | every release from 1.14.1 to 26.3 | `dragonbackup-0.9.0-mc.<version>-fabric.jar` |
| NeoForge | 1.20.3-26.3 | `dragonbackup-0.9.0-mc.<version>-neoforge.jar` |
| Forge | 1.14.4-1.15.2, 1.16.1-1.16.5, 1.17.1, 1.18-26.3 | `dragonbackup-0.9.0-mc.<version>-forge.jar` |
| Forge | 1.12.2, 1.10.2, 1.8.9, 1.7.10, 1.6.4, 1.5.2 | `dragonbackup-0.9.0-mc.<version>-forge.jar` |
| Bukkit: Spigot, Paper and forks (not Folia yet) | 1.8.8 and later | `dragonbackup-0.9.0-bukkit.jar` |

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

1. Put `dragonbackup-0.9.0-bukkit.jar` in the server's `plugins/` folder.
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
| `backupStore` | `"./dragon_backups"` | Where backups are kept (one folder per world): relative to the game or server folder, or an absolute path to an existing folder, also on another drive, where each game folder gets a folder of its own (if the drive is not connected, backups wait for it). Changing it moves the backups when a world next opens ([where backups are kept](guide.md#where-backups-are-kept-and-how-much-space-they-take)). |
| `tempCopyBase` | `null` (`<backupStore>/.temp-copies`) | Where the world is copied for each backup. On the world's drive, APFS (macOS), Btrfs and XFS make the copy instantly without using space; elsewhere it is a full copy, so it needs room for one copy of the world. The copy leaves out what the backup will (the same rules). |
| `readAllFiles` | `false` | Read (and validate) every file at every backup. By default, a file whose size and modification time are as the last backup found them is not read again by the backup or its validation, except in turn (each backup reads about 1/24 of such files, those read longest ago), when it was modified shortly before that backup, or after a validation found a difference (see [the engine notes](java-engine.md#files-not-read-again)). |
| `keepCutOffBackups` | `false` | A backup cut off before it finished (the server or computer stopped mid-backup): `false` deletes what it wrote, at the next backup; `true` keeps it as a partial snapshot, "Partial: cut-off backup": the backup before it with what it had written, which is not restored in game, only from the command line (`restore --allow-partial`). |
| `mirrorFolders` | `[]` | Folders that each keep a mirror of every store: a second, complete copy, on another drive, a network share or in a synced folder, brought up to date after each backup, in the background (the backup does not wait for it), which restores as the store does (`--store <folder>/<world>`). Laid out as `backupStore` (`<folder>/<world>`, `<folder>/_environments/<name>`); a relative folder is in the game folder, any other gets a folder per game, as `backupStore` does. A mirror that cannot be updated (a drive not connected) is a warning in chat, and the next backup catches up. Example: `["/Volumes/Backup Drive/dragon_backups"]`. |
| `mirrorVerifyHours` | `24` | How often, in hours, each mirror is also checked whole after its background sync (as `verify all --deep`: every chunk and file rebuilt and checked against its recorded hash; a new mirror at once). It reads the whole mirror, at low priority; a damaged mirror is a warning in chat. `0`: never. |
| `recompressJars` | `true` | After a backup, in the background at low priority, store the entries of jars the store had no older version of decompressed (`recompress-jars`): about 15% less space for a large modpack's game folder. A backup keeps them as the jar has them, so first backups and restores are fast; once recompressed, restoring those jars takes longer (a large modpack's game folder: about 20 s instead of 3 s). It goes on where it stopped if the game closes, and steps aside for backups. `false`: keep them as they are (changed entries of updated jars are still diffed). To go back after recompressing, run `recompress-jars --undo` on the store with this off. |
| `validate` | `true` | Check each backup against the world before it counts as done (see [validation](validation.md)). |
| `backupThreads` | `0` | Threads the backup engine uses during backups. `0`: a quarter of the computer's cores, from 1 to 4 (1 below 6 cores, 2 with 6-9, 3 with 10-13, 4 with 14 or more), so the game keeps up; more make a backup somewhat faster (much of its time is reading the disk) and, on a computer with few cores to spare, the game slower while it runs. `1` puts the least load on the machine. |
| `restoreThreads` | `0` | Threads the backup engine uses during restores. `0`: half the CPU cores, at most 8. Nobody plays during a restore, and a world with many changes since its first backup restores much faster with more (one test: 136 s with 1 thread, 70 s with 2, 22 s with 8). |
| `engineMemoryMB` | `1024` | The memory limit of the backup engine, which runs as its own Java process during each backup or restore and then ends (the game's own memory setting is separate). `0`: Java's default, a quarter of the computer's memory. What it needs depends little on the world's size: the list of every chunk takes about 10 bytes a chunk (an 8.5 GB modded world's, 23 MB). The rest is the work in progress, which grows with `backupThreads` and with the largest data file (comparing two versions of a modded world's 22 MB structure file took about 300 MB): that world backs up with 384 MB, slowly, and at full speed with 1 GB; and a limit above what it needs does not make backups faster (Java may just use more before cleaning up). A lower limit leaves more room for the game on a computer with little memory, but a backup that hits it fails (chat says so and names this setting). |
| `reopenWorldAfterRestore` | `true` | Singleplayer: open the world again after a restore. |
| `notifyOpsOnly` | `true` | Send backup messages only to players with Dragon Backup level 0 or more ([who can use it](guide.md#who-can-use-it)); `false`: to everyone. |
| `quietScheduledBackups` | `false` | Scheduled backups send no messages when they start and finish (failures and warnings still show); `/dragonbackup quiet on\|off` changes it ([scheduled backups](guide.md#scheduled-backups)). |
| `minecraftOpLevels` | `[2, 3, 3, 4, 4]` | The lowest Minecraft op level for each Dragon Backup level, 0 to 4. `-1` or `5` means no op level reaches that level (nor those above it), so only `/dragonbackup op` gives it. Not used in singleplayer (see `lanGuestLevel`). |
| `lanGuestLevel` | `0` | The Dragon Backup level of players who join a singleplayer world opened to LAN with cheats allowed (`-1`: none). Without cheats they have none. |
| `chunkRangeBackupLimit`, `chunkRangeRestoreLimit` | `32`, `32` | The most chunks a side of a chunk range backup by a level 1 player, or a chunk range restore by a level 3 player, may cover (`-1`: no limit). |
| `showInitiator` | `true` | `/dragonbackup info` names the player who asked for each backup or restore. `false`: only whether a player, the console or the schedule did. The name and UUID are recorded either way, in the store's `private/` folder. |
| `restoreOutsideLinks` | `"off"` | Symbolic links in a backup that point outside the restored folder, such as a link to worlds or a mods folder kept elsewhere. `"off"`: a restore of a snapshot with such links is refused, naming them, before anything changes. `"ignore"`: restored without them (named in the log). `"on"`: made again too; only if you restore no stores from others, as such a link could point the game at any file. Links that stay inside the folder are always made again. |
| `linkedWorlds` | `"off"` | A world folder that is itself a symbolic link (or junction) to a folder elsewhere, such as `saves/World` leading to another drive. `"off"`: its backups and restores are refused, naming the link, since a link that came with a world or pack from someone else could lead anywhere (a restore would move aside, and later delete, the folder it leads to). `"backup"`: backed up through the link; restores refused. `"on"`: restores too, into the folder the link leads to, and the link stays. Only for links you made yourself. Before 2026-11 this was `restoreLinkedWorlds` (`true` is `"on"`, carried over once). See [Symbolic links](guide.md). |
| `restoreThroughLinks` | `false` | Links (and junctions) that a `>` rule in the shared rule files (`world-backup.txt`, `environment-backup.txt`) names, which backups go through. `false`: a restore puts a folder (or file) of its own in the link's place, and what the link leads to is left as it was. `true`: what the link leads to is restored, and the link stays; what it held before is kept beside it until the second backup after. Rules in a world's or game folder's own rule files never count. Only for links you made yourself. See [Symbolic links](guide.md). |
| `verbose` | `true` | Write the engine's output to the game log. |
| `autoPruneTempCopies` | `true` | Delete the copies kept from failed backups automatically, after later backups. |
| `backupAllWorldsBeforeEnvironmentRestore` | `true` | Back up every world in `saves/` before an environment restore. |
| `allowBackupsInHardcore` | `false` | Allow backups (and so restores) of hardcore worlds. |
| `schedulerEnabled`, `schedulerIntervalHours` | `true`, `1` | The schedule for worlds that have none of their own: by default a backup every hour of play (`/dragonbackup schedule` sets a world's, `schedule off` stops it). |
| `diffThreshold` | `0.5` | Store a change as a diff only when it is smaller than this fraction of the whole chunk or file. |

Ignore rules (what backups leave out, and what restores keep) are separate files in
`config/dragonbackup/rules/` (`plugins/DragonBackup/rules/` on Bukkit), and each world has
its own in `<world>/dragonbackup/rules/`; see [leaving more out](guide.md#leaving-more-out).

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

Set `tempCopyBase` to a folder with room for a copy of the world and write permission. Backups also keep
1 GB (or a tenth of the world) free there and where the store is: chat names the disk when
there is not ([when the disk is nearly full](guide.md#when-the-disk-is-nearly-full)).

### A restore or cleanup fails with "access denied" or "directory not empty"

Another program had a file in the world or backup folder open: on Windows usually
antivirus, Windows Search or a sync tool such as OneDrive; on macOS a Finder window
writing `.DS_Store`. Deletes and folder renames are retried for about 5 seconds, which
covers brief interruptions. If it keeps happening, close windows showing those folders
and exclude `saves/` (or the server's world folder) and the backup folder from antivirus
scanning and cloud sync.

### The first backup after a Minecraft update is slow or large

When Minecraft updates a world to a new version, it rewrites the chunks it loads (or every
chunk, with "Optimize World" or `--forceUpgrade`). The next backup compares each rewritten
chunk with its stored version, so it takes longer than usual: up to several times as long
as a first backup of the world when every chunk was rewritten. Most updates still store
only small changes. A few change chunks too much for that (1.13 renamed every block, 1.18
made worlds taller): the chunks they rewrite are stored whole, as much space as a first
backup when they are all of them. 26.1 moved the region files to a new folder
(`dimensions/minecraft/overworld/region/`) and wrote block palettes in a new form; backups
follow both, so a world crossing into 26.x stores what changed in its chunks (about a sixth
of a first backup when every chunk was rewritten). Later backups are small and quick again.

### Validation failed

A backup that does not reproduce the world exactly is reported to operators and not
counted as done. Its temporary copy is kept for inspection, and the details are written
to `<backupStore>/<world>/private/logs/notify/dragonbackup_notify_<time>.json`; the
engine's log is in `<backupStore>/<world>/private/logs/`. Please report it: it means that snapshot would not restore
the world exactly.

### Logs

Each store keeps one log per month, `<backupStore>/<world>/logs/dragonbackup-YYYY-MM.log`;
earlier months are compressed (`.log.gz`, a few kilobytes each). `stats` in the
[command-line tool](command-line.md) shows how much space they take. They are never
deleted automatically.
