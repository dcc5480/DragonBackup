# Chat messages

For developers: every message the mods show players, and what causes it. A message in the code
that is missing here, or one here that the code no longer has, fails
`tests/ci/test_chat_messages.py`.

- [How messages are shown](#how-messages-are-shown): who sees them, colors, pages, paths
- [Commands](#commands): [any command](#any-command), [help](#help), [status and
  problems](#status-and-problems), [list, info and note](#list-info-and-note), [starting
  backups](#starting-backups), [chunk ranges and mark](#chunk-ranges-and-mark), [asking for a
  restore](#asking-for-a-restore), [cancel](#cancel), [progress, quiet and
  schedule](#progress-quiet-and-schedule), [prune](#prune), [op and deop](#op-and-deop)
- [During backups](#during-backups)
- [During restores](#during-restores)
- [After the next start](#after-the-next-start)
- [Where the backups are kept](#where-the-backups-are-kept)
- [Warnings from the engine](#warnings-from-the-engine)
- [Reasons inside other messages](#reasons-inside-other-messages)
- [Outside chat](#outside-chat): the restore screen, the progress bar, refused logins
- [Help texts](#help-texts)

## How messages are shown

**Notation.** `{...}` stands for what is filled in, such as a number, a size or a reason
([Reasons](#reasons-inside-other-messages)). Messages are given without their color code and
without `[DragonBackup]` in front, which most have. `{area}` is `blocks {x},{z} to {x},{z} ({n}
chunks) of {dimension}`, or in `info` `blocks {x},{z} to {x},{z} of {folder}; the rest of the world
is snapshot #{n}`. `{time}` is such as `2h 5m`.

**Colors.** Green: done or going on. Yellow: a warning, or nothing to do. Red: an error or a
refusal. Gold: a title, or a question waiting for an answer. Gray: a hint, or a command that takes a
moment. Messages about
backups and restores that give no color of their own get one from their words
(`BackupProcess.formatNotificationMessage`): red with ⚠ if they contain "failed", "aborted" or
"error", green if they start with "Starting" or "Restore of" or contain " complete", else
yellow. A message that only informs must therefore not contain those first three words.

**Who sees them.** Answers to a command go to whoever ran it. Everything else (the sections
from [During backups](#during-backups) on) goes to online players with Dragon Backup level 0
or more, or to everyone if `notifyOpsOnly` is `false`, and to the game's log as `[chat] ...`
with full paths. Nobody is told a failure's message once the operation was cancelled.

**The list of problems.** Red messages about backups and restores, and warnings, are also kept
for `/dragonbackup problems` (`RecentProblems`).

**Paths** are shortened for players (`ChatPaths`): the game folder is left out, a backup or
temp folder elsewhere is `<backupStore>` or `<tempCopyBase>`, and the home folder is `~`.

**Pages.** The closed chat shows 10 rows, so long answers come a page at a time
(`ChatPages`). The title then ends with the page and the command for the next one:
`Commands (1/3; next: /dragonbackup help 2)`. A number past the last page shows the last. The
server console gets all of it at once, without page numbers. These are paged:

| Command | Title | A page holds |
| --- | --- | --- |
| `/dragonbackup help [page]` | `Commands` | whole entries, up to 10 rows with the title |
| `/dragonbackup help <command> [page]` | `/dragonbackup {command}` | the same |
| `/dragonbackup restore help [page]` | `Restore help` | the same |
| `/dragonbackup problems [page]` | `Recent problems (UTC)` | the same; a problem longer than that has a page of its own |
| `/dragonbackup list [page]` | `Backups (UTC)` | 9 or 8 backups, one row each, cut with … if longer |
| `/dragonbackup list environment [page]` | `Environment backups (UTC)` | the same |

No other answer is paged. The longest are `status` (up to 9 lines) and `op list` (a line for
each player listed).

## Commands

### Any command

| Message | Color | When |
| --- | --- | --- |
| `Usage: {usage}` | yellow | The command is incomplete or has too many words ([usages](#usages)). |
| `This needs Dragon Backup permission level {n} ({what it allows}); you have level {n}.` | red | The player's level is too low (`you have every level` if the setting asks for more than 4). |
| `You do not have permission to use /dragonbackup.` | red | The player has no Dragon Backup level. On Bukkit the permissions `dragonbackup.use` and `dragonbackup.oplevel.{n}` count as op levels. |
| `Dragon Backup: the server is not available.` | red | The command came while no server was running. |
| `Expected a number but found '{text}'.` | red | A word where a number belongs. |
| `The number must be at least {n}, found {n}.` | red | A number that is too small. |
| `The number must be between {n} and {n}, found {n}.` | red | A number out of range. |
| `Backups are turned off (backupEnabled is false in Dragon Backup's settings).` | red | A command that starts a backup, with `backupEnabled` off. |
| `Backups are off in hardcore worlds (allowBackupsInHardcore is false in Dragon Backup's settings).` | red (yellow in `status` and `schedule`) | A command that starts a backup or restore, in a hardcore world. |
| `Wait for the running {operation} to end (/dragonbackup status shows how far it is).` | yellow | A backup or restore is asked for while another operation runs. `{operation}` is one of `backup`, `scheduled backup`, `chunk backup`, `environment backup`, `all-world backup`, `restore`, `chunk restore`, `backup store move`. |
| `Dragon Backup cannot run: {reason}` | red | The jar has no engine: `The backup engine is missing from the mod jar; reinstall the mod.` |

### Help

`/dragonbackup help` lists the commands the player's level allows ([usages](#usages)) and
ends with a gray hint. The texts of `help <command>` are under [Help texts](#help-texts).

| Message | Color | When |
| --- | --- | --- |
| `/dragonbackup help <command>: what one command does` | gray | The last line of `help`. |
| `There is no /dragonbackup {command}; /dragonbackup help lists the commands.` | yellow | `help` for an unknown command. |

### Status and problems

| Message | Color | When |
| --- | --- | --- |
| `You can use every Dragon Backup command.` | green | `status` at level 4. |
| `Your Dragon Backup permission level: {n} ({what it allows}).` | green | `status` at a lower level. |
| `{Backup or Restore} in progress ({activity}): {percent}%, {time left}.` | green | `status` during a backup or restore. The activities are under [Outside chat](#outside-chat). |
| `{Backup or Restore} in progress...` | green | The same, before anything can be measured. |
| `Running for: {time}` | green | The line after either. |
| `No backup or restore is running.` | yellow | `status` otherwise. |
| `Previous successful backup: {time} of play ago.` | green | `status`. |
| `No successful backups have been recorded in this world yet.` | yellow | `status` in a world never backed up. |
| `Scheduled backups every {time} of play; next in {time} of play.` | green | `status` and `schedule`. |
| `Scheduled backups every {time} of play; next in {time} of play, if anyone comes online by then (nobody has since the last one).` | green | The same on a server where nobody has played since the last backup (`skipIfNobodyPlayed`). |
| `Scheduled backups every {time} of play; the first is timed once the world is running.` | green | The same just after the world opened. |
| `No scheduled backups.` | yellow | The schedule is off. |
| `Backups are turned off (backupEnabled is false in Dragon Backup's settings), scheduled ones too.` | yellow | `status` and `schedule` with `backupEnabled` off. |
| `Scheduled backups are unavailable on this loader version.` | yellow | The loader gives no world time to schedule by. |
| `{the backups' folder is missing}` | red | `status`, while it is ([where](#where-the-backups-are-kept)). |
| `No errors or warnings from this world's backups and restores.` | green | `problems` with none kept. |
| `{date and time} {kind} error: {text} ({n} times)` | red, gray once over | A line of `problems`; `({n} times)` only if it was repeated. |
| `{date and time} {kind} warning: {text} ({n} times)` | yellow, gray once over | The same for a warning. |
| `The latest {kind} had {n errors and n warnings}: see /dragonbackup problems` | red or yellow | A player with level 0 or more joined, or ran `status`, and has not seen a problem of the latest backup or restore. `{kind}` is `backup`, `chunk backup`, `environment backup` or `restore`. |
| `The latest backups and restores had {n errors and n warnings}: see /dragonbackup problems` | red or yellow | The same for problems of several kinds. |

### List, info and note

| Message | Color | When |
| --- | --- | --- |
| `Reading the backups...` | gray | `list` and `info`, before they read. |
| `#{n}  {date} {time}  {name}` | green, gray, white | A line of `list` (times in UTC). |
| `#{n}  cannot be read: {reason}` | red | A backup whose file is damaged or missing. |
| `No backups of this world have been made yet; /dragonbackup start makes one.` | yellow | `list`, `info`, `note` or `restore` without any. |
| `No environment backups have been made yet; /dragonbackup start makes one.` | yellow | The same for environment backups. |
| `Failed to list backups: {reason}` | red | `list` could not read the store. |
| `There is no {world or environment} snapshot #{n}; /dragonbackup list shows them.` | red | A number that does not exist (`list environment` for environment snapshots). |
| `{World or Environment} snapshot #{n}: {name}` | gold | `info`, first line. |
| `Made {date} {time} UTC by {player}.` | green | `info`. In place of the player: `the schedule`, `the server console`, `the check of the stored backups` (a backup that started by itself to repair damage); ` (UUID stored)` follows a name whose UUID is kept too. |
| `{World or Environment} snapshot: #{n}` | green | `info`: the other half of the same backup. |
| `Chunk range backup: {area}.` | green | `info` for a chunk backup. |
| `World: {size}. Added to the store: {size}. Store total after it: {size}.` | green | `info`; `Game folder: ` or `Backed up: ` for an environment or chunk backup. |
| `Snapshot #{n} cannot be read: {reason}` | red | `info` or `restore` for a damaged one. |
| `Failed to read the snapshot: {reason}` | red | `info`, or a chunk restore without corners, could not read the store. |
| `Changing the note...` | gray | `note`, before it writes. |
| `Set the note of {world or environment} snapshot #{n}.` | green | Done. |
| `Removed the note of {world or environment} snapshot #{n}.` | green | `note` without text. |
| `Could not change the note: {reason}` | red | The store could not be written. |

### Starting backups

A backup's own messages are under [During backups](#during-backups).

| Message | Color | When |
| --- | --- | --- |
| `Backing up {area}...` | green | `start chunks`. |
| `This will back up every valid world under saves/ once.` | gold | `start all`, the first time. |
| `Run /dragonbackup start all again within 60s to proceed (/dragonbackup cancel: don't).` | gold | The line after it. |
| `Could not start the all-world backup: another backup or restore was started just before.` | yellow | Two commands at the same moment. |
| `Could not start the environment backup: another backup or restore was started just before.` | yellow | The same. |

Before the first backup, whoever asked for it is told what it takes. The low space lines
also come before later backups.

| Message | Color | When |
| --- | --- | --- |
| `The first backup may add up to {size} to the backups, and needs {size} more for temporary copies while it runs.` | yellow | The world or the game folder has no backups yet. |
| `Backing up every world may add up to {size} to the backups, and needs up to {size} more for temporary copies while it runs.` | yellow | `start all`. |
| `The game folder holds {size} to back up; this may add up to {size} to the backups.` | yellow | `start environment`. |
| `Low disk space: the backup may need about {size} on the disk for the {temporary world copy, world backups}, which has {size} free.` | yellow | The estimate comes close to the free space. Also `temporary environment copy`, `environment backups`, `temporary world copies`, `backups of {world}`. |
| `Low disk space: {size} free where the world's backups are kept.` | yellow | Little space is left, whatever this backup needs. |
| `Low disk space: {size} free where the environment backups are kept.` | yellow | The same for environment backups. |

### Chunk ranges and mark

| Message | Color | When |
| --- | --- | --- |
| `Ranges are whole chunks: the corners {x},{z} and {x},{z} round out to the chunk borders around them.` | gray | Corners that are not on chunk borders. |
| `At your permission level a chunk range {backup or restore} may be at most {n} chunks on a side; this one is {n} by {n}.` | red | An area over the limit for the level (`chunkRangeBackupLimit`, `chunkRangeRestoreLimit`). |
| `Stand at one corner of the area and run /dragonbackup mark, then at the opposite corner and run it again.` | gold | A command with `mark` in place of the corners. |
| `Ranges are whole chunks: every chunk the area touches is included.` | gray | The line after it. |
| `First corner: {x}, {z} in {dimension}. Now stand at the opposite corner and run /dragonbackup mark.` | green | The first `mark`. |
| `Second corner: {x}, {z}.` | green | The second `mark`; the command then runs. |
| `The first corner is in {dimension} and you are in {dimension}; mark the second corner in {dimension}.` | red | The corners are in two dimensions. |
| `No chunk range command is waiting for corners; start one with /dragonbackup start chunks mark [force] [note] or /dragonbackup restore chunks <snapshot> mark [force] [note].` | yellow | `mark` on its own. |
| `Only a player can mark corners.` | yellow | `mark` from the console. |
| `Only a player can mark corners; give the corners' coordinates instead.` | yellow | A command with `mark` from the console. |

### Asking for a restore

| Message | Color | When |
| --- | --- | --- |
| `Checking the snapshot...` | gray | `restore`, before it reads the store. |
| `Failed to read the backups: {reason}` | red | It could not be read. |
| `Snapshot #{n} is partial ({why}): what it lost is listed as in the snapshot before, so it is not restored in game. The command line's restore --allow-partial restores it.` | red | A snapshot imported from a zip that was cut off or held only changes. |
| `You asked to restore world snapshot #{n}.` | gold | The snapshot can be restored. |
| `You asked to restore environment snapshot #{n}.` | gold | The same for `restore environment`. |
| `Environment snapshot #{n} will also be restored.` | gold | An environment snapshot was named too. |
| `An environment snapshot brings back mods and scripts, which run when the game starts: restore one only from your own backups, or from a source you would trust with a modpack.` | yellow | Any restore with an environment snapshot. |
| `What happens next: /dragonbackup restore help.` | gold | Every whole restore. |
| `What is done in the world after you confirm is lost: the restore replaces it.` | gold | A restore of the world. |
| `Run /dragonbackup restore confirm within 10m to begin (/dragonbackup restore cancel: don't).` | gold | The last line. |
| `Checking {area} in snapshot #{n}...` | gold | `restore chunks`: the engine looks at what would change. |
| `Checking snapshot #{n}...` | gray | `restore chunks` without corners. |
| `Snapshot #{n} holds {area}.` | gold | Then the area comes from the chunk backup. |
| `Snapshot #{n} is a backup of the whole world; give the blocks to restore: /dragonbackup restore chunks <snapshot> [<x1> <z1> <x2> <z2> [dimension]] [force] [note]` | red | `restore chunks` without corners for a whole backup. |
| `This backs up these chunks first, then closes the world to put them back; the rest of the world keeps everything until it closes.` | gold | The check found nothing wrong. |
| `{the engine's lines}` | green, red for an error or warning | The check's result, at most 6 lines: what would change, or why it refuses ([Reasons](#reasons-inside-other-messages)). |
| `To restore anyway, add force at the end of the command. Chunks from a newer Minecraft may fail to load or be made anew, and conflicting block ids turn blocks into others; the backup made first can undo it.` | yellow | The check refused, and `force` overrides it. |
| `Confirming once the snapshot check is done...` | gray | `restore confirm` during the check. |
| `Another restore was asked for since the one you confirmed: confirm that one if you want it.` | yellow | A second `restore` during the check. |
| `No restore is waiting for confirmation. Run /dragonbackup restore <snapshot> first.` | yellow | `restore confirm` with nothing asked, after 10 minutes, or after the world was closed. |
| `Only {player}, who asked for this restore, can confirm it. /dragonbackup restore cancel cancels it.` | yellow | Someone else ran `restore confirm`. |
| `Could not start the restore: another backup or restore was started just before.` | yellow | Two commands at the same moment. |
| `Starting restore of world snapshot #{n}...` | green | Confirmed. |
| `Starting restore of world snapshot #{n} and environment snapshot #{n}...` | green | The same for both. |
| `Starting restore of environment snapshot #{n}...` | green | The same for the game folder. |
| `Starting restore of {area} from snapshot #{n}...` | green | The same for chunks. |

### Cancel

| Message | Color | When |
| --- | --- | --- |
| `Cancelling the {operation}...` | yellow | Something is running; what it says once stopped is under [During backups](#during-backups) and [During restores](#during-restores). |
| `It is already being cancelled.` | yellow | A second `cancel`. |
| `The restore is ready and the world is closing to put it in place; it can no longer be cancelled.` | yellow | Too late. |
| `Cancelled the restore that was waiting for confirmation.` | green | |
| `Cancelled the backup of every world that was waiting for confirmation.` | green | |
| `Stopped marking corners.` | green | |
| `No restore is running or waiting for confirmation; /dragonbackup cancel stops the {operation}.` | yellow | `restore cancel` during a backup. |
| `No restore is running or waiting for confirmation.` | yellow | `restore cancel` with nothing to cancel. |
| `Nothing to cancel: no backup or restore is running or waiting for confirmation.` | yellow | `cancel` with nothing to cancel. |

### Progress, quiet and schedule

| Message | Color | When |
| --- | --- | --- |
| `You see a progress bar during restores (/dragonbackup progress on: during backups too).` | green | `progress`, never changed. |
| `You see a progress bar during backups and restores.` | green | `progress`, turned on before. |
| `You see no progress bars; /dragonbackup status shows the progress.` | green | `progress`, turned off before. |
| `You now see a progress bar during backups and restores.` | green | `progress on`. |
| `You no longer see progress bars; /dragonbackup status shows the progress.` | green | `progress off`. |
| `Only players see progress bars; /dragonbackup status shows the progress.` | yellow | `progress` from the console. |
| `Could not save your choice: {reason}` | red | The file could not be written. |
| `Scheduled backups are quiet: no messages when they start or finish, only problems.` | green | `quiet`, while on. |
| `Scheduled backups say when they start and finish (/dragonbackup quiet on: only problems).` | green | `quiet`, while off. |
| `Scheduled backups are now quiet: no messages when they start or finish, only problems.` | green | `quiet on`. |
| `Scheduled backups now say when they start and finish.` | green | `quiet off`. |
| `Replacing the schedule of every {time}.` | yellow | `schedule <hours>` with a schedule set; the new schedule follows ([status](#status-and-problems)). |
| `The schedule needs at least 1 minute, and minutes from 0 to 59: /dragonbackup schedule <hours> [minutes], such as schedule 2 30.` | red | A time that does not work. |
| `Scheduled backups are off.` | green | `schedule off`. |
| `Scheduled backups were already off.` | yellow | The same, again. |

### Prune

| Message | Color | When |
| --- | --- | --- |
| `Deleting leftover temporary copies, in the background...` | green | `prune orphaned tempcopies`. |
| `Deleting leftovers and what restores replaced, in the background...` | green | `prune orphaned all`. |
| `{the engine's lines}` | green | What was deleted. |
| `Leftovers deleted.` | green | Done, if the engine said nothing. |
| `Cannot delete leftovers while a backup or restore is running.` | yellow | |
| `Could not delete the leftovers: {reason}` | red | |

### Op and deop

| Message | Color | When |
| --- | --- | --- |
| `{player} now has Dragon Backup permission level {n} ({what it allows}).` | green | `op` or `deop` changed it. |
| `{player} is back to the level their op level gives: {n} ({what it allows}).` | green | `default`. |
| `{player} was removed from dragonbackup-ops.json; their op level decides their level.` | green | `default` for a player who is not online. |
| `{player} set your Dragon Backup permission level to {n} ({what it allows}).` | yellow | Sent to the player it was changed for. |
| `{player} has level {n}; op raises it, deop lowers it.` | yellow | `op` with a level that is not higher. |
| `{player} has level {n}; deop lowers it, op raises it.` | yellow | `deop` with a level that is not lower. |
| `{player} is this world's host and can always use every command.` | yellow | A singleplayer host's level cannot change. |
| `{player} is not online; a player is added while online.` | red | `op` for a player not online and not listed. |
| `{player} is not online, so the level their op level gives is unknown.` | red | The change cannot be judged without it. |
| `You can set levels up to {n}, for players at level {n} or below ({player} has level {n}). Level 4 is given or taken from the server console, by a singleplayer host, or in dragonbackup-ops.json.` | red | A level or player above what one's own level allows. |
| `Could not save the change: {reason}` | red | `dragonbackup-ops.json` could not be written, or `dragonbackup-ops.json cannot be read, so nothing was changed in it: mend it, or delete it to start again`. |
| `Minecraft op level needed for each level: {list}` | gold | `op list`, first line. |
| `{player}: level {n} ({what it allows})` | green | `op list`, a line for each player. |
| `No players are listed in dragonbackup-ops.json.` | yellow | `op list` without any. |

`{what it allows}` is `no commands` (-1), `info and notifications` (0), `chunk backups` (1),
`backups` (2), `chunk restores and the schedule` (3), `restores and pruning` or `every
command` (4).

## During backups

Scheduled backups with `quietScheduledBackups` on show only the warnings and errors.

| Message | Color | When |
| --- | --- | --- |
| `Starting backup...` | green | |
| `Starting the first backup... it stores everything, so it takes longer than later ones.` | green | The world or the game folder has no backups yet. |
| `✓ Backup #{n} complete ({n} seconds).` | green | Done. |
| `✓ World source: {size}. Added: {size}. Store total: {size}.` | green | Its second line. |
| `✓ Environment #{n}. Source: {size}. Added: {size}. Store total: {size}.` | green | Its third, if the game folder was backed up too. |
| `✓ Chunk backup #{n} of {area} complete ({n} seconds).` | green | A chunk backup is done. |
| `✓ Copied: {size}. Added: {size}. Store total: {size}.` | green | Its second line. |
| `✓ Backup successful ({n} seconds)` | green | Done, but the engine's report could not be read. |
| `Starting environment backup...` | green | `start environment`. |
| `Environment backup #{n} complete ({n} seconds). Source: {size}. Added: {size}. Store total: {size}.` | green | Done. |
| `Environment backup successful ({n} seconds)` | green | Done, but the engine's report could not be read. |
| `Starting all-world backup for {n} worlds.` | green | `start all`, confirmed. |
| `All-world backup complete. Backed up {n} worlds.` | green | Done. |
| `All-world backup finished with {n} successes and {n} failures: {world: reason, ...}` | yellow | Some worlds failed. |
| `{Backup, Chunk backup or Scheduled backup} cancelled by {player}.` | yellow | `cancel`. Also `cancelled by the world closing` or `the server stopping`; that is told at the next start. |
| `Environment backup cancelled by {player}.` | yellow | |
| `All-world backup cancelled by {player} after {n} worlds.` | yellow | |

Leftovers of earlier backups and restores, told as a backup starts
([storage](storage.md)):

| Message | Color | When |
| --- | --- | --- |
| `An interrupted backup or restore left {n temporary world copies and n temporary environment copies}, deleted at the next backup start; move what you want to keep elsewhere.` | yellow | Found now. |
| `Deleted {n temporary world copies and n temporary environment copies} left by an interrupted backup or restore.` | yellow | Found the time before. |
| `What a restore replaced, kept at {path}, is deleted at the next backup start; move it elsewhere to keep it.` | yellow | The first backup after a restore. |
| `Deleted the copy of what a restore replaced, kept since the restore.` | yellow | The second one. `Deleted {n} copies` if there were several. |
| `The backups' old folder, {path}, left after moving them, is deleted at the next backup start; move it elsewhere to keep it.` | yellow | The first backup after `backupStore` was changed and the backups were copied to another drive. |
| `Deleted the backups' old folder, kept since they were moved.` | yellow | The second one. |

Problems:

| Message | Color | When |
| --- | --- | --- |
| `Backup failed: {reason}` | red | [Reasons](#reasons-inside-other-messages). |
| `Backup failed its check: {reason}` | red | The snapshot was made, but reading it back did not give what was copied (`validateBackup`). |
| `The copy it was made from is kept at {path}.` | yellow | The line after it, for finding out why. |
| `Backup not started: {low space}` | red | Less free space than backups leave ([low space](#low-disk-space)). |
| `Scheduled backup skipped: {low space}` | red | The same for a scheduled backup. |
| `Low disk space: {size} free on the disk holding {path}; backups stop before less than {size} is left there, and delete a temp copy cut short at once (it is a copy of the world as it is) so the game has room to save.` | yellow | A scheduled backup starts with just enough space. |
| `Scheduled backup skipped because another backup is already running. It will try again at the next scheduled time.` | yellow | |
| `The last three scheduled backups failed: /dragonbackup problems shows why.` | red | At the third failure in a row and each one after. Cancelled backups do not count. |
| `Environment backup failed: {reason}` | red | |
| `Environment backup failed: the backup engine could not start.` | red | |
| `Environment backup failed its check: {reason}` | red | |
| `All-world backup failed: {reason}` | red | |
| `All-world backup aborted: no valid worlds were found.` | red | |
| `All-world backup aborted: the environment backup could not start.` | red | |
| `All-world backup aborted: the environment backup failed: {reason}` | red | |
| `All-world backup aborted: the environment backup failed its check: {reason}` | red | |
| `Mirror {path} not updated: {reason}` | yellow | A mirror (`mirrorFolders`) could not be brought up to date. |
| `Mirror {path} is damaged: {reason}` | yellow | The mirror's check found damage. |
| `Mirrors not updated: {reason}` | yellow | The engine could not run. Also `Mirrors not updated: the engine exited with code {n} (see the store's log)`. |
| `Damage found in the stored backups of {store}: {n} stored chunk or file version(s) no longer match what was saved. A new backup starts now and repairs what it can. The disk may be failing, so check it.` | red | The check of the store after a backup (`storeCheckEvery`) found data that changed on the disk ([damaged backups](storage.md#damaged-backups)). `{store}` is `this world`, `the game folder` or `this world and the game folder`. Then `Starting backup...` follows. |
| `Damage found in the stored backups of {store}: ... The next backup repairs what it can. The disk may be failing, so check it.` | red | The same while something else runs or the world closes, or less than an hour after a backup started for it. |
| `Damage found in the stored backups of {store}: {n} stored chunk or file version(s) no longer match what was saved. All were repaired from a mirror. The disk may be failing, so check it.` | red | The same with a mirror (`mirrorFolders`) that had everything undamaged: no backup starts. If it had only some, `{n} were repaired from a mirror.` stands there, and what the backup repairs follows. |
| `{n} damaged version(s) in the stored backups of {store} repaired from a mirror; {n} left.` | green | Damage told of before, found undamaged in a mirror that was not connected then. |
| `Stored backups not checked: {reason}` | yellow | That check could not run. Also with `the engine exited with code {n} (see the store's log)`. |
| `Jars in {store} not recompressed: the engine exited with code {n} (run recompress-jars on the store to see why)` | yellow | The step that makes stored jars smaller failed; the backup is whole. |

## During restores

| Message | Color | When |
| --- | --- | --- |
| `Players without Dragon Backup permission are disconnected until the restore is done, as nothing done in the world meanwhile would be kept.` | yellow | A server starts a whole restore. |
| `The backup before the restore is complete. Restoring snapshot #{n}...` | green | |
| `The backup before the restore is complete. Restoring environment snapshot #{n}...` | green | |
| `Restore: {activity}, {percent}%, {time left}.` | yellow | Every so often, only to players whose Minecraft has no bar above the hotbar (before 1.8). |
| `✓ Restore of world snapshot #{n} is ready.` | green | |
| `✓ Restore of world snapshot #{n} and environment snapshot #{n} is ready.` | green | |
| `✓ Restore of environment snapshot #{n} is ready.` | green | |
| `✓ The world closes now to put it in place, then opens again.` | green | Its second line in singleplayer; `, then opens again` only with `reopenWorldAfterRestore`. |
| `✓ The server stops now to put it in place; start it again afterwards.` | green | The same on a server. |
| `✓ Minecraft closes now to finish it (if it stays open, close it yourself); start it again a minute later.` | green | The same with an environment snapshot. |
| `✓ The server stops now to finish it; start it again a minute later.` | green | The same on a server. |
| `✓ What it replaces is kept for a while; chat says where at the next start.` | green | Its last line. |
| `Pre-restore backup #{n} of the chunks is done. The world closes now, and {area} are put back from snapshot #{n} while it is closed; then it opens again.` | yellow | A chunk restore; the last part only with `reopenWorldAfterRestore`. |
| `Restore cancelled by {player}; the world was not changed.` | yellow | Also `Chunk restore`. |
| `The restore finishes once Minecraft has closed. If it stays open, close it yourself.` | yellow | Singleplayer, if the game did not close at once. |
| `The restore is ready, but Dragon Backup could not close the world.` | yellow | The loader gave no way to. |
| `Close the world (or stop the server) yourself to finish it; what is done in the world until then is lost.` | yellow | The line after it. |

Problems. Nothing has been changed after any of these:

| Message | Color | When |
| --- | --- | --- |
| `Restore not started: only {size} is free on the disk holding {path}, the restore writes {size} there, and restores keep at least {size} free there (1 GB, or a tenth of what is restored if more) so the game and other programs can still save. Free some space there. Adding force to /dragonbackup restore restores anyway (and backs up first anyway), if you accept that the disk may fill up.` | yellow | Too little space. |
| `Restore aborted: {reason}` | red | The backups' folder is missing ([where](#where-the-backups-are-kept)), or the world's folder is a link ([Reasons](#reasons-inside-other-messages)). |
| `Restore aborted: the world's folder was not found.` | red | |
| `Restore aborted: the world's folder is not inside the game folder; restore the two one at a time.` | red | A restore of both. |
| `Restore aborted: the backup of {world} before it failed: {reason}` | red | An environment restore backs up every world first (`backupAllWorldsBeforeEnvironmentRestore`). |
| `Restore aborted: the world could not be copied for the backup before it.` | red | |
| `Restore aborted: the chunks could not be copied for the backup before it.` | red | |
| `Restore aborted: the backup before it could not start.` | red | |
| `Restore aborted: the backup before it failed: {reason}` | red | |
| `Restore aborted: the backup before it failed its check: {reason}` | red | |
| `Restore of snapshot #{n} failed: {reason}` | red | The engine could not write the restored world. |
| `Restore of environment snapshot #{n} failed: {reason}` | red | |
| `Restore failed: {reason}` | red | Something unexpected. |
| `Environment restore failed: {reason}` | red | |
| `Restore failed: the backup engine is missing.` | red | The jar has no engine. |
| `Restore failed: the restored world files were not created.` | red | |
| `Restore failed: the restored world folder is empty.` | red | |
| `Environment restore failed: the restored files were not created.` | red | |
| `Restore failed while checking the restored files: {reason}` | red | |
| `Environment restore failed while checking the restored files: {reason}` | red | |
| `Restore failed: the game could not be closed to finish it.` | red | |
| `Restore failed: the program that finishes it once the game has closed could not start.` | red | An environment restore's helper. |
| `What was restored so far is in {path}, deleted by the second backup from now. It is not whole: do not put it in place yourself.` | yellow | The line after a restore that failed part way. |

## After the next start

What happened while no world was open is told once it is and someone who should see it is
online.

| Message | Color | When |
| --- | --- | --- |
| `What the restore replaced in the world is kept at {path} until the second backup from now, in case something went wrong. Move it elsewhere to keep it.` | yellow | A world restore is done. |
| `What the restore replaced in the game folder is kept at {path} {...}` | yellow | The same after an environment restore. |
| `What the restore replaced in the world's region files is kept at {path} {...}` | yellow | The same after a chunk restore. |
| `What the restore replaced where a link leads is kept at {path} {...}` | yellow | The same for a folder restored through a link (`restoreThroughLinks`). |
| `{the same} in case something went wrong; delete it, or run /dragonbackup prune orphaned all, once you no longer need it.` | yellow | Any of these with `autoPruneTempCopies` off. |
| `The restore did not put these back, as they were removed while the game closed (usually by a launcher, which sets them up again itself): {names}. The backup's copies are in {path} until the second backup from now.` | yellow | An environment restore from a launcher that removes files as the game closes. With `autoPruneTempCopies` off: `until you delete them, or run /dragonbackup prune orphaned all.` |
| `The restore was finished after Minecraft closed (Windows had kept some of the world's files in use).` | yellow | |
| `The last restore was cut short while it swapped folders (the game or the computer stopped); it was finished at this start.` | yellow | It stopped once the restored world was in place. |
| `The last restore was cut short while it swapped folders (the game or the computer stopped), so it was undone: {the world or the game folder} is as it was before the restore. Run the restore again to restore it.` | yellow | It stopped before that. |
| `The restore of {world} was cancelled: {the world closed or the server stopped} before it was ready, so nothing was changed. Run the restore again to restore it.` | yellow | The player left, or the server was stopped, while it was being prepared. |
| `The last restore was cancelled before it was put in place. Nothing was changed. Run the restore again to restore it.` | yellow | It was ready, but the game or the computer stopped first. |
| `The restore is done, but files it leaves alone (your ignore rules) could not all be moved back: {reason}` | yellow | |
| `They are in {path}, which is kept until you delete it.` | yellow | The line after it. |
| `Dragon Backup could not finish the last restore, which failed: {reason}` | red | Putting it in place failed. `unknown error.` if nothing was recorded. |
| `What happened is in {path}.` | yellow | The helper's log. |
| `Run the restore again to restore the world.` | yellow | The world is as it was. The prepared copy holds only what differs, so it is not named. |
| `The restored world is ready in {path}.` | yellow | The prepared copy is whole. |
| `Run the restore again, or close Minecraft and put that folder in place of the world yourself.` | yellow | The line after it. |
| `The restored game folder is ready in {path}.` | yellow | The same for an environment restore. |
| `Run the restore again, or close Minecraft and put those files in place of the current ones yourself.` | yellow | The line after it. |
| `The world as it was before the restore is in {path}.` | yellow | What was moved aside could not be put back. |
| `It is kept, since it may be the only copy of what you had: delete {path} once you no longer need it.` | yellow | The line after it. |
| `What it had prepared is deleted by the second backup from now.` | yellow | Everything was put back. |
| `What it had prepared is deleted by the second backup from now; move it elsewhere to keep it.` | yellow | The same, if the prepared copy is whole. |

## Where the backups are kept

| Message | Color | When |
| --- | --- | --- |
| `Backups are kept in {path}, inside this game folder: a launcher that deletes or reinstalls the pack deletes them too. To keep them apart, set backupStore in {path} to a folder outside it. (Shown once.)` | yellow | The first world opened. |
| `The folder for backups, {path}, does not exist: if it is on a drive, connect it. Backups and restores wait until it is there (create it to use it for the first time).` | red | The folder above `backupStore` is missing. It follows `Backup failed: ` or `Restore aborted: `. |
| `The backups' folder, {path}, is missing: if it is on a drive, connect it. Backups and restores wait until it is back; if it was deleted on purpose, create an empty folder there to start again.` | red | The folder had backups before. |
| `Moved the backups from {path} to {path}.` | yellow | `backupStore` was changed. |
| `Moved the backups from {path} to {path}. The old folder is kept until the second backup from now; move it elsewhere to keep it.` | yellow | The same to another drive. |
| `Backups are still in {path}: moving them to {path} failed ({reason}). New backups go there too until a move succeeds, which is tried again each time a world opens; to stop, set backupStore back.` | red | `{reason}` is `{path} does not exist: create it, or connect its drive`, `one folder is inside the other`, `{path} already holds files; Dragon Backup does not merge backups, so empty it or choose another folder`, `the copy differs from the original ({n} files, {n} bytes against {n} files, {n} bytes)`, or the system's. |
| `Backups are in {path}, which is missing: if it is on a drive, connect it, and they move to {path} when a world opens next. Backups and restores wait until then. To start over in {path} without them, delete {path}.` | red | `backupStore` was changed while the old folder's drive was away. |

## Warnings from the engine

Told to players with level 0 or more after the backup that found them, once each, always in
yellow, and with `World: ` or `Environment: ` in front. Some name command-line tools
([command-line.md](command-line.md)), as only those can do more about them.

| Message | When |
| --- | --- |
| `{n} new symbolic link(s) kept as links, not followed: what they point to is not in this backup ({links}). To back that up too, add a rule such as ">/{path}" to world-backup.txt` | Links that were not in the backup before (`environment-backup.txt` for the game folder). |
| `{n} symbolic link(s) a rule says to back up through were kept as links: {links}` | A `>` rule leads to something that cannot be followed. |
| `{n} ">" rule(s) in the folder's own rule file were ignored: only the shared rule files go through links, as a world from someone else brings its own rules: {rules}` | |
| `{n} rule(s) are not valid patterns and were ignored (a "\" must be followed by the character it stands for): {rules}` | |
| `{n} path(s) could not be read and are not in this backup: {paths}` | A folder that cannot be opened. |
| `{n} file(s) could not be read and are not in this backup: {files}` | |
| `{n} damaged region file(s) backed up as they are: {files}. The game makes chunks it cannot read anew; /dragonbackup restore chunks can bring them back from a backup made before the damage` | A region file with a chunk cut off or without a length, as after a crash, that was not damaged in the backup before. For the game folder without the advice. |
| `{file} ({n} GB) is backed up in parts; if it is a backup or an archive that need not be kept, an ignore rule can leave it out` | A very large file. |
| `{folder} holds a world (it has a level.dat) that the ignore rules do not leave out; it is backed up with the environment` | An old world copied into the game folder. |
| `The snapshot before this one cannot be read, so this one stores everything whole: {reason}` | |
| `The newest snapshot cannot be read, so what only it holds is stored again if it comes back: {reason}` | The first backup after a restore. |
| `Snapshot(s) {numbers} of this store are missing: their manifests are gone from snapshots/, but Dragon Backup never deleted them, so what they hold is still in the store. Put the files back (from a mirror, or from where the store was copied), or rebuild them with recover --missing-snapshots; or, to give them up, delete them by number (delete {numbers})` | Files of the store were deleted by hand or lost in a copy. Told at every backup. `Private snapshot(s)` for the private section. `Finishing {edit}, which was cut short, waits until then` may follow. |
| `Damage in the store: {n} of {n} damaged version(s) repaired from what was backed up now; {n} chunk(s) and file(s) stored again whole. This backup and later ones use no damaged data; {n} damaged version(s) remain in earlier backups, which cannot restore what uses them` | The first backup after the check found damage. The parts about what was stored again and what is left appear only if there is any. |
| `Finished {edit} first: it had been cut short` | A `remove`, `rewrite` or other edit on the command line had been stopped part way; this backup finished it. |
| `Could not finish {edit}, which was cut short: {reason}. The next backup tries again` | A `remove`, `rewrite` or other edit on the command line was stopped part way. `an edit` if its record cannot be read. |

## Reasons inside other messages

What can stand for `{reason}` above, besides the text of an error from the system or Java.

| Text | Meaning |
| --- | --- |
| `the world could not be copied` | The game's log says why. |
| `the world could not be copied: the disk holding {path} is full ({size} free); the partial copy was deleted. Free some space there, or set tempCopyBase to a drive with more room` | |
| `the backup engine could not start` | |
| `the backup engine stopped with exit code {n} (the game's log may say why)` | The engine ended without a reason. In shorter messages: `exit code {n}`. |
| `The backup ran out of memory (engineMemoryMB is {n}). Raise engineMemoryMB in Dragon Backup's settings, or set it to 0 for Java's default (a quarter of this computer's memory). Fewer backupThreads also needs less.` | |
| `The backup ran out of memory (Java's default limit, a quarter of this computer's memory). Set engineMemoryMB in Dragon Backup's settings higher, such as 4096. Fewer backupThreads also needs less.` | |
| `The disk holding {path} is full ({size} free): free some space there, or keep this on a drive with more room. ({the error})` | Of the disks a backup writes to, the one that is full. |
| `The backup engine is missing from the mod jar (/dragonbackup/dragonbackup-cli.jar)` | |
| `environment backup failed: {reason}` | The environment half of a backup. |
| `world validation failed`, `environment validation failed`, `world validation error: {reason}`, `environment validation error: {reason}` | What a check found; the store's log has the files. |
| `The world folder {name} is a link to {path}, which is backed up only when allowed. If you made that link yourself, set linkedWorlds to "backup" (backups only) or "on" (restores too) in {path}, then restart the game (or server).` | |
| `The world folder {name} is a link to {path}, so a restore would replace that folder, outside the game folder. If you made that link yourself, set linkedWorlds to "on" in {path}, then restart the game (or server) and ask again.` | |
| `The world folder {name} is a link to {path}. Restore the world and the game folder one at a time: restoring the game folder would put a folder of its own in the link's place.` | |
| `the world save did not finish within {n} minutes` | |
| `the world could not be saved: {reason}` | |
| `the world is closing` | |
| `Timed out while attempting to {action}`, `Failed to {action}: {reason}` | An engine command that `list`, `info`, `note` or `prune` runs. |
| `Could not {action}: {reason}` | Putting a restore in place. |

### Low disk space

| Text | When |
| --- | --- |
| `Only {size} is free on the disk holding {path}, and backups keep at least {size} free there (1 GB, or a tenth of the world if more) so the game and other programs can still save. Free some space there, or keep backups (backupStore) and temp copies (tempCopyBase) on a drive with more room.` | Before or during the copy. During it: `The temp copy was stopped: ` in front and ` The partial copy was deleted.` after. |
| `/dragonbackup start force backs up anyway, if you accept that the disk may fill up.` | Follows it for a backup someone asked for. For chunks: `Adding force to /dragonbackup start chunks backs up anyway`. |
| `Only {size} is free on the disk holding {path}, and backups keep at least {size} free there (1 GB, or a tenth of what is backed up if more) so the game and other programs can still save: nothing was backed up. Free some space there, or keep backups on a drive with more room.` | While the engine stores the backup. |
| `The backup's temp copy of the world was deleted at once, so the game has room to save.` | Follows it. |

### The check before a chunk restore

| Text | When |
| --- | --- |
| `snapshot {n} is a chunk range backup of {area}; chunks outside it are as in snapshot {n}` | A note, not a refusal. Or `as in no earlier snapshot (it lists none of them)`. |
| `Refusing chunk restore (use --force to override): {problems}` | One or more of the next four. |
| `block/item id maps differ for {n} ids ({ids})` | Before Minecraft 1.13, the mods changed since. |
| `{chunk} was saved by a newer Minecraft version (DataVersion {n} > world {n})` | |
| `{file} was damaged when it was backed up, so the snapshot holds it as a whole file only (restore-files gives it); its chunks are left as they are` | |
| `The snapshot has no chunks of dimension {name} (looked for {folders}); give the region folder instead` | |
| `Dimension {name} is in several world folders ({folders}); give the region folder instead` | |
| `The world has no region folder for dimension {name} (looked for {folders})` | A chunk backup of a dimension never visited. |
| `"{folder}" is not a region folder in the world: give a dimension's name (the_nether, mod:name), or a folder in the world such as DIM-1/region` | |

## Outside chat

**The progress bar** above the hotbar reads `{Backup or Restore}: {activity} |||||||||| {percent}%
{time left}`. The time left is `estimating the time left` (`status` only), `a few seconds
left`, `about {n} s left`, `about {n} min left` or `about {n} h {n} min left`. The activities:

`copying the world`, `backing up`, `backing up the game folder`, `backing up the world first`,
`checking the backup`, `checking the game folder's backup`

**The restore screen** (singleplayer):

| Text | When |
| --- | --- |
| `Restoring the world...` | The title. |
| `Cancelling the restore...` | The title after Cancel. |
| `Saving the world first (please wait)` | |
| `Restoring the world: saving it first (please wait)` | The game's own saving screen, where ours cannot show. |
| `Putting the restored world in place` | |
| `Opening the restored world again...` | |
| `Minecraft closes in a moment to finish the restore` | Windows kept the world's files in use. |
| `Close Minecraft to finish the restore` | The same, if the game cannot close itself. |
| `Restore failed, world unchanged: see the game log` | |

**A player who joins during a restore** is refused with `This server is restoring a backup. Try
again in a few minutes.`

### Usages

What `Usage: ` names, and the lines of `/dragonbackup help`, each shown from the level that
allows it:

```text
/dragonbackup problems [page]
/dragonbackup progress [on|off]
/dragonbackup quiet [on|off]
/dragonbackup list [environment] [page]
/dragonbackup info [environment] <snapshot|latest>
/dragonbackup mark
/dragonbackup cancel
/dragonbackup help [<command>] [page]
/dragonbackup restore help [page] | <world snapshot> [environment snapshot] [note] | environment
    <snapshot> [note] | /dragonbackup restore chunks <snapshot> [<x1> <z1> <x2> <z2>
    [dimension]] [force] [note] | confirm | cancel
/dragonbackup schedule [off | <hours> [minutes]]
/dragonbackup prune orphaned <tempcopies|all>
/dragonbackup status
/dragonbackup start [environment|all] [note]
/dragonbackup start chunks <x1> <z1> <x2> <z2> [dimension] [force] [note]
/dragonbackup start chunks mark [force] [note]
/dragonbackup restore <world snapshot> [environment snapshot] [force] [note]
/dragonbackup restore environment <snapshot> [force] [note]
/dragonbackup restore chunks <snapshot> [<x1> <z1> <x2> <z2> [dimension]] [force] [note]
/dragonbackup restore chunks <snapshot> mark [force] [note]
/dragonbackup restore confirm | cancel
/dragonbackup restore help [page]
/dragonbackup mark (a corner, for the two commands with mark)
/dragonbackup cancel (a running backup or restore)
/dragonbackup schedule
/dragonbackup quiet
/dragonbackup op <player> [level 0-4 (default 2) | default] | op list
/dragonbackup deop <player> [lower level -1 to 3 (default -1) | default]
```

## Help texts

`/dragonbackup help <command>`, a page at a time; each entry is one chat line.

```text
/dragonbackup start [note]: backs up this world and the game folder around it (mods, configs;
    only the world if the setting backupEnvironment is false). Needs level 2.
/dragonbackup start environment [note]: only the game folder.
/dragonbackup start all [note]: every world in saves/, one after another; run it twice to
    confirm.
/dragonbackup start chunks <x1> <z1> <x2> <z2> [dimension] [force] [note]: only the chunks
    between two corners (block coordinates, as on the F3 screen, in any order). Every chunk the
    area touches is included whole. Needs level 1.
/dragonbackup start chunks mark [force] [note]: the same, with the corners marked where you
    stand (/dragonbackup help mark).
Words at the end are a note kept with the backup. Saving pauses only while the world is copied;
    /dragonbackup cancel stops a backup.
Backups keep 1 GB (or a tenth of the world) free on the disks they write to, so the game can
    still save. /dragonbackup start [environment|all] force (or force after a chunk range's
    corners and dimension) backs up anyway: the game may then fail to save if the disk fills.
Backups keep what players leave behind (names, inventories, logs with chat and addresses) until
    removed, and environment backups keep mods' configs, which can hold passwords: share a store
    only without its private folder, and never an environment store.

/dragonbackup status: what is running, how far along it is and the time left; the last backup;
    the schedule; your level.

/dragonbackup problems [page]: the errors and warnings of this world's last backups and
    restores, newest first (at most 50 are kept).
Red and yellow ones are from the latest backup or restore; gray ones are over, as a later one
    went without them. Operators who join are told if the latest had any.

/dragonbackup progress [on|off]: whether you see a progress bar above the hotbar. Without on or
    off, says which.
By default the bar shows during restores only; on shows it during backups too, off never. The
    choice is yours alone and is kept.

/dragonbackup list [page]: this world's backups, newest first: number, date and kind.
/dragonbackup list environment [page]: the environment backups (the game folder).
The numbers are what info, note and restore take; info also shows a backup's note.

/dragonbackup info [environment] <snapshot|latest>: one backup's date, size, note and who made
    it.

/dragonbackup note [environment] <snapshot> [note (none: remove it)]: sets or changes a backup's
    note; with no text, removes it. Needs level 2.

/dragonbackup schedule: the schedule and when the next backup runs.
/dragonbackup schedule <hours> [minutes]: a backup every so often, counting only time the world
    runs. Needs level 3.
/dragonbackup schedule off: no more scheduled backups.
Unless changed, every world backs up each hour of play. On a server, a backup that comes due
    when nobody has been online since the last one is skipped.

/dragonbackup quiet [on|off]: on, scheduled backups say nothing when they start and finish
    (problems are still shown); off, they do. Without on or off, says which. Changing it needs
    level 3.

/dragonbackup cancel: stops the running backup or restore (it needs the level that starting it
    needs). A cancelled backup leaves no snapshot and costs the next one nothing.
With nothing running, it drops a restore or start all waiting for confirmation, or corners being
    marked.
A restore can no longer be cancelled once it is prepared and the world is closing.

/dragonbackup mark: marks a corner where you stand, for /dragonbackup start chunks mark [force]
    [note] or /dragonbackup restore chunks <snapshot> mark [force] [note].
Run one of those, stand at one corner and mark, then at the opposite corner and mark again: the
    second mark runs the command. Both corners must be in the same dimension.
Every chunk the area touches is included whole. Marks are forgotten when another such command
    starts, on /dragonbackup cancel, and when the world closes.

/dragonbackup prune orphaned tempcopies: deletes temp copies left by interrupted backups. Needs
    level 4.
/dragonbackup prune orphaned all: also leftovers inside the stores, and what restores replaced
    (kept until the second backup after the restore).
Without pruning, each backup start queues what is left over and the next one deletes it.

/dragonbackup op <player> [level 0-4 (default 2) | default] | op list: gives a player a Dragon
    Backup level, at most one below your own (level 4 only from the console or a singleplayer
    host). op list shows who has which.
Levels: 0 status and lists, 1 chunk backups, 2 backups and notes, 3 chunk restores and the
    schedule, 4 restores and pruning.

/dragonbackup deop <player> [lower level -1 to 3 (default -1) | default]: lowers a player's
    level (-1: no access), if it is below your own; default goes back to what their op level
    gives.

/dragonbackup help [page]: the commands you can use, a page at a time.
/dragonbackup help <command> (or /dragonbackup <command> help): what one command does.
```

`/dragonbackup restore help`, and `help restore`:

```text
/dragonbackup restore confirm runs the restore you asked for, within 10 minutes; /dragonbackup
    restore cancel drops it, or stops it while it is being prepared.
Every restore first backs up what it replaces, so restoring that backup undoes it. Nothing done
    after you confirm is kept.
Singleplayer: the world closes and opens again, restored. Server: it stops once the restore is
    ready; start it again.
What a restore replaced is kept until the second backup after it; chat says where.
Before an environment restore, every world in saves/ is backed up too ({on or off}: setting
    backupAllWorldsBeforeEnvironmentRestore).
/dragonbackup restore <world snapshot> [environment snapshot] [force] [note]: the whole world,
    and the game folder too if you name an environment snapshot.
/dragonbackup restore environment <snapshot> [force] [note]: only the game folder (mods,
    configs); the game or server closes to finish it.
/dragonbackup restore chunks <snapshot> [<x1> <z1> <x2> <z2> [dimension]] [force] [note]: only
    the chunks between two corners (block coordinates); the rest of the world stays as it is.
    Without corners: the chunks a chunk backup holds. Corners can be marked too: /dragonbackup
    help mark.
force: restore even with less than 1 GB (or a tenth of the restore) left free, or chunks a newer
    Minecraft saved. Words at the end are a note for the pre-restore backup.
```
