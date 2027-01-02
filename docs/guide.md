# Using Dragon Backup: a guide

Dragon Backup backs up your Minecraft worlds while you play, keeps every backup, and can
restore any of them to exactly the state it was in. It takes so little space that you can
back up a world every hour you play for months, and all of those backups together usually
take about as much space as the world itself. So if something goes wrong in your world, you
can go back to a time shortly before it happened.

Backups stay small because each one stores only what changed since the one before. On a large
world, an hour of play where little changed can add only a few hundred kilobytes. Exploring
adds more, as every new chunk is stored whole.

This guide covers the `/dragonbackup` command in singleplayer and on servers. Once installed,
Dragon Backup backs up every hour of play without being asked. You can change where backups are kept, how often they run,
who may use them, what they leave out, and how much processing power and memory they use:
see [settings](settings.md) and [what is backed up](what-is-backed-up.md). The
[command-line tool](command-line.md) does more without the game: restoring single files,
checking and editing backups, importing backups made with other tools.

## Terminology

- **World backup:** a copy of one world (every dimension, player data, mods' data in the
  world). `/dragonbackup start` makes one.
- **Game folder:** the folder Minecraft runs in, with your mods, configs, resource packs and
  worlds. On a server, it is the server's folder. Players know the default one as `.minecraft`.
- **Game folder backup:** a copy of the game folder without its worlds. `/dragonbackup start`
  makes one together with the world backup, unless the setting `backupGameFolder` is `false`.
- **Snapshot:** one backup, with a number. World and game folder snapshots are numbered
  separately; `/dragonbackup list` shows the numbers.
- **Store:** the folder that holds every backup of one world (or one game folder), in
  `dragon_backups/` by default ([where backups are kept](storage.md)).
- **Chunk:** a 16×16-block column of the world, from the bottom of the world to the top.
  Minecraft saves the world chunk by chunk, and backups store each changed chunk.
