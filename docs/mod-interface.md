# How the mods run the engine

The mods and the Bukkit plugin (`mod-common`, see [mod architecture](mod-architecture.md))
never back up or restore in the game process. They run the engine as a separate process
and talk to it through arguments, exit statuses and small JSON files. This page is that
contract, for developers. The commands for people (`backup`, `restore`, `list`, ...) are in
[command-line.md](command-line.md), and how the engine stores and restores in
[java-engine.md](java-engine.md).

## Starting the engine

The engine's CLI jar is embedded in every mod jar as `dragonbackup/dragonbackup-cli.jar`.
On first use `EmbeddedEngine` extracts it to `config/dragonbackup/cli/dragonbackup-cli-<crc>-<size>.jar`
(a mod update extracts its own copy and deletes the old one) and runs it with the game's
Java: `java -Xmx<M>m -jar dragonbackup-cli-<crc>-<size>.jar --threads N <command> ...`, where `M`
is the `engineMemoryMB` setting (0: Java's default) and `N` the `backupThreads` setting for
backups (0: a quarter of the cores, from 1 to 4) and `restoreThreads` for restores (0: half
the cores, at most 8). On Java 17 and later it adds `--enable-native-access=ALL-UNNAMED`, as
SQLite's driver loads a native library.

Backups (`mod-backup`, `mod-backup-game-folder`) run below the game's priority:
`nice -n 5 java ... --priority below-normal` (`nice` where there is one; `--priority` sets the
engine's thread priority, which Windows honors and Linux and macOS ignore). They give way
only when the game wants the CPU, so on a computer with cores to spare a backup takes as
long as before. Work in the background after a backup (`recompress-jars`, `mod-mirror`)
runs lower still, under backups too: `nice -n 19` and `--priority lowest`, one thread.
Restores keep the normal priority (the backup before a restore is a backup: behind the
restore screen the game leaves it the CPU anyway).

Running the engine as its own process keeps its classes and SQLite's native library out
of the game, and a failing backup cannot take the server down. The command lines the mod
runs are logged (`Spawning backup process: ...`) when `verbose` is on.

## Backups

1. **Pause saving.** `save-all flush` and `save-off` (the equivalent calls on each
   loader), so the world on disk is complete and stops changing. The flush's last step,
   waiting on the server thread for the storage threads and then forcing every open region
   file to the disk, is left out where it can be (`UnforcedSave`): a mixin on the storage
   threads' wait (Fabric, Forge and NeoForge from 1.16; Fabric and Forge 1.14-1.15 have no
   such force, or no Mixin) hands it to the backup, which waits for the writes on its own
   thread with saving paused. The copy reads the files through the operating system, which
   already has every write; the force only matters for a power cut, which changes nothing
   for a backup. On Paper 1.19.4+ and Spigot 1.18+ the plugin runs `save-all` and waits for the storage
   threads the same way (Paper's own from 1.19.4, after the chunks it is unloading; Minecraft's on Spigot from 1.18, first
   clearing the 10 s within which a save without flush skips a chunk it saved); Spigot
   1.16-1.17 keep `save-all flush` with the force left out of their region files, and older
   Paper forces none by default (see mod-architecture.md, "The save before a backup, by
   version").
2. **Copy the world** to `<tempCopyBase>/dragonbackup_<time>_<n>/<world>` (`tempCopyBase`
   defaults to `<backupStore>/.temp-copies`). On APFS, Btrfs and XFS the copy is a
   copy-on-write clone, which is instant and takes no space. The copy may take as long as it
   needs; a cancel, too little space or the world closing stops it.
3. **Resume saving** (`save-on`). The game carries on while the copy is backed up. If an
   administrator had turned saving off with `/save-off` before the backup, it is turned on for
   the backup's save (Minecraft before 1.16 saves no chunks otherwise) and off again here.
4. **Run `mod-backup`** on the copy (below) and wait for it.
5. **Report** the result from the notification file: in chat (players with Dragon Backup
   level 0 or more, `notifyOpsOnly`) and in the game log.

`/dragonbackup start gamefolder` skips steps 1-3 and runs `mod-backup-game-folder` on
the game folder. A Bukkit server with several world folders copies them all into one
bundle (`worlds/<folder>/...`) and passes the others with `--additional-world-path`, so
they become one snapshot.

### `mod-backup`

```bash
java -jar dragonbackup-cli.jar --threads 4 mod-backup \
  --world-path /srv/mc/world --store-path /srv/mc/dragon_backups/world \
  --restore-path /srv/mc/dragon_backups/.temp-copies/dragonbackup_20261008_120000_42/world \
  --world-name world --game-folder-path /srv/mc --game-folder-name mc \
  --validate --diff-threshold 0.5 \
  --notify-failure-path /srv/mc/dragon_backups/world/private/logs/notify/dragonbackup_notify_1759924800000.json \
  --progress-file /srv/mc/dragon_backups/.temp-copies/progress.json --verbose
```

| Argument | Meaning |
|---|---|
| `--world-path` | The live world folder (recorded in the snapshot; the restore target). |
| `--additional-world-path P` | More world folders backed up into the same snapshot (Bukkit; repeatable). |
| `--store-path` | The world's store. |
| `--restore-path` | The temporary copy to back up instead of `--world-path`; deleted after a valid backup. |
| `--world-name`, `--name` | The world's name, and the snapshot's name (scheduled and pre-restore backups name theirs). |
| `--policy-file`, `--exclude-path P` | Extra ignore rules, and paths to leave out (the store and temporary folders). |
| `--game-folder-path`, `--game-folder-name`, `--game-folder-store-path`, `--game-folder-policy-file` | Also back up this game folder into the game folder store (default `_gamefolders/<name>` next to the store), linked to the world snapshot. |
| `--validate` / `--no-validate`, `--full-validate` | Check the snapshot against the copy afterwards (the default; see [validation](validation.md)); `--full-validate` rebuilds everything. |
| `--diff-threshold` | The `diffThreshold` setting. |
| `--copied-at MS`, `--read-all` | When the temporary copy began (milliseconds since 1970): files modified shortly before it are read again by the next backup; and the `readAllFiles` setting. |
| `--carried FILE` | The files the copy left out because the copy index said the backup would not read them ([java-engine.md](java-engine.md#copies-of-what-did-not-change)). |
| `--keep-cut-off` | The `keepCutOffBackups` setting: a backup that was cut off before it finished is kept as a partial snapshot by the next backup, not deleted. |
| `--notify-failure-path` | Where to write the notification file (below), on success too. |
| `--progress-file` | Where to write progress (below). |
| `--mod-loader`, `--mod-version`, `--mod-minecraft-version` | Recorded in the snapshot. |
| `--initiated-by K`, `--initiated-by-name N`, `--initiated-by-uuid U`, `--note T` | Who asked for the backup (`player`, `console`, `command` or `schedule`; the name and UUID) and their note: metadata `initiated_by` and `note`. The mods pass them as `--option=value`, so a value may start with `-`. |
| `--from X,Z --to X,Z --dimension DIR` | A chunk range backup (chunk coordinates; `DIR` is the region folder as the store names it). `--restore-path` then holds copies of only the range's chunks, at their store paths; there is no game folder. |
| `--keep-free=0` | A forced backup or restore (`force`): no space kept free. |
| `--verbose`, `-v` | Print each step. |

`mod-backup-game-folder` takes `--game-folder-path`, `--store-path` (the game folder
store), `--game-folder-name`, `--game-folder-policy-file`, `--exclude-path`, `--name`,
the request options, the validation and diff options, `--notify-failure-path` and
`--verbose`. Both record `source_size` (bytes backed up) in the snapshot's metadata.

### Exit statuses

| Status | Meaning | What the mod does |
|---|---|---|
| 0 | Backed up (and validated). | Deletes the temporary copy and reports the result. |
| 1 | The backup failed. | Keeps the temporary copy (listed as orphaned) and reports the reason. |
| 2 | Validation failed: the snapshot does not reproduce the copy. | Keeps the copy for inspection and reports it to operators. |

Any engine command also exits with 2 on a usage error; the notification file tells the
two apart. Other commands exit with 0 or 1, `restore-chunks` with 3 when it refuses chunks
(see `help restore-chunks`), and `complete-restore-swap --defer-if-busy` with 3 when the
world is still in use (below). All statuses: [command-line.md](command-line.md#exit-status).

### Notification file

Written to `--notify-failure-path` when the backup ends, whatever the outcome (the mods put it in the store's
`private/logs/notify/`, which keeps the newest successful ones and every failure's):

```json
{
  "status": "success",
  "timestamp": "2026-10-08T12:01:32Z",
  "latest_snapshot_version": 42,
  "latest_environment_snapshot_version": 17,
  "world_name": "world",
  "source_path": "...",
  "source_size": 9129579391,
  "snapshot_added_size": 441091,
  "store_path": "...",
  "store_total_size": 7424966656,
  "environment_store_path": "...",
  "environment_source_size": 612345678,
  "environment_snapshot_added_size": 5216254,
  "environment_store_total_size": 5802557440
}
```

`"status": "backup_failed"` adds `reason` and the temporary copy paths.
`"status": "validation_failed"` adds `reason`, the chunk and file counts that were valid,
`temp_copy_path`, `keep_for_troubleshooting: true` and `next_steps`.

### Progress file

With `--progress-file` (`mod-backup`, `mod-backup-game-folder`, `restore`), the engine
keeps a JSON file of its phase (`environment_backup`, `backup`, `environment_validation`,
`validation`, `restore`: the game folder's backup and check apart from the world's, as
their speeds differ) and, per phase, the region files and other files done and in total
(`<phase>_region_completed`, `<phase>_region_total`, `<phase>_non_region_...`) and the work
done and in total (`<phase>_work_completed`, `<phase>_work_total`): the files' lengths plus
64 KiB for each file, about what opening it costs, so that many small files count for
their time. A file the copy left out as unchanged counts as a file only, in the backup and
in the check, as neither reads it. A total of -1 means the phase has not counted its files
yet. Updates are merged under a lock file
at most once a second, so several processes (the world and the game folder, a pre-restore
backup and the restore) can share one file; a restore keeps totals already in the file, so
the mod can write the restore's totals (from `snapshot-counts --json`: `region_file_count`,
`other_file_count`, `total_bytes`, `work`) before the pre-restore backup starts.

The mod reads the file every second and estimates the time left from it
(`ProgressEstimate`): each remaining phase's work over its rate, the rate measured as the
phase runs blended with the rate this world's earlier operations measured (kept in
`dragonbackup-worlds.json`). A game folder of many small files goes several times slower
than a world whose region files are mostly unchanged, so each keeps its own rate; with one
rate for both, measured on the game folder first, the time left showed many times the real
one until the world's turn came. A phase that has run a few seconds scales the others'
starting rates only once it has done 1% of its work. `/dragonbackup status` shows it, and so does a progress bar
above the hotbar during restores (`/dragonbackup progress on|off` per player, kept in
`dragonbackup-players.json`).

### Warnings

Lines starting with `Warning: game folder: ` (for example a world found in the game
folder, or paths the ignore rules left out) are collected by the mod and sent to
operators after the backup.

### `mod-mirror`

After a backup succeeds, a mod with `mirrorFolders` set starts the engine again, in the
background and at the lowest priority (Starting the engine), to bring the mirrors up to
date (java-engine.md "Mirrors"): `mod-mirror --store-path STORE [--game-folder-store-path
STORE] --mirror DIR [--mirror DIR ...] --check-every N --notify-failure-path FILE` (an
game folder backup alone: `--game-folder-store-path` only). Like a backup, it takes
`--keep-free SIZE` (default auto) for each mirror's drive. It reads the stores without their
write lock, so the next backup does not wait for it; the mod runs one per store at a time, and
once more if a backup ended meanwhile. After syncing, it checks an Nth of each mirror (the
rolling check, java-engine.md "Mirrors": all of it once every N syncs, `mirrorCheckEvery`,
24 by default; 0 never): stored chunk and file versions rebuilt and checked against their
recorded hashes as `verify all --deep` does, and none the store holds missing,
holding the mirror's write lock and with the one engine thread the mod gives it; where it is
goes in `mirror_check` in the mirror's `store_meta`. The notification file then holds
`{"status": "success", "mirrors": [{"path", "ok", "message", "checked"?, "verified"?,
"damaged"?, "files"?, "storeDamaged"?, "storeMissing"?}, ...]}`, one entry per mirror
(`checked`: what this sync's part was; `verified`: how a pass through the whole mirror that
ended went, or false when this part found damage; `files`: snapshot
files that differed from the store's and what was done; `storeDamaged`: store rows a sync found
failing their hash and did not copy; `storeMissing`: snapshots the store holds whose manifests
are missing, so the mirror kept its files); it exits 0 even if a mirror failed, and the mod shows each failed one in
chat ("Mirror ... not updated: ..."), each damaged one ("Mirror ... is damaged: ...") and each
of the others, also when scheduled backups are quiet. A damaged mirror is reported again at its next check,
not at every sync.

With `--check-store-every N` (`storeCheckEvery`, 24 by default; 0 never), the same process then
checks an Nth of each store's own data, and the mod runs it for that even without mirrors (no
`--mirror`). The notification file gets `"stores": [{"store", "checked", "damaged"?,
"example"?, "failed"?}, ...]`: `checked`: what this time's part was; `damaged`: how many stored
versions are damaged, only when some were not known yet, and `example` the first of them;
`repaired`: how many were repaired from the mirrors given; `left`: how many were not; `failed`:
why the store could not be checked. `repaired` without `damaged`: a mirror not connected before
has repaired what was known. On `damaged` the mod shows an error ("Damage found
in the stored backups of ...") and, unless `left` is 0, starts a backup, `--initiated-by check`,
at most once an hour; while something else runs or the world closes, it leaves the repair to the
next backup (java-engine.md, "Damage in the store").

## Restores

A restore never replaces files the running game has open:

1. The mod backs up the current world (and the game folder) first, named as a
   pre-restore backup; for a game folder restore with
   `backupAllWorldsBeforeGameFolderRestore`, every other world in `saves/` too.
2. `restore SNAPSHOT OUTPUT --progress-file F` rebuilds the snapshot in
   `<tempCopyBase>/restore-sessions/dragonbackup_restore_<time>` (`snapshot-counts --json`
   gives the totals first), and
   `restore-preserve-ignored --source-path OLD --dest-path NEW --snapshot-kind world|game folder
   --backup-policy-file F --restore-policy-file F` moves what persists from the old world
   into the restored one: the paths the backup left out (by its ignore rules) unless a
   negated restore rule drops them, and the paths the restore rules keep (defaults in
   `Preserve.java`: `*_KEPT_ON_RESTORE`, `SHARED_DROPPED_ON_RESTORE`). The mods pass their
   shared rule files (`rules/world-backup.txt`, `rules/world-restore.txt` and the
   game folder ones in their config folder); a folder's own rules
   (`dragonbackup/rules/backup.txt` and `restore.txt`, which the mods create in each world at
   server start) are read from the folder and come after them.
   Each moves whole and replaces the restored copy, if the snapshot had one; restored
   copies of paths that persist but no longer exist are removed. Nothing is merged. The
   exception is a folder that is left out but holds something a `!` rule takes back: what the
   rule takes back comes from the snapshot, and the rest of the folder moves piece by piece.
   So the restore need not write them: with `--swap-into LIVE --snapshot-kind K
   --backup-policy-file F --restore-policy-file F [--exclude-path REL ...]` (the rules the
   swap will use, and for a game folder the paths it keeps as they are) `restore` leaves
   out every path that persists, except inside a dropped folder, and the result after the
   swap is the same. Not for a snapshot of several world folders (Bukkit's), whose paths
   are not the live folder's.
   A restore also adds `--keep-unchanged RECORD` (in the session folder: `kept-files.json` for a
   world, `kept-game-folder-files.json` for a game folder). Files that are there already as the
   snapshot has them are not written, and RECORD lists them. The state file names it
   (`kept_files`, `kept_environment_files`), and the swap moves those files from the old folder
   into the restored one
   ([java-engine.md](java-engine.md#restores-that-write-only-what-differs)).
3. The world is closed: singleplayer leaves to a screen saying it is being restored (no
   buttons; `SingleplayerRestoreFlow`), a dedicated server stops. The mod swaps the folders once the server has saved and closed its worlds
   (`BackupProcess.onServerShutdownComplete`; in singleplayer on a thread of its own, the
   restore screen showing meanwhile), and keeps the old folder until the restored
   world has started. It passes `--defer-if-busy`: on Windows, a swap refused because
   something still holds a file in the world (NeoForge and Forge 1.16+ watch
   `<world>/serverconfig/` until after that point) is put back with nothing moved, the
   state stays `prepared` and the command exits with 3; the mod then swaps it once the game
   lets go, with the helper of step 4 on a dedicated server, or in singleplayer by trying
   again every 2 s, three times; then the game closes (the screen says so first) and the
   helper swaps once it has exited (`BackupProcess.closeToFinishRestore`), and the next
   start says the restore was finished, or why not and where the helper's log is. Tests
   only: while a file named like the state file plus `.test-busy` exists, a swap with
   `--defer-if-busy` finds the world in use on any system.
4. A game folder restore (and every Bukkit world restore, since Bukkit disables plugins
   before it saves) writes a state file and starts
   `complete-restore-swap --state-file F --wait-pid PID --wait-lock F.game` as a detached
   process. It waits for the game process to exit and then swaps the folders. The game holds
   `F.game` locked (`BackupProcess.holdGameLock`) until its process ends, and the helper goes
   by that lock (`ModCommands.waitForGameExit`): in a launcher's sandbox, looking a process up
   may be refused or never answered. Without the lock (a drive that has none) it goes by the
   process alone. After the wait it reads the state again, and does nothing if the restore is
   no longer prepared. For a game folder restore it also lists the game folder's entries
   before the wait, and every 0.5 s after it until they have stayed the same for 2 s (10 s at
   most). What was there while the game ran and is missing twice in a row is taken for a
   launcher's, set up for each start. The state records those names (`removed_on_close`), and
   the swap does not put them back, or leaves them alone if they are there again
   (`ModCommands.removedOnClose`). The helper's log names them, and the next start tells the
   player, with where the backup's copies are. Dawn's Auto Sync works so. The state lists what
   game folder backups left out (`environment_preserve_exclude_relpaths`: the world
   folders the server reports, the stores), which the swap keeps as it is, and for a world
   restored with the game folder the folders its restore wrote (`restored_world_relpaths`,
   besides the world itself), which the game folder's preservation leaves alone. It also
   names the rule files in use (`world_backup_policy_file`, `world_restore_policy_file`,
   `environment_backup_policy_file`, `environment_restore_policy_file`): the swap reads
   them from the old game folder, where they were before the restore. Paths in the state
   that would leave the game folder (`..`, absolute) are ignored. The game folder itself
   never moves (Windows refuses to rename a folder a program works in or holds a file in):
   its entries do, one by one, and an entry the snapshot lacks that the restore would keep
   whole (the world, the stores) stays where it is (`swap_kept_in_place`). The helper runs
   from a copy of the engine jar in the restore's session folder, not from `config/`. Before
   restoring a world into the restored game folder, the mod removes any copy of it the
   game folder snapshot held, and spreads a restored snapshot of several folders (Bukkit's
   `<level>_nether`, ...) into the game folder.
   A server that is not on Windows adds `--or-when-told`, and stays until the swap is done
   (`BackupProcess.letHelperSwap`): once its server thread has ended, it writes a line to the
   helper's standard input from a shutdown hook, and waits for the helper to exit. The helper
   then waits for the world's lock instead of the process. If the server exits without having
   said anything, the helper swaps after that, as it does without the flag.
5. A restore still `prepared...` at the next start, with no helper holding its lock (the
   server and the helper were killed, or the computer stopped), is cancelled before any world
   opens: the mod sets the state to `swap_failed` with `swap_not_begun`, and says so once the
   server has started. Nothing is run and nothing is moved. A helper that still holds its lock
   a minute into that start, with nothing moved and `F.game` free, has missed the game's exit:
   the mod takes `F.game` and cancels the restore the same way (`BackupProcess.giveUpOnHelper`).
   A swap that has begun (`swapping`) is never cancelled by a start: it is waited for however
   long it takes.

Partial restores run `restore-chunks SNAPSHOT WORLD --from X,Z --to X,Z --blocks --dimension D`
first with `--dry-run` (the summary the player confirms). The
pre-restore backup is then a chunk range backup of the same chunks (saving pauses only
while they are copied), and the state file says `prepared_chunks`, with `snapshot_version`,
`chunks_from`, `chunks_to` (chunk coordinates), `dimension`, `force`, `store_path`,
`chunk_restore_target` (the world folder, or for a Bukkit server the folder holding its
world folders) and `rollback_world_path`. Once the world is closed,
`complete-restore-swap --state-file F` puts the chunks into the live region files, copying
the originals to `rollback_world_path` first, and marks the state `swapped` (or
`swap_failed`, reported at the next start; a failed one is never applied later).

A restore asked for with `force` (`/dragonbackup restore ... force`) is run with
`--keep-free=0`, as is the backup before it, so neither keeps space free, and
`restore-chunks` also gets `--force`.

## Housekeeping

- `list --json` lists snapshots for `/dragonbackup list` and `/dragonbackup info`: besides
  sizes and counts, each entry has `note`, `initiated_by`, `source_size`,
  `linked_environment_snapshot_version` (world snapshots), `linked_world_snapshot_version`
  (game folder snapshots) and `chunk_range` (chunk range backups). A snapshot whose file
  cannot be read has only `version` and `error`. The mod takes the snapshots' numbers from the
  names in the store's `snapshots/` folder and asks only for those it shows
  (`--snapshots 41,40,39`), so its commands take as long with a thousand snapshots as with ten.
- `note SNAPSHOT --note=TEXT` sets a snapshot's note (`/dragonbackup note`); without
  `--note` it removes it.
- Temporary copies and their state are tracked in an orphan manifest in the store.
  `prune orphaned tempcopies|all --temp-base DIR` (`/dragonbackup prune orphaned ...`)
  deletes those left by failed backups, and `advance-tempcopy-queue --temp-base DIR --json`
  runs before each backup and restore when `autoPruneTempCopies` is on: it deletes the
  copies queued the time before and queues the stale ones for the next time.
- `estimate-size --source-path P --snapshot-kind world|game folder --store-path S
  --policy-file F --exclude-path P` reports how much a backup would read after the ignore
  rules.
