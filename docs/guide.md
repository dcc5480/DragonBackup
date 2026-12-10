# Using Dragon Backup

Dragon Backup backs up your Minecraft worlds while you play, keeps every backup, and
puts any of them back exactly as it was. Each backup stores only what changed since the
one before, usually a few hundred kilobytes for an hour of play on a large world, so you
can keep backups as often as you like for as long as you like.

This guide covers the `/dragonbackup` command, singleplayer and servers.
[Installing](install.md) covers setup and settings; the [command-line guide](command-line.md)
covers working with backups outside the game.

## All commands

`/dragonbackup help` (or `/dbackup help`) lists the commands your level allows, a page at a
time: each page of `help`, `restore help` and `list` fits in the chat while it is closed
(`/dragonbackup help 2` shows the next; the console gets everything at once).
`/dragonbackup help <command>` (or `/dragonbackup <command> help`) explains one command,
whatever your level. Snapshot
numbers come from `list`; `latest` works where a number does in `info`. Words at the end
of a backup or restore command are a note kept with it.

| Command | Level | What it does |
|---|---|---|
| `help [command] [page]` | 0 | The commands your level allows, or what one command does |
| `status` | 0 | What is running (how far along, and the time left), the last backup, the schedule, your level |
| `progress [on\|off]` | 0 | Whether you see a progress bar above the hotbar ([Progress](#progress)) |
| `list [environment] [page]` | 0 | World (or environment) backups, newest first ([Listing backups](#listing-backups)) |
| `info [environment] <n\|latest>` | 0 | One backup's details: date, size, note, who made it |
| `schedule` | 0 | The schedule and when the next backup runs |
| `quiet` | 0 | Whether scheduled backups say when they start and finish |
| `start chunks <x1> <z1> <x2> <z2> [dimension] [force]` | 1 | Back up only those chunks ([Backing up part of a world](#backing-up-part-of-a-world)) |
| `start chunks mark [force]`, `mark` | 1 | The same, with corners marked where you stand ([Marking corners](#marking-corners)) |
| `cancel` | 1+ | Stop the running backup or restore, or drop what is waiting for confirmation ([Cancelling](#cancelling)) |
| `start [environment\|all]` | 2 | Back up this world and the game folder, only the game folder, or everything ([Backing up](#backing-up)) |
| `note [environment] <n> [text]` | 2 | Set, change or (with no text) remove a backup's note |
| `schedule off \| <hours> [minutes]` | 3 | Back up every so often while the world runs ([Scheduled backups](#scheduled-backups)) |
| `quiet on\|off` | 3 | Scheduled backups without messages, except problems ([Scheduled backups](#scheduled-backups)) |
| `restore chunks <n> [<x1> <z1> <x2> <z2> [dimension]] [force]`, `restore chunks <n> mark` | 3 | Put back chunks from a backup; without corners, the chunks a chunk backup holds ([Restoring part of a world](#restoring-part-of-a-world)) |
| `restore <n> [environment n] [force]`, `restore environment <n> [force]` | 4 | Put back a whole world, and the game folder ([Restoring](#restoring)) |
| `restore confirm`, `restore cancel`, `restore help [page]` | 3 | Confirm or cancel the restore just asked for; explain restores |
| `prune orphaned <tempcopies\|all>` | 4 | Delete leftovers of interrupted backups ([Deleting backups](#deleting-backups)) |
| `op <player> [level\|default]`, `deop <player> [level\|default]`, `op list` | 1+ | Give or take Dragon Backup levels ([Giving and taking levels](#giving-and-taking-levels)) |

## Who can use it

Commands need a Dragon Backup permission level:

| Level | Commands | Minecraft op level needed (default) |
|---|---|---|
| 0 | `help`, `status`, `progress`, `list`, `info`, and backup messages in chat | 2 |
| 1 | Backups of a range of chunks, of at most 32 chunks a side | 3 |
| 2 | Backups of the world or the game folder, notes | 3 |
| 3 | Restores of a range of chunks, of at most 32 chunks a side; the schedule and quiet scheduled backups | 4 |
| 4 | Restores of the world or the game folder, pruning | 4 |

- **Servers:** the console can use everything. Over RCON, a command that answers after a
  moment (`list`, `info`, `note`, restore checks) first replies that it is working, so RCON
  tools that wait for each reply do not hang. The answer itself does not reach RCON, which
  returns only what a command writes at once: use the console or the
  [command line](command-line.md) for these. Players get the levels their op level
  reaches (`minecraftOpLevels` in the [settings](install.md#configuration); `-1` or `5`
  there means no op level reaches that level, as in `[2, 3, 3, 4, -1]`), unless
  `/dragonbackup op` gave them another (below). On Bukkit servers (Spigot, Paper), which
  have no op levels, operators count as op level 4, and the permissions
  `dragonbackup.oplevel.1` to `dragonbackup.oplevel.4` give a player that op level.
- **Singleplayer:** you can use everything, without enabling cheats, and give a player any
  level, including 4. Players who join a world you open to LAN get level 0 (status and
  backup messages) if you open it with cheats allowed, and none without (setting `lanGuestLevel`; the op levels
  above do not apply, since cheats make every guest op level 4 and Minecraft has no `/op`
  on LAN). `/dragonbackup op` gives a single player another level.
- **Hardcore worlds:** backups are off, since a backup would let you undo a death. Turn
  them on with `allowBackupsInHardcore` in the [settings](install.md#configuration).

### Giving and taking levels

```text
/dragonbackup op Alex          level 2: Alex can make backups
/dragonbackup op Alex 3        level 3: chunk restores too
/dragonbackup deop Alex        level -1: no Dragon Backup commands, whatever Alex's op level
/dragonbackup deop Alex 0      level 0: status, list and info only
/dragonbackup op Alex default  back to the level Alex's op level gives (deop Alex default too)
/dragonbackup op list          the levels set this way, and the op levels each level needs
```

A player with level L can give others levels up to L - 1, and lower the level of players
at L - 1 or below. Level 4 is given or taken only from the server console, by the host of
a singleplayer world, or by editing the file. On a server the levels are kept in
`config/dragonbackup/dragonbackup-ops.json` (on Bukkit, `plugins/DragonBackup/`), like
`ops.json`; in singleplayer, in `dragonbackup/dragonbackup-ops.json` inside the world
folder, so a level you give applies only in that world. A player listed there has exactly
that level, higher or lower than their op level gives. The player must be online to be
added. Edits to the file apply at once; if it cannot be read, only the console and a
singleplayer host can use Dragon Backup until it is fixed. Backups keep the file, but a
restore leaves the current one as it is.

Two things widen who has a level, as they do for Minecraft's own commands. On an
offline-mode server names are not checked, so anyone can join under an operator's name and
get their level (as with `ops.json`); a name-only entry written into the file by hand also
matches whoever has that name later. And data pack functions run at
`function-permission-level` (2 by default): set to 4, they count as the console, with every
Dragon Backup level.

## Backing up

```text
/dragonbackup start
```

backs up the world (in singleplayer the one you are in, on a server the server's world)
and the game folder around it (mods, configs, resource packs, scripts: the
"environment"). Saving pauses for a moment while the world is copied,
then the game carries on while the copy is backed up. Chat shows when it is done, with
the backup's number and how much it added:

```text
[DragonBackup] ✓ Backup #42 complete (14 seconds).
World source: 8.50 GiB. Added: 441.6 KiB. Store total: 6.91 GiB.
Environment #17. Source: 571.3 MiB. Added: 5.0 MiB. Store total: 5.40 GiB.
```

"Store total" is the room the world's (or the game folder's) backups take on disk now, all
of them together; `/dragonbackup info` shows it for each backup as it was after that one.
Jars in the game folder are compressed further in the background after a backup, which
lowers it a little more (the latest backup's figure is updated then).

The first backup of a world stores all of it and takes longest (seconds to a few minutes
for a large world); later ones store only what changed. Each backup is checked against the
world before it counts as done, so a backup that reports success restores exactly.

| Command | What it does |
|---|---|
| `/dragonbackup start` | Backs up this world and the game folder |
| `/dragonbackup start environment` | Backs up only the game folder |
| `/dragonbackup start all` | Backs up the game folder, then every world in `saves/` (and a server's world), one after another; run it twice within 60 seconds to confirm |
| `/dragonbackup start chunks <x1> <z1> <x2> <z2> [dimension]` | Backs up only the chunks between two corners (below) |
| `/dragonbackup start force` | Backs up even with less space free than backups keep ([when the disk is nearly full](#when-the-disk-is-nearly-full)) |
| `/dragonbackup status` | Shows a backup or restore in progress (how far along, and the time left), the last backup, the schedule and your permission level |

Words after a backup command are a note kept with the backup (`/dragonbackup start before
the wither fight`); put the note in quotes if it starts with a word the command would read,
such as `"all done"`.

### Backing up part of a world

```text
/dragonbackup start chunks -200 -200 150 120
/dragonbackup start chunks -50 -50 50 50 the_nether portal rebuild
```

backs up only the chunks between two corners (block coordinates, as on the F3 screen), in
the overworld unless a dimension is named (`the_nether`, `the_end` or a modded
dimension's id). The corners can be given in either order, and the range is made of
whole chunks: every chunk the area touches is included, so it is rounded out to chunk
borders (16-block steps), and the reply shows the blocks it covers. Saving pauses only while those chunks are copied, a few milliseconds for a
small area, and the backup stores just them. The rest of the world in this snapshot is the
world as the snapshot before it had it: restoring it whole gives that world with these
chunks as they were when you backed them up, and `/dragonbackup restore chunks <snapshot>`
(below) puts back only these chunks.

### Marking corners

Instead of typing coordinates, stand at the corners:

```text
/dragonbackup start chunks mark            (or: /dragonbackup restore chunks 42 mark)
/dragonbackup mark                         at one corner
/dragonbackup mark                         at the opposite corner: the command runs
```

Words after `mark` are the note (`force` may come first).

The second mark runs the command with both corners and the dimension you are in (both
marks must be in the same dimension). Marks are only kept for that one command: starting
another chunk command with `mark` replaces them, `/dragonbackup cancel` drops them, and
they are forgotten when the world closes.

### Scheduled backups

```text
/dragonbackup schedule 1          every hour of play
/dragonbackup schedule 0 30       every 30 minutes of play
/dragonbackup schedule            show the schedule and when the next backup runs
/dragonbackup schedule off
```

Every world backs up once an hour of play unless you change it (the first backup an hour
after the world first opens with Dragon Backup; settings `schedulerEnabled` and
`schedulerIntervalHours` change that default for every world).

The schedule belongs to the world, and counts time only while the world is running: a
paused singleplayer game or a stopped server does not move it forward, so you never come
back to a pile of identical backups. A scheduled backup that comes due while another
backup is still running is skipped (chat says so), and the next one runs on time.
Changing the schedule needs level 3, since it decides every backup to come.

```text
/dragonbackup quiet on            scheduled backups say nothing unless something goes wrong
/dragonbackup quiet off
```

With `quiet on` (setting `quietScheduledBackups`), scheduled backups tell no one, operators
and a singleplayer host included, when they start and finish; failures and warnings still
show. Backups someone starts with `/dragonbackup start` always say when they finish.

### Progress

`/dragonbackup status` shows how far a backup or restore has got and about how long it has
left. The estimate is the work left over the speed so far, and it learns this world's
speeds from earlier backups, so it is rough for the first backup and close after that.

During a restore, players who see backup messages also see a progress bar above the
hotbar (anything done in the world meanwhile is about to be replaced anyway); in
singleplayer the restore screen shows the progress instead. Backups show
none, since the world stays in use. Each player can change that for themselves:

```text
/dragonbackup progress on         a progress bar during backups and restores
/dragonbackup progress off        no progress bars
/dragonbackup progress            show your choice
```

Minecraft before 1.8 has no bar above the hotbar; there a restore's progress goes to chat
once a minute instead.

### Cancelling

```text
/dragonbackup cancel              stop the running backup or restore, or drop what waits
/dragonbackup restore cancel      stop a restore, or drop the one waiting for confirmation
```

With nothing running, `/dragonbackup cancel` drops a restore or a `start all` waiting for
confirmation, or stops marking corners. A restore cannot be asked for, nor confirmed,
while a backup runs, and a backup cannot start during a restore.

A cancelled backup stops at once and leaves no snapshot; what it had already stored is
reused by the next backup, so nothing is wasted. A cancelled restore leaves the world as
it is (the pre-restore backup, if it had finished, stays). Cancelling needs the level that
starting the operation needs (3 for a scheduled backup, as for the schedule itself); the
player who asked for a restore can always drop it before confirming. Once a restore is
prepared and the world is closing to put it in place, it can no longer be cancelled.

A restore waiting for confirmation is forgotten when the world closes or the server
restarts, so it is never confirmed by accident later. Only the player who asked for it (or
the console, for one asked for there) can confirm it; anyone with the level can cancel it.

## Listing backups

```text
/dragonbackup list [page]
/dragonbackup list environment [page]
```

Each line shows when the snapshot was made, its number and its name, a page at a time.
World and environment snapshots are numbered separately; `/dragonbackup start` makes one of
each, and a world restore can name the environment snapshot to restore with it. The
[command-line tool](command-line.md)'s `list` shows more: the Minecraft version and how
much each snapshot added.

```text
/dragonbackup info 42                    everything about world snapshot 42 ("latest" works too)
/dragonbackup info environment 17
/dragonbackup note 42 before the raid    set the note of world snapshot 42
/dragonbackup note 42                    remove it
```

`info` shows a snapshot's name, when it was made and by whom (a player's name, the console
or the schedule), its note, the snapshot made with it in the other store, the chunks of a
chunk backup, the Minecraft version, the size of what it backed up and how much it added to
the store. The player's UUID is recorded too, in the store's `private/` folder, but not
shown. Set `showInitiator` to `false` in the [settings](install.md#configuration) to show
only whether a player, the console or the schedule made each backup.

## Restoring

Read `/dragonbackup restore help` once; it shows the same rules in game.

```text
/dragonbackup restore 42                 put world snapshot 42 back
/dragonbackup restore 42 17              world snapshot 42 and environment snapshot 17
/dragonbackup restore environment 17     only the game folder
/dragonbackup restore confirm            run the restore you asked for (within 10 minutes)
```

Words after the snapshot numbers are a note for the pre-restore backup (`force` may come
first: see [when the disk is nearly full](#when-the-disk-is-nearly-full)).

Every restore first backs up the world as it is now (a "pre-restore" backup), so a restore
can always be undone by restoring that one. Then:

- **Singleplayer:** the world closes to a screen saying it is being restored (not the
  title screen, so nothing can open a world meanwhile), the restored world is put in place
  and opened again. If Windows keeps some of the world's files in use for more than a few
  seconds, the screen says so and the game closes; the restored world is put in place once
  it has, and the next start says whether that worked.
- **Server:** the server stops and the restored world is put in place as it shuts down.
  Start it again as usual.
- **Environment restores** replace mods and configs the game has loaded, so the game or
  server closes completely and the files are swapped after it exits (on Bukkit, world
  restores too). A server started again at once, by a script that restarts it, waits for
  that swap to finish before it opens a world. Before such a
  restore, every other world in `saves/` is backed up too (setting
  `backupAllWorldsBeforeEnvironmentRestore`), in case the old mods change them. An
  environment restore leaves every world as it is (worlds have their own backups), even if
  the environment snapshot holds an old copy of one because a rule let it in; restoring a
  world together with the environment gives exactly the restored world.

In singleplayer, the restore screen covers the world from the moment you confirm, since
nothing done in the world until the restore is done would be kept: it shows what the restore
is doing, a progress bar and a Cancel button, which stops the restore and takes you back to
the world as it was. (From Minecraft 1.14 the game is paused meanwhile; before, it keeps
running behind the screen, as pausing would also stop the restore.) On a server, a world or
environment restore first disconnects the players without a Dragon Backup permission
level, and anyone without one who joins until it is done ("This server is restoring a
backup"), since what they did would not be kept; players with a level stay to follow it
(and those who may, to cancel it) until the server closes for the swap, and are told that
nothing done meanwhile is kept. A chunk restore keeps everything outside its chunks, and
disconnects no one.
The restore is written to a new folder, saved to the disk for good, and swapped in once the
world has closed; in singleplayer the world then opens again. Quitting the game (or
stopping the server) before the restore is ready cancels it, and chat says so at the next
start. If the game, the
server or the computer stops during the swap (killed, or a power cut), the next start puts
everything back as it was before the restore, before it opens a world, and chat asks you to
run the restore again; if it stopped only once the restored world was in place, the next
start finishes the swap, and chat says so. On Windows, putting back a game folder (after an
environment restore) can need the game closed, as its own files are in use: the game then
closes at that start, says why in its log, and a helper puts everything back once it has;
start it again a minute later. What it
replaced (the world, or for an environment restore the game folder) is kept, in case
something went wrong: chat names where once the restored world has started, and it is
deleted at the second backup after that (the first says so). Move it elsewhere to keep it;
`/dragonbackup prune orphaned all` deletes it at once. It takes as much space as what it
replaced. Anything the backup left
out on purpose (such as a mod's own `backups/` folder) is moved over from it whole,
replacing any copy an older backup held, so old and new files are never mixed; only
temporary copies, CoreTweaks' class caches and a world map mod's rendered map (drawn again from the
worlds) are dropped. Dragon Backup's own settings (`config/dragonbackup/`, on Bukkit
`plugins/DragonBackup/`) and permission levels (`dragonbackup-ops.json`) are backed up, so
older ones can be looked at, but a restore keeps the current ones the same way.

### Restoring part of a world

```text
/dragonbackup restore chunks 42 -200 -200 150 120
/dragonbackup restore chunks 42 -50 -50 50 50 the_nether
```

puts back the area between two corners (block coordinates, as on the F3 screen) from
snapshot 42, and keeps the rest of the world as it is now: undo a griefed base without
losing everyone else's work. The dimension is `overworld` (the default), `the_nether`,
`the_end` or a modded dimension's id. As with chunk backups, whole chunks are restored:
the area is rounded out to chunk borders, so blocks near its edge but outside it come back
too if they share a chunk with it. Dragon Backup first shows how many chunks would
change; `/dragonbackup restore confirm` runs it. The pre-restore backup holds only those
chunks (saving pauses just while they are copied), then the world closes (singleplayer:
to the restore screen and back; a server stops) and the chunks are put into its region files
while it is closed. Everything outside the area keeps what was done up to then.

```text
/dragonbackup restore chunks 43          put back the chunks a chunk backup holds
```

Without corners, the chunks of a chunk backup are put back (a backup of the whole world
has no chunks of its own, so it needs corners): the pre-restore backup of a chunk restore
undoes it this way.

It refuses chunks saved by a newer Minecraft version than the world, which the game could
not load, and on 1.7.10 Forge chunks whose block ids mean other blocks in the world now.
Add `force` at the end to restore them anyway (it also lets the restore run with less than
1 GB free). Chunks from older versions need nothing: Minecraft upgrades them when it loads
them.

### Getting back a single file

A player's inventory (`playerdata/<uuid>.dat`), a config file or a mod's data can be
restored on its own with the command-line tool's `restore-files`, without touching the
rest: see [the command-line guide](command-line.md#restoring-single-files).

## What is backed up

- **World backups** hold the whole world folder: every dimension, player data, maps,
  advancements, and data that mods keep in the world.
- **Environment backups** hold the game folder: `mods/`, `config/`, resource packs,
  shader packs, scripts, `server.properties`, whitelists, and so on.

Both leave out other backup folders (`backup/`, `backups/`) and Dragon Backup's own files.
Environment backups also leave out the worlds (`saves/`, and a server's world folders),
which have their own backups, a launcher's download cache at the top of the game folder
(`cache/`: copies of the pack's mods and of the game), CoreTweaks' class caches
(`coretweaks/cache/`), the engine the mod unpacks from its jar (`config/dragonbackup/cli/`;
the mod jar itself in `mods/` is backed up), and the rendered map of a world map mod
(`cache*` folders under `xaero/world-map/`; in singleplayer the map is drawn again from the
world, and on servers from the map's own region files, which are backed up), all of which
are rebuilt. Other folders named `cache` are backed up, as
some hold what cannot be made again, such as JourneyMap's and VoxelMap's explored maps;
VoxelMap's goes to the private part, as it names servers by address. A world found anywhere else in the
game folder, such as an old copy, is backed up with the environment, and operators get a
warning naming it so it can be left out.

Saved logins are left out too: files and folders whose name says not to send or share
them (`DO_NOT_SEND`, `DO_NOT_SHARE`), as an account-switcher mod names its folder, and the
official launcher's files at the top of the game folder (`launcher_*`: its accounts and
tokens, and `launcher_profiles.json`, where older launchers kept them), and an account
mods' saved logins (`.ReAuth.cfg`, `config/oauth.cfg`). A restore leaves the current ones as they are; losing the game folder loses only
the launcher's list of installations, which the launcher recreates with its defaults. Mods can
keep other secrets, such as tokens or passwords in their configs, which backups cannot
recognize: leave those out with a rule (below) if the backups may be shared.

### Leaving more out

Rules use the same syntax as `.gitignore` files: one pattern per line, `cache/` a folder
of that name anywhere, `/logs/` only at the top, `*.zip` files by name, and a line starting
with `!` takes back what an earlier rule (or a default) says. A line starting with `?`
backs a path up in the store's private part instead ([sharing backups](#sharing-backups)),
and `!?` back in the store itself; a `!` rule after a `?` rule un-ignores without changing
which part a path goes to, and a name that really starts with `?` is written `\?`. Later
rules win. Some names are left out whatever the rules say, and no `!` rule takes them back:
`session.lock` (the game's lock, rewritten whenever a world opens, and unreadable on Windows
while the game runs), `.DS_Store`, `Thumbs.db` and `desktop.ini` (folder views macOS and
Windows keep and recreate), and names starting with `._` (where macOS keeps a file's
extended attributes on SMB shares and FAT or exFAT drives; backups keep none). The rules
are in plain text files, which Dragon Backup creates with explanations and the defaults
listed:

| File | Applies to |
|---|---|
| `config/dragonbackup/rules/world-backup.txt` | Every world's backups |
| `config/dragonbackup/rules/environment-backup.txt` | Environment backups |
| `<world>/dragonbackup/rules/backup.txt` | That world's backups (after the file above, so it can override it) |

**Order matters.** When several rules match a path, the last one decides, so a `!` or `?`
rule only overrides the rules before it. A backup applies, in this order: the built-in
defaults, then the shared file (`world-backup.txt` or `environment-backup.txt`), then the
world's own `backup.txt`, each file from top to bottom. (The command-line tool adds its
options after these: [rule order](command-line.md#rule-order).) For example, `?logs/` near
the top and `logs/` further down leaves logs out altogether; swapped, it backs them up
privately. A `!` rule can take back a file inside a folder an earlier rule leaves out
(unlike in Git).

On Bukkit servers the first two are in `plugins/DragonBackup/rules/`. A world's own rules are
backed up with it, so they travel with the world (on Bukkit, worlds whose dimensions are in
separate folders use only the shared file). For example:

```gitignore
# Old world copies and archives kept in the server folder
old-worlds/
*.zip

# A mod's cache that rebuilds itself
config/somemod/cache/

# Keep this file even though another rule leaves its folder out
!backups/keep-me.txt

# Back up a mod's chat history, but in the private part
?config/chatmod/history/
```

Paths left out of a backup are left as they are by a restore of it: the current ones are
kept. More paths a restore should keep, even though backups keep them, go in
`config/dragonbackup/rules/world-restore.txt` (world restores, and a world's own
`<world>/dragonbackup/rules/restore.txt`) and `environment-restore.txt` (environment
restores); a rule there starting with `!`, such as `!mods/somemod/cache/`, makes the restore
drop a path backups leave out instead of keeping it. Here too the last matching rule
decides: the defaults below, then the shared file, then the world's own `restore.txt`. By default temporary copies and
CoreTweaks' class caches (which describe the mods they were built from) and a world map mod's
rendered map (which would show the worlds as they are now) are dropped, and the backup
stores, other mods' `backup/` and `backups/` folders, saved logins, Dragon Backup's settings
and a world's `dragonbackup/` folder (its rules and levels), and (for environment restores)
every world are kept, even if a rule lets them into backups.

Rule files from early development versions (`.dragonbackupignore` and its variants) are moved to
these names once.

Symbolic links (and Windows junctions) are backed up as links, not followed: what a link
points to is not in the backup. Each backup with links names them in its log, and operators
see a link in chat when it first appears or changes, so a folder kept elsewhere through a
link (a world's `region/` on another drive, say) is noticed. The links are kept
in the store's private part, since they often name folders on this computer by full path.
A restore makes a link again if it points inside the restored folder (`../region` from a
subfolder, say). Links pointing elsewhere need a choice, since a link from someone else's
store could point the game at any file, which it would then write into (a region file
linked to a document, say): by default, a restore of a snapshot with such links is refused
before anything changes, and names them. Set `restoreOutsideLinks` in the
[settings](install.md#configuration) to `"ignore"` to restore without them (they are named
in the log, to be made again by hand), or, if they are your own, such as links to worlds
or a mods folder on another drive, to `"on"` to make them again. Windows makes links only
in developer mode or for an administrator; a junction comes back as a link (its target is
a full path, so it counts as pointing elsewhere).

A world folder that is itself a link (or junction), such as `saves/World` leading to a
folder on another drive, is neither backed up nor restored unless you allow it. A link
that came with a world or pack from someone else, rather than one you made, could lead
anywhere: a backup would store whatever is there, and a restore would move aside the
folder the link leads to, outside the game folder, which is deleted with the rest of what
a restore replaced, at the second backup after. So by default both are refused, naming the
link. If you made the link yourself, set `linkedWorlds` in the
[settings](install.md#configuration) and restart the game (or server): `"backup"` backs the
world up through the link and still refuses restores; `"on"` also restores the folder the
link leads to in place, and the link stays as it is. A world restored together with the game
folder (`restore N env M`) is refused either way, as the game folder's restore would put a
folder of its own in the link's place; restore the two one at a time. Chunk restores
rewrite region files where the game writes them, and are not refused. A folder that cannot be read (no permission) is named
in a warning too, and is not in that backup.

To back up what a link leads to instead, name the link in a rule starting with `>`, in
`world-backup.txt` or `environment-backup.txt` (a `>` rule in a world's own rules is
ignored, with a warning, since a world from someone else brings those, and a link in it
could lead to any folder of yours, or the whole drive): `>region` for a
world whose `region/` folder is on a faster drive, `>/mods` for a game folder whose mods
are shared with another. What the link leads to is then backed up as if it were in the
link's place, and by default a restore makes **a new folder (or file) in the link's place, not the
link**: the link is gone after the restore, and what it led to is left as it was. Make the
link again by hand if you want it back. If you made the link yourself, set
`restoreThroughLinks` in the [settings](install.md#configuration) to `true`: a restore then
restores what the link leads to, and the link stays, as does a link inside what it leads to
that the backup went through (a rule names everything under its path). That needs the `>` rule in the shared
rule files in `config/dragonbackup/rules/`, not in a world's own rules, since a world from
someone else could otherwise choose any folder to restore into. The restore prepares that
part on the link's drive, beside what the link leads to, so a link to another drive costs a
copy there as the restore finishes; on the same drive it is a rename, as for the
rest of the world. What the link led to before is kept beside it (in
`.dragonbackup-restore-sessions/`) until the second backup after, like the rest of what a
restore replaces. Minecraft 1.20 and later open a world with a link in it only if
`allowed_symlinks.txt` in the game (or server) folder names where it leads, such as
`[prefix]D:/fast/region`. A link that leads to a folder holding it (a loop),
to a folder already backed up through another link, or nowhere stays a link, and the
backup's warnings say which and why.

Nothing Dragon Backup deletes or moves follows a link or junction: deleting a folder with a
junction in it removes the junction, never what it leads to. Folders and files Windows marks
specially but that are where they seem, such as OneDrive's, are backed up like any other.

A macOS Finder alias is not a link but a small file that only Finder can follow (Java,
Minecraft and mods see a plain file), so it is backed up as a file, byte for byte, with the
flag that marks it as an alias, so Finder still shows a restored one as an alias. An
alias holds the full path of what it points to (often with your account's name), so
aliases are backed up in the private part, like logs.

Empty folders are kept too, and a restore makes them again.

Backups keep each file's modification time and permission bits (such as a server script
being executable), and restores set them again; backups from before format 12 (November
2026) have no times, and files restored from them have the time of the restore. Other
extended attributes are not kept (on macOS: Finder tags and colors, download quarantine
flags; on Windows: alternate data streams, such as the mark on a downloaded file), nor
ownership or access lists.

## Where backups are kept, and how much space they take

[Files and folders](files.md) lists everything Dragon Backup keeps, and where, for
singleplayer, servers and Bukkit.

Backups are in `dragon_backups/` in the game folder (singleplayer) or the server folder:
one folder per world (`dragon_backups/<world>`), and the environment backups in
`dragon_backups/_environments/<game folder>`. Change the place with `backupStore` in the
[settings](install.md#configuration); `tempCopyBase` is where the short-lived copy of the
world is made during a backup.

Backups inside the game folder go with it: a launcher's "Delete Pack" (or a reinstall
that clears the folder) deletes them too. The first time a world opens with the store
there, chat says so once. To keep backups apart, set `backupStore` to an absolute path
outside the game folder, such as another drive (`D:/Minecraft backups`). Each game folder
gets its own folder in it, named after the game folder (for a MultiMC or Prism instance,
after the instance), so several packs can share one path: `D:/Minecraft backups/My pack/`
holds what `dragon_backups/` would. A pack deleted and installed again under the same
name finds its backups there; a different game folder with the same name gets
`My pack (2)`.

Keep the store on a local drive, not in a cloud-synced folder (OneDrive, iCloud Drive,
Google Drive, Dropbox) or on a network drive (SMB, NFS, sshfs). A store is an SQLite
database with a journal beside it (`store.db-wal`) that must stay in step with it: sync tools
copy the two files at different times, and SQLite's makers advise against network file
systems, whose locking it cannot rely on. A store on a network drive does work (tested on
SMB from macOS and Linux, and sshfs from macOS): there it keeps its journal the slower, older way, which needs no
memory shared through the disk, and a backup from two computers at once into the same store
is still something to avoid. On Linux, an SMB share refuses the database's locks unless it
is mounted with the `nobrl` option (the backup says so); with it the locks stay on that
computer, so only that computer may use the store. A store in a synced folder works on one computer too, but it
is in the cloud only once the sync tool has uploaded it: one that cannot (an account that is
full) says so in its own notifications, not in Dragon Backup's. For a copy elsewhere, set
`mirrorFolders` (or `backup --mirror DIR` from the command line): each backup then brings a
mirror there up to date, a complete store of its own (see below), or copy the whole store
folder while no backup or restore is running. A game folder in a synced folder works, but each
backup's temporary copy and each restore are uploaded too, and a sync tool holding a file
open can make a restore's folder swap wait or fail (see
[install.md](install.md#a-restore-or-cleanup-fails-with-access-denied-or-directory-not-empty)).

Names with accents or other non-ASCII letters can be written in two Unicode forms, composed
(NFC) and decomposed (NFD), which look the same. Some sync tools and network drives change
or mix them: Dropbox on macOS renames such files to the decomposed form seconds after they
are written, so the next backup stores them again under the new name, and a restore on
Linux gives them that form. sshfs on macOS through FUSE-T lists the decomposed form of
names stored composed on the server, and then cannot open or delete them by that name: a
backup names such files as unreadable and leaves them out, and they cannot be removed from
that Mac. World and pack folders rarely have such names (only what players name: a
datapack, a structure file, a world's own folder); if yours do, keep them off such drives.

When `backupStore` changes, the backups move the next time a world opens: renamed on the
same drive, or on another drive copied, checked, and the old folder kept until the second
backup after the move (chat names it; move it elsewhere to keep it). Backups and restores
wait while the move runs. Nothing is ever merged: if the new folder already holds files,
or the move fails, the backups stay where they were, new backups go there too, and chat
says why each time a world opens, until the move succeeds or `backupStore` is set back.
Where the backups are now is recorded in `store-location.json` next to the settings.

**Backups on a separate drive.** With the store (or `tempCopyBase`) on another drive than
the world:

- Each backup copies the world to `tempCopyBase` (the store's drive by default) while
  saving is paused, then stores only what changed. The copy is a full one across drives, so
  `tempCopyBase` on the world's drive keeps that pause shorter; on APFS (macOS), Btrfs and
  XFS the copy is then instant and takes no space.
- A world restore is prepared on the world's own drive when it has room for a copy of the
  world and the usual reserve (1 GB, or a tenth of the world if more): in
  `.dragonbackup-restore-sessions`, a hidden folder in the folder holding the world (`saves/`
  in singleplayer, the server folder on a server). The restore reads the backups from the
  other drive and writes the restored world there while the game still runs, so the swap,
  once the world closes, only renames: the world aside, the restored one into its place.
  What it replaced stays there until the second backup after, as always.
- Without that room it is prepared on the backups' drive instead, and the swap copies both
  worlds across drives while the world is closed (each copy written to the disk for good
  before the original goes), which takes longer.
- An environment restore is always prepared beside the game folder, on its drive.

Environment backups leave `.dragonbackup-restore-sessions` out, and environment restores keep
it, so a restore's copy is never backed up or removed by mistake.

A folder outside the game folder must exist: the path given as `backupStore` is not created
(create it once), and once backups are there, a missing folder is never made again in its
place, since new backups there would start over without the old ones. If it is on a drive
that is not connected (or a mount point without its drive), backups and restores, and the
commands that read backups (`list`, `info`, `note`, `prune`), stop with a message saying so
until it is back; `status` says it too. To start over after deleting the backups on purpose,
create an empty folder where they were.

Chat shows paths relative to the game folder, so a home folder's name (often a person's)
stays out of screenshots and streams. A path in a store outside the game folder starts
with `<backupStore>` (and with `<tempCopyBase>` for a temp folder set elsewhere); the
game's log, and the console of a server, keep full paths.

How much space backups take depends on how much of the world changes, not on how often
you back up. An hour of play usually adds well under 1% of the world. One real example,
a modded 1.7.10 server over six and a half years: 431 copies of the world, 2,380 GiB of
world data in all, fit in a 6.9 GiB store, smaller than the 8.5 GiB world itself
([details](java-engine.md#six-years-of-a-modded-server)). 92% of that store is chunks kept the
first time they appeared, as the world was explored; the changes to chunks in all 431 copies
took 5%.

To keep a second copy of your backups, copy the whole `dragon_backups` folder (while no
backup is running), for example to an external drive or with a sync tool. A store copied
between Windows, macOS and Linux keeps working.

### Mirrors

A store is one folder on one drive: a failing drive, a folder deleted by mistake or damage
that creeps in takes every backup in it. A mirror is a second, complete copy of each store
in another place (another drive, a network share, a synced folder), brought up to date
after each backup. List the folders in `mirrorFolders` in the config (or give
`backup --mirror DIR` on the command line); each holds the mirrors laid out as the backup
folder does, `<folder>/<world>` and `<folder>/_environments/<name>`. A mirror is a store
like any other: `verify`, `list` and `restore` read it as they read the store (`--store
<folder>/<world>`), so if the store is lost, restore from the mirror, or copy the mirror
back as the store.

In game, a mirror is brought up to date in the background after each backup, at low
priority, so backups and restores never wait for a slow drive or share (`backup --mirror` on
the command line waits for it). The first sync copies the whole store; after that each one
copies only what the backups since added. After an edit (`remove`, `rewrite`, `delete` and the like), the next backup
compares the whole mirror with the store, so it reads the mirror once. Once a day
(`mirrorVerifyHours`), and right after a mirror is made, the background sync also checks the
mirror whole, as `verify all --deep` does: every chunk and file rebuilt and checked against
the hash recorded when it was backed up, so damage that creeps into the mirror (a failing
drive) is found while the store is still there to repair it from. A damaged mirror is a
warning in chat; the next sync copies the store's data over the damage, but only what passes
the store's own check, so damage in the store never replaces a sound copy in the mirror. The
check also compares the mirror's snapshot files with the store's and keeps whichever copy
still reads. Damage found in the store is a warning too (the mirror keeps its sound copy):
restore from the mirror (`--store <folder>/<world>`), or move the damaged store aside and copy
the mirror in its place. To start a mirror afresh, move its folder aside: the next backup
makes a new one. On the command line,
check a mirror with `verify all --deep --store <folder>/<world>`. A mirror is
secondary to the backup: one that cannot be brought up to date (a drive not connected, a
share that is down) is a warning in chat, the backup itself succeeds, and the next backup
catches the mirror up. A sync cut short (the game closed, a pulled drive) is caught up by
the next one: a mirror is written without forcing each step onto the disk, so after a crash
or power cut its newest snapshot may need that next sync before it restores. A folder that holds
other files, another store, or another store's mirror is refused, so nothing there is
overwritten. The mirror copies the store as it is: damage in the store is copied too, so
`verify --deep` the store now and then. Damage in the mirror itself is found by `verify
--deep` on the mirror; after an edit the next backup's full comparison repairs it, and a
mirror deleted is made anew by the next backup. On a network share or in a
synced folder, the notes on such places above apply to the mirror as to a store.

### When the disk is nearly full

Backups keep some space free on the disks they write to (the store's, and the temporary
copy's), so that the game and other programs can still save: 1 GB, or a tenth of the
world if that is more.

- **Before a backup**: with less than that free, the backup is not started, and chat says
  so in red, with how much is free and where. A scheduled backup is skipped (and counts
  toward the warning after several failed scheduled backups). When a full copy of the
  world would leave less than that, scheduled backups say so when they start.
- **While it runs**: the temporary copy stops if the free space falls below that. On APFS
  (macOS), Btrfs and XFS the copy is a clone, which takes almost no space; elsewhere it is
  a full copy of the world. The backup itself checks the space as it writes, and stops
  before less is left.
- A backup stopped either way is not a backup: nothing of it is listed or restored, the
  earlier backups are untouched, and its temporary copy is deleted at once. What it had
  written to the store is replaced by the next backup's.

`/dragonbackup start force` (and `start all force`, `start environment force`, and a chunk
backup with `force` after its corners and dimension, or after `mark`) backs up anyway, for a world small enough to fit. If the disk does fill up, the backup stops the
same way, the store stays whole, and chat says the disk is full and how much is free. The
risk is to the game, not the backups: the world may be saving to the same disk at that
moment, and a save that fails for want of space can lose recent changes or damage the
world's files. Free some space, or keep backups (`backupStore`) and the temporary copies
(`tempCopyBase`) on a drive with more room, rather than forcing backups as a habit.

Restores keep the same space free where they write the restored world (or game folder),
counting what they restore: a restore needs room for a full copy of the snapshot, plus 1 GB
or a tenth of that (whichever is more) left over. With less, the restore is not started,
before its pre-restore backup, and chat says how much is free and where. The restore
checks again as it writes and stops before less is left; the world in use is untouched,
since the restored copy is swapped in only once it is complete. A chunk restore rewrites
only a few region files, so it needs just 1 GB free. Remember too that what a restore
replaces is kept until the second backup after it, so for a while the disk holds both.

`force` after the snapshot numbers (`/dragonbackup restore 42 force`, `restore 42 17
force`, `restore environment 17 force`, or `restore chunks ... force`) restores anyway, and
its pre-restore backup backs up anyway too. The risks are those of a forced backup, and a
little more lasting: after a forced restore the disk stays nearly full while the replaced
world is kept, so scheduled backups are skipped until space is freed.

### Personal data in backups

Backups keep what the world and the game folder hold about people, and keep it until you
remove it: Dragon Backup never deletes a backup by itself. What that is:

- **Names and UUIDs** of everyone who joined: the lists of players, ops, the whitelist and
  bans, and in the world itself the owners of pets, signs, books and mods' records.
- **What players did and where**: each player's file (inventory, position), statistics and
  advancements, and (from the backup times and logs) when they played.
- **Addresses, chat and commands**: a server's logs record the address each player joined
  from, everything said in chat and every command typed, including `/login` passwords on
  offline-mode servers with a login plugin; the ban list holds banned addresses.
- **About this computer**: the folders each backup came from (which name your account), and
  who asked for each backup (always recorded; `showInitiator` only hides the name from
  `info`). Notes are whatever was typed.
- **Login sessions in crash logs**: when Java itself crashes it writes `hs_err_pid<n>.log`
  into the game folder, with the whole command the game was started with. On a client
  that includes the account name and the session's access token, which signs in as that
  account until it expires (usually within a day). They are logs, so backed up in the
  private part; never share `private/` or a copy of the game folder with them in it.

Most of this goes to the store's private part ([sharing backups](#sharing-backups)); a
world's chunks and `level.dat` stay in the store itself.

If you run a server, these backups are personal data you keep, and privacy laws (such as
the GDPR in Europe) may give players a right to know what you keep and to have it deleted.
Tell players that the server keeps backups, and for how long. To keep less:

- leave out what you do not need, with rules in `environment-backup.txt`: `logs/` and
  `*.log` leave out the logs (their chat, commands and addresses), `crash-reports/` the
  crash reports ([leaving more out](#leaving-more-out));
- when a player asks to be deleted, `find` lists every backed-up version that holds their
  UUID or name, `remove` takes their files (`playerdata/<uuid>.dat`, their statistics and
  advancements) out of every backup and erases them from the store, and `rewrite` replaces
  their UUID or name wherever else it is (chunks, lists of players, logs)
  ([command line](command-line.md#finding-a-players-data-or-a-secret)). A store's own logs
  (`private/logs/`) and older stores you copied elsewhere are not changed by them;
- delete old backups you no longer need with `delete`, or a whole store.

### Sharing backups

Each store (`dragon_backups/<world>`, `dragon_backups/_environments/<game folder>`) has a
`private` folder: the folders on this computer that each backup came from (which name your
account on it), who asked for each backup, where imported backups were downloaded from,
the store's logs, and the private part of the backups (`private/store`): the files `?`
rules choose. By default those are files a world or game folder works without that name
players, hold their addresses or describe this computer: logs anywhere (`*.log`, with
`logs/` and `crash-reports/`), each player's file, advancements and statistics in a world,
and in the game folder the lists of players who joined, ops, the whitelist and bans, the
client's server list, command history and screenshots, map mods' maps and waypoints of
servers, two plugins' player data (Essentials' and AuthMe's), and Dragon Backup's own
settings (which can name folders by full path; restores keep the current ones anyway).
They are backed up and restored like the rest. To
give someone a world's history, copy its store without `private`: it restores the same,
without the private files (a restore says they are missing), and its links between a
world's backups and its environment backups still work if you share both stores in the
same layout.

What a backup holds is still yours to judge before sharing:

- **A world's chunks and `level.dat` stay in the store itself**, and can hold players'
  names and UUIDs, from which current names can be looked up: the owners of pets, what
  players wrote on signs, in books and in item names, and mods' own records. A
  singleplayer world keeps its player (inventory, position) in `level.dat`. Those are
  minor details, but `rewrite` (below) can replace them before sharing.
- **Environment backups are not for sharing.** Besides mods and configs, they hold
  whatever mods keep in their configs, such as tokens or passwords, and `server.properties`
  (with an RCON password, if one is set). Saved logins are left out by default
  ([what is backed up](#what-is-backed-up)), but no rule can recognise every secret.

The command-line tool's `find` lists every stored version that holds a text or a player's
UUID; `remove` takes files or folders out of backups and erases them from the store, for
example a player's files when they ask, or a config that held a password; `rewrite`
replaces a player's UUID or name everywhere in a store
([command line](command-line.md#removing-files-from-backups)); and `move-private` moves
files backed up before a `?` rule named them into the private part, in every backup
(`move-main` moves them back, and `apply-private-rules` puts every path where the rules
now say; [command line](command-line.md#moving-files-into-or-out-of-the-private-part)).

### Restoring backups from someone else

A store from someone else deserves the same care as any modpack or world download, because
that is what it holds: a restore puts back exactly what was backed up. Dragon Backup checks
that a store is undamaged and that a restore stays inside its folder, but it cannot tell
whether what someone backed up is safe:

- **An environment backup holds mods, configs and scripts**, and mods and scripts are
  programs that run with your account's rights when the game starts. Restore one only from
  your own backups, or from a source you would trust with a modpack.
- **A world can hold data packs** (which run game commands) and chunks or items built to
  crash or lag the game, and old Minecraft versions have known security flaws in how they
  read data. Open a world from elsewhere on an up-to-date version where you can, as with
  any downloaded world.

### Deleting backups

Dragon Backup keeps every backup; there is no automatic deletion. Deleting a world's
folder in `dragon_backups/` deletes all of that world's backups. Delete the whole folder,
`private/` with it: a store made again beside an old `private/` folder refuses to back up,
since that private part belongs to the old store. The
[command-line tool](command-line.md) deletes chosen backups (`delete`) or chosen files from
backups (`remove`).

`/dragonbackup prune orphaned tempcopies` deletes the copies interrupted backups left
behind; `prune orphaned all` also deletes leftovers inside the stores and what restores
replaced. Without it, each backup start queues what is left over and the next deletes it.

## When something goes wrong

- A backup that fails, or that does not match the world when it is checked, is reported
  to operators with the reason, and its temporary copy is kept for inspection (deleted at
  once when the disk is full: [when the disk is nearly full](#when-the-disk-is-nearly-full)).
  `/dragonbackup prune orphaned tempcopies` deletes those copies once you are done with
  them (with `autoPruneTempCopies`, they are deleted automatically after later backups).
- See [troubleshooting](install.md#troubleshooting) for common problems. Each store keeps
  a log, `dragon_backups/<world>/private/logs/dragonbackup-<year>-<month>.log`.

### Lag

Each backup writes a line to the game log and to its store's
`private/logs/lag.log` saying how the server kept up: the time from one server tick to the
next (50 ms when it keeps up) in the minute before the backup and in each of its phases,
with the computer's CPU load and the game's garbage collection while it lasted. The phases
are `save` (the world is saved before it is copied: the game waits while it hands every
changed chunk to its storage threads, and the backup then waits for those to write, without
making the disk confirm each region file, which matters only for a power cut; on Spigot,
older Paper and Minecraft before 1.16 the game's own full save runs), `copy` (the
world is copied while saving is paused) and `engine` (the backup itself, in its own
process). For example, `before ... mean 50ms max 61ms; save 0.4s ... max 410ms; copy 2.1s
... mean 51ms; engine 31.0s ... mean 58ms p95 75ms cpu 70%` says the save held the game for
0.4 s and the backup made ticks about 16% longer while it ran. Longer ticks during `engine`
with a high CPU load mean the backup's threads compete with the game: set `backupThreads`
lower in the [settings](install.md#configuration) (`1` loads the computer least, and
backups then take longer). A long `save` comes from the world itself (much changed since
the last save); a slow `copy`, from the disk. In singleplayer a paused game does not tick,
so gaps over 2 s are counted apart, as `paused-or-stalled`.
