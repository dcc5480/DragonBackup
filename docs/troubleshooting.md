# Troubleshooting

Common problems and what to do about them. When a backup or restore fails, chat says why;
the details are in the logs ([below](#logs)).

## `/dragonbackup` is missing

1. Check that the jar is the one for your loader and Minecraft version
   ([version coverage](versions.md)), and on Fabric that Fabric API for the same version is
   in `mods/` too.
2. Search the game's log, `logs/latest.log`, for `dragonbackup`: an error there says why
   the mod did not load.
3. Only players with a Dragon Backup level see the command: on a server, operators (level
   2 and up, by default); on a world opened to LAN, its host, and players who joined only if
   it was opened with cheats allowed or the host gave them a level
   ([who can use it](guide.md#who-can-use-it)).

## Forge: `java.lang.UnsupportedClassVersionError`

Forge 1.12.2 and older run only on Java 8. Choose Java 8 in your launcher's settings for
that installation.

## A backup fails: the temporary copy

Each backup starts by copying the world (`tempCopyBase`, inside the backup folder by
default). Set `tempCopyBase` in the [settings](settings.md) to a folder with room for a copy
of the world, where the game may write. Backups also keep 1 GB (or a tenth of the world,
if more) free on the disks they write to; chat names the disk when there is not that much
([when the disk is nearly full](storage.md#when-the-disk-is-nearly-full)).

A failed backup's temporary copy is kept for a look (deleted at once when the disk is full).
`/dragonbackup prune orphaned tempcopies` deletes those copies; with `autoPruneTempCopies`
on (the default), later backups delete them anyway.

## A backup fails validation

Every backup is checked against the world before it counts as done. One that does not
reproduce the world exactly is reported to operators and not counted. Its temporary copy is
kept, and the details are written to
`<backupStore>/<world>/private/logs/notify/dragonbackup_notify_<time>.json`. Please report
it ([validation](validation.md)): it means that backup would not have restored the world
exactly.

## "Snapshot(s) ... of this store are missing"

A file in the store's `snapshots/` folder (or `private/store/snapshots/`) is gone: deleted
by hand, or left out when the store was copied. What that snapshot holds is still in the
store, so nothing is lost yet. Backups go on and warn; edits (`delete`, `remove`, `rewrite`,
moves) are refused, and mirrors keep their copy. Put the file back (from a mirror, or from
where the store was copied), or rebuild it with `recover --missing-snapshots`; to give the
snapshot up, delete it by number
([command line](command-line.md#a-snapshot-whose-manifest-is-missing)).

## A restore or cleanup fails with "access denied" or "directory not empty"

Another program had a file in the world or backup folder open: on Windows usually
antivirus, Windows Search or a sync tool such as OneDrive; on macOS a Finder window. Deletes
and folder renames are retried for about 5 seconds, which covers brief interruptions. If it
keeps happening, close windows showing those folders, and leave `saves/` (or the server's
world folder) and the backup folder out of antivirus scans and cloud sync.

## The server or game stops by itself while it starts, after a restore

Start it again. Some restores can only be finished once the game has closed: those of the
game folder, and world restores on Bukkit, Spigot and Paper. A small program waits for that.
A server in a container (as many hosting panels run them) stops that program too, so the
restore is finished at the next start instead. By then the server has already read some of
the old files, so it stops once, and the log says `The restore is done. The game stops now`.
Some panels start it again by themselves. Chat says at the following start that the restore
was finished.

If the restore could not be finished then either, chat says so, nothing was changed, and it
is not tried again. Chat names the folder holding the restored files, which you can copy
into place by hand while the server is stopped. The game's log says what went wrong.

## The first backup after a Minecraft update is slow or large

When Minecraft updates a world to a new version, it rewrites the chunks it loads (or every
chunk, with "Optimize World" or `--forceUpgrade`). The next backup compares each rewritten
chunk with its stored version, so it takes longer than usual: up to several times as long as
a first backup when every chunk was rewritten. Most updates change little in each chunk, and
little is stored. A few change chunks so much that they are stored whole, as much space as
a first backup when every chunk was rewritten: 1.13 (every block renamed) and 1.18 (taller
worlds). 26.1 moved the region files and wrote block palettes in a new form; backups follow
both, and store about a sixth of a first backup when every chunk was rewritten. Later
backups are small and quick again.

## Lag

Each backup writes a line to the game log, and to its store's `private/logs/lag.log`, saying
how the game kept up: the time from one server tick to the next (50 ms when it keeps up)
in the minute before the backup and during each part of it, with the computer's CPU load and
the game's garbage collection. The parts are:

- `save`: the world is saved before it is copied; the game waits while it hands every
  changed chunk to be written.
- `copy`: the world is copied while saving is paused.
- `engine`: the backup itself, in its own process, while the game carries on.

For example, `before ... mean 50ms max 61ms; save 0.4s ... max 410ms; copy 2.1s ... mean
51ms; engine 31.0s ... mean 58ms p95 75ms cpu 70%` says the save held the game for 0.4 s and
the backup made ticks about 16% longer while it ran.

- Longer ticks during `engine`, with a high CPU load: the backup's threads compete with the
  game. Set `backupThreads` lower in the [settings](settings.md); `1` loads the computer
  least, and backups then take longer.
- A long `save`: much of the world changed since it was last saved.
- A slow `copy`: the disk. Keeping `tempCopyBase` on the world's drive helps.

In singleplayer a paused game does not tick, so gaps over 2 s are counted apart, as
`paused-or-stalled`.

## Logs

- The game's log, `logs/latest.log`, has a line for each backup and restore, and the
  engine's output (setting `verbose`).
- Each store keeps its own log, one file a month:
  `<backupStore>/<world>/private/logs/dragonbackup-<year>-<month>.log`. Earlier months are
  compressed (`.log.gz`, a few kilobytes each) and never deleted automatically;
  `stats` in the [command-line tool](command-line.md) shows how much space they take.
- `/dragonbackup status` shows what is running, the last backup and the schedule.

When reporting a problem, the store's log for that month and the game's log help most. Both
can hold player names and the folders on your computer: look them over before sharing.
