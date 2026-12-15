# Settings

Every setting Dragon Backup has, what it does and its default. The defaults suit most
players; this page is for changing where backups go, how often they run, who may use them,
and how much of the computer they use.

## The settings file

The settings are in `config/dragonbackup/dragonbackup.json` in the game folder (singleplayer)
or the server folder; on Bukkit servers, `plugins/DragonBackup/dragonbackup.json`. The file
appears the first time the game or server starts with Dragon Backup installed, with every
setting at its default. Edit it with any text editor while the game or server is closed, or
restart after editing. Relative paths in it are relative to the game or server folder.

Some things are set with commands instead and kept elsewhere: a world's schedule
(`/dragonbackup schedule`), quiet scheduled backups (`/dragonbackup quiet`), each player's
progress bar (`/dragonbackup progress`) and permission levels (`/dragonbackup op`). What
backups leave out is set with [rules](what-is-backed-up.md#leaving-more-out), in plain text
files beside the settings. [Files and folders](files.md) lists every file.

## Backups

| Setting | Default | What it does |
|---|---|---|
| `backupEnabled` | `true` | `false` turns every backup off, scheduled or asked for. |
| `schedulerEnabled` | `true` | Whether worlds back up on a schedule unless a world has its own (`/dragonbackup schedule`). |
| `schedulerIntervalHours` | `1` | Hours of play between scheduled backups, for worlds without a schedule of their own. |
| `quietScheduledBackups` | `false` | `true`: scheduled backups say nothing when they start and finish; failures and warnings still show. `/dragonbackup quiet on` and `off` change it. |
| `validate` | `true` | Check each backup against the world before it counts as done ([validation](validation.md)). Turning it off saves a little time and gives up that check. |
| `readAllFiles` | `false` | `true`: read every file at every backup. By default a file whose size and modification time have not changed is not read again, except in turn: each backup reads the files read longest ago, about 1/24 of those files' bytes, so each is read again about once every 24 backups. Files modified just before the previous backup, and every file after a validation found a difference, are read anyway. |
| `keepCutOffBackups` | `false` | A backup cut off before it finished (the game or computer stopped): `false` deletes what it wrote, at the next backup. `true` keeps it as a partial snapshot, restored only from the [command line](command-line.md) (`restore --allow-partial`). |
| `allowBackupsInHardcore` | `false` | Hardcore worlds are not backed up, since a restore would undo a death. `true` allows it. |
| `diffThreshold` | `0.5` | A changed chunk or file is stored as a diff only when the diff is smaller than this fraction of it; otherwise it is stored whole. |

## Where backups go

| Setting | Default | What it does |
|---|---|---|
| `backupStore` | `"./dragon_backups"` | Where backups are kept, one folder per world. A relative path is inside the game or server folder; an absolute path (another drive, say) must be an existing folder, and each game folder gets a folder of its own in it. Changing it moves the backups the next time a world opens ([storage](storage.md#where-backups-are-kept)). |
| `tempCopyBase` | `null` (`<backupStore>/.temp-copies`) | Where the world is copied at the start of each backup. On the world's own drive the copy is quicker; on APFS (macOS), Btrfs and XFS it is then instant and takes no space. Elsewhere it needs room for a copy of the world. |
| `mirrorFolders` | `[]` | Folders that each keep a complete second copy of every store, brought up to date after each backup, in the background ([mirrors](storage.md#mirrors)). Example: `["E:/Backup mirror"]`. |
| `mirrorVerifyHours` | `24` | Each mirror is checked all through about once every this many hours, a share after each sync: every stored chunk and file version rebuilt and checked against its hash, and every snapshot's references. `0`: never. |
| `autoPruneTempCopies` | `true` | Delete what failed backups and restores leave behind (temporary copies, what a restore replaced, the old folder after `backupStore` changes) at later backups. `false`: keep it until `/dragonbackup prune orphaned`. |
| `recompressJars` | `true` | After a backup, in the background, store new mod jars' contents decompressed: about 15% less space for a large modpack's game folder, and restoring those jars takes longer (one large pack: about 20 s instead of 3 s). `false`: keep them as they are; `recompress-jars --undo` on the [command line](command-line.md) reverses what was done. |

## Who can use it

See [who can use it](guide.md#who-can-use-it) for what each level allows.

| Setting | Default | What it does |
|---|---|---|
| `minecraftOpLevels` | `[2, 3, 3, 4, 4]` | The lowest Minecraft operator level that gives each Dragon Backup level, 0 to 4. `-1` or `5` means no operator level reaches that level (nor those above it), so only `/dragonbackup op` gives it. Not used in singleplayer. |
| `lanGuestLevel` | `0` | The level of players who join a singleplayer world opened to LAN with cheats allowed (`-1`: none). Without cheats they have none. |
| `notifyOpsOnly` | `true` | Send backup messages only to players with a Dragon Backup level; `false`: to everyone. |
| `showInitiator` | `true` | `/dragonbackup info` names who asked for each backup. `false`: only whether it was a player, the console or the schedule. The name is recorded either way, in the store's private part. |
| `chunkRangeBackupLimit` | `32` | The most chunks a side that a level 1 player may back up with `start chunks` (`-1`: no limit). |
| `chunkRangeRestoreLimit` | `32` | The most chunks a side that a level 3 player may restore with `restore chunks` (`-1`: no limit). |

## Restores

| Setting | Default | What it does |
|---|---|---|
| `reopenWorldAfterRestore` | `true` | Singleplayer: open the world again after a restore. `false`: stay on the title screen. |
| `backupAllWorldsBeforeEnvironmentRestore` | `true` | Back up every world in `saves/` before the game folder is restored, in case the older mods change them. |
| `restoreOutsideLinks` | `"off"` | Symbolic links in a backup that lead outside the restored folder. `"off"`: such a restore is refused, naming them. `"ignore"`: restored without them. `"on"`: made again too; only for your own backups ([links](what-is-backed-up.md#symbolic-links)). |
| `linkedWorlds` | `"off"` | A world folder that is itself a link to a folder elsewhere. `"off"`: not backed up or restored. `"backup"`: backed up through the link. `"on"`: restored too, into the folder the link leads to. Only for links you made ([links](what-is-backed-up.md#symbolic-links)). |
| `restoreThroughLinks` | `false` | Links that a `>` rule backs up through: `false` puts a folder of its own in the link's place; `true` restores what the link leads to and keeps the link ([links](what-is-backed-up.md#symbolic-links)). |

## How much of the computer it uses

Backups run in a separate Java process, the backup engine, started for each backup or
restore and ended after it.

| Setting | Default | What it does |
|---|---|---|
| `backupThreads` | `0` | Threads the engine uses for backups. `0`: a quarter of the computer's cores, from 1 to 4 (1 below 6 cores, 2 with 6-9, 3 with 10-13, 4 with 14 or more), so the game keeps up. More make backups somewhat faster and the game slower while they run; `1` loads the computer least ([lag](troubleshooting.md#lag)). |
| `restoreThreads` | `0` | Threads the engine uses for restores. `0`: half the cores, at most 8. Nobody plays during a restore, and more threads restore a much-changed world much faster (one test: 136 s with 1 thread, 70 s with 2, 22 s with 8). |
| `engineMemoryMB` | `1024` | The engine's memory limit, separate from the game's. `0`: Java's default, a quarter of the computer's memory. Most worlds need far less than the default; the largest data file in the world matters more than the world's size (one 8.5 GB modded world backs up at full speed with 1 GB, slowly with 384 MB). A backup that runs out says so in chat and names this setting. |
| `verbose` | `true` | Write the engine's output to the game log. |

## Kept by the mod

`storeLocationNoticeShown` records that the one-time note about backups inside the game
folder has been shown. It is not meant to be edited.
