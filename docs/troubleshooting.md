# Troubleshooting

Common problems and what to do about them. When a backup or restore fails, chat says why;
the details are in the logs ([below](#logs)).

## A world no longer opens

The in-game restore works on the world you have open. If a world crashes the game or does not
open, restore it with the command-line tool, which is inside the Dragon Backup jar in your
`mods/` folder:

1. Close the game (or stop the server).
2. Open a terminal in the game folder, the one that holds `saves/` and `mods/`. On Windows, open
   the folder in File Explorer, type `cmd` in the address bar and press Enter.
3. List the world's backups. Replace `MyWorld` with the name of the world's folder in `saves/`,
   and the jar's name with yours:

   ```bash
   java -jar mods/dragonbackup-<version>-mc.1.21.11-fabric.jar --store dragon_backups/MyWorld list
   ```

4. Restore one from before the problem, by its number, into a new folder in `saves/`:

   ```bash
   java -jar mods/dragonbackup-<version>-mc.1.21.11-fabric.jar --store dragon_backups/MyWorld restore 42 saves/MyWorld-restored
   ```

5. Start the game. The restored world is in the world list beside the broken one, under the same
   name (its folder name, shown below the name, is different).
6. When the restored world is as you want it, close the game, move the broken world's folder out
   of `saves/`, and rename `MyWorld-restored` to `MyWorld`. Later backups then go on in the same
   store. A folder with another name gets a store of its own.

On a server, restore into a new folder beside the world folder, move the broken world folder
elsewhere, and give the restored one its name.

If the terminal says that `java` is not found, use the Java that your launcher installed. The
launcher's settings for the installation show where it is; put that path, in quotes, in place of
`java`.

If the game itself no longer starts after a mod or config changed, restore the game folder the
same way into a new folder, then copy back what you need, such as `mods/` and `config/`. Its
backups are in `dragon_backups/_environments/<name of the game folder>`, and `restore` needs
`--confirm` for them ([restoring from the command line](command-line.md#restoring)).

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

## "The latest backup had 1 error"

You were not online when it happened. `/dragonbackup problems` lists the errors and warnings of
recent backups and restores, newest first ([errors and warnings](guide.md#errors-and-warnings)).

## A backup fails: the temporary copy

Each backup starts by copying the world (`tempCopyBase`, inside the backup folder by
default). Set `tempCopyBase` in the [settings](settings.md) to a folder with room for a copy
of the world, where the game may write. Backups also keep 1 GB or a tenth of the world's
size, whichever is larger, free on the disks they write to; chat names the disk when there is not that much
([when the disk is nearly full](storage.md#when-the-disk-is-nearly-full)).

A failed backup's temporary copy is kept for a look (deleted at once when the disk is full).
`/dragonbackup prune orphaned tempcopies` deletes those copies; with `autoPruneTempCopies`
on (the default), later backups delete them anyway.

## "Backup cancelled by the world closing"

The world was closed, or the server stopped, while Dragon Backup was still copying it. The copy
would have mixed files from before and after the last save, so the backup was cancelled. Nothing
is lost: the world itself was saved as usual, and the next backup holds everything. Once the
copy is done, which usually takes seconds, closing the world no longer stops the backup.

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

## A restore was cancelled because the game or the computer stopped

Run the restore again. If the game, the server or the computer stops after a restore is ready
but before any file was moved, the next start cancels it, and chat says so. Nothing was
changed. A restore is never put in place at a later stop, since that would undo what was
played in between. [If a restore is interrupted](guide.md#if-a-restore-is-interrupted) says
what happens at each later point.

If this happens every time on a server, something stops the server's process before it is
done. After it has saved its worlds, a server on Linux or macOS keeps running until the
restore is in place. That usually takes seconds, but it can take minutes when the restored
files have to be copied from another drive. Give your hosting panel or service manager more time before it kills the
server.

## The first backup after a Minecraft update is slow or large

When Minecraft updates a world to a new version, it rewrites the chunks it loads (or every
chunk, with "Optimize World" or `--forceUpgrade`). The next backup compares each rewritten
chunk with its stored version, so it takes longer than usual: up to several times as long as
a first backup when every chunk was rewritten. Most updates change little in each chunk, and
little is stored.

Some updates change chunks so much that they are stored whole: Minecraft 1.13 (every block was
renamed) and Minecraft 1.18 (worlds became taller). If every chunk was rewritten, that takes as
much space as a first backup. Minecraft 26.1 moved the world's files and changed how blocks are
written; if every chunk was rewritten, the next backup takes about a sixth of the space of a
first backup. Backups after that are small and quick again.

## Lag

Minecraft updates the world in steps called ticks, 20 a second. When the game keeps up, a new
tick starts every 50 ms; when ticks take longer than that, you see lag. To show whether backups
cause any, each backup writes a line to the game log and to its store's `private/logs/lag.log`,
with the time between ticks in each of these periods:

- `before`: the minute before the backup, for comparison.
- `save`: Minecraft saves the world. The game waits while it prepares every changed chunk for
  writing.
- `copy`: Dragon Backup copies the world. Saving is paused, but the game goes on.
- `engine`: the backup itself, made from the copy by a separate program while the game goes on.

Here is an example, shortened, with one period to a line:

```text
before ticks 1200 mean 50ms p95 52ms max 61ms
save 0.4s max 410ms
copy 2.1s mean 51ms
engine 31.0s mean 58ms p95 75ms max 120ms cpu 70% gc 45ms
```

| In the line | What it means |
|---|---|
| `0.4s`, `31.0s` | how long the period lasted |
| `ticks` | how many ticks there were |
| `mean` | the average time from one tick to the next |
| `p95` | 95% of the ticks came within this time, so only the slowest 5% took longer |
| `max` | the longest time between two ticks |
| `cpu` | how busy the computer's processor was, counting every program |
| `gc` | how long the game spent on garbage collection (Java freeing memory) |

In this example the save held the game up for about 0.4 s. While the engine ran, the average
time between ticks was 58 ms, compared with 50 ms before the backup, so ticks took 16% longer
(58 / 50 = 1.16).

What to do about lag:

- Longer ticks during `engine`, with a high CPU load: the backup's threads compete with the
  game. Set `backupThreads` lower in the [settings](settings.md). `1` uses the least
  processing power, and backups then take longer.
- A long `save`: much of the world changed since it was last saved.
- A long `copy`: the disk is slow. Keeping `tempCopyBase` on the same drive as the world
  helps.

In singleplayer the game does not tick while it is paused, so times over 2 s between ticks
are counted separately, as `paused-or-stalled`.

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