- **Level:** what a player may do with Dragon Backup, 0 to 4 ([who can use it](#who-can-use-it)).

## Commands

`/dragonbackup help` (or `/dbackup help`) lists the commands your level allows, a page at a
time; `/dragonbackup help 2` shows the next page. `/dragonbackup help <command>` explains one
command.

| Command | Level | What it does |
|---|---|---|
| `help [command] [page]` | 0 | The commands your level allows, or what one command does |
| `status` | 0 | What is running (how far along, and the time left), the last backup, the schedule, your level |
| `problems [page]` | 0 | The errors and warnings of recent backups and restores ([errors and warnings](#errors-and-warnings)) |
| `progress [on\|off]` | 0 | Whether you see a progress bar above the hotbar ([progress](#progress)) |
| `list [gamefolder] [page]` | 0 | Backups, newest first ([listing backups](#listing-backups)) |
| `info [gamefolder] <n\|latest>` | 0 | One backup's details: date, size, note, who made it |
| `schedule` | 0 | The schedule and when the next backup runs |
| `quiet` | 0 | Whether scheduled backups announce themselves |
| `start chunks <x1> <z1> <x2> <z2> [dimension]` | 1 | Back up only those chunks ([part of a world](#backing-up-part-of-a-world)) |
| `start chunks mark`, `mark` | 1 | The same, with corners marked where you stand ([marking corners](#marking-corners)) |
| `cancel` | as what it stops | Stop the running backup or restore, or withdraw a request that is waiting for confirmation ([cancelling](#cancelling)) |
| `start [gamefolder\|all]` | 2 | Back up this world and the game folder, only the game folder, or everything ([backing up](#backing-up)) |
| `note [gamefolder] <n> [text]` | 2 | Set, change or (with no text) remove a backup's note |
| `schedule off \| <hours> [minutes]` | 3 | Back up every so often while the world runs ([scheduled backups](#scheduled-backups)) |
| `quiet on\|off` | 3 | Scheduled backups without messages, except problems |
| `restore chunks <n> [<x1> <z1> <x2> <z2> [dimension]]`, `restore chunks <n> mark` | 3 | Restore part of the world; nothing happens until you enter `restore confirm` ([part of a world](#restoring-part-of-a-world)) |
| `restore help [page]` | 0 | Explain restores |
| `restore confirm`, `restore cancel` | as the restore | Confirm or cancel the restore just asked for ([restoring](#restoring)) |
| `restore <n> [<game folder n>]`, `restore gamefolder <n>` | 4 | Restore a whole world, or the game folder, or both; nothing happens until you enter `restore confirm` ([restoring](#restoring)) |
| `prune orphaned <tempcopies\|all>` | 4 | Delete what interrupted backups left behind ([deleting backups](storage.md#deleting-backups)) |
| `op <player> [level\|default]`, `deop <player> [level\|default]`, `op list` | 1+ | Give or take levels ([giving and taking levels](#giving-and-taking-levels)) |

Words at the end of a backup or restore command are a note kept with it
(`/dragonbackup start before the wither fight`); put the note in quotes if it starts with a
word the command would read, such as `"all done"`. `latest` works in place of a number in
`info`.

## Who can use it

Each command needs a Dragon Backup level. On a server, a player's level comes from their
Minecraft operator level (op level) unless `/dragonbackup op` gave them another:

| Level | Allows | Needs, by default |
|---|---|---|
| 0 | `help`, `status`, `progress`, `list`, `info`, and backup messages in chat | op level 2 |
| 1 | Backups of a range of chunks, up to 32 by 32 chunks | op level 3 |
| 2 | Backups of the world or the game folder, notes | op level 3 |
| 3 | Restores of a range of chunks, up to 32 by 32 chunks; the schedule and quiet mode | op level 4 |
| 4 | Restores of the world or the game folder, pruning | op level 4 |

So "needs level 3" means Dragon Backup level 3, which by default is Minecraft op level 4.
The op levels are the setting `minecraftOpLevels` ([settings](settings.md#who-can-use-it)).

- **Servers:** the console can use everything. On Bukkit servers (Spigot, Paper), which have
  no op levels, operators count as op level 4, and the permissions `dragonbackup.oplevel.1`
  to `dragonbackup.oplevel.4` give a player that op level. Over RCON, a command that answers
  after a moment (`list`, `info`, `note`, restore checks) first replies that it is working;
  its answer does not reach RCON, so use the console or the
  [command line](command-line.md) for these. Players who may not use Dragon Backup are not
  offered `/dragonbackup` while typing.
- **Singleplayer:** you can use everything, without cheats. Players who join a world you
  open to LAN get level 0 (status and backup messages) if you open it with cheats allowed,
  and none without (setting `lanGuestLevel`). `/dragonbackup op` gives one player another
  level.
- **Hardcore worlds** are not backed up, since a restore would undo a death. The setting
  `allowBackupsInHardcore` turns backups on.

### Giving and taking levels

```text
/dragonbackup op Alex          level 2: Alex can make backups
/dragonbackup op Alex 3        level 3: chunk restores too
/dragonbackup deop Alex        level -1: no Dragon Backup commands, whatever Alex's op level
/dragonbackup deop Alex 0      level 0: status, list and info only
/dragonbackup op Alex default  back to the level Alex's op level gives
/dragonbackup op list          the levels set this way, and the op level each level needs
```

A player with level L can give others levels up to L - 1, and lower the level of players at
L - 1 or below. Level 4 is given or taken only from the server console, by the host of a
singleplayer world, or by editing the file. A player listed in the file has exactly that
level, higher or lower than their op level gives, and must be online to be added.

On a server the levels are kept in `config/dragonbackup/dragonbackup-ops.json` (on Bukkit,
`plugins/DragonBackup/`), like `ops.json`; in singleplayer in the world folder,
`dragonbackup/dragonbackup-ops.json`, so a level you give applies only in that world. Edits
to the file apply at once; if it cannot be read, only the console and a singleplayer host
can use Dragon Backup until it is fixed. Backups keep the file, but a restore leaves the
current one as it is.

Two things widen who has a level, as they do for Minecraft's own commands. On an
offline-mode server names are not checked, so anyone can join under an operator's name and
get their level (as with `ops.json`); a name-only entry written into the file by hand also
matches whoever has that name later. And data pack functions run at
`function-permission-level` (2 by default): set to 4, they count as the console.

## Backing up

```text
/dragonbackup start
```

backs up the world (in singleplayer the one you are in, on a server the server's world) and
the game folder around it. Saving pauses for a moment while the world is copied; then the
game carries on while the copy is backed up. Chat shows when it is done, with the backup's
number and how much it added:

```text
[DragonBackup] ✓ Backup #42 complete (14 seconds).
World source: 8.50 GiB. Added: 441.6 KiB. Store total: 6.91 GiB.
Game folder #17. Source: 571.3 MiB. Added: 5.0 MiB. Store total: 712.4 MiB.
```

- **Source** is the size of what was backed up: the world, or the game folder without its worlds.
- **Added** is how much this backup added to the store.
- **Store total** is the space that all backups of this world (or of the game folder) take now. The
  world and the game folder have separate stores, so add the two totals to get the space used by
  both: in this example 6.91 GiB + 712.4 MiB, about 7.6 GiB.

`/dragonbackup info` shows the store total as it was after each backup. Mod jars are compressed
further in the background after a backup, which lowers the total a little more.

To back up the game folder only when you ask for it, set `backupGameFolder` to `false` in the
[settings](settings.md). `/dragonbackup start` and scheduled backups then back up only the
world.

The first backup of a world stores all of it and takes longest (seconds to a few minutes for
a large world); later ones store only what changed. Each backup is checked against the world
before it counts as done, so a backup that reports success restores exactly.

| Command | What it does |
|---|---|
| `/dragonbackup start` | Backs up this world and the game folder |
| `/dragonbackup start gamefolder` | Backs up only the game folder |
| `/dragonbackup start all` | Backs up the game folder, then every world in `saves/` (and a server's world), one after another. This can take long and use a lot of space, so nothing starts until you confirm it by entering the same command again within 60 seconds |
| `/dragonbackup start chunks <x1> <z1> <x2> <z2> [dimension]` | Backs up only the chunks between two corners (below) |
| `/dragonbackup start force` | Backs up even with less space free than backups keep ([when the disk is nearly full](storage.md#when-the-disk-is-nearly-full)) |

### Backing up part of a world

```text
/dragonbackup start chunks -200 -200 150 120
/dragonbackup start chunks -50 -50 50 50 the_nether portal rebuild
```

The `start chunks` command backs up only the chunks between two corners, given as block
coordinates (x and z, as on the F3 screen), in either order. The dimension is the overworld unless
named: `the_nether`, `the_end` or a modded dimension's id. Every chunk the area touches is
included whole, so the area is rounded out to chunk borders (16-block steps); the reply shows the
blocks it covers. So the area is never empty: from (20, 20) to (20, 20) is the one chunk around
that block, and from (20, 20) to (20, 200) is the row of 12 chunks that the line crosses.
Saving pauses only while those chunks are copied, a few milliseconds for a small area.

There are two ways to restore such a backup. Suppose backup 42 is of the whole world, and backup 43
is a chunk backup of your base, made an hour later:

- **Only the chunks:** `/dragonbackup restore chunks 43` puts your base back as it was in backup
  43, and leaves the rest of the world as it is now. This is usually what you want.
- **The whole world:** `/dragonbackup restore 43` replaces the entire world. Your base comes from
  backup 43. Backup 43 has nothing newer for the rest of the world, so the rest comes from backup 42,
  and what you did outside your base since backup 42 is undone.

### Marking corners

Instead of typing coordinates, you can mark the two corners by standing at them. This takes three
commands:

```text
/dragonbackup start chunks mark            1. begin (or: /dragonbackup restore chunks 42 mark)
/dragonbackup mark                         2. stand at one corner
/dragonbackup mark                         3. stand at the opposite corner; the command runs
```

The first command does not mark a corner yet. It only says what to do with the area, so you can
enter it anywhere and then walk to the first corner. When you mark the second corner, the backup
starts (or, for a restore, Dragon Backup shows what it would change and asks you to confirm it).

Both corners must be in the same dimension. Words after `start chunks mark` are the note (`force`
may come first). Marks are kept only for that one command: starting another chunk command with
`mark` replaces them, `/dragonbackup cancel` discards them, and they are forgotten when the world
closes.

### Scheduled backups

Every world backs up once an hour of play unless you change it; the first scheduled backup
comes an hour after the world first opens with Dragon Backup.

```text
/dragonbackup schedule 2 30       every 2 hours and 30 minutes of play
/dragonbackup schedule 1          every hour
/dragonbackup schedule 0 30       every 30 minutes
/dragonbackup schedule            show the schedule and when the next backup runs
/dragonbackup schedule off        no scheduled backups in this world
```

The numbers are hours, then minutes. The schedule belongs to the world, and counts only time
the world is running: a paused singleplayer game or a stopped server does not move it
forward, so you never come back to a pile of identical backups. A scheduled backup that
comes due while another backup is running is skipped (chat says so, unless scheduled backups
are quiet), and the next one runs on time.

On a server, a scheduled backup is also skipped when nobody has been online since the last one
started, so an empty server does not add backups. When players leave, the next scheduled backup
still runs and holds everything they did. The first scheduled backup after the server starts
always runs. Chunk loaders and farms can change the world while nobody is online; the next backup
that runs includes those changes. To back up on schedule even then, set `skipIfNobodyPlayed` to
`false` in the [settings](settings.md). (By default, Minecraft 1.21.2 and later servers also pause
after a minute with nobody online, which stops the schedule. Paper does not.)

Changing the schedule needs level 3, since it decides every backup to come. The
settings `schedulerEnabled` and `schedulerIntervalHours` change the default for every world.

By default, scheduled backups announce themselves like any other: a line when they start
and when they finish, to players with a Dragon Backup level.

```text
/dragonbackup quiet on            scheduled backups say nothing unless something goes wrong
/dragonbackup quiet off           the default
```

With `quiet on`, scheduled backups tell no one when they start and finish; failures and
warnings still show. Backups someone starts with `/dragonbackup start` always say when they
finish.

### Errors and warnings

Chat shows the errors and warnings of a backup or restore to the players who are online when
they happen. Dragon Backup also keeps the last 50 of each world, so nobody has to be online to
find out about them:

```text
/dragonbackup problems            the newest first
```

Red lines are errors and yellow lines are warnings. Gray lines are errors and warnings from the
past that are resolved: a later backup or restore of the same kind did not have that problem.

When a player with a Dragon Backup level joins, chat tells them if the latest backup had errors
or warnings, and how many. An error of the latest backup is repeated each time they join, until a
backup succeeds. A warning is not repeated to someone who has already seen it.

### Progress

`/dragonbackup status` shows how far a backup or restore has got, what it is doing (for
example backing up the game folder, or checking the backup), and about how long it has
left. The time left is estimated from the work left and the speed so far, and from how fast
earlier backups of the same world went. So it is rough for a world's first backup, and
closer after that.

During a restore, players who see backup messages also see a progress bar above the hotbar;
in singleplayer the restore screen shows the progress instead. Backups show no bar by
default, since the world stays in use. Each player can change that for themselves:

![The progress bar above the hotbar during a backup, at 26%](images/backup-progress.jpg)

```text
/dragonbackup progress on         a progress bar during backups and restores
/dragonbackup progress off        no progress bars
/dragonbackup progress            show your choice
```

Minecraft before 1.8 has no bar above the hotbar; there a restore's progress goes to chat
once a minute.

### Cancelling

```text
/dragonbackup cancel              stop the running backup or restore
/dragonbackup restore cancel      stop only a restore, not a backup
```

A cancelled backup stops at once and leaves no snapshot; what it had stored is reused by the
next backup. A cancelled restore leaves the world as it is (its pre-restore backup, if it
had finished, stays). If nothing is running, both commands
withdraw a restore that you asked for but have not confirmed yet, so that it can no longer be
confirmed. `/dragonbackup cancel` also withdraws an unconfirmed `start all`, and stops marking
corners.

Cancelling needs the level that starting the operation needs (3 for a scheduled backup, as
for the schedule); the player who asked for a restore can always withdraw it before confirming.
Once a restore is prepared and the world is closing to put it in place, it can no longer be
cancelled. A restore cannot be asked for or confirmed while a backup runs, and a backup
cannot start during a restore.

## Listing backups

```text
/dragonbackup list [page]
/dragonbackup list gamefolder [page]
```

Each line shows a snapshot's number, when it was made and what kind of backup it is, such as
"Manual backup" or "Scheduled backup". The newest come first. Players see a page at a time; the
console shows every snapshot. To read a snapshot's note, use `info` (below). The
[command-line tool](command-line.md)'s `list` shows more: the Minecraft version and how much
each snapshot added.

```text
/dragonbackup info 42                    everything about world snapshot 42 ("latest" works too)
/dragonbackup info gamefolder 17
/dragonbackup note 42 before the raid    set the note of world snapshot 42
/dragonbackup note 42                    remove it
```

`info` shows when a snapshot was made and by whom (a player, the console or the schedule),
its note, the snapshot made with it in the other store, the chunks of a chunk backup, the
Minecraft version, the size of what it backed up and how much it added. Set `showInitiator`
to `false` in the [settings](settings.md) to show only whether a player, the console or the
schedule made each backup.

## Restoring

```text
/dragonbackup restore 42                 restore world snapshot 42
/dragonbackup restore 42 17              world snapshot 42 and game folder snapshot 17
                                         (or: restore 42 gamefolder 17)
/dragonbackup restore gamefolder 17     only the game folder
/dragonbackup restore confirm            run the restore you asked for (within 10 minutes)
```

A restore asked for is not run until you confirm it. Only the player who asked (or the
console, for one asked for there) can confirm it; anyone with the level can cancel it. It is
forgotten if not confirmed within 10 minutes, or when the world closes or the server
restarts, so it is never confirmed by accident later. `/dragonbackup restore help` sums up
restores in game.

Every restore first backs up what it replaces as it is now (a **pre-restore backup**), so a restore
can be undone by restoring that one. Words after the snapshot numbers are a note for it.
A restore then writes only the files and chunks that differ from the snapshot. It
takes longer the more has changed since, not the larger the world is. Files that are already
right are still checked, so a damaged one is replaced. Then:

- **Singleplayer:** a screen covers the world from the moment you confirm, since nothing done
  in the world until the restore is done would be kept. It shows what the restore is doing,
  a progress bar and a Cancel button. (From Minecraft 1.14 the game is paused meanwhile;
  before, it keeps running behind the screen.) The world then closes, the restored world is
  put in place, and it opens again.

  ![The restore screen: "Checking the backup: 44%, a few seconds left", a progress bar and a Cancel button](images/restore-screen.jpg)

- **Server:** players without a Dragon Backup level are disconnected, and anyone without one
  who joins is turned away until it is done ("This server is restoring a backup"), since
  what they did would not be kept. Players with a level stay to follow it, and are told that
  nothing done meanwhile is kept. Once the restore is ready, the server stops and the
  restored world is put in place as it shuts down. Start it again as usual.
- **Game folder restores** replace mods and configs the game has loaded, so the game or
  server closes completely and the files are swapped after it exits (on Bukkit, world
  restores too). Start it again afterwards; a server started again at once, by a script,
  waits for the swap to finish. Before such a restore, every other world in `saves/` is
  backed up too (setting `backupAllWorldsBeforeGameFolderRestore`), in case the older mods
  change them. A game folder restore leaves every world as it is; restore a world together
  with the game folder (`restore 42 17`) to bring back both.

### What a restore replaces

What a restore replaced (the world, or the game folder) is kept in case something went
wrong: chat names the folder once the restored world has started, and it is deleted at the
second backup after that (the first says so; with `autoPruneTempCopies` off, it stays until
`/dragonbackup prune orphaned all`). Move it elsewhere to keep it;
`/dragonbackup prune orphaned all` deletes it at once. After a restore of the world it holds
only the files the restore changed or removed, not a whole world: files that were already
right are moved into the restored world. To go back, restore the pre-restore backup. What backups leave out on purpose, such as a mod's own `backups/` folder, is
carried over from it; see [what restores keep](what-is-backed-up.md#what-restores-keep).

A restore of the game folder does not put back files or folders that were at the top of the
game folder while the game ran and were removed as it closed, since some launchers set files
up for each start and remove them after it. If there were any in the backup, chat names them
at the next start, with the folder that holds the backup's copies.

### If a restore is interrupted

The restore is written to a new folder and saved to the disk for good before it is swapped
in, once the world has closed. So:

- Quitting the game (or stopping the server) before the restore is ready cancels it, and chat
  says so at the next start.
- If the game, the server or the computer stops once the restore is ready but before any file
  was moved, the next start cancels the restore, and chat asks you to run it again. Nothing
  was changed.
- If the game, the server or the computer stops during the swap (killed, or a power cut),
  the next start puts everything back as it was before the restore, before it opens a world,
  and chat asks you to run the restore again. If it stopped once the restored world was in
  place, the next start finishes the swap, and chat says so.
- On Windows, if another program keeps some of the world's files open for more than a few
  seconds, the restore screen says so and the game closes; the restored world is put in place
  once it has, and the next start says whether that worked. Putting back a game folder can
  also need the game closed, since its own files are in use: the game then closes at the
  next start, says why in its log, and a helper finishes once it has. Start it again a minute
  later.

### Restoring part of a world

```text
/dragonbackup restore chunks 42 -200 -200 150 120
/dragonbackup restore chunks 42 -50 -50 50 50 the_nether
```

restores the area between two corners (block coordinates, as on the F3 screen) from snapshot
42, and keeps the rest of the world as it is now: undo a griefed base without losing
everyone else's work. The dimension is `overworld` (the default), `the_nether`, `the_end` or
a modded dimension's id. Whole chunks are restored, so blocks near the edge of the area come
back too if they share a chunk with it.

Dragon Backup first shows how many chunks would change; `/dragonbackup restore confirm` runs
it. The pre-restore backup holds only those chunks. Then the world closes (singleplayer: to
the restore screen and back; a server stops), and the chunks are written into its region
files while it is closed. A chunk restore disconnects no one.

```text
/dragonbackup restore chunks 43          restore the chunks a chunk backup holds
```

Without corners, the chunks of a chunk backup are restored; this is how the pre-restore
backup of a chunk restore undoes it. A backup of the whole world has no chunks of its own, so
it needs corners.

A chunk restore refuses chunks saved by a newer Minecraft version than the world, which the
game could not load, and on 1.7.10 Forge, chunks whose block ids mean other blocks in the
world now. Add `force` at the end to restore them anyway (it also lets the restore run with
less than 1 GB free). Chunks from older versions need nothing: Minecraft upgrades them when
it loads them.

### Getting back a single file

A player's inventory (`playerdata/<uuid>.dat`), a config file or a mod's data can be
restored on its own with the command-line tool's `restore-files`, without touching the rest:
see [the command-line guide](command-line.md#single-files).
