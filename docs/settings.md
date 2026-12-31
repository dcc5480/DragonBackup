# Settings

The settings file lets you customize how Dragon Backup works. The defaults suit most
players, but you can change where backups are kept, how often they run, who may use them,
and how much processing power and memory they use. This page lists every setting with its
default.

## The settings file

The settings are in `config/dragonbackup/dragonbackup.json` in the game folder (singleplayer)
or the server folder; on Bukkit servers, `plugins/DragonBackup/dragonbackup.json`. The file
appears the first time the game or server starts with Dragon Backup installed, with every
setting at its default. Edit it with any text editor while the game or server is closed, or
restart after editing. Relative paths in it are relative to the game or server folder.

If the file cannot be read after an edit (a missing quote or comma, for example), Dragon Backup
uses the default settings until the file is corrected and the game or server is restarted. It
leaves the file as it is, does not move any backups, and says in the game log what is wrong
with it.

Some things are set with commands instead and kept elsewhere: a world's schedule
(`/dragonbackup schedule`), quiet scheduled backups (`/dragonbackup quiet`), each player's
progress bar (`/dragonbackup progress`) and permission levels (`/dragonbackup op`). What
backups leave out is set with [rules](what-is-backed-up.md#leaving-more-out), in plain text
files in the same folder as the settings file. The [files and folders](files.md) page lists
every file Dragon Backup makes.

## Backups

| Setting | Default | What it does |
|---|---|---|
| `backupEnabled` | `true` | `false` turns every backup off, scheduled or asked for. |
| `backupEnvironment` | `true` | Whether each backup of the world also backs up the game folder (mods, configs, scripts). `false`: only the world is backed up, and the game folder only when someone runs `/dragonbackup start environment` or `start all`, or restores it. A game folder that did not change adds a few kilobytes to a backup. |
| `schedulerEnabled` | `true` | Whether worlds back up on a schedule. `false`: no scheduled backups, except in worlds given a schedule of their own with `/dragonbackup schedule`, which always takes precedence over this setting. |
| `schedulerIntervalHours` | `1` | Hours of play between scheduled backups, for worlds without a schedule of their own. |
| `skipIfNobodyPlayed` | `true` | On a server, skip a scheduled backup when nobody has been online since the last one ([scheduled backups](guide.md#scheduled-backups)). `false`: back up on schedule whether or not anyone plays. |
| `quietScheduledBackups` | `false` | `true`: scheduled backups say nothing when they start and finish; failures and warnings still show. `/dragonbackup quiet on` and `off` change it. |
| `validate` | `true` | Check each backup against the world before it counts as done ([validation](validation.md)). Turning it off saves a little time and gives up that check. |
| `readAllFiles` | `false` | `true`: read every file at every backup. By default, a backup skips files whose size and modification time have not changed since the last one, which makes backups much faster. To be safe, those files are also read again from time to time: each backup reads about 1/24 of them, a different share each time, so every file is read at least once every 24 backups. |
| `keepCutOffBackups` | `false` | What to do with a backup that was cut off before it finished (because the game or computer stopped). `false`: delete what it wrote, when the next backup runs. `true`: keep it as a partial backup, which can only be restored from the [command line](command-line.md) (`restore --allow-partial`). A partial backup mixes files saved at two different times (from it and from the backup before it), so the world it restores may not be consistent: use it only to rescue something no complete backup has. |
| `allowBackupsInHardcore` | `false` | Hardcore worlds (detected automatically) are not backed up, since a restore would undo a death. `true` allows it. |
| `diffThreshold` | `0.5` | A changed chunk or file is stored as a diff only when the diff is smaller than this fraction of it; otherwise it is stored whole. |

## Where backups go

| Setting | Default | What it does |
|---|---|---|
| `backupStore` | `"./dragon_backups"` | Where backups are kept, one folder per world. A relative path is inside the game or server folder; an absolute path (another drive, say) must be an existing folder, and each game folder gets a folder of its own in it. Changing it moves the backups the next time a world opens ([storage](storage.md#where-backups-are-kept)). |
| `tempCopyBase` | `<backupStore>/.temp-copies` | Where the world is copied at the start of each backup. It is not in the file until you add it, such as `"tempCopyBase": "D:/temp"`. A copy on the same drive as the world is quicker. On APFS (macOS), Btrfs and XFS it is instant and takes no extra space, because these file systems can make a copy (a "clone") that shares the original's data until either one changes. Elsewhere it needs enough free space for a copy of the world. |
| `mirrorFolders` | `[]` | Folders that each keep a complete second copy of all your backups, brought up to date in the background after each backup ([mirrors](storage.md#mirrors)). Example: `["E:/Backup mirror"]`. |
| `mirrorCheckEvery` | `24` | How often each mirror is checked, in backups. The check makes sure the mirror's copy of every backup is complete and undamaged, and damage it finds is repaired from your backups at the next backup. The work is spread out: with `24`, about 1/24 of the mirror is checked after each backup, a different share each time, so all of it has been checked after 24 backups (24 hours of play with hourly backups). `0`: never check. |
| `storeCheckEvery` | `24` | How often your stored backups themselves are checked for damage, in backups, spread out in the same way: with `24`, about 1/24 of them is checked in the background after each backup. Damage, such as a failing disk causes, is an error in chat, and it is repaired right away as far as possible, from a mirror or by a new backup of the world ([damaged backups](storage.md#damaged-backups)). `0`: never check. |
| `autoPruneTempCopies` | `true` | Delete what failed backups and restores leave behind (temporary copies, what a restore replaced, the old folder after `backupStore` changes) when the next backup runs. `false`: keep it until `/dragonbackup prune orphaned`. |
| `recompressJars` | `true` | After a backup, in the background, store new mod jars' contents decompressed: about 15% less space for a large modpack's game folder, and restoring those jars takes longer (one large pack: about 20 s instead of 3 s). `false`: keep them as they are; `recompress-jars --undo` on the [command line](command-line.md) reverses what was done. |

## Who can use it

See [who can use it](guide.md#who-can-use-it) for what each level allows.

| Setting | Default | What it does |
|---|---|---|
| `minecraftOpLevels` | `[2, 3, 3, 4, 4]` | The lowest Minecraft operator level that gives each Dragon Backup level, 0 to 4. `-1` or `5` means no operator level reaches that level (nor those above it), so only `/dragonbackup op` gives it. Not used in singleplayer. |
| `lanGuestLevel` | `0` | The level of players who join a singleplayer world opened to LAN with cheats allowed (`-1`: none). Without cheats they have none. |
| `notifyOpsOnly` | `true` | Send backup messages only to players with a Dragon Backup level; `false`: to everyone. |
| `showInitiator` | `true` | `/dragonbackup info` names who asked for each backup. `false`: only whether it was a player, the console or the schedule. The name is recorded either way, in the backups' [private section](what-is-backed-up.md#the-private-section). |
| `chunkRangeBackupLimit` | `32` | The largest area a level 1 player may back up with `start chunks`, in chunks along each side: with `32`, up to 32 by 32 chunks. `-1`: no limit. |
| `chunkRangeRestoreLimit` | `32` | The largest area a level 3 player may restore with `restore chunks`, in chunks along each side: with `32`, up to 32 by 32 chunks. `-1`: no limit. |

## Restores

| Setting | Default | What it does |
|---|---|---|
| `reopenWorldAfterRestore` | `true` | Singleplayer: open the world again after a restore. `false`: stay on the title screen. |
| `backupAllWorldsBeforeEnvironmentRestore` | `true` | Back up every world in `saves/` before the game folder is restored, in case the older mods change them. |
| `restoreOutsideLinks` | `"off"` | What to do when a backup holds symbolic links that lead outside the folder being restored. `"off"`: refuse the restore, and name the links. `"ignore"`: restore everything but those links. `"on"`: restore the links too. Use `"on"` only for backups you made yourself: a link in a backup from someone else could lead the game to any file on your computer, which it would then write into ([links](what-is-backed-up.md#symbolic-links)). |
| `linkedWorlds` | `"off"` | What to do with a world folder that is itself a link to a folder elsewhere. `"off"`: neither back it up nor restore it. `"backup"`: back it up through the link. `"on"`: also restore it, into the folder the link leads to. Use `"backup"` or `"on"` only for links you made yourself ([links](what-is-backed-up.md#symbolic-links)). |
| `restoreThroughLinks` | `false` | How to restore a link that a [rule](what-is-backed-up.md#symbolic-links) told backups to follow (a rule starting with `>`). `false`: replace the link with an ordinary folder holding what was backed up. `true`: restore into the folder the link leads to, and keep the link. |

## Performance

Backups and restores are done by a separate Java program, the backup engine, which runs
only while a backup or restore is in progress. These settings control how much processing
power and memory it uses.

| Setting | Default | What it does |
|---|---|---|
| `backupThreads` | `0` | How many threads (processor cores) the engine uses for backups. `0`: use a quarter of the computer's cores, at least 1 and at most 4 (1 below 6 cores, 2 with 6-9, 3 with 10-13, 4 with 14 or more), so the game keeps running smoothly. Using more threads makes backups somewhat faster, but the game may slow down while they run. `1` uses the least processing power ([lag](troubleshooting.md#lag)). |
| `restoreThreads` | `0` | How many threads the engine uses for restores. `0`: use half the computer's cores, at most 8. Nobody plays during a restore, and more threads restore a much-changed world much faster. In one test on an Apple M3 Pro, restoring a 4.9 GB world in which 76,000 chunks had changed took 136 s with 1 thread, 70 s with 2 and 22 s with 8. |
| `engineMemoryMB` | `1024` | The most memory the engine may use, in MB, separate from the game's. `0`: Java's default, a quarter of the computer's memory. Most worlds need far less than the default. The size of the world's largest file matters more than the size of the world: one 8.5 GB modded world backs up at full speed with 1024 MB, and slowly with 384 MB. If a backup runs out of memory, the chat message says so and suggests raising this setting. |
| `verbose` | `true` | Write the engine's output to the game log. |

## Set by Dragon Backup itself

`storeLocationNoticeShown` records that the one-time note about backups inside the game
folder has been shown. It is not meant to be edited.
