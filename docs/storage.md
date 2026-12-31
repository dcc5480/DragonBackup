# Where backups are kept

This page explains where Dragon Backup keeps your backups, how much space they take, how to
keep a second copy on another drive, and what happens when a disk is nearly full. The
[files and folders](files.md) page lists every file Dragon Backup makes.

## Where backups are kept

By default backups are in `dragon_backups/` in the game folder (singleplayer) or the server
folder: one folder per world, `dragon_backups/<world>/`, and the game folder's own backups
in `dragon_backups/_environments/<game folder>/`. Each of these folders is a **store**: a
database of every backup of that world, and a `private/` folder next to it
([the private section](what-is-backed-up.md#the-private-section)).

Backups inside the game folder go with it: a launcher's "Delete Pack", or a reinstall that
clears the folder, deletes them too. The first time a world opens with the backups there,
chat says so once. To keep them apart, set `backupStore` in the [settings](settings.md) to a
folder outside the game folder, such as on another drive (`D:/Minecraft backups`). Each game
folder gets a folder of its own there, named after it (for a MultiMC or Prism instance,
after the instance), so several packs can share one path: `D:/Minecraft backups/My pack/`
then holds what `dragon_backups/` would. A pack deleted and installed again under the same
name finds its backups there; a different game folder with the same name gets
`My pack (2)`.

A folder outside the game folder must already exist: create it yourself before you set
`backupStore` to it. If the folder is missing later, Dragon Backup does not create a new one.
Usually it is missing because its drive is not connected, and in a new, empty folder your
backups would start over from nothing while the real ones are on the other drive. Instead,
backups, restores and the commands that read backups (`list`, `info`, `note`, `prune`) stop
with a message saying so until the folder is back; `status` says so too. If you deleted the
backups on purpose and want to start over, create an empty folder where they were.

When `backupStore` changes, the backups move the next time a world opens: renamed on the
same drive, or copied to another drive, checked, and the old folder kept until the second
backup after the move (chat names it; move it elsewhere to keep it). Backups and restores
wait while the move runs. Nothing is merged: if the new folder already holds files, or the
move fails, the backups stay where they were, new backups go there too, and chat says why
each time a world opens, until the move succeeds or `backupStore` is set back.

Chat shows paths relative to the game folder, so the name of your home folder (often your
own name) stays out of screenshots and streams. A path in a store outside the game folder
starts with `<backupStore>`. The game's log, and a server's console, show full paths.

## How much space backups take

The first backup of a world stores all of it, and takes about as much space as the world,
often somewhat less.
After that, each backup stores only the chunks and files that changed, mostly as small
diffs, so the space depends on how much of the world changes, not on how often you back up.
An hour of play in places already explored often adds well under 1% of the world.
Exploring adds every new chunk whole, and mods that change the world on their own can add
more, so how much a backup adds varies widely.

One example, a modded 1.7.10 server over six and a half years: 147 distinct copies of its
world, which is now 8.5 GiB, fit in a 6.9 GiB store, smaller than the world itself. (The
import found 431 copies, 2,380 GiB in all, but the others were repeats, which take no extra
space.) The server's rsnapshot backups, which store each unchanged file only once, kept 82
of these copies in 36 GiB: on average, each added about 0.34 GiB on top of the latest world,
though some copies were hours apart and others weeks. Most of the store (92%) is chunks
stored the first time they appeared, as the world was explored; the changes across all the
copies took 5%
([details](java-engine.md#six-years-of-a-modded-server)).

`/dragonbackup start` shows how much each backup added and the store's total, and `stats` in
the [command-line tool](command-line.md) breaks a store down.

## Local drives, network drives and synced folders

Keep stores on a local drive. A store is an SQLite database with a journal beside it
(`store.db-wal`) that must stay in step with it:

- **Cloud-synced folders** (OneDrive, iCloud Drive, Google Drive, Dropbox) copy the two files
  at different times. A store there works on one computer, but it is in the cloud only once
  the sync tool has uploaded it, and a tool that cannot (a full account) says so only in its
  own notifications.
- **Network drives** (SMB, NFS, sshfs) work, tested on SMB from macOS and Linux and sshfs
  from macOS, with the journal kept the slower, older way. Never back up into the same store
  from two computers at once. On Linux, an SMB share refuses the database's locks unless it
  is mounted with the `nobrl` option (the backup says so); with it the locks stay on that
  computer, so only that computer may use the store.

For a copy elsewhere, use [mirrors](#mirrors), or copy the whole store folder while no
backup or restore is running. A store copied between Windows, macOS and Linux keeps working.

A game folder in a synced folder works, but each backup's temporary copy and each restore
are uploaded too, and a sync tool holding a file open can make a restore wait or fail
([troubleshooting](troubleshooting.md#a-restore-or-cleanup-fails-with-access-denied-or-directory-not-empty)).

Names with accents or other non-ASCII letters can be written in two Unicode forms that look
the same. Some sync tools and network drives change them: Dropbox on macOS renames such
files to the other form seconds after they are written, so the next backup stores them
again under the new name, and sshfs on macOS (through FUSE-T) lists names it then cannot
open, so backups leave those files out with a warning. World and pack folders rarely have
such names (only what players name: a data pack, a structure, a world's folder); if yours
do, keep them off such drives.

## Copying or moving a game folder

If the backups are inside the game folder, they move with it, and a copy of the game folder has
its own copy of the backups. If `backupStore` is a folder elsewhere:

- **You moved or renamed the game folder:** it goes on using the same backups.
- **You copied the game folder and still have the original:** the original keeps its backups.
  The copy starts with no backups, in a new folder of its own in `backupStore`.

## Backups on another drive

With the store (or `tempCopyBase`) on another drive than the world:

- Each backup copies the world to `tempCopyBase` (the store's drive by default) while
  saving is paused. Across drives that is a full copy, so `tempCopyBase` on the world's
  drive keeps the pause shorter; on APFS (macOS), Btrfs and XFS the copy is then instant and
  takes no space.
- A world restore is prepared on the world's own drive when it has room for a copy of the
  world and the usual reserve (1 GB or a tenth of the world's size, whichever is larger), in
  `.dragonbackup-restore-sessions/`, a hidden folder next to the world's. The restored world is
  written there while the game still runs, so once the world closes, the swap only renames
  folders.
- Without that room it is prepared on the backups' drive, and the swap copies both worlds
  across drives while the world is closed, which takes longer.
- A restore of the game folder is always prepared inside the game folder, so on its drive
  ([files and folders](files.md#what-restores-keep-during-and-after)).

## Mirrors

A store is one folder on one drive: a failing drive, a folder deleted by mistake or damage
that creeps in takes every backup in it. A **mirror** is a second, complete copy of each
store in another place (another drive, a network share, a synced folder), brought up to
date after each backup.

**To keep a copy in the cloud,** put a mirror in the folder that your cloud storage program
(Google Drive, OneDrive, iCloud Drive, Dropbox) keeps in sync. The store stays on your own drive,
where backups are quick and safe, and the program uploads the mirror. For example, on Windows:

```json
"mirrorFolders": ["D:/OneDrive/Minecraft backups"]
```

Dragon Backup does not upload anything itself, so check now and then that the program has
finished. Each backup changes the mirror's `store.db`, and some programs upload the whole file
again when it changes; the cloud then needs room for the whole mirror, and a large one can take a
while to upload.

List the folders in `mirrorFolders` in the [settings](settings.md),
or give `backup --mirror <folder>` on the command line. Each folder holds the mirrors laid
out as the backup folder is: `<folder>/<world>` and `<folder>/_environments/<name>`, in a
folder per game folder (`<folder>/<pack name>/<world>`) when the folder is outside the game
folder, as for `backupStore`. A mirror
holds the private sections and the logs too, so keep it where only you can read it, as the
store itself ([files and folders](files.md#mirrors)). The logs, with the status files of
backups and restores that failed, are there to find out what happened if the store is lost.

- **A mirror is a store like any other.** `verify`, `list` and `restore` read it as they read
  the store (`--store <folder>/<world>`). If the store is lost, restore from the mirror, or
  copy the mirror back as the store.
- **It never holds up a backup.** In game, a mirror is brought up to date in the
  background after each backup, at low priority (`backup --mirror` on the command line waits
  for it). The first sync copies the whole store; after that, each copies only what the
  backups since added. One that cannot be brought up to date (a drive not connected, a share
  that is down) is a warning in chat; the backup still succeeds, and the next backup catches
  the mirror up.
- **It is checked** a little at a time: about 1/24 of it after each backup, a different
  share each time, so that all of it is checked once every 24 backups (`mirrorCheckEvery`)
  without one long check: every stored chunk and file version rebuilt and compared with the
  hash recorded when it was backed up, the versions it holds compared with the store's so
  that none is missing, and, once per round, its snapshot files, logs, status files and copy
  index compared with the store's. Each part is the same size however long since the last;
  data added or changed since is checked when the round reaches it, within one round. A copy
  that no longer reads is replaced by the one that does, and one that differs while both
  read is reported and left as it is on both sides, as nothing says which is sound. A
  damaged mirror is a warning in chat, and the next sync copies the store's data over the
  damage, but only data that passes the store's own check, so damage in the store never
  replaces a sound copy in the mirror. Damage a sync finds in the store is a warning too, and
  the whole store is then checked and [repaired from the mirrors and the world](#damaged-backups).
  If the store is damaged beyond that, such that it no longer opens, restore from the mirror
  (`--store <folder>/<world>`), or move the damaged store aside and copy the mirror in its place.
- **After an edit** of the store on the command line (`remove`, `rewrite`, `delete` and the
  like), its mirrors are brought up to date right away, comparing the whole mirror with the
  store (reading the mirror once): those the game's settings list, if they are there already,
  and any given with `--mirror` ([command line](command-line.md#editing-a-store)). What the edit
  erased is erased from the mirror as well, and its space is given back. With
  `--no-mirror`, or if one cannot be reached then, the next backup does it, and until then the
  mirror still holds what the edit erased. An edit cut short in the store is cut short in the
  mirror too, which says so, until it is finished. A mirror edited itself is made the same as
  its store again at the next sync.
- **A snapshot whose manifest is missing** from the store (its file in `snapshots/` deleted
  by hand or lost in a copy) is kept in the mirror: while the store misses one, a sync
  removes no snapshot from the mirror, and says so. Copy the file back from the mirror
  ([command line](command-line.md#a-snapshot-whose-manifest-is-missing)).
- **A sync cut short** (the game closed, a drive pulled) is caught up by the next one; until
  then the mirror's newest backup may not restore.
- **It needs about as much space as the backups themselves,** and grows with them. Like
  backups, a mirror keeps [some space free](#when-the-disk-is-nearly-full) on its drive. When
  less is left, your backups go on as usual, the mirror stops growing, and chat warns after each
  backup that the mirror was not updated. The mirror keeps every backup it already has. Once
  there is room again, the next backup brings it up to date.
- **To start a mirror again from nothing,** move its folder (`<folder>/<world>`) somewhere else,
  or delete it. The next backup creates the folder again and copies everything into it. If the
  folder holds other files, or the mirror of another store, Dragon Backup leaves it alone and
  warns in chat, so nothing there is overwritten.

On a network share or in a synced folder, the notes on such places
[above](#local-drives-network-drives-and-synced-folders) apply to mirrors too.

## Damaged backups

A failing disk can change stored data without any program noticing, and because most backups
store only what changed, later backups build on earlier ones. So Dragon Backup checks the
stored backups themselves: after each backup, in the background and at low priority, it
rebuilds about 1/24 of the stored chunks and files and compares them with the hashes recorded
when they were backed up, a different share each time (`storeCheckEvery` in the
[settings](settings.md)). A check that is interrupted, for example by a power cut, does the same
share again after the next backup.

When it finds damage:

1. It checks everything else in the store at once, to learn the full extent.
2. With [mirrors](#mirrors), it replaces everything damaged that a mirror holds undamaged,
   trying each mirror in turn.
3. It shows an error in chat, which `/dragonbackup problems` keeps for operators who are not
   online.
4. If anything is left to repair, a new backup starts by itself. It reads the whole world and
   repairs every damaged chunk and file that the world still has as it was stored, which also
   repairs the earlier backups that use them. What has changed in the world since is stored again
   whole, so that this backup and all later ones are complete.

What neither a mirror nor the world has cannot be repaired. The backups that need it are kept, as
everything else in them is sound, and restoring one of them stops and names the damage. If a
mirror was not connected at the time, connect it: the repair is tried again after each backup. In
any case, check the disk: one that has damaged data once may do so again.

## When the disk is nearly full

Backups keep some space free on the disks they write to (the store's, the temporary copy's
and each [mirror](#mirrors)'s), so that the game and other programs can still save: 1 GB or a
tenth of the world's size, whichever is larger.

- **Before a backup:** with less than that free, the backup does not start, and chat says
  so in red, with how much is free and where. A scheduled backup is skipped (and counts
  toward the warning after several failed scheduled backups). When a full copy of the world
  would leave less than that, scheduled backups say so when they start.
- **While it runs:** the temporary copy stops if the free space falls below that (on APFS,
  Btrfs and XFS the copy takes almost no space; elsewhere it is a full copy). The backup
  checks the space as it writes, and stops before less is left.
- A backup stopped either way leaves no backup: the earlier ones are untouched, and its
  temporary copy is deleted at once.

`force` backs up anyway: `/dragonbackup start force` (also `start all force`,
`start environment force`, or `force` after a chunk backup's corners). If the disk then
fills up, the backup stops the same way and the store stays whole. The risk is to the
game: the world may be saving to the same disk, and a save that fails for want of space can
lose recent changes or damage the world's files. Free some space, or move the backups
(`backupStore`) and temporary copies (`tempCopyBase`) to a drive with more room, rather than
forcing backups as a habit.

Restores keep the same reserve where they write the restored world (or game folder): a
restore needs room for a full copy of what it restores, plus 1 GB or a tenth of the size of
what it restores, whichever is larger. With less, the restore does not start, and chat says how much is free and where. A chunk restore
rewrites only a few region files, so it needs just 1 GB free. What a restore replaces is kept
until the second backup after it, so for a while the disk holds both. `force` after the
snapshot numbers (`/dragonbackup restore 42 force`) restores anyway, its pre-restore backup
included; afterwards the disk stays nearly full while the replaced world is kept, so
scheduled backups are skipped until space is freed.

## Deleting backups

Dragon Backup keeps every backup; it never deletes one by itself. There are two ways to delete
backups yourself, and they treat [mirrors](#mirrors) differently:

- **To delete all of a world's backups,** close the game and delete the world's whole folder in
  `dragon_backups/`, including the `private/` folder in it. (If `private/` is left behind, new
  backups of that world fail, because it belongs to the deleted backups.) Mirrors are not
  touched, so you still have a copy if this was a mistake. The world's next backup starts over,
  and chat then warns that the mirror belongs to other backups and was not updated. Move or
  delete the mirror's folder for that world to get a new mirror.
- **To delete chosen backups, or chosen files from every backup,** use the
  [command-line tool](command-line.md) (`delete` and `remove`). It deletes them from the
  mirrors too, so that what you wanted gone is gone everywhere. With `--no-mirror` it leaves
  the mirrors alone, but only until the next backup. To keep a mirror as it is for good, copy
  it to another place first.

Interrupted backups and restores leave things behind: temporary copies, and what a restore
replaced. Each backup start lists them and the next backup deletes them (setting
`autoPruneTempCopies`; with it off they stay until pruned).
`/dragonbackup prune orphaned tempcopies` deletes the temporary copies at once;
`prune orphaned all` also deletes leftovers inside the stores and what restores replaced.
